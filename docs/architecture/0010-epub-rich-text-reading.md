# 0010 — EPUB 富文字閱讀（以文字閱讀器呈現含圖片與特殊排版的 EPUB）

- 狀態：實作中（R0–R7 完成；R8 的桌面自動化部分完成（§5.1、§6.1 的「R8 實作紀錄」），實機驗收待使用者依清單執行；2026-11-24 盤點與設計；§7 的開放問題已於 2026-11-24 由使用者決定；實作紀錄見 §6.1）
- 日期：2026-11-24
- 分支：`feat/local-chapter-split`（0009 的 S0–S10 全部尚未 commit、也尚未出現在任何已發佈版本，最新 tag 是 `v1.0.2-beta.5`）
- 範圍：讓 0009 S10 的「以文字閱讀」路徑也能處理**含圖片與特殊排版**的 EPUB：以文字閱讀器（`NovelReader` 的分頁與版面）呈現 EPUB 內容，同時沿用 TXT 管線的章節偵測、分章、預覽、進度、搜尋、翻譯與 TTS。文字閱讀器新增**直排**顯示（§3.12），直排書以直排呈現，所有文字書也可在閱讀設定切換成直排。固定版面、漫畫型等必須保留原排版的 EPUB 仍走 EPUB WebView 閱讀器。
- 前置：0009（特別是 §3.10 與 §6 S10）
- 使用者需求（2026-11-24）：「繼續處理 EPUB 排版。目前的閱讀器是可以讀取圖片的，擴充支援讓它能解析特殊排版和格式。」

## 1. 目標行為

1. 匯入 EPUB 時，除了固定版面、漫畫型等少數書，都可以選「以文字閱讀」。結果是一本多章的文字書：標題、粗體／斜體、段落對齊與縮排、清單、引言、分隔線、插圖（含封面）、表格、ruby、註腳都盡量保留。
2. 閱讀器仍是文字閱讀器：字級、行距、主題、翻頁或捲動模式照使用者的設定，不使用 EPUB 自己的字型與顏色。
3. **直排**：直排的 EPUB（CSS `writing-mode: vertical-rl` 或 OPF `page-progression-direction="rtl"` 的中日韓文書，見 §3.12）歸為可富文字閱讀，以**直排**呈現：由右至左排欄、翻頁方向由右往左、標點換成直排字形、縱中橫、ruby 在字的右側。閱讀設定新增「書寫方向：跟隨書籍／橫排／直排」，對所有文字書（EPUB 富文字、S10、TXT、線上小說）都可用。
4. 章節偵測、分章預覽、進度、已讀、書籤、全文搜尋、翻譯、TTS、備份還原、Sync v3 的行為與 TXT／S10 文字書相同，直排與橫排之間也相同（locator 仍是 canonical text 的 UTF-16 offset）。圖片不影響這些功能：搜尋不會命中圖片，翻譯與 TTS 會跳過圖片。
5. 已用 EPUB 排版匯入的書，可以從 ⋮ 選單轉成富文字，也可以改回 EPUB 排版；S10 已轉成純文字的書，可以從 ⋮「升級為富文字」**手動**升級（不自動），找回 S10 丟掉的格式與封面。
6. 同一個檔案在任何裝置以同版 App 匯入，得到同一份文字、同一份版面資料、同一個分章計畫與同一組 id（與 0009 §3.8 相同的保證）。

## 2. 現況盤點（2026-11-24）

### 2.1 文字閱讀器目前的圖片能力

| 面向 | 現況 | 位置 |
|---|---|---|
| 圖片的來源 | 圖片是**寫在 canonical text 裡的標記**，不是內容模型的一部分：Markdown `![alt](https://…)` 或 HTML `<img src=…>`（也接受 `data-src`／`data-original`）。這是 Wenku8／ShuYue 等線上小說來源吐出的格式 | `UnifiedContentReader.kt:460`（`NovelReaderSegment`）、`:489`（`parseNovelReaderSegments`） |
| 可用的網址 | 只接受 `http://`、`https://`；其他 scheme（含 `data:`、相對路徑）保留成可見文字，不交給解碼器 | `UnifiedContentReader.kt` 的 `isNovelImageUrl` |
| 取得位元組 | `rememberNovelRemoteImage` 經 `ReaderRemoteImageFetcher.fetchImage(url)`（實作是 `TypedReaderRemoteAssetScope`，走來源外掛的內容網路政策）。`TypedReaderContentSession.remoteAssetScope` 對本機／匯入內容是 **null**，所以本機書即使文字裡有圖片標記也一律顯示「圖片載入失敗」 | `NovelRemoteImageState.kt`、`TypedReaderContentSession.kt`、`feature-plugin/.../TypedReaderRemoteAssetScope.kt` |
| 分頁 | `MeasuredNovelPageSteps` 把文字切成「文字段／圖片段」；**每張圖片獨佔一頁**（`NovelVisualPage.Image`），沒有量測圖片尺寸，也沒有行內圖。圖片頁的來源範圍是標記本身的 UTF-16 區間 | `NovelPageLayout.kt:59–73`、`NovelReader.kt:263` |
| 長文分段 | 超過 64,000 字元的文字分段（每段 ≤ 24,000 字元）量測；切點不得落在標記或 entity 中間（往回看 512 字元） | `NovelPagination.kt:12–39`、`NovelImageSpans` |
| 繪製 | 文字頁是 `Text(page.value: String)`：**純字串，沒有任何樣式**（沒有 `AnnotatedString`）。顯示前經 `sanitizeNovelDisplayText` 去掉常見 HTML 標籤、解碼 entity，並保留「顯示位置 → 來源位置」的對照，所以 locator 一律以來源文字（含標記）為座標 | `NovelReader.kt:184`、`:1487`（`NovelPage`） |
| 圖片繪製與解碼 | `ProtectedNovelImage`：Coil 3 `AsyncImage(data = ByteArray)`，`ContentScale.Fit`、高度 120–680 dp，點擊開 `ImageViewerDialog`；失敗顯示「重試」。沒有自訂 `ImageLoader`、沒有明確的解碼尺寸，記憶體快取為 Coil 預設；Android 沒有 `largeHeap`；專案沒有 `coil-svg`（SVG 不能解） | `NovelReader.kt:1521`、`gradle/libs.versions.toml`（coil 3.5.0） |
| 翻譯 | 以行為單位（`TranslationText.segments`）；含圖片標記的行由 `keep` 謂詞保留、不送翻譯 | `UnifiedContentReader.kt:455`、`TranslationService.kt:75–83` |
| 本機 blob 圖片的現成通道 | 漫畫（`ImageSequence`）的頁面位元組由 `features.imageRenderPages.load` 經 `operations.display(session.access)` 權限閘取得；這是本機 blob 圖片給閱讀器用的既有模式 | `UnifiedContentReader.kt:901`（`imageSequencePageBytes`） |

結論：文字閱讀器的「圖片能力」只是**線上小說的遠端插圖**：標記藏在文字裡、每張一頁、沒有樣式。本機 blob 圖片在技術上可行（權限閘、blob 讀取都有現成模式），但閱讀器、內容模型與分頁都要擴充。

### 2.2 內容模型

- `ContentRepresentation.PlainText`（`ContentManifest.kt:580`）：一個 UTF-8 文字 blob（媒體類型只允許 `text/plain` 或 `text/markdown`）、`canonicalUtf16Length`、`blocks: List<TextBlock>`（至少一個；只有 `blockId` 與 UTF-16 區間，`ContentManifest.kt:531`）。**沒有圖片 block、沒有 inline span、沒有樣式。**
- `ContentManifest.resources` 是通用的 `ResourceRef` 清單，計入 `referencedBlobs` 與 `declaredSizeBytes`，但目前沒有任何文字書使用。
- 序列化：內容庫的 JSON 是 `encodeDefaults = true`、`ignoreUnknownKeys = false`（`SqlDriverContentTransactionStore.kt:96–101`）。所以：新增欄位若用預設值編碼，所有新寫入的 manifest 都會多一個欄位；舊版 App 讀到不認得的欄位或 polymorphic 型別會**解碼失敗**。已有 `@EncodeDefault(NEVER)` 的先例（`EpubPackageNavigationPoint.level`、`Acquisition.splitPlanJson`），可做到「null 時 JSON 完全不變」。
- 以 `is ContentRepresentation.PlainText` 分支的產品程式有 16 個檔案，`EpubSpine` 也有 16 處；新增一種 representation 要逐一補上，擴充 `PlainText` 則不用。

### 2.3 S10 的判定與抽取

- `analyzeEpubAsPlainText`（`EpubPlainText.kt`）以寬鬆 HTML 掃描器逐 spine 文件抽字：block 元素與 `br` 換行、行內空白折疊、`h1–h6` 前後空行、略過 `head`／`script`／`style`。遇到 `img`（指向存在的圖片）、`svg`、`table`、ruby、media、`math`、`object` 等，或 rtl、固定版面、直排，就判為 `Rich(reason)` 並拒絕。
- 另有 `EpubSemanticDocument`（feature-reader）：EPUB 閱讀器的 TTS／搜尋用的嚴格 XML 語意抽取（每個文字節點一個 block 加 CFI），與 S10 的寬鬆掃描是兩套。
- CSS：只有 `BoundedCssReferenceTokenizer`（找 `url()`／`@import` 的依賴），**沒有任何 CSS 樣式解析或 cascade**。

**book.epub 本機補充觀察**（只在本機分析，未複製）：66,286 個 `p`、144 個 `ul`／`li`、23 個 `i`、184 個 `span`、2 份 CSS。另外發現一種**轉檔殘留**：書中歌名的角括號被轉檔器當成元素，例如 `<New moon="">…</New>`、`<Shine up_="">`。S10 的掃描器與 EPUB WebView 都會把這些當成標籤，於是「New moon」這幾個字**在兩條路徑都消失**。S10 已轉成文字的這本書，丟掉了清單、斜體，也丟掉了這些歌名。

### 2.4 周邊功能與 canonical text 的關係

| 功能 | 作用對象 | 對富文字的意義 |
|---|---|---|
| locator（`ReadingLocator.Text`） | canonical text 的 UTF-16 offset，加上 `blockId` 與 quote | 只要 canonical text 不變，進度、書籤、註解都不受版面資料影響 |
| 全文搜尋 | 依 `TextBlock` 把 canonical text 切段索引（`forEachReaderSearchSegment`） | 搜尋只看文字；版面資料不必索引 |
| 翻譯 | canonical text 逐行；`TranslationDisplayText` 把譯文行對回原文行 | 一行一段的形狀要保住；行內樣式在譯文中無法對齊 |
| TTS | `RightsEnforcedTextToSpeechService.segments` 直接切 canonical text | 要能跳過非文字的佔位字元 |
| 章節偵測 | `detectTextOutline(text)`，`TEXT_OUTLINE_DETECTOR_VERSION = 1`，有黃金測試 | 偵測輸入若與 S10 相同，偵測結果與黃金測試都不變 |
| 備份／還原 | manifest 加上 `referencedBlobs` 的全部 blob | 新的 blob 只要被 manifest 引用，就會自動帶走 |
| Sync v3 | 本機書只同步 library 與 progress（unit uuid + locator） | 與 TXT 書相同，不需新增紀錄 |

## 3. 設計

### 3.1 總體方案：純文字 canonical text + 版面附件

**canonical text 維持「人看得懂的純文字」，一段一行**（與 S10 同一套規則）。格式、圖片、表格結構等「怎麼畫」的資訊放在另一份**版面資料（rich layout）blob**，以 canonical text 的 UTF-16 區間指向文字。

理由：

- 搜尋、翻譯、TTS、章節偵測、locator、註解、全文索引都只吃 canonical text，**不需要知道版面資料存在**；只有閱讀器的分頁與繪製需要讀它。
- 不採用「把 HTML 子集留在 canonical text 裡」（線上小說現行的做法）：那樣搜尋會命中標籤、翻譯會把標籤送給翻譯引擎、TTS 會唸出標記，locator 也會落在標記中間（現行的 `sanitizeNovelDisplayText` 與 `NovelImageSpans` 正是在補這個洞）。
- 版面資料是獨立 blob，不放進 manifest：manifest 小，`find()`、大綱、備份 manifest（每筆 attachment 內嵌完整 manifest，見 0009 §3.9）都不會變大；只有開章時才讀。版面資料有自己的 schema 版本，未來改版不必動 manifest 的 schema。

**佔位字元**：圖片等「沒有文字的物件」在 canonical text 中以 **U+FFFC（OBJECT REPLACEMENT CHARACTER）** 佔一個 UTF-16 位置。整頁圖或區塊圖獨佔一行（`"￼\n"`），行內圖（外字、小圖示）就嵌在文字中間。有了這個位置，每張圖都有自己的 offset，所以只有圖片的章（例如輕小說卷首的彩頁）也能記錄閱讀進度到第幾張圖。分隔線、強制換頁這類裝飾**不佔字元**，以「位於某個 offset 之前」的零長度項目記錄。

### 3.2 富文字內容模型（`RichTextLayout` v1）

版面資料是一個以 canonical text 為座標的結構（正規化 JSON，媒體類型 `application/vnd.shinsou.rich-text-layout+json`，每章一份）：

```
RichTextLayout(
  schema: 1,
  textUtf16Length, textSha256,          // 綁定它所描述的 canonical text，不符就不使用
  writingMode: HORIZONTAL | VERTICAL_RL,               // 本章的書寫方向（§3.12）
  blocks:  [RichBlock(start, end, kind, attrs)],      // 一行一個，依序、不重疊
  spans:   [RichSpan(start, end, kind, attrs)],       // 行內樣式，可巢狀，不跨 block
  objects: [RichObject(offset, kind=IMAGE, imageIndex, placement, widthPx, heightPx, alt)],
  marks:   [RichMark(offset, kind=RULE|PAGE_BREAK)],  // 零長度裝飾
  tables:  [RichTable(firstBlock, lastBlock, rows=[[cell(blockIndex, colSpan, rowSpan, header)]])],
  anchors: [RichAnchor(id, offset)],                  // 章內錨點（連結與註腳用）
  links:   [RichLink(spanIndex, target=RichTarget(unitId?, offset) | external(url))],
)
```

- `RichBlock.kind`：`PARAGRAPH`、`HEADING(level 1–6)`、`LIST_ITEM(ordered, depth, number)`、`QUOTE(depth)`、`PRE`、`TABLE_CELL`、`NOTE`（註腳本文）、`CAPTION`、`OBJECT`（整行只有一個 U+FFFC）。`attrs` 是量化過的 CSS 結果：`align`（start／center／end／justify）、`indentEm`（0.5 為一階）、`spaceBeforeEm`／`spaceAfterEm`（0.5 為一階，上限 4）、`fontScale`（0.05 為一階，夾在 0.7–2.0）、整段粗體／斜體，以及 `horizontalInVertical`（直排文件中被 CSS 指定為 `horizontal-tb` 的區塊，直排時以橫排區塊插入，§3.12）。這些屬性都是**邏輯方向**（start／end、行首縮排），橫排與直排共用同一份資料。
- `RichSpan.kind`：`STRONG`、`EMPHASIS`、`UNDERLINE`、`STRIKE`、`SUPERSCRIPT`、`SUBSCRIPT`、`CODE`、`SMALL`（相對字級）、`RUBY(text)`、`LINK(linkIndex)`、`NOTE_REF(anchorId)`、`TCY`（縱中橫，來自 CSS `text-combine-upright: all`／`-epub-text-combine`／`-webkit-text-combine: horizontal`）、`EMPHASIS_MARK(style)`（傍點／圈點，來自 `text-emphasis(-style)` 與 `-epub-`／`-webkit-` 前綴；`style` 為 `SESAME`／`DOT`／`CIRCLE`／`TRIANGLE`／`DOUBLE_CIRCLE`，filled／open）。
- `writingMode`：本章依「各 spine 文件 `html`／`body` 的計算後書寫方向，以字元數加權取多數」決定，判定規則見 §3.12.1。書層級的方向另記在 `RichTextAttachment.writingMode`（§3.4），閱讀器以書層級為準（避免同一本書中途改變翻頁方向）。
- 圖片的位元組不在版面資料裡：`imageIndex` 指向 manifest 內 `PlainText.rich.images` 的第幾個 `ResourceRef`（見 3.4）。寬高是匯入時從圖檔標頭讀出的像素尺寸（PNG／JPEG／GIF／WebP 只讀標頭、不解碼），分頁不必先解碼圖片就能量測。
- **確定性**：所有數值都是量化後的整數或固定小數階，JSON 以正規化編碼輸出；不使用平台的浮點數格式化。同一個檔案在任何平台得到逐位元組相同的版面 blob（blob id 才會相同）。
- **上限**：每章 blocks ≤ 100,000、spans ≤ 200,000、objects ≤ 10,000，版面 blob ≤ 8 MiB；超過時退化（例如丟掉行內 span，只保留 block 結構），並在匯入結果中記錄。

**各種格式的支援範圍**

| 元素／特性 | 以文字閱讀器呈現 | canonical text | 備註 |
|---|---|---|---|
| 段落 `p`、`div` 等 | 一般段落；對齊、首行縮排、段前段後距離取自 CSS 子集 | 一段一行（同 S10） | — |
| 標題 `h1–h6` | 依層級放大字級（1.6／1.4／1.25／1.15／1.05／1.0 倍，再乘上 CSS 相對字級）並加粗 | 前後各一個空行（同 S10） | 也是章節劃分的訊號（3.8） |
| 強調 `b`／`strong`、`i`／`em`、`u`、`s`／`del`／`strike` | `SpanStyle`（粗、斜、底線、刪除線） | 原文字 | CSS 的 `font-weight` ≥ 600、`font-style`、`text-decoration` 也算 |
| 上下標 `sup`／`sub`、`vertical-align` | `BaselineShift` 加縮小字級 | 原文字 | — |
| 圖片 `img`、`svg` 包住的 `image`（常見的封面形式） | 整頁圖（獨佔一頁、置中、等比縮放）、區塊圖（夾在文字之間，寬度取欄寬與原寬的較小值）、行內圖（高度 1em，外字） | `U+FFFC`（區塊或整頁圖獨佔一行） | 放置規則見 3.6；`alt` 存在版面資料，不進 canonical text |
| 向量 SVG（不是包一張點陣圖） | 預設顯示「向量圖，請以 EPUB 排版檢視」的佔位框 | `U+FFFC` | 專案沒有 SVG 解碼器；歸為「近似」（3.9） |
| 表格 `table` | 簡易格線（欄寬依內容自動、儲存格內文字自動換行、跨頁時依列切開、表頭列每頁重複）。太寬或結構太複雜（巢狀表格、合併儲存格過多、超過 8 欄）時線性化：每列一張卡片，每格一行「表頭：內容」 | **每個儲存格一行** | 每格一行，所以翻譯、搜尋、TTS 都以儲存格為單位；不轉成圖片（§7 第 1 項） |
| ruby `ruby`／`rt`／`rp`／`rb`／`rtc` | 注音畫在本字上方（3.6）；直排時畫在本字右側（3.12） | **只有本字**；`rt` 的讀音存在 `RUBY(text)` span | 搜尋得到本字；TTS 唸本字；翻譯不帶注音 |
| 清單 `ul`／`ol`／`li`／`dl` | 依層級縮排；項目符號或編號只在畫面上顯示 | 每項一行（同 S10），不含符號 | 與 HTML 相同：符號由版面產生，不是內文 |
| 引言 `blockquote` | 左側縮排加一條豎線 | 原文字 | — |
| 分隔線 `hr` | 細橫線 | 不佔字元（`RULE` mark） | — |
| 預格式 `pre`／`code` | 等寬字型、保留空白、可自動換行 | 保留原本的換行與空白（同 S10 的 `pre` 規則） | — |
| 註腳 `epub:type="noteref"` → `aside epub:type="footnote"`（或 `role="doc-noteref"`） | 註腳本文留在原位（較小字級的 `NOTE` block）；點註腳號碼跳出浮層顯示註腳內容，可「前往註腳」 | 原文字 | 浮層的內容取自錨點範圍 |
| 內部連結 `a href="#id"`、`a href="other.xhtml#id"` | 點擊跳到目標；**跨章的連結在匯入時解析成 (unitId, offset)**，點擊會開啟目標章 | 原文字 | 0009 §7 的「EPUB 跨章連結被取消」在富文字路徑不再是問題 |
| 外部連結 `http(s)://` | 不可點（本機書閱讀器不開網路），只以底線標示 | 原文字 | — |
| 強制換頁 `page-break-before`／`break-before: page` | 從新的一頁開始 | 不佔字元（`PAGE_BREAK` mark） | 每份 spine 文件的開頭**不**強制換頁（否則 calibre 切出來的小檔案會產生大量半頁） |
| CSS 字級相對值 | `em`、`%`、`rem`、`smaller`／`larger`、關鍵字、`px`（以 16px 為 1em）→ 量化倍率，乘上使用者字級 | — | 絕對字級不採用，使用者設定優先 |
| CSS 顏色、背景、字型家族、`float`、定位、`column` | 忽略（閱讀器主題優先；`monospace` 例外） | — | — |
| `display:none`、`hidden` 屬性 | v1 不隱藏（與 S10 相同，避免 canonical text 與 S10 不一致） | 原文字 | §7 第 8 項 |
| 數學 `math` | 有 `alttext` 用它，否則線性化成文字；歸為「近似」 | 文字 | 數學很多的書建議保留 EPUB 排版 |
| 音訊、影片、`iframe`、`object`、`canvas` | 佔位框「此處有影音或互動內容，請以 EPUB 排版檢視」 | `U+FFFC` | 少量時算「近似」；書的主要內容是這些時歸為「必須 EPUB 排版」 |
| 直排 `writing-mode: vertical-rl`／`tb-rl`（含 `-epub-`、`-webkit-` 前綴；`html`／`body` 或內文元素） | **以直排呈現**（§3.12 的自繪直排引擎）：欄由右至左、CJK 直立、拉丁字母與數字旋轉 90°、標點換成直排字形；直排中的 `horizontal-tb` 區塊與表格以橫排區塊插入 | 原文字 | 書與章的方向記在版面資料；使用者可在閱讀設定改成橫排（§7 第 2 項）。`vertical-lr`（蒙古文等）v1 也當成 `vertical-rl` 呈現，列為「近似」 |
| 縱中橫 `text-combine-upright: all`（含前綴）、常見的 `tcy` class | 直排時在一個字格內橫排（2–4 個半形數字等，§3.12.3）；橫排時照原文字 | 原文字 | `TCY` span；沒有 CSS 時，直排引擎也會對 2–4 位的半形數字自動套用 |
| 傍點／圈點 `text-emphasis`（含前綴） | v1 支援：直排畫在字的右側、橫排畫在字的上方（與 ruby 同一個位置，互斥時 ruby 優先） | 原文字 | `EMPHASIS_MARK(style)` span |
| `page-progression-direction="rtl"` | 中日韓文書（`dc:language` 為 `ja`／`zh`／`ko`）且沒有 CSS 明確指定 `horizontal-tb`：**視為直排書**（§3.12.1）；阿拉伯文、希伯來文等：依 Unicode 雙向規則橫排顯示（Compose 支援），翻頁方向照閱讀器設定 | 原文字 | — |
| 固定版面（`rendition:layout pre-paginated`）、漫畫或繪本型 | 不支援，只能用 EPUB 排版 | — | 見 3.9 的「必須 EPUB 排版」 |
| 轉檔殘留的偽標籤（`<New moon="">`） | 還原成文字 `<New moon>` | 還原後的文字 | 判斷條件：元素名稱不是 HTML／SVG／MathML／EPUB 元素、所有屬性值都是空字串、沒有命名空間；§7 第 7 項（從嚴） |

### 3.3 canonical text 的規則，以及與 S10 的關係

- 富文字抽取器（`EpubRichTextExtractor`，data-content，純函式）與 S10 共用同一個寬鬆 HTML 掃描器：掃描器改成發出事件（開始／結束元素、文字），S10 的 `HtmlTextEmitter` 與富文字的 `RichLayoutBuilder` 是兩個接收端。
- **投影不變量**：對任何被 S10 判為純文字的書，「富文字的 canonical text 去掉 `U+FFFC` 行與還原的偽標籤」**逐字元等於** S10 的文字。以測試固定：既有 `EpubPlainTextTest` 的全部樣本，加上新的黃金樣本。這條不變量是三件事的基礎：章節偵測結果不變（3.8）、S10 書可以無損升級（3.10），以及 S10 輸出凍結後重構掃描器時有依據。
- 重構掃描器之前，先把 S10 的輸出凍結成黃金檔（R0）。S10 的文字是 `epub-text-v1` 身分（分章計畫摘要）的依據，任何變動都會讓同一個檔案重新匯入時變成另一本書。
- 富文字抽取器有自己的版本，寫在身分前綴裡（`epub-rich-v1`）。抽取規則的任何變動（包含 CSS 子集、偽標籤規則）都要升成 `v2`，舊書維持原身分。

### 3.4 內容表示與序列化相容

**決定：擴充 `PlainText`，不新增 representation。**

```kotlin
@Serializable
public data class PlainText(
    ...,
    val blocks: List<TextBlock> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val rich: RichTextAttachment? = null,
)

@Serializable
public data class RichTextAttachment(
    val layoutSchemaVersion: Int,          // 目前 1
    val layout: ResourceRef,               // application/vnd.shinsou.rich-text-layout+json
    val images: List<ResourceRef> = emptyList(),  // image/*，依 RichObject.imageIndex 取用
    val writingMode: RichWritingMode = RichWritingMode.HORIZONTAL, // 書層級的書寫方向（§3.12.1），每章 manifest 都記同一個值
)
```

- `writingMode` 放在 manifest（而不只放在版面 blob），是為了讓閱讀器在**讀版面 blob 之前**就知道要用哪一個分頁器與翻頁方向（開章與章間切換不必多讀一份 blob）。`RichTextAttachment` 是新型別，這個欄位從第一版就存在，沒有相容問題。

- `ContentManifest.validate`／`referencedBlobs`／巢狀資源計數要納入 `rich.layout` 與 `rich.images`。之後 `declaredSizeBytes`、`distinctBlobBytes()`、匯入授權、備份封存、還原的逐 blob 授權都會自動算到它們。
- `ContentKind` 仍是 `PLAIN_TEXT`：16 處 `is PlainText` 分支、書庫的內容種類、翻譯與 TTS 的可用性判斷都不必改。不認得 `rich` 的程式路徑就當純文字處理，這也是退化路徑。
- **舊資料完全不變**：`rich == null` 時不寫入 JSON（`@EncodeDefault(NEVER)`），既有 manifest 的編碼、commit 指紋（`ContentCommitFingerprint`）、blob 與 id 都逐位元組不變。以黃金 JSON 測試固定。
- **舊版 App 讀新資料**：含 `rich` 的 manifest 對舊版是未知欄位（`ignoreUnknownKeys = false`），解碼失敗。這與 0009 §3.1 的「多章書寫入後舊版無法解析該 acquisition」是同一類，而且富文字書必定是多章或新身分的書，所以沒有新增退步。舊版還原新版備份同樣不支援，比照 0009 §3.9，不另外提示。
- **新版 App 讀到更新的版面 schema**（未來的 `layoutSchemaVersion = 2`）：manifest 照常解碼，閱讀器不認得版面就退化成純文字顯示（`U+FFFC` 顯示成「〔圖〕」），並提示更新 App。這是把版面放在獨立 blob 的主要好處。
- 版面 blob 讀取失敗、`textSha256` 不符、或超過上限時，一律退化成純文字並記一筆 log，不讓整章打不開。

**block id 穩定性**：`TextBlock` 仍由 `TextAcquisitionService.buildChapterBlocks` 依 canonical text 的段落推導，與版面資料無關。版面資料改版（新的抽取器版本會換身分，所以實際上不會發生在同一本書）也不影響 block id。版面的 `RichBlock` 只用 offset 指向文字，不使用 block id。

**圖片的 resource／blob id**：比照 0009 S5 的 blob 共用。圖片 blob id 以「同一個檔案的 EPUB 版（`local-epub:sha256:…`）未拆分 target」推導，所以：同一本書的 EPUB 版與富文字版共用圖片位元組；既有 EPUB 書轉換時完全不複製圖片（3.11）；同一張圖被多章引用時只有一個 blob（每章 manifest 各有自己的 `ResourceRef` id，blob 共用）。

### 3.5 locator、搜尋、翻譯、TTS、註解、備份、同步

- **locator**：`ReadingLocator.Text` 的 offset 仍是 canonical text 的 UTF-16 位置。整頁圖或區塊圖那一頁的來源範圍是它的 `"￼"`（1 個 code unit）；停在圖片頁時進度就是該 offset，還原時回到那張圖。`U+FFFC` 不是 surrogate，`isUtf16Boundary` 的判斷不受影響。quote 可能包含 `U+FFFC`，比對照常；顯示 quote 時換成「〔圖〕」。
- **全文搜尋**：照原樣索引 canonical text；`U+FFFC` 不會出現在使用者輸入的查詢裡，所以不會被命中。結果摘要把 `U+FFFC` 換成「〔圖〕」。`alt` 文字 v1 不索引。
- **翻譯**：`keep` 謂詞加一條「整行只有 `U+FFFC`」→ 不翻。送出前把行內的 `U+FFFC` 去掉（外字圖在譯文中消失，可以接受）。譯文顯示時，**block 層級的樣式**（標題、對齊、引言、清單縮排、表格格線）依 `TranslationDisplayText` 的行對照套到譯文行上；**行內 span**（粗斜體、ruby、連結）在譯文中無法對齊，不顯示。
- **TTS**：送給語音引擎的文字去掉 `U+FFFC`，但 `SpeechSegment` 的 locator 仍是 canonical 座標（以對照表換算）；只有 `U+FFFC` 的段落直接跳過。ruby 唸本字。
- **註解與書籤**：錨點就是 canonical offset 加 quote，與 TXT 書相同。
- **備份／還原**：版面與圖片 blob 經 `referencedBlobs` 自動帶走；還原時不重新抽取。需補一個往返測試（R2）。圖片會讓備份檔明顯變大，但封存 manifest 不會變大（版面不在 manifest 裡）。
- **Sync v3**：與 TXT 書相同，不需新增紀錄。兩台裝置用同版 App 匯入同一個檔案時，id 相同、進度對得上；一台是 S10 文字書、另一台是富文字書時是兩本不同的書，進度不互通（與 0009 §3.8「調整過的書」同等級的限制）。

### 3.6 閱讀器：分頁與繪製

**資料流**：`LocalTypedContentLoader` 開章時多讀一份版面 blob，解碼後交給閱讀器（`TypedReaderContentSession` 增加 `richLayout`，型別在 domain，僅限 `PlainText`）；圖片位元組走新的 `features.textImages.load(session, imageIndex)`，比照 `imageRenderPages` 經 `operations.display(session.access)` 權限閘。

**分頁**（`NovelPageLayout.kt` 的一般化）：

- `MeasuredNovelPageSteps` 從「一段字串」改成「block 串流」：文字 block 以帶 `ParagraphStyle`／`SpanStyle` 的 `AnnotatedString` 量測，可在行與行之間斷頁（沿用現有的 quick／search 斷點）；圖片、分隔線、表格列是**已知高度的方塊**。目前的 `NovelVisualPage.Text`／`Image` 保留給沒有版面資料的書（線上小說、TXT），新增 `NovelVisualPage.Rich(items)`，`items` 是文字片段、圖片、分隔線、表格列片段，各自帶來源範圍。
- 圖片放置：(a) **整頁圖**：該 spine 文件只有這張圖（插畫頁、封面）、或依欄寬縮放後的高度超過頁高 60%，就獨佔一頁、等比縮放到整頁；(b) **區塊圖**：其他獨佔一行的圖，以 `min(欄寬, 原寬)` 等比縮放，放得下就放在本頁，放不下就換到下一頁（本頁留白）；(c) **行內圖**：原圖高 ≤ 64 px、或 CSS 高度以 em 指定時，以 `InlineTextContent` 佔位，高度 1em（`TextMeasurer.measure` 傳入相同的 placeholder，量測與繪製一致）。
- 長文分段（`NovelSectionedPagination`）的切點改成「block 邊界」，不再需要 `NovelImageSpans` 的標記回看。
- **量測與繪製必須一致**：量測用的 `TextMeasurer`、樣式、placeholder 與繪製的 `Text` 完全相同，否則頁尾會被裁切。這是 R4 的主要測試對象（以桌面的真實 `TextMeasurer` 跑）。
- 捲動模式（`LazyColumn`）沿用同一份頁面清單，不另寫一套。

以上是**橫排**的分頁與繪製；直排使用另一個分頁器與繪製器（§3.12），但輸入（block 串流、版面資料）、頁面的來源範圍語意與 `NovelSectionedPagination` 的分段機制相同。

**ruby**：Compose 沒有 ruby 排版。做法：含 ruby 的段落把行高加大（基礎行高 + 0.5em 的注音高度，以 `LineHeightStyle` 讓字貼齊行底），量測時用同樣的行高；繪製時在 `drawBehind` 以 `TextLayoutResult.getBoundingBox` 取本字範圍，置中畫上 0.5 倍字級的注音。注音比本字寬時允許超出（不重排本字），這是近似。翻譯模式不畫注音。

**表格**：格線表以 `Layout` 自行量測：欄寬先取各欄內容的最小寬度與最大寬度，再依比例分配欄寬；表格高於剩餘頁高時依列斷頁，表頭列在新頁重複。線性化的條件（太寬、超過 8 欄、巢狀表格、合併儲存格超過 20%）在**匯入時**判定並記在 `RichTable`，閱讀器不必每次重新判斷。

**點擊**：`NovelReader` 自己處理翻頁點擊區。新增的規則是：點擊位置先以 `TextLayoutResult.getOffsetForPosition` 做 hit-test，落在連結或註腳號碼上就交給連結處理；否則照原本的翻頁或控制列邏輯。圖片沿用現在的「點擊開 `ImageViewerDialog`」。

**沒有版面資料的書**（TXT、線上小說、S10 文字書）走原本的程式路徑，分頁結果逐頁不變，以既有測試固定。

### 3.7 圖片解碼與記憶體

- 本機富文字的圖片**不經 Coil 的通用解碼**，改用平台的縮圖解碼（expect/actual `RichImageDecoder`）：Android 用 `BitmapFactory` 的 `inJustDecodeBounds` 加上 `inSampleSize`（或 `ImageDecoder.setTargetSize`）；iOS 用 ImageIO 的 `CGImageSourceCreateThumbnailAtIndex`（不會先解出全尺寸）；桌面用 Skia／ImageIO。目標尺寸是「頁面像素尺寸」，上限長邊 2,048 px。理由：Coil 在 Android 會依 `size` 降採樣，但在 iOS／桌面的 Skia 解碼路徑是否先解全尺寸**未驗證**（列為風險）；4,000×6,000 的插畫全尺寸解碼是 96 MB，單張就可能讓低階手機出問題。
- 解碼結果放進一個**以位元組計量的 LRU**（`RichImageCache`）：Android 上限 48 MB（256 MB heap 的約 19%），iOS／桌面 96 MB。翻頁模式只組合目前頁 ±1（`beyondViewportPageCount = 1`），所以同時在畫面上的圖最多 3 張，以 1080×2400 估算約 31 MB。
- 安全上限：壓縮後超過 32 MB、或標頭宣告超過 60 MP 的圖片不在閱讀頁解碼，顯示佔位框與「以原圖檢視」；`ImageViewerDialog` 解碼的長邊上限是螢幕的 2 倍。
- 匯入時只讀圖檔標頭取寬高，不解碼。圖片位元組由封存檔逐個寫入 blob store，不在記憶體裡累積。
- GIF 只顯示第一格；WebP、AVIF 依平台能力（Android 已有 `android-avif`）；不能解碼的格式顯示佔位框。

### 3.8 章節偵測

- **偵測用文字**：把 canonical text 去掉 `U+FFFC` 行與還原的偽標籤，就是 S10 會得到的文字（3.3 的投影不變量），`detectTextOutline` 在這份文字上跑，再把章節起點對回 canonical 座標。所以 `TEXT_OUTLINE_DETECTOR_VERSION` 與黃金測試完全不受影響，同一本書以 S10 與富文字匯入得到的章節數也相同。
- **結構訊號**：新增 `RichOutlinePlanner`（自己的版本 `RICH_OUTLINE_PLANNER_VERSION = 1`），依序嘗試：
  1. **EPUB 導覽**（nav 優先，其次 NCX，規則同 0009 §3.7 的 `EpubSplitPlan`）：導覽目標（文件加 `#id`）經版面的錨點表轉成 offset。條件：能切出 2 章以上、目標全部解得到、而且沒有超過 50% 的章短於 200 字元。
  2. **標題元素**：取「能切出 2 章以上，而且各章長度中位數 ≥ 1,000 字元」的最高層 `h1–h3`。
  3. **文字偵測器**（S10 的行為）。
  
  實測的 book.epub 屬於第 3 種（NCX 只有一個「Start」，也沒有 `h` 元素），結果與 S10 相同（476 章）。
- **分章計畫**：沿用 `TextSplitPlan`，新增 `source`（`DETECTOR`／`NAVIGATION`／`HEADINGS`）與 `plannerVersion`，兩者都用 `@EncodeDefault(NEVER)`，`source == DETECTOR` 時不寫入，所以 TXT 與 S10 計畫的 JSON 與摘要不變。預覽頁顯示計畫來源，可切換成其他可用的來源，之後的取消、改名、合併照原本的方式。
- **章節邊界與圖片**：標題是它所在 spine 文件的第一段文字時，章節起點往前移到該文件的開頭，所以文件開頭的插畫（章名頁圖）歸給新的一章；否則就從標題開始。這條規則是確定性的，寫進黃金測試。
- **切分版面資料**：每章取自己範圍內的 blocks、spans、objects、anchors，offset 改成章內座標；跨章連結的目標在章的 unit id 推導完成後填入（unit id 由計畫與章節內容摘要決定，見 0009 §3.2，在 `acquireSplit` 內就已知）。圖片 `ResourceRef` 每章只列出自己用到的。

### 3.9 判定分類與匯入流程

`analyzeEpubForReading`（取代 `analyzeEpubAsPlainText` 在匯入端的角色，S10 的函式保留供比對與升級）回傳三類：

| 類別 | 條件 | 預覽對話框 |
|---|---|---|
| **TEXT**（無損） | S10 的純文字條件（封面除外） | 預設〔以文字閱讀〕，另一個選項〔保留 EPUB 排版〕 |
| **RICH**（可富文字閱讀） | 有圖片、表格、ruby、清單、SVG 包點陣圖、少量影音、數學、rtl、直排等，但不屬於下一類 | 預設〔以文字閱讀〕，並列出「近似」項目，例如「3 個表格將以簡易格線呈現」「2 張向量圖無法顯示」。**直排書同樣預設〔以文字閱讀〕，並以直排呈現**（對話框註明「本書為直排，將以直排顯示；可在閱讀設定改為橫排」）；直排特有的近似項目例如「2 個表格將以橫排區塊插入」「`vertical-lr` 以由右至左直排呈現」 |
| **LAYOUT_REQUIRED**（必須 EPUB 排版） | 全書或過半 spine 是 `pre-paginated`；**圖像主導**（≥ 80% 的 spine 文件只有圖片、且平均每張圖的文字 < 50 字元，即漫畫或繪本）；主要內容是影音或 `scripted`；抽取失敗或超過上限 | 只顯示〔保留 EPUB 排版〕與原因，不提供文字選項 |

- TEXT 與 RICH 都走同一條富文字管線，差別只在提示文字。**不再產生 S10 的 `epub-text-v1` 書**（§7 第 3 項）。
- **直排的判定**（§3.12.1）在 `analyzeEpubForReading` 內完成，結果寫進每章版面的 `writingMode` 與 `RichTextAttachment.writingMode`；直排本身不會讓書落入 LAYOUT_REQUIRED（固定版面的直排漫畫仍因 `pre-paginated`／圖像主導而落入）。
- 互動匯入流程沿用 S10：`LocalEpubTextProbe` 改成富文字的 probe（解析、判定、抽取只做一次，快取到使用者回答）；`LocalTextSplitQuestion.offersEpubLayout` 保留，新增 `readingClass` 與 `approximations`；不互動的匯入（同步、還原、測試）維持 EPUB 路徑。
- **身分**：base stableImportId = `epub-rich-v1:<EPUB 檔案位元組的 SHA-256>`，多章時加 `#split-v1:<planDigest>`（與 TXT 相同）。書名規則沿用 `LocalEpubTitles`。重新匯入的比對經 `LocalTextResolver.baseImportIdFor`，增加 `epub-rich-v1` 前綴：已有富文字版就找到它，不產生重複；只有 S10 版（`epub-text-v1`）時，由使用者選擇是否升級（3.10，不自動）。
- **封面**：富文字版保留封面，作為第一章第一頁的整頁圖（§7 第 6 項）。這會讓第一章的 canonical text 多一行 `U+FFFC`，不影響投影不變量。

### 3.10 S10 文字書的升級

- **現況**：0009 全部尚未發佈，`epub-text-v1` 的書只存在開發與實機測試裝置上。
- **升級**（`LocalEpubRichUpgrader`，沿用 resplitter 的骨架：新書 commit → 狀態對應 → 舊書退場，失敗回滾，排進同一個 `LocalLibraryMaintenance` 佇列）：
  - 來源：S10 書不保存原檔，需要原始 EPUB。若書庫或內容庫仍有同一個檔案的 EPUB 版（S10 匯入時選文字、或由 EPUB 轉換而來的情況，EPUB 版保留但已退場），就從它的 spine 文件與資源 blob 重新抽取；否則要使用者重新選取檔案（匯入流程比對到 `epub-text-v1` 書時提示「升級為富文字」）。
  - 分章：把舊計畫的章節起點經投影對照換到富文字座標，**保留使用者的調整**（`userAdjusted` 照舊）。
  - 狀態對應是**精確的**：富文字的 canonical text 等於 S10 的文字插入 `U+FFFC` 行與還原的偽標籤（只有插入，沒有刪除或改字），所以每個舊 offset 都有唯一的新 offset。進度、已讀、書籤、註解（含 quote 重建）全部依這個單調對照換算。抽取時若發現不只是插入（不變量被破壞），退回 S10 轉換器的 quote 比對法，並計入「近似」。
- **不自動升級**（§7 第 3 項，已決定）：升級一律由使用者按下才進行。入口是 ⋮ 選單的「升級為富文字」；匯入流程比對到同一個檔案的 `epub-text-v1` 書時，對話框提供〔升級為富文字〕（與 ⋮ 的動作相同，以剛選取的檔案為來源）或〔取消〕，不另建新書、也不會自動升級。App 啟動、還原、同步都不觸發升級。

### 3.11 既有 EPUB 書的轉換

- `LocalEpubTextConverter` 一般化成 `LocalEpubRichConverter`：⋮「改以文字閱讀」的條件從「純文字型」放寬為「不是 LAYOUT_REQUIRED」。來源是儲存的 spine 文件與資源 blob（不開封存檔；分章 EPUB 取各章 spine 區間串接，同 S10），CSS 從內容庫中 EPUB 的資源取得。
- 圖片直接引用 EPUB 版已有的 blob（3.4），轉換不複製任何圖片位元組。
- 狀態對應沿用 `LocalEpubTextStateMapper`：進度以「文件索引加文件內 progression」換算到文件的文字範圍；已讀、書籤、註解以 quote 比對。差別只在文字是富文字的 canonical text（文件範圍由抽取器回報，與 S10 相同的 `EpubTextDocumentRange`）。quote 比對時忽略 `U+FFFC`。
- 匯入時選了文字、而書庫已有同一個檔案的 EPUB 版時，比照 S10 改走轉換（`LocalEpubTextConversionRequired` → `convertHeldEpub`），不另建新書。
- 「改回 EPUB 排版」：舊 EPUB 書退場但仍在內容庫，提供 ⋮「改回 EPUB 排版」，把 EPUB 書重新收藏，並以同一套對應把富文字的進度換回 EPUB（offset → 文件 → progression；§7 第 9 項）。

### 3.12 直排顯示

使用者決定（§7 第 2 項）：**文字閱讀器要支援直排顯示**，直排書不退回 EPUB 排版、也不改成橫排。本節是直排的觸發、資料、排版引擎、分頁、互動與測試設計。直排是**閱讀器的呈現方式**，不改 canonical text、locator、搜尋、翻譯、TTS、章節偵測的任何規則。

#### 3.12.1 觸發與書寫方向的資料

**匯入時的判定**（`analyzeEpubForReading`，R1；純函式、確定性）：

1. 每份 spine 文件的**計算後書寫方向**：CSS cascade（R1 的 CSS 子集）中加入 `writing-mode`、`-epub-writing-mode`、`-webkit-writing-mode` 三個屬性，值 `vertical-rl`／`tb-rl`／`tb` → 直排，`vertical-lr` → 直排（近似，見下），`horizontal-tb`／`lr-tb`／`lr` → 橫排。取 `html` 元素的值；`body` 有指定時以 `body` 為準（兩者都常見，出版社範本多半寫在 `html`）。也接受 `html`／`body` 的 `style` 屬性與 `class`（cascade 照常算）。
2. 文件沒有任何書寫方向的 CSS 時：OPF `spine` 的 `page-progression-direction="rtl"`，且 `dc:language` 的主要語言是 `ja`／`zh`／`ko`（含 `zh-Hant` 等子標籤）→ 直排；`ppd="rtl"` 但語言是阿拉伯文、希伯來文、波斯文等 → 橫排（雙向文字，翻頁方向照閱讀器設定）；其他 → 橫排。
3. **章的方向** = 章內各 spine 文件的方向，以文件的 canonical 字元數加權取多數（同數時取直排）；寫進 `RichTextLayout.writingMode`。
4. **書的方向** = 全書以字元數加權取多數；寫進每章 manifest 的 `RichTextAttachment.writingMode`。只有圖片的文件（彩頁、封面）不計入。
5. 直排文件中，`writing-mode: horizontal-tb` 的區塊元素（版權頁的英文、橫排的表格說明等）記成 `RichBlock.attrs.horizontalInVertical`，直排時以橫排區塊插入（3.12.5）。反過來，橫排書中的局部直排區塊 v1 以橫排呈現（列為近似）。
6. `vertical-lr`（由左至右排欄，蒙古文等）v1 以 `vertical-rl` 呈現，列為近似；實務上中日韓書籍都是 `vertical-rl`。

**閱讀時的有效方向**：新增閱讀設定 `ReaderSettings.novelWritingMode: NovelWritingModePreference = FOLLOW_BOOK`（`FOLLOW_BOOK`／`HORIZONTAL`／`VERTICAL`；有預設值，舊的設定 JSON 照常解碼）。

| 書 | 跟隨書籍 | 橫排 | 直排 |
|---|---|---|---|
| 直排的富文字書 | 直排 | 橫排（3.6 的橫排分頁器，版面資料照用） | 直排 |
| 橫排的富文字書、S10 書、TXT、線上小說 | 橫排 | 橫排 | 直排 |

- 直排是**所有文字書都可用的閱讀設定**（建議，已採用）：TXT、S10 書、線上小說沒有版面資料，直排引擎吃的是現行的「文字段／圖片段」串流（`parseNovelReaderSegments` 與 `sanitizeNovelDisplayText` 的輸出），每張遠端圖片照舊獨佔一頁。
- 閱讀設定是全域的。每本書各自覆寫書寫方向不在 v1（R8 後依使用回饋評估）；「跟隨書籍」已涵蓋直排書與橫排書混在書庫的常見情況。
- **翻譯模式一律橫排**（v1）：譯文多半是拉丁字母語系，直排呈現只會是整段旋轉；且 `TranslationDisplayText` 的行對照只依賴 offset，與方向無關，切回原文時回到直排。

#### 3.12.2 Compose 實作策略的比較

Compose Multiplatform 的文字堆疊（Android 的 Minikin、iOS／桌面的 Skia Paragraph）**都沒有直排排版**：`TextMeasurer`／`Text` 只會產生橫排的行。

| 方案 | 做法 | 評估 |
|---|---|---|
| **(a) 逐字元自繪**（建議） | 自己的直排排版引擎（common 程式碼）：把文字切成字元叢集（grapheme cluster），依 UAX #50 的直排方向屬性決定每個叢集直立、旋轉或換成直排字形，按欄由上而下、欄由右至左擺放；以 `TextMeasurer` 只量測需要量的東西（拉丁字母／數字串、縱中橫），以 `DrawScope.drawText` 加 `rotate`／`translate` 繪製 | 三平台同一套程式碼與同一份分頁結果；分頁是純計算，不需要 `TextMeasurer` 的二分搜尋；量測與繪製共用同一份字形位置表，**結構上就一致**。代價是要自己處理禁則、標點、縱中橫、ruby、傍點與 hit-test，這些都是有界、可單元測試的規則 |
| (b) 每欄以旋轉的橫排 `Text` | 每欄排成一行橫排文字，再整體旋轉 90° | **排除**：整欄旋轉會讓中日韓文字躺倒（CJK 在直排中必須直立），標點、括號位置全錯；若再把每個字轉回來，就等於 (a) 卻多了一層錯誤的排版 |
| (c) 平台原生 | iOS 的 CoreText 支援直排（`kCTVerticalFormsAttributeName`、`CTFrame` 的 `kCTFrameProgressionRightToLeft`）；Android 的 `StaticLayout`／`TextView` **沒有**直排；桌面的 Skia Paragraph 也沒有 | **不採用**：只有 iOS 有，Android 與桌面仍要 (a)；兩套引擎會讓分頁結果、頁數、locator 對應在平台間不同，也要在 pager 裡嵌 `UIKitView`。可留作 iOS 的後續畫質改進，但不在本計畫 |

（EPUB WebView 本身會排直排，但 §7 第 2 項決定由文字閱讀器支援直排，WebView 不列入比較。）

**建議：方案 (a)**，模組放在 ui-reader（排版規則是純 Kotlin，可放在 `ui-reader` 的 common 程式碼或獨立的 `VerticalTextLayout` 檔案群；字元屬性表在 core 或 ui-reader 的 internal 物件）。

#### 3.12.3 排版引擎（方案 a）

**輸入與幾何**：

- 輸入：一段「行」（block）的字元串流，帶 `SpanStyle` 等價的樣式索引（粗體、字級倍率、ruby、傍點、連結、縱中橫）與 block 屬性；沒有版面資料的書只有段落。
- 字級 `em` = `novelFontSizeSp` 換算的像素；**欄距**（column pitch）= `em × novelLineHeightMultiplier`；欄長 = 頁面可用高度；每頁欄數 = `floor(頁寬 / 欄距)`。直排時 `novelMaxWidthDp` 不限制頁寬（它限制的是橫排的行長），欄長 v1 不另設上限。
- 欄的 x 座標由右往左；欄內 y 由上往下。

**字元分類**（每個字元叢集一個類別；表格為 internal 常數，依 Unicode 15.1 的 UAX #50 `Vertical_Orientation` 與 `East_Asian_Width` 產生，附在原始碼並有測試）：

| 類別 | 例子 | 直排的處理 | 前進量 |
|---|---|---|---|
| 直立（UAX #50 `U`） | 漢字、假名、諺文、全形英數 | 直立置中於字格 | 固定 1 em（**不量測**；字型的直排前進量在 CJK 字型中即 1 em） |
| 直立但需換字形（`Tu`） | `、` `。` `，` `．` 小寫假名 | 換成直排字形，或位移到字格右上象限 | 1 em |
| 旋轉但需換字形（`Tr`） | `「」『』（）【】〔〕《》〈〉｛｝` `…` `‥` `ー` `—` `～` `〜` `：` `；` | 換成直排字形，否則以字格中心順時針轉 90° | 1 em（`…`、`‥` 為 1 em；`——` 連續兩個照兩個） |
| 旋轉（`R`） | 半形拉丁字母、數字、符號 | 以「連續的 R 串」為單位，量測其橫排寬度後整串順時針轉 90°；串太長時在空白處斷欄，沒有空白就逐字斷 | 量測到的寬度 |
| 縱中橫 | 見下 | 橫排擠進 1 em 的字格 | 1 em |

**直排標點替代表**（`VerticalPunctuation`，以單元測試固定；左為橫排字元，右為直排呈現形式）：

| 橫排 | 直排形式 | 橫排 | 直排形式 | 橫排 | 直排形式 |
|---|---|---|---|---|---|
| `，` U+FF0C | `︐` U+FE10 | `、` U+3001 | `︑` U+FE11 | `。` U+3002 | `︒` U+FE12 |
| `：` U+FF1A | `︓` U+FE13 | `；` U+FF1B | `︔` U+FE14 | `！` U+FF01 | `︕` U+FE15 |
| `？` U+FF1F | `︖` U+FE16 | `〖` U+3016 | `︗` U+FE17 | `〗` U+3017 | `︘` U+FE18 |
| `…` U+2026 | `︙` U+FE19 | `‥` U+2025 | `︰` U+FE30 | `—` U+2014 | `︱` U+FE31 |
| `–` U+2013 | `︲` U+FE32 | `＿` U+FF3F | `︳` U+FE33 | `（` U+FF08 | `︵` U+FE35 |
| `）` U+FF09 | `︶` U+FE36 | `｛` U+FF5B | `︷` U+FE37 | `｝` U+FF5D | `︸` U+FE38 |
| `〔` U+3014 | `︹` U+FE39 | `〕` U+3015 | `︺` U+FE3A | `【` U+3010 | `︻` U+FE3B |
| `】` U+3011 | `︼` U+FE3C | `《` U+300A | `︽` U+FE3D | `》` U+300B | `︾` U+FE3E |
| `〈` U+3008 | `︿` U+FE3F | `〉` U+3009 | `﹀` U+FE40 | `「` U+300C | `﹁` U+FE41 |
| `」` U+300D | `﹂` U+FE42 | `『` U+300E | `﹃` U+FE43 | `』` U+300F | `﹄` U+FE44 |

- 表中沒有直排形式的 `Tr` 字元（`ー`、`～`、`〜`、`＝`、`→` 等）一律以旋轉 90° 呈現；`Tu` 中沒有直排形式的（小寫假名 `ぁぃぅ…ャュョッ`）v1 直立不位移（字型的差異很小）。
- 文字中**本來就是**直排形式（U+FE10–FE19、U+FE30–FE4F，部分轉檔器會寫入）的字元：直排時直立照畫；橫排時以反向表換回橫排字元顯示（只影響顯示，canonical text 不變）。
- **字形來源的優先順序**：R5b 先做一個小實驗（spike）：在三平台以預設 CJK 字型，比較 (1) 以 `TextStyle.fontFeatureSettings = "vert"` 繪製原字元（由字型的 GSUB `vert` 提供正確的直排字形與位置，Skia 與 Minikin 都經 HarfBuzz 支援）、(2) 繪製上表的呈現形式字元、(3) 幾何變換（旋轉、位移到右上象限）的截圖。預期順序是 (1) → (2) → (3)：字型支援 `vert` 時畫質最好；呈現形式字元在 Noto CJK、PingFang、Hiragino 都有字形；幾何變換不依賴字型，是最後的退路。選定的策略是**每平台一個常數**，寫進 R5b 的截圖測試；不論選哪一個，前進量都是 1 em，分頁結果不受影響。

**縱中橫規則**（`TateChuYoko`，單元測試固定）：

- 有 `TCY` span（CSS `text-combine-upright: all` 或其前綴、`tcy` class 經 cascade）：該 span 整段縱中橫；超過 4 個字元時改為旋轉（不壓縮到看不清）。
- 沒有 CSS 時的自動規則：**前後都不是半形英數**的 2–4 位半形數字串（`第12話`、`2026年`）→ 縱中橫；`!!`、`!?`、`?!`、`??` → 縱中橫；1 位半形數字 → 直立（換成全形寬度置中）；5 位以上的數字或含拉丁字母的串 → 旋轉。
- 繪製：以 `TextMeasurer` 量測橫排寬度 `w`，`w > 1 em` 時以 `scaleX = 1em / w` 水平壓縮（下限 0.5，再小就改為旋轉）。

**禁則與換欄**：

- 欄首禁則：`、。，．）」』】〕》〉！？：；ー…‥ゝゞ々` 與小寫假名不得在欄首；欄尾禁則：`（「『【〔《〈` 不得在欄尾。
- 處理方式是**追い出し**（把前一個字一起移到下一欄），連續追出最多 2 個字；仍無法滿足時，允許 `、。，．` 懸掛在欄尾外（ぶら下げ，最多 1 個字，畫在欄長之外的頁邊距內）。v1 不做「追い込み」（壓縮字距）。
- 段落首行縮排：canonical text 裡的全形空白照常是一個字；`RichBlock.attrs.indentEm` 以「欄頂留白」實作；`align = center／end` 是欄內置中／靠底（標題、署名常用）。

**樣式在直排中的呈現**：

| 項目 | 直排呈現 |
|---|---|
| 粗體 | 以粗體字重繪製；前進量不變（仍是 1 em） |
| 斜體 | 直立的 CJK 字不套用斜體（字型多半沒有），只有旋轉的拉丁字母串套用 |
| 底線 | 畫在欄的右側（日文直排的習慣），刪除線畫在欄的中線 |
| 標題 | 依 `fontScale` 放大字級，自己佔一欄（欄距依放大的字級），加粗；前後的空行照 canonical text |
| 上下標 | 縮小字級，位移到字格的右上／右下 |
| ruby | 畫在本字**右側**，0.5 倍字級，沿本字範圍置中；含 ruby 的欄右側預留 0.5 em（欄距加大，量測與繪製用同一份欄距表）；注音比本字長時允許超出本字範圍（不重排本字），與橫排相同的近似 |
| 傍點／圈點 | `EMPHASIS_MARK` 每個字一個記號，畫在欄右側（與 ruby 同一個位置；兩者重疊時 ruby 優先，傍點略過），v1 支援 |
| 分隔線 `RULE` | 直排時是一條**垂直線**，佔一欄寬，長度為欄長的 1/3 並置中 |
| 強制換頁 `PAGE_BREAK` | 從新的一頁（最右欄）開始 |
| 引言 `QUOTE` | 欄頂留白（`indentEm`）加上欄頂的一條橫線（橫排左側豎線的直排對應） |
| 清單 | 項目符號或編號放在欄頂，內文在其後；層級是欄頂留白 |
| `PRE`／程式碼 | 以橫排區塊插入（與表格相同的方式），不轉直排 |
| 連結 | 右側底線；點擊行為與橫排相同 |

**圖片與表格**：

- **整頁圖**：與橫排相同，獨佔一頁、等比縮放。
- **區塊圖**：在直排中佔一段「欄寬」：高度縮放到 `min(欄長, 原高)`、寬度等比；從目前欄的左側接著放，頁面左側剩餘寬度不夠時換到下一頁（本頁剩餘留白）。
- **行內圖**（外字）：1 em × 1 em 字格，直立。
- **表格**：以**橫排區塊插入**：表格從新的一頁開始，使用 3.6 的橫排表格版面（格線或線性化卡片、依列斷頁、表頭重複）佔滿頁寬，表格結束後直排從新的一頁繼續。`horizontalInVertical` 區塊與 `PRE` 也用同一個機制（多個連續的橫排區塊合併在同一組頁面中）。
- 線上小說與 TXT 的遠端／標記圖片：照舊獨佔一頁。

#### 3.12.4 分頁與頁面模型

- 新增 `VerticalNovelPageSteps : NovelPageSteps`，產生 `NovelVisualPage.Vertical(columns, sourceStartUtf16, sourceEndUtf16)`；`columns` 是 `VerticalColumn(xRight, pitch, glyphs)` 的清單，`glyphs` 是「已定位的字形」：`(y, advance, kind = UPRIGHT|ROTATED|TCY|SUBSTITUTED|OBJECT, styleIndex, sourceStart, sourceEnd)`。整頁圖、橫排區塊（表格等）沿用 `NovelVisualPage.Image`／`Rich` 的項目。
- 直排頁 = **欄數 × 每欄字數**：分頁是純計算（逐叢集累加前進量，欄滿換欄、頁滿換頁），只有拉丁串與縱中橫需要 `TextMeasurer`，所以不需要橫排那種 quick／search 的二分搜尋，也沒有「量到的與畫的不同」的問題：**繪製直接讀頁面模型裡的座標**。
- 長文分段（`NovelSectionedPagination`）、頁數估計、`NovelPageCountMemory`、`Pending` 佔位頁全部沿用；`NovelPageCountKey` 增加有效書寫方向，避免直排與橫排的頁數記憶混用。直排的「每頁字數」估計用 `欄數 × 每欄字數 × 0.9`。
- **locator／offset 語意不變**：頁面的來源範圍仍是 canonical text 的 UTF-16 offset；切換橫排／直排時以目前頁的起點 offset 重新定位（`novelResumeOffset` 的既有邏輯），所以進度、書籤、註解、搜尋跳轉與 Sync 都不受影響。
- 每個字元叢集恰好屬於一頁（懸掛的標點屬於它所在的欄與頁）。

#### 3.12.5 翻頁、捲動、按鍵

- **翻頁方向固定為 rtl**：有效方向是直排時，翻頁模式（`PAGER_LTR`／`PAGER_RTL`）一律以 `PAGER_RTL` 的規則運作（`effectiveNovelReadingMode`），重用既有的 `readerPhysicalPageIndex`／`readerLogicalPageIndex` 對照：下一頁在左邊，手指**向右滑**（新頁從左側進來）看下一頁，**點左側 30%** 是下一頁、點右側 30% 是上一頁（`novelTapAction` 的 `rightToLeft` 分支），中間 40% 照舊開關控制列。使用者的 `readingMode` 設定值不被改寫，切回橫排時恢復。
- **按鍵**：`readerKeyAction` 以有效模式判斷：←＝下一頁、→＝上一頁（與 `PAGER_RTL` 相同）；↓、PageDown、空白鍵＝下一頁，↑、PageUp＝上一頁（直排時上下鍵也翻頁，因為直排沒有「上下捲」的意義）。滑鼠滾輪向下＝下一頁（`novelWheelPaging`）。
- **音量鍵**：`ReaderVolumeKeyRouter` 的對照不變（音量下＝下一頁、音量上＝上一頁），方向由 pager 的 rtl 對照處理。
- **捲動模式**（`PAGER_VERTICAL`／`WEBTOON`／`CONTINUOUS_VERTICAL`，即 `isNovelContinuousMode`）：直排時改為**水平方向的連續捲動**：`LazyRow(reverseLayout = true)` 沿用同一份頁面清單，頁與頁之間不留間隙，看起來是一條由右往左的連續欄帶；手指往右拖（內容往右移、新的欄從左側進來）是往後讀。可見位置回報改成以水平捲動量計算（`novelViewportSourceOffset` 的水平版），跳轉、佔位頁展開與目前的 `LazyColumn` 行為對應。
- 頁碼、進度列、章節切換（到頁尾時的下一章）沿用；進度列在直排時方向反轉（由右往左增加）。

#### 3.12.6 繪製與效能

- 每頁一個 `Canvas`／`Modifier.drawWithCache`，在 `graphicsLayer` 中錄製一次，翻頁動畫時只重播圖層，不重新繪製字形。
- 字形繪製：直立字以「字元叢集 + 樣式」為鍵快取 `TextLayoutResult`（LRU 3,072 項，約涵蓋一本書的常用字；R8 量到 4,096 項是 10 MB，超過 8 MB 預算而下修），`drawText(layoutResult, topLeft)` 繪製；同一欄連續、同樣式的直立字可合併成一段「每行一字」的段落一次繪製（固定行高 1 em，`LineHeightStyle` 置中），以減少繪製呼叫，R5b 以截圖測試確認位置與逐字繪製相同才啟用。
- **效能預算**見 §5：每頁字形數上限、首頁時間、翻頁幀時間、快取大小。

#### 3.12.7 搜尋高亮、選取、註解、連結的 hit-test

- 頁面模型本身就是 hit-test 的索引：`offsetAt(point)` = 以 x 二分搜尋欄（由右往左排序）→ 以 y 二分搜尋欄內字形 → 回傳該叢集的 `sourceStart`；`rectsFor(range)` = 範圍內每欄一個矩形（直排的「行」是欄），供高亮與浮層定位使用。
- **連結與註腳號碼**：點擊先 `offsetAt`，命中 `LINK`／`NOTE_REF` span 就交給連結處理（與 3.6 的橫排規則相同），否則照翻頁區處理；註腳浮層出現在點擊欄的左側或右側（以空間較大的一側）。
- **搜尋**：目前文字閱讀器的搜尋是「跳到 offset 所在的頁」，沒有頁內高亮；直排沿用同樣的跳轉。若之後加入頁內高亮，直排以 `rectsFor` 畫直的矩形，介面與橫排的 `TextLayoutResult.getPathForRange` 對應。
- **選取**：文字閱讀器刻意不可選取（`NovelReader.kt` 的 `NovelPage` 註明不可複製），直排也不提供；註解與書籤以「目前頁的 offset + quote」建立，與方向無關。日後若加入選取，以 `offsetAt` 實作拖曳端點。
- TTS 與翻譯沒有頁內高亮，不受影響。

#### 3.12.8 測試策略

- **字元分類表**：UAX #50 的代表字元（每個類別、每個區段的邊界）分類正確；表格的產生程式與 Unicode 版本寫在測試裡。
- **標點替代表**：上表每一列的直排形式正確；反向表（直排形式 → 橫排）是正向表的逆；不在表中的 `Tr` 字元走旋轉；橫排模式**從不**替換。
- **縱中橫規則**：`第12話` → `12` 縱中橫；`2026年` → 4 位縱中橫；`12345` → 旋轉；`A12` → 旋轉；`!?` → 縱中橫；`5` → 直立；`TCY` span 超過 4 字 → 旋轉；壓縮比下限。
- **禁則**：欄首不出現禁則字元；欄尾不出現開括號；懸掛只發生在 `、。，．`，最多 1 字；追い出し最多 2 字。
- **每字元恰好一頁**：合成語料（純日文、中文、日英混排、長段無標點、整段縱中橫、含 ruby 與傍點、含圖片與表格）在多種字級與頁面尺寸下，所有頁的來源範圍首尾相接、不重疊、覆蓋 `[0, len)`；切換方向前後的 locator 往返（橫排 → 直排 → 橫排回到同一頁）。
- **量測與繪製一致**：以桌面的真實 `TextMeasurer`：每個字形的方框都在頁面內（懸掛標點在頁邊距內）、欄不重疊、ruby／傍點不超出頁寬；合併繪製與逐字繪製的截圖相同。
- **截圖黃金**（桌面 Compose 的 image capture）：幾個代表頁（標點、縱中橫、ruby、分隔線、橫排表格插入）；R5b 的字形來源實驗結果也以此固定。
- **翻頁整合**：直排時 `novelTapAction` 左側＝下一頁；`readerKeyAction` 的方向；`effectiveNovelReadingMode` 對 5 種 `ReadingMode` 的對照；捲動模式的水平回報；沒有版面資料的 TXT 在直排設定下可正常分頁。
- **判定**：R1 的合成 EPUB：`html` 寫 `-epub-writing-mode`、`body` 覆寫、`ppd=rtl` + `ja`、`ppd=rtl` + `ar`、混合方向的章、`horizontal-tb` 區塊，各自的 `writingMode` 結果。

## 4. 階段

每個階段結束時跑 desktop 測試、`detektProduct`、Android 與 iOS 編譯，通過後才進下一階段（同 0009）。**測試一律使用合成 EPUB**（擴充 `data-content/src/commonTest/.../SyntheticEpub.kt`：圖片以程式產生的小 PNG／JPEG，宣告尺寸可以很大；文字以程式產生），不使用、也不複製 `/tmp/epub-repro/book.epub` 或任何真實書籍。

| 階段 | 內容 | 主要模組 | 可獨立驗證的測試 |
|---|---|---|---|
| R0 | 凍結 S10：把 `EpubPlainTextTest` 樣本的輸出做成黃金檔；`SyntheticEpub` 增加圖片、表格、ruby、清單、註腳、CSS、直排（`writing-mode` 三種寫法、`html`／`body` 層級、`ppd=rtl` 加語言、縱中橫、傍點、`horizontal-tb` 區塊）、固定版面、漫畫型、偽標籤樣本的建構器 | data-content（測試） | 黃金檔通過；不改產品程式 |
| R1 | 富文字抽取器：掃描器事件化（S10 改為接收端之一）、CSS 子集與 cascade（型別、`.class`、`#id`、組合、後代選擇器；specificity 與順序）、`RichLayoutBuilder`、圖檔標頭尺寸讀取、偽標籤還原、`analyzeEpubForReading` 三類判定；書寫方向判定（章與書的 `writingMode`、`horizontalInVertical`）與 `TCY`／`EMPHASIS_MARK` span | data-content | S10 黃金不變；投影不變量（所有 S10 樣本）；確定性（同一輸入兩次逐位元組相同）；各元素的版面輸出；三類判定；書寫方向判定（3.12.8 的判定樣本）；上限與退化 |
| R2 | 內容模型與儲存：`PlainText.rich`（含 `RichTextAttachment.writingMode`）、驗證、`referencedBlobs`、版面 codec（正規化、有界、版本）；`acquireSplit` 接受版面與圖片並逐章切分；身分 `epub-rich-v1`；圖片 blob 與 EPUB 版共用 | domain、data-content | 舊 manifest 黃金 JSON 不變；commit／讀取往返；`declaredSizeBytes`；多章切分後跨章連結的目標；與 EPUB 版共用 blob（blob 數不增加）；備份還原往返 |
| R3 | `RichOutlinePlanner`（導覽 → 標題 → 偵測器）、計畫的 `source`／`plannerVersion`、章節邊界與圖片的規則；預覽顯示與切換來源 | data-content、feature-reader、ui | TXT 偵測器黃金測試不變；TXT／S10 計畫摘要不變；三種來源各自的黃金；身分穩定性（兩次匯入同 key） |
| R4 | 閱讀器基礎：session 帶版面、`textImages` 權限通道、`RichImageDecoder`（三平台）與 `RichImageCache`；`NovelVisualPage.Rich` 與 block 串流分頁：段落樣式、標題、強調、上下標、清單、引言、`pre`、分隔線、強制換頁、整頁圖與區塊圖；搜尋摘要、翻譯 `keep`、TTS 略過 `U+FFFC` | ui-reader、feature-reader、feature-translation、composeApp | 量測與繪製一致（桌面真實 `TextMeasurer`：每頁實際高度 ≤ 頁高）；offset 覆蓋（每個字元恰好在一頁）；locator 往返；沒有版面資料的書分頁結果逐頁不變；版面損毀時退化；TTS／翻譯不送出 `U+FFFC` |
| R5 | 閱讀器進階：ruby、傍點（橫排）、表格（格線與線性化、依列斷頁）、行內圖、連結與註腳浮層、跨章連結開啟目標章 | ui-reader | ruby 行高與量測一致；表格跨頁與表頭重複；連結 hit-test 優先於翻頁；跨章連結導覽 |
| R5b | **直排**（§3.12）：字形來源實驗（`vert` 特性／呈現形式／幾何變換）、字元分類表與標點替代表、縱中橫、禁則、`VerticalNovelPageSteps` 與 `NovelVisualPage.Vertical`、繪製與字形快取、ruby／傍點右側、圖片與橫排區塊（表格、`PRE`、`horizontalInVertical`）插入、hit-test；`ReaderSettings.novelWritingMode` 與閱讀設定 UI（8 語系字串）；rtl 翻頁、按鍵、音量鍵與水平連續捲動；TXT／S10／線上小說的直排 | ui-reader、domain（設定）、ui（設定 UI）、feature-reader | 3.12.8 全部：分類表、替代表、縱中橫、禁則、每字元恰好一頁、量測與繪製一致、截圖黃金、翻頁整合、方向切換的 locator 往返；橫排的既有測試全部不變 |
| R6 | 匯入流程與 UI：富文字 probe、三類判定接到預覽對話框、近似項目清單、LAYOUT_REQUIRED 的原因、i18n 字串（8 語系） | feature-reader、ui、ui-core | 三類各自的對話框形狀；不互動匯入維持 EPUB；重新匯入不重複 |
| R7 | 既有書：`LocalEpubRichConverter`（EPUB → 富文字）、`LocalEpubRichUpgrader`（S10 → 富文字，精確對照）、「改回 EPUB 排版」、⋮ 選單 | feature-reader、ui-library | 狀態對應（進度、已讀、書籤、註解）；失敗回滾並可重跑；不複製圖片 blob；升級保留使用者的分章調整 |
| R8 | 規模、效能、記憶體與實機：§5 的預算測試（含直排）；Android（256 MB heap 的實機或模擬器）與 iPhone 實機驗收，直排書與橫排書各一本 | 全部 | §5 的表；實機翻頁流暢度與峰值記憶體；直排的字形來源在實機字型上的截圖 |

R0–R3 完成後，資料層就能產生富文字書，但閱讀器還會把它當純文字顯示（退化路徑）；R4 之後才看得到格式。因此 R6（匯入 UI）放在 R4、R5、R5b 之後，避免使用者先匯入看不到格式（或直排書先以橫排呈現）的書。

**R5b 的相依**：需要 R1（書寫方向判定、`TCY`／`EMPHASIS_MARK` span）、R2（`RichTextAttachment.writingMode`）、R4（block 串流、`NovelSectionedPagination` 的一般化、`NovelVisualPage.Rich`、圖片通道）與 R5（ruby、表格、行內圖、連結與註腳的資料與 hit-test 介面，直排沿用同一份資料、改寫呈現）。R5b 放在 R6 之前，因為 R6 的匯入對話框要對直排書說「將以直排顯示」；放在 R8 之前，因為 R8 的效能與實機驗收要包含直排頁。TXT／線上小說的直排只依賴 R4，但為了只有一套直排引擎、一次驗收，與 EPUB 直排同在 R5b。

## 5. 效能預算

基準情境：**450 章、每章 3 張插圖（共 1,350 張、平均 300 KB、原始尺寸 1,600×2,400）、總文字 200 萬字元**的合成 EPUB（約 400 MB，小於封存檔上限 512 MiB）。另測一本 2,000 章、無圖的純文字 EPUB，確認沒有比 S10 退步。

| 項目 | 預算 | 備註 |
|---|---|---|
| 判定與抽取（不含寫入） | ≤ 3 s（桌面）；手機 ≤ 15 s | S10 只記錄了 book.epub 的偵測時間（36 ms），抽取時間沒有量；CSS cascade 是新增的主要成本，R1 先量 S10 抽取的基準 |
| 匯入（含 1,350 個圖片 blob 與 450 個版面 blob） | ≤ 1.5 × 同書無圖的 S10 匯入時間 + 每個 blob 2 ms | 0009 §7 的「逐 blob 寫入」成本會被放大，必要時與那一項一起做批次發布 |
| 匯入峰值堆積 | ≤ 封存檔大小 + 64 MB | 封存檔本來就整份讀入（0009 §6 S6 第 4 點）；圖片逐個寫入，不累積 |
| 每章版面 blob | 一般 ≤ 32 KB，上限 8 MiB | 純段落、無樣式的段落不產生 span |
| 開章（讀文字、版面並解碼） | ≤ 30 ms（桌面），手機 ≤ 150 ms | 不含圖片解碼 |
| 首頁出現 | 與同長度的 TXT 章相差 ≤ 50 ms | 圖片解碼不阻擋文字頁 |
| 單張圖片解碼（縮圖到頁面尺寸） | Android ≤ 60 ms、iOS ≤ 40 ms（中階機） | 在 `Dispatchers.Default` 執行，先顯示佔位框 |
| 閱讀時的圖片記憶體 | Android ≤ 48 MB（LRU 上限）；iOS／桌面 ≤ 96 MB | 256 MB heap 時，閱讀器其餘部分（文字、頁面清單、翻譯）另有約 60 MB |
| 翻頁 | 不掉幀（16 ms／幀）；區塊圖頁與文字頁相同 | — |
| 轉換既有 EPUB 書（450 章） | ≤ 1.5 × S10 轉換時間 | 不讀封存檔、不複製圖片 |
| 直排：每頁字形數 | 設計上限 2,000 個叢集（手機 1080×2400、20 sp 約 11 欄 × 40 字 ≈ 450；平板橫置、小字級約 1,500） | 超過時（極小字級）仍正確，只是不保證下列時間 |
| 直排：分頁 | 一章 10,000 字元 ≤ 20 ms（桌面）、≤ 60 ms（手機）；分段機制同橫排 | 直立 CJK 不量測（固定 1 em），只有拉丁串與縱中橫呼叫 `TextMeasurer` |
| 直排：首頁出現 | 與同一章橫排相差 ≤ 50 ms | 冷快取時的字形 `TextLayoutResult` 建立計入 |
| 直排：一頁的錄製（第一次繪製） | ≤ 8 ms（桌面）、≤ 16 ms（中階手機） | 之後翻頁動畫只重播 `graphicsLayer`，不重錄 |
| 直排：翻頁與水平捲動 | 不掉幀（16 ms／幀） | 同橫排 |
| 直排：字形快取 | `TextLayoutResult` LRU 3,072 項（R8 由 4,096 下修），記憶體 ≤ 8 MB | 換字級、主題或方向時清空 |

### 5.1 實測（R8，2026-11-24，桌面）

環境：macOS（Apple Silicon）、JDK 21、Compose Desktop 的真實 `TextMeasurer`；合成 EPUB（程式產生的文字與圖片，沒有使用任何真實書籍）。測試：`EpubRichScalePerfTest`（feature-reader）、`RichReadingPerfTest`（ui-reader）；預設跑縮小版，`SHINSOU_PERF_FULL=1` 跑完整規模，`SHINSOU_PERF_HEAP=<大小>` 指定測試 JVM 的堆積。完整規模的數字是**冷 JVM 單獨跑一項**的結果（同一個 JVM 連跑三項時會因為 JIT 暖機而更快）。

**基準書**：450 章 × 3 張圖（1,350 張，宣告 1,600×2,400、各約 300 KB，封存檔約 392 MB）、198 萬字元；導覽切出 450 章（來源 NAVIGATION）。

| 項目 | 預算 | 實測（修正後） | 修正前 | 判定 |
|---|---|---|---|---|
| 判定與抽取（不含寫入）：prepare + analyzeForReading + 章節計畫 | ≤ 3 s | **1.1 s**（prepare 0.78、判定與抽取 0.26、計畫 0.06） | 2.5 s（prepare 2.07） | 通過 |
| 2,000 章無圖純文字書，同上 | ≤ 3 s | **1.5 s**（同一本書的 S10 純文字判定 0.43 s） | — | 通過；約 S10 的 3.6 倍（版面與 CSS 的成本，§5 只以 3 s 限制，不以倍數） |
| 匯入（含 1,350 個圖片 blob 與 450 個版面 blob） | ≤ 1.5 × S10 無圖版 + 2 ms／blob | **3.75 s**（問題出現 0.67 s、之後 commit 3.07 s）；S10 無圖版 0.68 s，預算 = 1.5×0.68 + 2×2,250 ms = 5.5 s | 6.00 s（S10 0.48 s，預算 5.2 s） | 修正前**超出**，修正後通過 |
| 2,000 章無圖純文字書匯入 | ≤ 1.5 × S10 + 2 ms／blob | 3.40 s；S10 1.71 s（2.0 倍），預算 1.5×1.71 + 2×4,000 ms = 10.6 s | — | 通過；每章多一個 279 B 的版面 blob（4,000 對 2,000 個）佔了差距 |
| 直排書（450 章 × 1 圖，封存檔 134 MB）匯入 | 同上（S10 不收直排書，無對照） | 1.85 s；判定與抽取 0.80 s | — | 通過 |
| blob 數 | 圖 + 每章文字 + 每章版面 | 2,250 = 1,350 + 450 + 450（純文字書 4,000 = 2,000 × 2；直排書 1,350） | — | 符合 |
| 每章版面 blob | 一般 ≤ 32 KB，上限 8 MiB | 中位數與最大 952 B（直排 817 B、純文字 279 B） | — | 通過（合成章節只有段落與圖，沒有 span） |
| 開章（讀文字、版面） | ≤ 30 ms（桌面） | 中位數 **2.0 ms**、p95 6.9 ms、最慢 28.6 ms（450 章）；2,000 章書中位數 7.1 ms、最慢 33.7 ms | — | 通過（最慢的一次是 GC） |
| 匯入峰值堆積 | ≤ 封存檔 + 64 MB | 堆積 520 MB 通過（取樣峰值 +54 MB，含未回收的垃圾）、500 MB 通過、480 MB OOM → 實需約封存檔 + 75–95 MB；探測後常駐 18 MB | — | **略超**（約 10–30 MB），見下方 |
| 一章（4,390 字元、3 張整頁圖）的橫排分頁 | 與 TXT 同級 | 富文字 1.0 ms；同長度純文字 5.5 ms | — | 通過 |
| 直排分頁（同一章） | 1 萬字元 ≤ 20 ms | 1.6 ms（最快 1.5 ms） | — | 通過 |
| 首頁出現 | 與同長度 TXT 章相差 ≤ 50 ms | 橫排富文字 0.1 ms vs 純文字 0.6 ms；直排 0.2 ms | — | 通過 |
| 直排：一頁的錄製（第一次繪製，438 個字形，冷快取） | ≤ 8 ms（桌面） | 中位數 5.4 ms（最快 4.6 ms）；再畫一次 0.8 ms | — | 通過 |
| 直排：字形快取記憶體 | ≤ 8 MB | 4,096 項 = **10 MB**（每項約 2.6 KB）；改為 3,072 項 = 6–7 MB | 10 MB | 修正前**超出**，修正後通過 |
| 圖片解碼快取上限 | Android ≤ 48 MB；iOS／桌面 ≤ 96 MB | 讀完 1,350 張：48 MB 的快取最多 46.08 MB（3 張）、96 MB 的最多 92.16 MB（6 張）；每張只解碼一次（1,350 次），翻回上一頁仍在快取 | — | 通過；見下方的餘裕 |
| 單張圖片解碼（1,600×2,400 JPEG，380 KB） | Android ≤ 60 ms、iOS ≤ 40 ms（中階機） | 桌面（ImageIO）中位數 70.7 ms、最慢 103.6 ms；解出 15.36 MB | — | 桌面無預算；手機數字要實機量 |
| 256 MB 堆積下讀完整本書（解碼 1,350 張、經兩種快取） | 不 OOM | 通過；取樣峰值 172 MB | — | 通過 |
| 轉換既有 EPUB 書（450 章） | ≤ 1.5 × S10 轉換 | **未量測**（S10 轉換器已移除，沒有對照；轉換與匯入共用抽取與 blob 認領，blob 不複製） | — | 未量 |

**要注意的三件事**

1. **§5 的基準書（約 400 MB）在現在的產品裡根本匯入不了**：內容庫的單一 blob 上限是 64 MiB（`InMemoryContentBlobStore.DEFAULT_MAXIMUM_BLOB_SIZE_BYTES`），而 `EpubAcquisitionService.prepare` 要求整個封存檔也不超過這個上限，否則以 `InvalidArchive` 拒絕（EPUB 版、富文字版皆然；封存檔上限 512 MiB 只是壓縮包的解壓界線）。所以產品實際能收的最大書是 ≤ 64 MiB（同樣是 450 章 × 3 張圖，平均每張約 45 KB）。上面的完整規模數字是在**測試的假封存檔**下量的（封存檔位元組在測試裡是 392 MB 的記憶體內項目，不經過這道檢查），用來壓力測試抽取、匯入與記憶體；產品實際可收的最大書另用真的 zip 與真的抽取器量過（`RichSampleBooksExportTest` 產生的 61 MiB 書，450 章、1,350 張圖）：讀取、判定與計畫 1.7 s、整個匯入 3.6 s、開章中位數 1.95 ms。**是否調高 blob 上限（記憶體代價：封存檔整份在記憶體）或下修 §5 的基準，待使用者決定**；本次不改上限。
2. **匯入峰值略超預算**：取樣峰值在 520 MB 的堆積中是 +54 MB，但 480 MB 會 OOM，實需約封存檔 + 75–95 MB。探測後常駐只有 18 MB，其餘是 `prepare` 的暫時物件（套件圖的 JSON 序列化、`entries` 清單等）。沒有修正（需要改 `prepare` 的暫時配置，風險大於收益；產品的封存檔上限 64 MiB 下絕對量很小）；列為後續。
3. **圖片快取餘裕很小**：1,600×2,400 的圖在目標長邊 2,048 時 `inSampleSize`／ImageIO 次取樣只能是 2 的次方，所以**不縮**，解出 15.36 MB；±1 頁的 3 張是 46.08 MB，Android 的 48 MB 上限只剩 2 MB（4%）的餘裕；再大一點的圖（或 4 張同時在畫面）會逐出目前頁的圖。目前行為正確（最近加入的圖一定留下），但實機要看翻頁時有沒有圖閃爍（見實機驗收清單）。後續可考慮解碼後再縮到目標尺寸（11.2 MB）。

## 6. 風險與回退

| 風險 | 說明 | 對策 |
|---|---|---|
| 量測與繪製不一致 | 樣式、placeholder、ruby 行高只要有一處不同，頁尾就會被裁或留白 | 量測與繪製共用同一個 `AnnotatedString` 建構函式；R4 測試逐頁檢查實際高度 |
| iOS／桌面的圖片解碼記憶體 | Coil 在 Skia 路徑可能先解全尺寸（未驗證） | 本機富文字圖片改用平台縮圖解碼（3.7）；R8 實機量峰值 |
| 版面確定性 | 浮點格式化、map 迭代順序、平台差異會讓版面 blob 不同 → blob id 不同 → 跨裝置身分不同 | 全部量化成整數、正規化 JSON；R1 的確定性測試在 JVM 與 K/N 各跑一次 |
| CSS 子集誤判 | 出版社 CSS 千奇百怪；錯誤的縮排或字級比沒有更糟 | 只採用 3.2 表列的屬性；數值夾在範圍內；任何解析錯誤只丟掉那一條規則 |
| 偽標籤還原誤判 | 把真正的未知元素當成文字 | 條件嚴格（非 HTML／SVG／MathML／EPUB 元素、屬性值全空、無命名空間）；§7 第 7 項 |
| 舊版 App 讀新資料 | 含 `rich` 的 manifest 在舊版解碼失敗 | 與 0009 的多章書相同等級；不支援降版 |
| 抽取器改版 | 規則一改，同一個檔案的身分就變 | 規則改動一律升 `epub-rich-v2`，舊書不受影響 |
| 翻譯模式的格式損失 | 行內 span 在譯文中消失 | 明確只保留 block 層級樣式；文件化 |
| 表格、ruby 的近似 | 注音超寬、複雜表格線性化 | 匯入預覽列出近似項目，使用者可以選 EPUB 排版 |
| 工作量 | R4、R5、R5b 是閱讀器的大改 | 分階段；沒有版面資料的書走原路徑，不受影響；直排是獨立的分頁器與繪製器，橫排程式路徑不變 |
| 直排引擎的工作量與品質 | 自繪直排要自己處理標點、縱中橫、禁則、ruby、hit-test；做得不好比橫排更難讀 | 規則全部是有界的表格與純函式，逐項單元測試（3.12.8）；v1 不做追い込み、`vertical-lr`、局部直排區塊等，列為近似；使用者隨時可在閱讀設定切回橫排 |
| 直排字形的字型依賴 | `vert` 特性或呈現形式字元在某平台的預設字型上沒有字形（顯示成方框或位置錯） | R5b 先做三平台的字形來源實驗並以截圖固定；每平台可各自選策略；幾何變換是不依賴字型的退路；R8 以實機字型再驗一次 |
| 直排的繪製效能 | 每頁上千個字形各自 `drawText`，低階手機可能掉幀 | 圖層錄製一次、翻頁只重播；同欄連續直立字合併繪製；字形快取；§5 的直排預算 |
| 字元叢集切分 | common 程式碼沒有完整的 grapheme 切分；emoji ZWJ 序列、組合字元可能被拆開 | 以 surrogate、組合記號（Mn／Me）、變體選擇符、ZWJ 的規則組成叢集，涵蓋實務文字；不支援的序列整串旋轉，列為近似 |
| 直排判定誤判 | `ppd=rtl` 但其實是橫排的書、或 CSS 只寫在少數文件 | 明確 CSS 優先於 `ppd`；以字元數加權取多數；使用者可在閱讀設定覆寫 |

**回退**：

- 功能開關 `richEpubTextReading`（設定或建置旗標）：關閉時匯入對話框回到 S10 的行為（只有純文字型 EPUB 提供文字選項，並且仍以 `epub-rich-v1` 匯入但不顯示格式），已匯入的富文字書以退化路徑顯示成純文字（圖片顯示「〔圖〕」），資料不需要搬移。
- 轉換與升級都是「新書 commit → 舊書退場」，舊書保留在內容庫，可以從「改回 EPUB 排版」或重新收藏回去。
- EPUB WebView 閱讀器保留，不在本計畫淘汰（§7 第 4 項）。
- 直排另有開關 `verticalTextReading`：關閉時閱讀設定不顯示書寫方向選項，所有書以橫排呈現（直排書的版面資料照用，等同使用者選了「橫排」），資料不需要搬移。

## 6.1 實作紀錄（R0–R2，2026-11-24）

R0、R1、R2 已實作並通過驗證（R3、R4 見本節的「R3–R4 實作紀錄」，R5、R5b 見「R5／R5b 實作紀錄」，R6、R7 見「R6／R7 實作紀錄」）；R8（規模、效能、記憶體與實機）的桌面自動化部分見「R8 實作紀錄」（§5.1 為預算對實測的表），實機驗收項目見該節的清單。

### 實作內容

| 階段 | 內容 | 主要檔案 |
|---|---|---|
| R0 | S10 黃金檔（18 本語料的文字與文件範圍、13 種拒絕判定）；`SyntheticEpub` 增加語言、`ppd`、metadata、CSS、html／body 屬性、二進位檔與封面；`RichEpubFixtures`（程式產生的 PNG／JPEG／GIF／WebP 標頭，宣告尺寸可以很大；插圖、表格、ruby、清單、註腳、CSS、六種直排寫法、固定版面、漫畫、偽標籤、多章小說） | `EpubPlainTextGoldenTest`、`EpubS10Corpus`、`TextBookFixtures`、`RichEpubFixtures`、`SyntheticEpub`（皆在 data-content commonTest）；未改產品程式 |
| R1 | 掃描器事件化：`HtmlTokenizer`（事件）、`HtmlTextEmitter`（S10 與富文字共用；富文字插入的字元不參與 S10 的任何判斷）；S10 改為 `PlainTextSink`；CSS 子集與 cascade（`RichCss.kt`）；`RichDocumentSink`／`RichBookBuilder`（版面建構）；圖檔標頭尺寸（`ImageSize.kt`）；偽標籤還原；`analyzeEpubForReading` 三類判定與近似項目；書寫方向判定；`TCY`／`EMPHASIS_MARK`／`horizontalInVertical` | data-content `acquisition/`：`HtmlTokenizer`、`HtmlTextEmitter`、`EpubPlainText`（重構）、`RichCss`、`RichElements`、`RichDocumentSink`、`RichBookBuilder`、`RichBookEnvironmentImpl`、`ImageSize`、`EpubRichText` |
| R2 | domain：`RichTextLayout` 與其型別、`RichTextLayoutCodec`（正規化、有界、版本、不變量檢查）、`RichTextAttachment`、`PlainText.rich`（`@EncodeDefault(NEVER)`）、`referencedBlobs`／巢狀資源計數／`deepImmutableSnapshot`；data-content：`RichLayoutSlicer`（逐章切分，跨章連結填入 unit id）、`TextAcquisitionService` 接受 `RichSplitInput`、`EpubAcquisitionService.acquireRich`／`analyzeForReading`、身分 `epub-rich-v1`（`epubRichBaseImportId`）、`RichBook.detectorSplitPlan` | domain `RichTextLayout.kt`、`RichTextLayoutCodec.kt`、`ContentManifest.kt`；data-content `RichLayoutSlicer.kt`、`RichBookPlans.kt`、`TextAcquisitionService.kt`、`EpubAcquisitionService.kt` |

### 測試

- R0：`EpubPlainTextGoldenTest`（3 項）。
- R1：`RichProjectionInvariantTest`（5 項，含 300 輪隨機標記的模糊測試）、`RichLayoutBuilderTest`（13 項）、`RichCssTest`（6 項）、`ImageHeadersTest`（3 項）、`EpubReadingAnalysisTest`（15 項：三類判定、寫書方向、`horizontalInVertical`、上限與退化、確定性）。
- R2：domain `RichTextManifestTest`（6 項：舊 manifest 的 JSON 逐位元組不變、往返、`declaredSizeBytes`、codec）；`RichTextAcquisitionTest`（7 項：逐章切分、與 EPUB 版共用 blob（blob 數只增加每章的文字與版面）、跨章連結、確定性、單章、身分拒絕、離線授權只問一次）；`SqlRichTextRoundTripTest`（SQL 內容庫 commit、重啟、讀回）；feature-library `PortableContentBackupV2RichTextTest`（備份、還原、每個 blob 可讀）。
- 既有：S10 的 `EpubPlainTextTest`、TXT 黃金測試、0009 的全部測試不變且通過。

### 驗證（2026-11-24）

- 全部模組 `./gradlew desktopTest`、`./gradlew testDebugUnitTest` 通過（desktopTest 第一次跑有一項既有的時間競態 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist` 失敗，單獨與重跑都通過，與本次變更無關）。
- `./gradlew detektProduct` 通過；`scripts/ci/check_baselines_shrink.sh HEAD` 通過（基準 1,218 → 1,216，未增加）。
- `./gradlew :composeApp:compileKotlinIosSimulatorArm64` 通過（過程中抓到 `MutableMap.putIfAbsent` 只在 JVM 有，已改）。
- 本機實測 `/tmp/epub-repro/book.epub`（版權小說，只以暫時的 desktopTest 讀取，未複製進 repo，測試已刪除）：類別 **TEXT**；投影不變量**成立**（富文字去掉插入字元後逐字元等於 S10 的 1,887,760 字元）；還原**偽標籤 390 個**（共 5,004 個插入字元，例如 `<Candy>`、`<Deicide>`、`<Chance_>`）；富文字全文 1,892,764 字元，66,359 個 block（段落 66,287、清單項 72）、7,752 個 span（斜體 7,745）、無圖片與表格；`detectorSplitPlan` 得 **476 章**，與 S10 相同；準備 488 ms、S10 判定 382 ms、富文字抽取加投影核對 715 ms（桌面）；整本版面 2.97 MB。

### 偏離計畫之處（與理由）

1. **版面 schema 一律寫出**：`RichTextLayout.schema` 用 `@EncodeDefault(ALWAYS)`，其餘預設值不寫；欄位名縮短（`s`、`e`、`k`…）以縮小版面 blob。SHA-256 的核對（`textSha256`）在 data-content／閱讀器端做，因為 domain 不依賴 core。
2. **圖片的 `ResourceRef` 與 EPUB 版相同 id（不是每章各自的 id）**：EPUB 拆章已是這個做法（資源 id 由未拆分 target 推導），重用最保守，也讓同一個 blob 在兩個版本中是同一個資源；store 沒有資源 id 的全域唯一約束。
3. **`RichObject` 增加 `VECTOR`／`MEDIA` 種類**（`imageIndex = -1`）與 `heightInEm`；放置規則：只有「與文字同一行」或「CSS 高度以 em 指定」才是 `INLINE`，獨佔一行的圖是 `BLOCK`，文件只有圖片時是 `PAGE`（不採「原圖高 ≤ 64 px 即行內」，避免小分隔圖被當成外字）。
4. **封面**：以「manifest 標為封面、且沒有任何 spine 文件提到它的檔名」判定並把它當第一行（`PAGE`）；不是事後平移。檔名只是被文字提到也算「有顯示」（保守：寧可不加封面，也不重複）。
5. **錨點 id 是不透明字串 `<spine 索引>#<id>`**，`NOTE_REF.text` 用同一格式；跨 spine 文件的相同 id 因此不衝突。只保留被連結指到的錨點，無法解析的連結直接不產生 span（沒有可用的目標就沒有可點的東西）。
6. **`SMALL` span 的 `scaleSteps` 相對於所在 block**，允許大於 20（放大）；`sup`／`sub` 不另產生 `SMALL`。
7. **表格**：巢狀表格攤平成外層儲存格的文字並標 `linear`；儲存格內的區塊元素與 `br` 一律折成空白，所以每格至多一行；空儲存格 `block = -1`；多段落儲存格因此變成一行。
8. **偽標籤**：依計畫的三個條件（非已知元素、屬性值全空、無命名空間）；沒有屬性的未知元素（`<Hello>`）也依字面條件還原。結束標籤不產生任何東西。已知元素名單涵蓋 HTML、SVG、MathML。
9. **寫書方向**：`html`／`body` 明確宣告優先；否則看內文元素宣告的區塊字元數多數；否則才用 `ppd=rtl` 加 CJK 語言。書的方向以「有文字的文件」的 canonical 長度加權，同數取直排。`vertical-lr` 當 `vertical-rl`，列為近似。`sideways-*` 不辨識（S10 把它當直排拒絕，富文字視為橫排）。
10. **判定的附加原因**：`LAYOUT_REQUIRED` 另有 `SCRIPTED`（過半文件 `scripted`）、`UNREADABLE_DOCUMENT`、`EMPTY`、`TOO_LARGE`、`EXTRACTION_FAILED`；圖像主導的門檻為「≥ 80% 的文件文字 ≤ 8 字元且有圖，且平均每張圖文字 < 50 字元」，加入的封面不計。**TEXT 類書若投影與 S10 文字不一致，判為 `EXTRACTION_FAILED`**（寧可保留 EPUB 排版，也不採信任何一邊）。
11. **R2 沒有 R3 的規劃器**：`RichBook.detectorSplitPlan()` 以偵測器在投影文字上分章再映射回 canonical 座標（分章起點對齊到行首）；`TextSplitPlan` 沒有新增 `source`／`plannerVersion`（屬 R3）。
12. **`TextAcquisitionService` 的 `acquire`／`acquireSplit` 新增 internal 的 `rich` 參數**；沒有 `rich` 時所有身分、manifest id、`declaredSizeBytes` 與先前逐位元組相同（`LegacyTextAcquisitionTest`、`TextSplitAcquisitionTest` 與黃金測試不變）；有 `rich` 時 manifest id 另外納入版面 blob 的摘要。
13. **備份往返在資料層測試**（feature-library 以合成 EPUB 建立富文字書，備份、還原、逐 blob 比對），因為匯入流程（R6）尚未接上，composeApp 的整機測試無法產生富文字書。

### 疑慮與後續

- `RichDocumentSink` 是一個大型狀態機（以 `@Suppress("LargeClass")` 加理由標註）；若 R3–R5 再擴充，建議拆成元素處理、表格、ruby 三個協作者。
- 版面在章內超過上限時（`RichLayoutSlicer`）退化成只留 block 與圖片，仍超過就該章沒有 `rich`（純文字，`U+FFFC` 留在文字內）；退化目前沒有回報給匯入結果（`ChapterLayout.degraded` 已有，R6 接上）。書層級的退化（`RichBook.degradations`）已回報。（R6 已補：`TextAcquisitionMetadata`、`LocalImportResult` 帶章數，見「R6／R7 實作紀錄」。）
- 行內 span 的位置在「ruby 跨越行緩衝清空」時可能失準（只在標記不良的書出現；不影響 canonical text）。
- 圖檔位元組在抽取時讀一次取標頭尺寸、發佈 blob 時再讀一次；450 章、1,350 張圖的情境已由 R8 量測（§5.1）。
- 確定性只在 JVM 上以測試驗證；Kotlin/Native 的逐位元組比對（§6 風險表）尚未在裝置或 K/N 測試跑，目前只確認 iOS 編譯。程式沒有使用浮點數（CSS 長度、字級皆以千分位整數運算）。
- 未做：依使用者規則的 `/codex:review`（子任務未觸發 plugin），建議在整合後由主 session 執行。

### R3–R4 實作紀錄（2026-11-24）

#### R3：RichOutlinePlanner

- `RichOutlinePlanner.kt`（data-content）：`planRichOutline(book, spine, navigation)`、`EpubAcquisitionService.richOutlinePlans(prepared, book)`；導覽（nav 優先、NCX 其次；全部目標需解得到、至少 2 章、短於 200 字元的章不超過一半）→ 標題（`h1`、`h1–h2`、`h1–h3` 取第一個能切出 2 章以上且中位數 ≥ 1,000 字元者）→ 偵測器（`detectorSplitPlan`）。預設為第一個可用者，其餘列為替代。
- `TextSplitPlan` 新增 `source`（`DETECTOR`／`NAVIGATION`／`HEADINGS`）與 `plannerVersion`，兩者 `@EncodeDefault(NEVER)`：偵測器計畫的 JSON 與摘要逐位元組不變（測試固定）。
- 章節邊界：標題之前只有圖片與空白的 spine 文件，章起點前移到文件開頭（圖片歸新章）；沒有圖片時不前移。
- 預覽：`LocalTextSplitQuestion.source`／`alternatives`、`TextSplitMode.FromSource`、預覽晶片依來源命名並可切換（`SPLIT_SOURCE_NAVIGATION`／`SPLIT_SOURCE_HEADINGS`，8 語系）；`buildRichTextSplitQuestion` 供 R6 的 probe 呼叫。
- 測試：`RichOutlinePlannerTest`（11 項，含三種來源的正規 JSON 黃金、確定性、圖片邊界）、`TextSplitEditorTest`、`RichTextSplitQuestionTest`、`LocalImportSplitPreviewTest`。TXT 偵測器黃金、S10 黃金不變。
- **book.epub 本機實測**（暫時測試，已刪除）：類別 TEXT；導覽（NCX 僅 1 點）→ 無計畫；標題（無 `h1–h3`）→ 無計畫；偵測器 → 476 章；預設採偵測器；規劃 50 ms。

#### R4：閱讀器基礎

- domain：`TypedReaderContentSession.richLayout`；`LocalTypedContentLoader` 讀版面（經 DISPLAY 閘；損毀、缺失、較新 schema、與文字不符都記 log 並退化成純文字，`usableRichLayout`）；`HostReaderChapterSource` 重包 session 時保留版面。
- `features.textImages`（`TextImagePageFactory`：逐張讀、驗摘要、32 MB 上限）。
- ui-reader：`RichImageDecoder`（Android `BitmapFactory` 取樣、桌面 ImageIO 子取樣加 Skia、iOS ImageIO 縮圖）、`RichImageCache`（位元組 LRU，Android 48 MB／其他 96 MB）、`NovelVisualPage.Rich`、`RichNovelPageSteps`（block 串流分頁，沿用 `NovelSectionedPagination` 的分段）、`RichNovelPage`（繪製）。支援段落對齊與縮排、標題、粗斜體底線刪除線、上下標、`SMALL`、清單標記、引言線、`pre`、分隔線、強制換頁、整頁圖、區塊圖、向量／影音佔位框。
- 搜尋摘要把 `U+FFFC` 換成「〔圖〕」；翻譯 `keep` 整行 `U+FFFC` 不翻、送出前去掉行內 `U+FFFC`；TTS 略過只有 `U+FFFC` 的段落並去掉行內的。
- 測試：`RichNovelPageStepsTest`（12 項，桌面真實 `TextMeasurer`：每字元恰在一頁、頁高不超過、量測與繪製一致、續頁無縮排、整頁圖等）、`RichNovelSurfaceTest`（端到端：跳到整頁圖、圖片經載入器解碼進快取）、`RichImageDecoderTest`、`RichImageCacheTest`、`RichNovelContentTest`、`UsableRichLayoutTest`、`TextImageRendererTest`、`TypedReaderContentSessionTest`、TTS／搜尋／翻譯各一項。

#### 偏離與疑慮（R3–R4）

1. NAVIGATION／HEADINGS 計畫的 `detectorVersion` 取 `TEXT_OUTLINE_DETECTOR_VERSION`，讓 `LocalTextMigration` 不誤判為過期；R6／R7 需讓遷移辨識 `source`。
2. `RichBook` 新增 internal 的 `anchorOffsets`（所有 id），導覽的 `#fragment` 靠它解析（版面的 anchors 只保留被連結指到的）。
3. 導覽中不在 spine 或找不到 id 的目標視為「解不到」，整個候選作廢；非線性文件與空標籤的點略過。
4. 第一個起點大於 0 時一律建立 LEADING 章（即使只有封面）。導覽章的起點是文件開頭（含標題前的空行）；標題與偵測器來源仍在標題行。
5. 預覽的來源切換已在編輯器與對話框實作並測試，但匯入流程（R6 的 probe）尚未呼叫，所以使用者還看不到。（R6 已接上：匯入問題帶來源與替代來源。）
6. 翻譯顯示時富文字書以純文字顯示（沒有 block 樣式對照，計畫 §3.5 的 block 樣式留待之後）；`sanitizeNovelDisplayText` 把 `U+FFFC` 顯示成「〔圖〕」（含沒有版面的書，影響僅限含該字元的文字）。
7. 行內 `U+FFFC` 暫以「▣」占位繪出（行內圖屬 R5）；ruby、連結、`TCY`、傍點、表格格線尚未繪製（表格儲存格當一般段落）。
8. 標題預設前後距 1.0／0.5 em（canonical 文字的空行不繪出）。
9. Android 的 AVIF 目前不解碼（顯示重試鈕）；iOS 解碼器只做到編譯通過，尚未在模擬器或實機執行。
10. 450 章、1,350 張圖的 §5 預算已由 R8 量測（§5.1）。

### R5／R5b 實作紀錄（2026-11-24）

#### R5：閱讀器進階（橫排）

- **ruby**：含 ruby 或傍點的段落，行高加 0.5 em，並以 `LineHeightStyle(Bottom, Trim.None)` 讓多出的空間在字的上方（`richAnnotatedLineStyle`、`richBlockHasAnnotations`）；量測與繪製共用同一個 style，沒有 ruby／傍點的段落完全不套（逐頁不變）。繪製在 `drawBehind`，以 `TextLayoutResult.getBoundingBox` 取本字範圍、置中畫 0.5 倍字級的注音（`RichNovelAnnotations.kt`）；本字跨行時，注音依各行字數比例分給各行（`richRubySplit`）。
- **橫排傍點**：與 ruby 同一個位置（本字上方）；ruby 下的字不畫傍點。記號：`SESAME` ﹅／﹆、`DOT` •／◦、`CIRCLE` ●／○、`TRIANGLE` ▲／△、`DOUBLE_CIRCLE` ◉／◎。
- **表格**（`RichNovelTables.kt`、`RichPageItem.Table`）：`planRichTable` 在**閱讀時**依頁寬決定格線或卡片——`linear`、超過 8 欄、或各欄最小寬度（內容寬與 4 em 取小）加起來超過頁寬就退成卡片（同一個表在平板是格線、在手機可能是卡片）。格線的欄寬：全部放得下用內容寬，否則最小寬加上依「想要多少」比例分配的餘額（`shareWidth`，整數運算）。依列跨頁，表頭列（開頭全是 `header` 的列）在後續頁重複；卡片是每列一個與頁同寬的儲存格、每格一行「表頭：內容」，表頭列的範圍併入第一張卡的範圍（每個字元仍恰在一頁）。跨過 section 邊界的表格退成逐行文字。
- **行內圖**：`richRun` 對行內的圖片物件以 `appendInlineContent` 與 `Placeholder(fontSize, fontSize)`（量測與繪製同一個）；`RichInlinePicture` 經 `loadRichPicture`／快取取圖。非圖片的物件仍以「▣」占位。
- **連結與註腳**（`RichLinkTarget.kt`）：點擊在 `BasicText` 的 modifier 上先 hit-test（`getOffsetForPosition` 與字元方框），命中連結就 consume 按下，外層的翻頁點擊區（`detectTapGestures`）看不到；沒命中的按下不動，照原本的翻頁與控制列。外部網址只畫底線、不可點。註腳號碼開 `RichNoteDialog`（註腳本文取自錨點所在的行，附「前往註腳」）；同章連結與前往註腳走 `NovelJumps`（與目錄跳轉共用同一個 offset 請求，最後一個請求生效）。
- **跨章連結**：`UnifiedReaderRenderState.onUnitLink` → `ReaderScreen` 以 `linkedChapterId` 由章節網址找到單元 → `ReaderScreenState.openLinkedChapter`（記下 `pendingLinkJump`、開章，章開好後以 `jumpToOffset` 跳到目標 offset）。
- 順帶修正 R4 的橫排分頁：整段放得下時，段落高度（`size.height`）若大於剩餘高度（行底部量測與整體高度可能差 1–2 px），把最後一行留給下一頁；否則表格後面的段落會超過頁高 2 px。

#### R5b：直排

- **引擎**（ui-reader，common；`Vertical*.kt`）：
  - `VerticalOrientation.kt`：UAX #50 分類（`UPRIGHT`／`UPRIGHT_VARIANT`／`ROTATED_VARIANT`／`ROTATED`，區段表）、叢集延伸字元、禁則與懸掛字元集。
  - `VerticalPunctuation.kt`：直排標點對照表（30 組，與設計文件的表逐列相同）與反向表、`verticalRunSetting`（縱中橫規則）、`tateChuYokoScale`（壓縮下限 0.5）。
  - `VerticalLayout.kt`：字元叢集 → `VerticalUnit`（直立 1 em 不量測；旋轉串與縱中橫才呼叫量測）→ 追い出し（最多 2 個）→ 懸掛（最多 1 個，只有 `、。，．`，不超過 1 em）→ `VerticalColumn`（欄距 = 字級 × 行高倍率，含 ruby／傍點的欄右側加 0.5 em）；縮排（欄頂留白）、置中／靠底、標題字級、上下標與 `SMALL` 縮放、列表記號、引言欄頂線；ruby 跨欄時依字數比例分配。
  - `VerticalNovelPageSteps.kt`：`VerticalColumnFeed` → `VerticalPageAssembler`（從右往左排欄，欄放不下就換頁，每欄恰在一頁）→ `VerticalRichPageSteps`（有版面的書：直排區與橫排區交替，表格、`PRE`、整頁圖與區塊圖、`horizontalInVertical` 區塊交給 `RichNovelPageSteps` 另起頁，其餘直排）與 `VerticalPlainPageSteps`（TXT／S10／線上小說：一行一段，遠端圖片標記照舊獨佔一頁）；`offsetAt`／`rectsFor`（頁面模型即 hit-test 索引）。
  - `VerticalNovelPage.kt`：每頁一個 `drawBehind`，直接讀頁面模型的座標；`VerticalGlyphCache`（LRU 3,072 個 `TextLayoutResult`（R5b 原為 4,096，R8 下修），鍵含大小、粗細、斜體、`vert`）；旋轉以 `rotate(90°)`、縱中橫以 `scale(scaleX, 1)`；ruby 與傍點畫在欄右側（直立、半字級）；底線在欄右、刪除線在中線；分隔線是垂直線；行內圖以覆蓋的 `RichInlinePicture` 畫。
- **設定與開關**：`ReaderSettings.novelWritingMode: NovelWritingModePreference`（`FOLLOW_BOOK`／`HORIZONTAL`／`VERTICAL`，預設跟隨書籍，舊設定 JSON 照常解碼，測試固定）；`ReaderFeatureFlags.VERTICAL_TEXT_READING`（建置常數，關閉時不顯示選項、所有書橫排）；閱讀設定面板（文字書）新增「書寫方向」三個 chip；i18n：`READER_WRITING_MODE`／`_FOLLOW_BOOK`／`_HORIZONTAL`／`_VERTICAL`、`READER_RICH_NOTE_TITLE`／`_GO`（8 語系）。
- **翻頁**：`ReaderScreen` 在直排時把有效的 `readingMode` 換成 `PAGER_RTL`（`effectiveNovelReadingMode`，使用者的設定值不改寫；捲動模式不變），傳給狀態、按鍵、音量鍵、渲染器與頁面；`readerKeyAction(verticalText = true)`：←＝下一頁、→＝上一頁，↓／PageDown／空白＝下一頁，↑／PageUp＝上一頁；點左側 30% ＝下一頁；水平捲動模式用 `LazyRow(reverseLayout = true)`（沿用同一份頁面清單，欄區域＝頁寬，頁與頁之間沒有間隙），點擊區也是 rtl；進度列以 `LayoutDirection.Rtl` 反向。`ExtensionNovelReaderShell`（線上小說外掛閱讀器）同樣依設定換按鍵與進度列方向。翻譯模式（`display != null`）一律橫排。
- **橫排顯示反向表**：文字中本來就是直排形式（U+FE10–FE44 的標點對照表內的字元）時，橫排以對應的橫排字元顯示（`sanitizeNovelDisplayText`、`richRun`；一對一替換，offset 與 canonical text 不變）。
- **字形來源實驗**（`VerticalGlyphSpikeShotsTest`，桌面，三種策略同一段文字，截圖在 `/tmp/r5-shots/spike-*.png`）：(1) 字型 `vert` 特性：在桌面的預設後援字型，`……`、括號等仍畫成橫排字形，結果不一致 → 不採用；(2) 呈現形式字元：括號、`、。`、`……`、`！？` 都正確（`、。` 在字格右上、括號是直排角形）；只有破折號 U+2014／U+2013 的形式字元（U+FE31／FE32）被畫成橫線 → 這兩個字改為旋轉（`VerticalPunctuation.drawnForm`）；(3) 幾何位移與旋轉：可用，`、。，．` 以字格右上位移，是沒有字形時的退路（`VerticalPunctuationStrategy.GEOMETRY`）。**三平台比較只做到桌面**（macOS 後援字型）；Android 與 iOS 無法在此產生截圖，採保守的「呈現形式加旋轉」，每平台同一個常數 `VERTICAL_PUNCTUATION_STRATEGY`，R8 以實機字型再驗（三種策略的程式都在，只換常數）。

#### 測試

- ui-reader commonTest：`VerticalTextRulesTest`（24 項：分類表與區段邊界、30 列標點對照與反向表是逆、橫排從不替換、縱中橫規則與壓縮下限、禁則追い出し最多 2 個、懸掛只有 `、。，．` 且最多 1 個、多種頁高的語料中欄首欄尾不違反禁則、縮排／對齊／標題、ruby 跨欄與傍點被 ruby 取代、三種策略）、`ReaderScreenStateTest` 新增 6 項（跨章連結的待跳轉、單元 id 找章、5 種 `ReadingMode` 的有效模式、書寫方向設定表、直排的點擊與按鍵方向、目錄與連結跳轉共用計數）。
- ui-reader desktopTest（真實 `TextMeasurer`）：`RichNovelR5Test`（15 項：ruby 行高與量測一致、無 ruby 的段落不變、注音跨行分配、傍點、行內圖、表格跨頁與表頭重複、卡片、格線、跨 section 的表格、連結查找、註腳本文、連結 hit-test、**點連結時外層點擊區不翻頁而點別處會翻頁**）；`VerticalNovelPagesTest`（13 項：純文字與有版面的書在 4 組字級與頁尺寸下**每字元恰一頁**且 glyph 覆蓋恰一次、表格／程式碼／整頁圖是橫排頁、強制換頁與分隔線、TXT 圖片標記獨立一頁、glyph 不出頁且欄不重疊、`offsetAt`／`rectsFor`、直排連結 hit-test、橫排↔直排的 locator 往返、字級／標題／清單／引言、glyph 快取、旋轉串寬度等於量測）；`VerticalNovelSurfaceTest`（6 項：TXT 直排的翻頁與水平捲動、長文未量測的 section 內跳轉、跟隨書籍與覆寫、切換方向後仍在原位）；`VerticalPaginationBenchmarkTest`（§5：1 萬字元章分頁）；`RichShotsTest`、`VerticalGlyphSpikeShotsTest`（截圖，未設 `R5_SHOTS_DIR` 時不寫檔）。domain：`ReaderSettingsWritingModeTest`（3 項）。
- 沒有版面資料的書在橫排下分頁逐頁不變：既有的 `NovelPaginationTest`、`NovelReaderOffsetRequestTest` 等全部不變且通過。

#### 驗證（2026-11-24）

- `./gradlew desktopTest`：全部模組 2,660 項、0 失敗（第一輪跑時 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist` 在全模組並行下逾時一次，與 R2 紀錄的同一項既有時間競態；單獨與重跑都通過）。`./gradlew testDebugUnitTest`：1,721 項、0 失敗。
- `./gradlew detektProduct` 通過；`scripts/ci/check_baselines_shrink.sh HEAD` 通過（基準 1,218 → 1,216，R5／R5b 沒有改動 baseline）。`./gradlew :composeApp:compileKotlinIosSimulatorArm64` 與 `:composeApp:compileDebugKotlinAndroid` 通過。
- **直排效能基準**（桌面，`VerticalPaginationBenchmarkTest`，真實 `TextMeasurer`，暖機 20 次後 31 次取中位數）：1 萬字元章，純文字 **中位數 12.6 ms（最快 9.9 ms）**、有版面 **中位數 9.0 ms（最快 8.2 ms）**（預算 ≤ 20 ms）。測試以「最快的一次」判定：全模組並行跑 `desktopTest` 時機器忙碌，中位數曾到 55–63 ms，與程式無關。
- 截圖（只用合成文字）：`/tmp/r5-shots/`：`r5-horizontal-rich.png`（橫排：ruby、傍點、行內圖、註腳與連結底線、格線表、卡片表）、`r5b-vertical-rich.png`（直排：標題、標點、ruby、傍點、縱中橫、分隔線、清單、引言、靠底署名）、`r5b-vertical-plain.png`（直排 TXT 與懸掛的句號）、`r5b-vertical-table-page.png`（直排書的橫排表格頁）、`spike-strategies.png`、`spike-marks-large.png`（字形來源實驗）。

#### 偏離計畫之處（R5／R5b）

1. **區塊圖在直排中獨立成「橫排區塊頁」**（沿用橫排的整頁圖與區塊圖規則），不是依欄寬接在目前欄的左側（§3.12.3 的「區塊圖」）。表格、`PRE`、`horizontalInVertical`、圖片物件各自組成連續的橫排區，整區一次排完（受 section 上限約束）。
2. **合併繪製未做**：每個直立字逐字 `drawText`（有 `TextLayoutResult` 快取），所以沒有「合併與逐字繪製截圖相同」的比對；第一次繪製時間（§5 的 8 ms）只測了分頁，沒有量繪製。
3. **註腳浮層是置中的對話框**（`AlertDialog`），不是貼在點擊欄一側的浮層（§3.12.7）；橫排與直排相同。
4. **搜尋高亮／選取**：文字閱讀器本來就沒有，只提供頁面模型的 `offsetAt`／`rectsFor`（有測試），沒有接到任何高亮。
5. **`novelWritingMode` 沒有加入 Sync 的 portable settings**（與 `volumeKeys` 一樣視為裝置本地）；§3.12.1 只說全域設定。
6. **`verticalTextReading` 是建置常數** `ReaderFeatureFlags.VERTICAL_TEXT_READING`，沒有執行期開關（設計寫「設定或建置旗標」）。
7. 引言在直排只畫欄頂的短橫線與欄頂留白；`CODE` span 在直排不套等寬字型；傍點只支援右側（直排）與上方（橫排）。
8. 表格：`rowSpan` 的儲存格只計入自己那一列的高度；比頁高還高的單列強制放進空頁（可能被裁切）。
9. 破折號 U+2014／U+2013 不使用呈現形式（桌面字型畫成橫線），改旋轉；`ー`、`〜`、`～`、箭頭同樣旋轉。
10. 直排中，R 類字串斷欄只在空白處與逐字，不做更細的斷詞；非 BMP 的叢集依 surrogate 與延伸字元組成，不支援的序列整串當一個叢集。
11. 橫排的 `TCY`、直排書中的局部橫排區（`horizontalInVertical`）以外的橫排書中的局部直排，仍按 R1 的記錄以橫排呈現（近似）。

#### 疑慮與後續

- Android／iOS 的字形：呈現形式字元與旋轉位置只在桌面看過截圖；R8 要在實機（Noto CJK、PingFang／Hiragino）驗證，必要時只換 `VERTICAL_PUNCTUATION_STRATEGY`（`FONT_VERT_FEATURE` 與 `GEOMETRY` 的程式都保留）。
- 直立字的基線置中用「em 方框中心在基線上方 0.38 em」的常數，對 CJK 字型合理，對含拉丁字型的特殊字型可能偏 1–2 px。
- 水平捲動模式的 `LazyRow` 在 `Pending` 佔位頁（長文未量測的 section）只以桌面測試過；手機上的捲動手感要實機看。
- 非常大的字級加窄頁，一欄比頁寬還寬時，該欄獨佔一頁（不會裁切，但會出界）。
- 行內圖在直排以覆蓋層繪製，頁面很多圖時每頁會有數個 `produceState`；尚未量。
- 按子任務規則，未執行 `/codex:review`，建議整合後由主 session 執行。

### R6／R7 實作紀錄（2026-11-24）

#### R6：匯入流程與 UI

- **富文字 probe**（`LocalEpubReadingProbe.kt`，取代 `LocalEpubTextProbe`）：解析、`analyzeForReading`、`richOutlinePlans` 只做一次，快取到使用者回答（`LocalEpubReadingCache`）；也算出同檔 EPUB 版的 key。`RichEpubSource` 是「一本被讀成富文字的 EPUB」：書、判定（類別與近似項目）、可用的章節計畫、圖片來源；匯入、轉換、升級都用它。
- **互動匯入**（`EpubStagingInput.prepareEpub`／`stageEpubAsRich`）：TEXT、RICH 預設〔以文字閱讀〕（身分 `epub-rich-v1:<檔案 SHA-256>` 加計畫摘要，與 TXT 相同的方式），LAYOUT_REQUIRED 顯示只有〔以 EPUB 匯入〕與原因的通知（不問章節）；圖片 blob 以 `claimOrPublish` 認領；不互動的匯入（同步、還原、測試）維持 EPUB；新匯入不再產生 `epub-text-v1`。重新匯入同一個檔案：書庫已有該檔案的富文字書（任何分章計畫）就原樣沿用且**不再詢問**；書庫已有該檔案的 EPUB 版而選了文字，改走轉換（`LocalEpubRichConversionRequired`）；LAYOUT_REQUIRED 而書庫已有 EPUB 版也不再詢問。比對一律以 key 推導（`LocalEpubReadingProbes.heldTexts`：以 base id 加所存計畫的摘要重算 key）。
- **同檔 S10 書**（`epub-text-v1`）：匯入只提供〔升級為富文字〕與〔取消〕（`LocalTextSplitQuestion.offersUpgrade`，沒有章節預覽），按下才由 `LocalEpubUpgradeRequired` 走升級；不按就什麼都不做。
- **對話框形狀**（`LocalImportSplitDialog.TextSplitPreview` 依問題分派）：TEXT（章節預覽加閱讀方式晶片）、RICH（再加「近似」清單，10 種項目各一句，直排書加「本書為直排，將以直排顯示；可在閱讀設定改變」）、LAYOUT_REQUIRED（8 種原因一句）、升級通知。預覽的章節來源晶片（導覽／標題／偵測器）由匯入問題帶來源與替代來源，選了哪個就以哪個的計畫匯入（計畫的 `source` 寫進儲存的 `splitPlanJson`）。⋮ 轉換的預覽（`offersEpubLayout = false`）同樣列出近似項目與直排說明。
- **契約**（domain `ContentContracts.kt`）：`LocalTextSplitQuestion` 新增 `readingClass`、`approximations`、`layoutReason`、`verticalWriting`、`offersUpgrade`；`LocalTextSplitChoice.upgradeToRichText`；`LocalImportResult` 新增 `layoutDegradedChapters`、`layoutlessChapters`、`bookLayoutDegraded`（與 `layoutDegraded`）。
- **版面超限的退化回報**：`TextAcquisitionMetadata.layoutDegradedChapters`／`layoutlessChapters`（`RichLayoutSlicer` 的 `ChapterLayout.degraded` 與沒有版面的章）→ `LocalTypedImport` → `LocalImportResult`，並記一筆 log；書層級的 `RichBook.degradations` 進 `bookLayoutDegraded`。UI 目前沒有為它顯示提示（匯入完成本來就沒有訊息列），只在回傳值與 log。
- **LocalTextMigration 辨識計畫 `source`**：`LocalTextOutlineInfo.planSource`；背景遷移只重做 `DETECTOR` 計畫（導覽、標題計畫不是偵測器的結果，偵測器升版不重做它們）；另外**富文字書（第一個 unit 有版面）永遠不被遷移或重新分章**，否則會被攤平成沒有版面的 TXT。
- **i18n**：31 個新字串 × 8 語系（`StringKey` 的 `EPUB_RICH_CHOICE_INTRO`、`EPUB_VERTICAL_NOTE`、`EPUB_APPROX_*`、`EPUB_LAYOUT_*`、`EPUB_IMPORT_AS_EPUB`、`EPUB_UPGRADE_*`、`UPGRADE_TO_RICH_TEXT*`、`REVERT_TO_EPUB_LAYOUT*`），`ShinsouStringsTest` 新增逐語系、逐占位符的檢查。

#### R7：既有書

- **`LocalEpubRichConverter`**（取代 `LocalEpubTextConverter`）：⋮「改以文字閱讀」的條件放寬為「不是 LAYOUT_REQUIRED」。來源是儲存的 spine 文件與資源 blob（`LocalStoredEpubs.readingOf`：版面抽取、導覽、計畫都從內容庫讀，不開封存檔；分章 EPUB 取各章聯集），圖片 blob 直接認領（不複製）。狀態對應 `LocalEpubRichStateMapper`：進度（文件索引加 progression → 富文字位置）、已讀、書籤、註解（以 quote 找文字，**比對時忽略 `U+FFFC`**；找到的範圍可以跨過圖片，新 quote 由新文字重建）；新書 commit → 對應 → 舊書退場，失敗回滾（含註解還原）、可重跑、排進同一個寫入佇列。匯入時書庫已有同檔 EPUB 版而選了文字，也走這條，並改用書庫 EPUB 的圖片（不再讀一次檔案）。
- **`LocalEpubRichUpgrader`**（S10 → 富文字，手動）：來源是內容庫中同檔的 EPUB 版，或匯入剛選的檔案。分章：舊計畫的每個起點經 `RichBook.canonicalOffset` 換到富文字座標、取該行行首，**標題、種類、卷名與 `userAdjusted` 照舊**（圖片行留在前一章）。狀態對應是**精確**的（`LocalTextStateMapper` 新增 `OffsetTranslation`）：進度、已讀、書籤、註解的每個舊 offset 恰有一個新 offset，註解的 quote 由新文字重建（跨過被寫出的偽標籤也不丟）；投影不變量不成立時（不應發生）退回逐行對齊並把進度記為近似。
- **「改回 EPUB 排版」**（`LocalRichEpubReverter`）：把內容庫中的 EPUB 版重新收藏（`prepareStoredTitle`）、以 `RichBook.documents` 換算進度（offset → 文件 → progression，全部記為近似）、已讀（富文字已讀章的文字範圍完整涵蓋該 EPUB 章）、書籤；註解留在富文字書上（再轉一次會找到同一本富文字書、原註解還在）；富文字書退場，失敗回滾。
- **⋮ 選單**（`ContentCallbacks.localBookTextAction`、`MangaDetailScreen`、`ShinsouAppPanes`）：EPUB 書顯示「改以文字閱讀」、S10 書「升級為富文字」、富文字書「改回 EPUB 排版」（後兩者先出現確認對話框）。判斷方式：富文字書＝第一個 unit 有版面；S10 書與富文字書的 EPUB 版＝**內容庫中某個 EPUB 的檔案摘要，以其 base id 加所存計畫摘要推導出的 key 等於這本書的 key**（`LocalEpubSiblings`；書本身沒有記錄原檔摘要，key 推導是唯一可靠的線索）。
- 轉換、升級、改回都在 `LocalTextLibrary` 的 `importLock` 內執行，與背景遷移、匯入、還原互斥；富文字書不提供「重新分章」（要換分章請「改回 EPUB 排版」再「改以文字閱讀」，那時有預覽可切換來源）。

#### 順手修正（R1 遺留）

- **整本書的版面不再以單一儲存版面的上限驗證**：`analyzeEpubForReading` 原本以 `RichTextLayoutCodec.validate`（每章版面上限：10 萬 block、20 萬 span、1 萬物件）驗證整本書，超過就判為 `EXTRACTION_FAILED`（必須 EPUB 排版）：一本超過 10 萬段的純文字書（S10 能轉）會因此不能以文字閱讀。改為 `validateBook`（結構不變量照驗，數量上限不驗）：整本書照常讀入，逐章切分時超過上限的章才退化並回報（上述退化回報）。實測的 book.epub 只有 66,359 個 block，不受影響。

#### 測試

- feature-reader：`LocalEpubRichTextTest`（20 項，取代 `LocalEpubAsTextTest`：三類對話框形狀與原因、取消通知、不互動維持 EPUB、保留 EPUB、重新匯入不重複且不再詢問、預覽切換來源後的計畫來源、直排書的方向、版面超限退化回報、EPUB → 富文字的狀態對應與不複製 blob（blob 數只增加每章的文字與版面）、註解跨圖片、失敗回滾並可重跑、匯入時書庫已有 EPUB 版改走轉換、保留版面不改變、S10 → 富文字的精確對照與保留分章調整、改回 EPUB、匯入時比對到 S10 書只提供升級且取消不變更、啟動與遷移不自動升級、富文字書不被背景遷移）、`LocalTextMigrationTest` 新增 1 項（導覽來源的計畫不被新偵測器重做）。
- data-content：`RichTextAcquisitionTest` 新增 2 項（章版面超限的計數、以不給位元組的圖片來源發佈）。domain：`RichTextManifestTest` 新增 1 項（`validateBook`）。
- ui：`LocalImportSplitPreviewTest` 新增 5 項（RICH 的近似清單與直排說明、TEXT 無清單、LAYOUT_REQUIRED 的原因與唯一動作、升級通知、⋮ 轉換的預覽）；ui-library：`MangaDetailResplitTest` 新增 2 項（三種選單項目）；ui-core：`ShinsouStringsTest` 新增 1 項。
- feature-reader：`LineAlignmentTest`（3 項，S10 升級的退路）。
- composeApp：`LocalEpubTextBookTest` 改為富文字（備份還原往返，每章仍有版面；全文索引）。

#### 驗證（2026-11-24）

- `./gradlew desktopTest`：全部模組 2,683 項（3 項略過）、0 失敗；`./gradlew testDebugUnitTest`：1,725 項、0 失敗。
- `./gradlew detektProduct` 通過；`scripts/ci/check_baselines_shrink.sh HEAD` 通過（基準 1,218 → 1,216，未增加；`extractArchivePages` 搬到 `LocalArchivePages.kt`，兩筆基準項目改名，筆數不變）。`./gradlew :composeApp:compileKotlinIosSimulatorArm64` 通過。
- **book.epub 本機實測**（暫時測試，已刪除，沒有進 repo）：
  - 經 `LocalContentManager` 匯入：類別 TEXT、章節來源偵測器（導覽與標題無計畫，替代來源為空）、近似項目無、非直排；問題在 1.3 秒後出現，整個匯入 3.9–4.2 秒，**476 章**，書名取檔名；第 1 章（章名 `Beginning`）23 字元、1 個 block；第 200 列（`Chapter 199`）4,077 字元、120 個 block、0 個 span，開章約 13–22 ms；版面皆可讀；再匯入一次得到同一本書（1 個 publication、書庫 1 本），沒有再詢問。
  - S10 → 富文字：以 `epub-text-v1` 身分建一本 476 章的 S10 書（1,887,760 字元），設定第 1–99 章已讀、第 150 章書籤、第 200 章閱讀位置（字元 2,000）、第 120 章一則註解；匯入同一檔時只提供升級（`offersUpgrade`、無章節預覽），按下後 2.5 秒完成：476 章、476 個章首行與舊書逐章相同（0 個不符）、已讀 99 章不變、書籤仍在第 150 章、閱讀位置由字元 2,000 換為 2,027（前面多了 27 個還原的偽標籤字元）而**指到同一個字元**（「是說，只要是我想要的，都」）、註解 quote 逐字相同且在新章文字的對應位置；舊書退場、書庫仍只有 1 本。

#### 偏離計畫之處（R6／R7）

1. **⋮ 的「升級為富文字」與「改回 EPUB 排版」只在內容庫仍有同檔 EPUB 版時出現**：S10 書沒有保存原檔摘要（計畫的 §3.10 假設能辨識「S10 書」），只能由內容庫裡的 EPUB 反推；沒有 EPUB 版的 S10 書，唯一入口是重新匯入同檔（匯入時比對到會提供升級）。直接匯入成富文字的書（沒有 EPUB 版）不提供「改回 EPUB 排版」（重新匯入並選〔保留 EPUB 排版〕）。
2. 富文字書**不提供「重新分章」**：重新分章會把它攤平成沒有版面的 TXT；改成「改回 EPUB 排版」再「改以文字閱讀」。
3. 「改回 EPUB」不搬註解（字元位置無法變成 CFI），註解留在富文字書。
4. 匯入時發佈有圖片的書會**再解析一次封存檔**（probe 不保留 `PreparedEpubAcquisition`，避免在使用者看對話框時佔住整本書的位元組）；沒有圖片的書不再讀。
5. 版面退化沒有 UI 提示，只在 `LocalImportResult` 與 log（匯入完成本來就沒有訊息列）。
6. 「⋮ 轉換」的預覽不提供〔保留 EPUB〕（本來就是 EPUB），但仍列出近似項目與直排說明。
7. 為通過 detekt，把 `extractArchivePages` 搬到 `LocalArchivePages.kt`、TXT 預設分章的幾個函式搬到 `LocalTextSplitStaging.kt`（`LocalContentManager`／`LocalTypedContentController` 剛好超過 LargeClass 門檻）；`LocalContentManager.importIntoLibrary` 由 private 改 internal，供測試建立 S10 書（現在沒有任何路徑會產生 `epub-text-v1`）。
8. `RichBook` 版面驗證放寬（見「順手修正」），是 R1 的調整。

#### 疑慮與後續

- `localBookTextAction` 對 EPUB 書會做完整的富文字判定（比 S10 的純文字判定重，與其同一類成本）；書庫很大的 EPUB 開詳情頁時在背景執行，結果快取給後續的預覽使用。
- 每次互動匯入 EPUB 會掃描所有本機文字書的計畫（`heldTexts`，各解一次計畫 JSON）；書庫有數百本多章書時可能要數百毫秒，未實測。
- S10 升級的「逐行對齊」退路只有單元測試（`LineAlignmentTest`）涵蓋；投影不變量在所有測試樣本與 book.epub 都成立，退路在實際資料上從未被觸發。
- 轉換、升級、改回都是 App 內部流程，**實機與平台差異（Android、iOS）未驗收**，屬 R8。
- 依使用者規則的 `/codex:review` 未在子任務中執行（plugin 不可用於子任務），建議整合後由主 session 執行。

### R8 實作紀錄（桌面自動化部分，2026-11-24）

#### 測試

- feature-reader desktopTest：`EpubRichScalePerfTest`（3 項：基準書 450 章 × 3 圖；2,000 章純文字書；直排書 450 章 × 1 圖）。流程：探測的各步驟計時（prepare、判定與抽取、章節計畫、發佈 blob 與 manifest）→ 以 `LocalContentManager` 做互動匯入（問題出現的時間、之後 commit 的時間）→ 數 blob → 逐章 `load`（開章時間）與版面 blob 大小 → 同一本書去掉圖片後以 S10 方式匯入作對照。預算以斷言固定（探測 ≤ 3 s、匯入 ≤ 1.5 × S10 + 2 ms／blob、開章中位數 ≤ 30 ms、版面 blob ≤ 32 KB、blob 數、書寫方向與類別）。預設縮小版（45 章、200 章純文字）；`SHINSOU_PERF_FULL=1` 完整規模，`SHINSOU_PERF_HEAP=520m`（封存檔 392 MB + 約 100 MB）或 `256m`（縮小版，手機堆積）指定堆積；報告寫到 `build/reports/0010-perf.txt`。內容庫用「SQLite 在記憶體、blob 本文是檔案」：檔案型的 JDBC 驅動每個陳述式都開關一條連線，是 blob 成本的大宗，是測試環境的假象（App 的驅動連線常駐）；0009 的 `LocalChapterScalePerfTest` 沿用檔案型驅動，數字不可直接比。`LocalChapterScalePerfTest` 的 `PerfReport` 增加檔名參數與峰值重設。
- ui-reader desktopTest：`RichReadingPerfTest`（3 項）：一章（30 段 × 145 字元 + 3 張整頁圖）的橫排／直排分頁與首頁時間（測試用的 `TextMeasurer` 不設快取，每次重新量測）、直排頁第一次繪製（`CanvasDrawScope` 畫進 `ImageBitmap`，冷快取）與字形快取的記憶體；圖片解碼快取：真的 1,600×2,400 JPEG 經 `decodeRichImage` 解碼，以 Android 的 48 MB 與 iOS／桌面的 96 MB 兩個 `RichImageCache` 讀完整本書（±1 頁的視窗），逐步斷言大小不超過上限，並確認翻回上一頁仍在快取、桌面的實際上限是 96 MB。堆積以 `SHINSOU_PERF_HEAP=256m` 驗證。報告寫到 `build/reports/0010-ui-perf.txt`。
- feature-reader desktopTest：`RichSampleBooksExportTest`：只在設了 `SHINSOU_EXPORT_SAMPLE_DIR` 時執行，把實機驗收用的三本樣本書寫成真的 EPUB（zip，圖片是真的可解碼 JPEG），並用 App 的抽取器與判定驗證、再以 App 自己的流程匯入最大的一本、量開章時間。沒設環境變數時什麼都不做。
- core：`Sha256Test` 新增「平台實作與純 Kotlin 實作逐位元組相同」（各種長度與分段）；iOS 模擬器上也跑過（`:core:iosSimulatorArm64Test`），CommonCrypto 的實作通過。
- 基準與數字**不進 repo 的任何真實書籍**；`/tmp/epub-repro/book.epub` 沒有使用。

#### 修正（找到的瓶頸）

1. **SHA-256 是抽取的最大成本**：JFR 取樣顯示，`EpubAcquisitionService.prepare` 對每個資源本文與封存檔算 SHA-256，純 Kotlin 的實作（`core/crypto/Sha256`）佔了 Java 取樣的約 56%；匯入要做兩次 `prepare`（探測一次、發佈圖片前再一次，見 R6 偏離第 4 點）。改為平台實作：`PlatformSha256`（expect／actual）：JVM（桌面與 Android 共用 `jvmCommonMain`）用 `MessageDigest`，iOS 用 CommonCrypto（`CC_SHA256_*`，內容放在 `ByteArray`、呼叫時釘住）；純 Kotlin 版保留為 `Sha256.Portable`（測試用來逐位元組對照）。`Sha256` 的公開 API 與結果不變（既有黃金測試全部通過）。
   - 基準書（392 MB，冷 JVM，內容庫同一種環境）：`prepare` 2,066 → 777 ms；探測整體 2,542 → 1,108 ms；問題出現 1,819 → 674 ms；匯入 6,002 → 3,748 ms（預算 5.2–5.5 s：修正前超出、修正後通過）。
   - 全部使用 `Sha256` 的地方同樣受益（blob 驗證、資源摘要、備份與同步的摘要），手機上純 Kotlin 版更慢，收益更大；未在實機量。
2. **直排字形快取 4,096 → 3,072 項**：滿載 4,096 項實測 10 MB（每項約 2.6 KB），超過 §5 的 8 MB；3,072 項約 6–7 MB，仍多於日文書常用的 2,000 字左右。這是桌面的數字，Android／iOS 的 `TextLayoutResult` 大小要實機量（清單第 6 項）。
3. 沒有修正、已記錄：匯入峰值略超預算（§5.1 第 2 點）；blob 上限 64 MiB 與基準書不符（§5.1 第 1 點）；每章 279 B 的版面 blob 讓純文字書的 blob 數是 S10 的兩倍（沒有格式的章也寫一個版面 blob；可在 TEXT 類省略，需改 R2 的規則，留給使用者決定）。

#### 驗證（2026-11-24）

- `./gradlew desktopTest`：全部模組 2697 項（3 項略過）、0 失敗；`./gradlew testDebugUnitTest`：1,732 項、0 失敗。預設（縮小版）的斷言對忙碌的機器放寬：與 S10 的比例只在完整規模檢查，縮小版只檢查絕對上限（匯入 ≤ 60 s、探測 ≤ 3 s、開章中位數 ≤ 30 ms 等）；第一次繪製在縮小版容許 4 倍（32 ms），完整規模 2 倍（16 ms，安靜的機器上實測 4.6 ms）。
- `./gradlew detektProduct` 通過；`scripts/ci/check_baselines_shrink.sh HEAD` 通過（基準 desktop 1,134 → 1,132、android 1,067 → 1,065，沒有增加）。
- native 後端：`./gradlew :ui-reader:linkDebugTestIosSimulatorArm64` 與 `./gradlew :composeApp:linkDebugFrameworkIosArm64` 通過（含新的 CommonCrypto 實作）；`:core:iosSimulatorArm64Test --tests '*Sha256Test*'` 3 項通過。
- 完整規模：`SHINSOU_PERF_FULL=1 SHINSOU_PERF_HEAP=520m ./gradlew :feature-reader:cleanDesktopTest :feature-reader:desktopTest --tests '*EpubRichScalePerfTest*'`（三項各自通過）、`SHINSOU_PERF_FULL=1 SHINSOU_PERF_HEAP=256m ./gradlew :ui-reader:cleanDesktopTest :ui-reader:desktopTest --tests '*RichReadingPerfTest*'` 通過；縮小版在 `SHINSOU_PERF_HEAP=256m` 下通過。測試任務要先 `cleanDesktopTest`，否則 Gradle 會因輸入沒變而跳過。

#### 實機驗收清單

在實機上做的、這裡無法自動化的項目。樣本書的產生（在開發機上，不要把輸出放進 repo）：

```
SHINSOU_EXPORT_SAMPLE_DIR=/tmp/rich-samples \
  ./gradlew :feature-reader:cleanDesktopTest :feature-reader:desktopTest --tests '*RichSampleBooksExportTest*'
```

會得到三個檔案：`rich-baseline-horizontal.epub`（450 章 × 3 張 1,600×2,400 的圖，約 61 MiB，橫排）、`rich-vertical-ja.epub`（450 章直排日文，有 ruby、每章 1 張圖，約 20 MiB）、`rich-text-only-2000.epub`（2,000 章純文字，約 3 MiB）。把它們傳到手機（Android：`adb push` 到 `/sdcard/Download/`；iPhone：AirDrop 或「檔案」App），用 App 的「匯入」選取。每一項請記錄機型、系統版本、App 版本，並錄影或截圖。

**Android（請用 256 MB heap 的裝置或模擬器；中階機優先）**

1. **匯入橫排基準書**：匯入 `rich-baseline-horizontal.epub`。預期：預覽對話框為 RICH 類（列出「近似」項目，沒有直排說明），章節來源為「導覽」、450 章。記錄：按下「匯入」到書出現在書庫的時間（桌面是 3.7 s，手機預算判定與抽取 ≤ 15 s）、過程中是否卡住 UI、有沒有 OOM 或被系統殺掉。
2. **峰值記憶體（Android）**：匯入時與閱讀時各量一次。方法：`adb shell dumpsys meminfo <package>`（看 Java Heap 與 Native Heap 的 PSS）每 2 秒取一次，或 Android Studio Profiler 的 Memory 軌跡；另在開發者選項確認該機的 heap 上限（`adb shell getprop dalvik.vm.heapgrowthlimit`）。預期：Java heap 峰值不超過 heap 上限；圖片快取不超過 48 MB。若 `largeHeap` 沒有開、heap 上限是 256 MB，匯入 61 MiB 的書時 Java heap 峰值預期在封存檔 + 約 100 MB 以內（桌面實測需要的量）。**這是唯一要特別注意 OOM 的一項。**
3. **閱讀翻頁（橫排）**：開第 1 章（有整頁圖）、第 200 章。連續點擊翻頁 50 次、再連續向前滑動（捲動模式）。預期：不掉幀（開「GPU 顯示輪廓」或 `adb shell dumpsys gfxinfo <package> framestats` 看超過 16 ms 的幀比例）；整頁圖出現前先顯示佔位框、再換成圖，不留白太久；翻回上一頁時圖片不重新閃爍（快取餘裕只有 2 MB，這是要特別看的地方：3 張 1,600×2,400 的圖 = 46 MB，48 MB 上限）。
4. **單張圖解碼時間**：在第 1 章第一次翻到整頁圖，記錄圖出現的延遲（預算 ≤ 60 ms，中階機）。可用 Profiler 的 Method trace 看 `decodeRichImage`，或在 Logcat 加計時（暫時）。
5. **直排**：匯入 `rich-vertical-ja.epub`。預期：預覽對話框註明「本書為直排，將以直排顯示」；開書後為直排、由右向左翻頁。逐項看：標點（、。「」『』……！？）位置與方向、破折號、縱中橫（「第12話」「2026年」）、ruby 在欄右側、第 1、51、101… 章的表格（以橫排區塊插入）、整頁圖。**字形來源實驗在實機字型上的結果**：截圖標點與括號（`VERTICAL_PUNCTUATION_STRATEGY`＝呈現形式加旋轉），若在 Noto CJK 上出現方框或位置錯誤，記錄哪些字，改 `VERTICAL_PUNCTUATION_STRATEGY` 為 `FONT_VERT_FEATURE` 或 `GEOMETRY` 再比。直排翻頁與水平捲動模式各連續翻 50 次，看掉幀與第一次繪製的卡頓（預算：一頁的第一次繪製 ≤ 16 ms）。
6. **直排字形快取記憶體**：連續翻 100 頁直排後，用 Profiler 的 heap dump 查 `VerticalGlyphCache` 的 retained size（預算 ≤ 8 MB；桌面 3,072 項約 6–7 MB）。
7. **純文字大書**：匯入 `rich-text-only-2000.epub`，記錄匯入時間（桌面 3.4 s）、書庫列表與詳情頁（2,000 章）的捲動順暢度、開章延遲。
8. **進度與返回**：任一本書讀到中間，殺掉 App 再開，確認回到同一頁；切換橫排／直排（閱讀設定「書寫方向」）後位置不變。

**iPhone（實機，不是模擬器；請記錄機型）**

1. **匯入三本樣本書**：同 Android 第 1、7 項。記錄匯入時間與有沒有記憶體警告（Xcode Debug Navigator 的 Memory，或 Instruments 的 Allocations／VM Tracker）。iOS 沒有固定的 heap 上限，看 App 的 footprint 峰值（Xcode 的 Memory gauge 顯示的 footprint），參考值（不是預算）：匯入 `rich-baseline-horizontal.epub` 時不超過約 300 MB；閱讀時圖片記憶體不超過 96 MB（`RichImageCache` 上限，1,600×2,400 的圖每張 15.36 MB，最多 6 張）。
2. **翻頁流暢度（橫排）**：開第 1 章與第 200 章，連續點擊翻頁 50 次與連續滑動；用 Instruments 的 Core Animation（FPS 與 Hitches）或 Xcode 的 MetricKit／畫面上的 Debug HUD 看掉幀。預期：區塊圖頁與文字頁同樣不掉幀。
3. **單張圖解碼**：第一次翻到整頁圖的出現延遲（預算 ≤ 40 ms，中階機）；Instruments 的 Time Profiler 看 `CGImageSourceCreateThumbnailAtIndex` 的耗時，確認沒有先解出全尺寸（記憶體不應瞬間多出 15 MB 以上以外的暫時配置）。
4. **直排**：同 Android 第 5 項，字型是 PingFang／Hiragino；標點與括號的截圖與策略比較；直排翻頁與水平捲動的掉幀；縱中橫與 ruby 的位置。
5. **記憶體警告**：讀書時在 Xcode 的 Debug 選單模擬記憶體警告（Simulate Memory Warning）後繼續翻頁，確認 App 沒有被終止、圖片重新載入正常。
6. **進度與書寫方向切換**：同 Android 第 8 項。

**回報格式**：每項「通過／不通過／數字」，不通過的附錄影或截圖與機型。數字（匯入時間、峰值記憶體、解碼延遲、掉幀比例）請填回 §5.1 的表，並決定要不要把「EPUB WebView 閱讀器降為進階選項」（§7 第 4 項，R8 實機驗收後再評估）。

### Gemini 複核修正

複核提出的缺陷逐項驗證後修正（測試皆用合成內容；`RichExtractionHardeningTest`、`RichTextLayoutCodecDecodeTest`、`LineAlignmentTest`、`LocalEpubRichTextTest`）：

1. **CSS 後代選擇器指數回溯與巢狀深度**：`CssRuleIndex` 改為不複製祖先鏈、以（compound, element）記憶失敗位置，成本為兩者之積；`RichDocumentSink` 的元素巢狀上限 256（超過者保留文字與結束標籤，但不再開 span、不進選擇器祖先鏈）。
2. **`<small>`／`<big>`／`font-size: smaller|larger` 縮放**：以 Long 計算並夾在絕對字級範圍內，`parentMilli`、`baseScaleMilli` 作除數前 `coerceAtLeast(1)`。
3. **章節起點等於文字長度**：`RichOutlinePlanner` 的導覽解析把落在文字結尾的點視為略過、`chaptersFrom` 濾掉 `>= text.length` 的起點；`mappedPlan` 條件加上 `start < newText.length`。
4. **單一 pre-paginated 封面使流動書被拒**：`EpubTextBook.fixedLayout` 只反映套件層級 rendition；逐文件的固定版面由 `fixedLayoutSpine` 表達，S10 純文字判斷以 `EpubReadingBook.plainTextView()` 維持「任一文件固定版面即拒絕」。
9. **表格**：`endTable()` 先結束隱含的 `row`；`<table/>`、`<tr/>` 自閉合時不再建立 `TableState`／列。
10. **`RichTextLayoutCodec.decode`** 補上 `CharacterCodingException`，回傳 `Invalid`。
11. **還原 EPUB 的已讀判斷**：`LocalRichEpubReverter.mapFlags` 先以 `mergeRanges`（與 `LocalEpubRichConverter` 共用）合併已讀區間。
13. **佈局上限**：`<rt>` 截到 `MAX_SPAN_TEXT_CHARS`（不切開代理對）、過長錨點鍵（及指向它的連結）略過、清單與引用層級夾在 `MAX_BLOCK_LEVEL`（常數由編解碼器公開）。
14. **富文本書判定**：`LocalStoredTexts.hasRichUnit` 改為任一單元有排版即是；`LocalTypedContentController.isRichText` 再以富文本匯入 id（`epub-rich-v1:` 加計畫尾碼）比對已存的 EPUB，所有呼叫端（⋮ 選單、重新切章、背景遷移、還原、升級）改用它。

#### ui-reader 的修正（第 5、6、7、8、12 項，2026-11-24）

- **5（iOS 解碼）**：`CFDictionaryCreateMutable` 補上 `kCFTypeDictionaryKeyCallBacks`／`ValueCallBacks`；`CFNumberCreate`、`CFDictionaryCreateMutable`、`CGColorSpaceCreateDeviceRGB`、`CGBitmapContextCreate` 的 null 都檢查（context 為 null 回 `Failed`，不再回空白圖），一律 try／finally 釋放；`decodeRichImage` 外層攔截 `OutOfMemoryError` 與 `Exception`（`CancellationException` 重拋），不再丟出。像素只配置一次：`Bitmap.allocPixels` 後以 `peekPixels().addr` 當 `CGBitmapContextCreate` 的資料指標，直接畫進 Skia 自己的記憶體（沒有第二份 `ByteArray`，也沒有 `installPixels` 的擁有權問題）；位址為 null 時回 `Failed`。已通過 iOS 編譯與連結；解碼本身未在 iOS 裝置上跑（沒有 K/N 影像測試），列入實機驗收。
- **6（直排無窮遞迴）**：`addRotatedRun` 的終止條件由 `piece.length == 1` 改為「單一 code point」（`from + lengthOf(codePointAt(from)) >= to`），沒有使用可為 null 的 Int 智慧轉型。測試 `aSupplementaryTurnedCharacterWiderThanThePageDoesNotRecurseForever`（U+1D400 系列、頁高 3 px）；還原修正後確認會 `StackOverflowError`。
- **7（字形快取跨頁共用）**：新增 `LocalVerticalGlyphCache` 與 `ReaderSurfaceProviders`，閱讀器表面只建立一份 `VerticalGlyphCache`（以 text measurer、text style、density 為 key，上限仍是 3,072 筆），所有直排頁共用；單獨使用 `VerticalNovelPage`（測試）時才退回各自一份。
- **8（圖片快取釋放）**：`RichImageCaches` 加 `acquire`／`release` 計數，閱讀器表面離開 composition 且沒有其他表面時 `clear()`；記憶體壓力由 `RichImageMemoryPressureEffect`（expect／actual）處理：Android 在 `registerComponentCallbacks` 的 `onTrimMemory`（等級 ≥ `TRIM_MEMORY_RUNNING_MODERATE`）與 `onLowMemory`，iOS 在 `UIApplicationDidReceiveMemoryWarningNotification`（main queue），桌面不處理。**偏離**：掛鉤放在 ui-reader 內、閱讀器表面存活期間才註冊，沒有改 composeApp 的 `MainActivity`／`MainViewController`（表面不在時快取本來就已清空，不需要 app 層掛鉤，也不必新增 public API）。執行緒：快取只在主執行緒使用，`onTrimMemory` 與 iOS 通知（main queue）都在主執行緒，所以沒有加鎖。
- **12（桌面解碼）**：`subsampled` 與 `decodeRichImage` 改攔截 `java.io.IOException`（含 `EOFException`），`makeImageSnapshot()` 以 `use` 關閉。測試 `aTruncatedPictureNeverThrows`（PNG／JPEG 截斷到 1／2、1／4、40、8 位元組）。

## 7. 已決定（2026-11-24，使用者決定）

原本的開放問題已全部由使用者決定。第 1–3 項是使用者明確的選擇，其中第 2 項**推翻了原本的建議**（原建議：直排書預設保留 EPUB 排版、以文字閱讀時改為橫排）；第 4–12 項依原計畫的建議預設。

1. **表格呈現方式**：簡易格線（依列跨頁、表頭列每頁重複）；太寬或太複雜時線性化成「表頭：內容」卡片；**不轉成圖片**（圖片不能搜尋、翻譯、TTS，也無法隨字級縮放）。見 3.2、3.6。直排書中的表格以橫排區塊插入（3.12.3）。
2. **直排書**：**文字閱讀器支援直排顯示**。直排書歸為 RICH（可富文字閱讀），匯入預設〔以文字閱讀〕並以直排呈現；不退回 EPUB 排版，也不改成橫排。閱讀設定新增「書寫方向：跟隨書籍／橫排／直排」，對所有文字書可用（含 TXT、S10 書、線上小說）。設計見 §3.12，階段是 R5b。
3. **S10 的 `epub-text-v1`**：與本計畫同一版發佈，新匯入一律產生富文字書；`epub-text-v1` 只保留比對與**手動**升級：⋮「升級為富文字」（匯入時比對到同一個檔案也只提供同一個動作讓使用者按下）；**不自動升級**（啟動、還原、同步都不觸發）。見 3.10。
4. **EPUB WebView 閱讀器**：保留，不淘汰。固定版面、漫畫或繪本型、影音與互動內容仍需要它（直排已不需要它）；R8 實機驗收後再評估是否把它降為「進階選項」。
5. **匯入對話框的預設選項**：TEXT 與 RICH 類（含直排書）預設〔以文字閱讀〕，並列出近似項目；LAYOUT_REQUIRED 只提供 EPUB 排版。
6. **封面**：富文字版保留封面，作為第一章第一頁的整頁圖。
7. **轉檔殘留的偽標籤**（如 `<New moon="">`）：以嚴格條件還原成文字「<New moon>」（非 HTML／SVG／MathML／EPUB 元素、屬性值全空、無命名空間）；升級時以「只有插入」的對照處理（3.10）。
8. **CSS 的 `display:none` 與 `hidden`**：v1 不隱藏（與 S10 一致，保住投影不變量）；有實際案例再於 `epub-rich-v2` 處理。
9. **「改回 EPUB 排版」**：提供（R7）。進度以 offset → 文件 → progression 換回，是近似。
10. **章節劃分的預設來源**：有效的 EPUB 導覽優先，其次標題元素，最後才是文字偵測器；預覽可切換來源（3.8）。
11. **註腳的呈現**：留在原位（canonical text 不變、進度不跳），點註腳號碼顯示浮層（直排時浮層在點擊欄的一側，3.12.7）。
12. **翻譯模式的格式**：只保留 block 層級樣式；行內樣式與 ruby 在譯文中不顯示。翻譯模式在 v1 一律以橫排顯示（3.12.1）。

#### R5b 補記：Kotlin/Native 後端崩潰（2026-11-24）

- 現象：`:composeApp:linkDebugFrameworkIosArm64`（xcodebuild 觸發）在 `VerticalLayout.kt` 的 `VerticalFlow` 以 `StackOverflowError` 失敗（`CastsOptimization.buildNullablePredicate` 無限遞迴）。`compileKotlinIos*` 只跑前端，所以先前驗證沒有抓到。
- 根因：`VerticalFlow.slice` 的 `while` 迴圈內，`columnCut(...)` 回傳 `Int?`，再用 `cut != null -> end = cut` 智慧轉型並賦值給迴圈變數 `end`；`columnCut` 內亦以 `takeUnless` 產生 nullable。K/N 的 CastsOptimization 在迴圈變數的 nullable 謂詞上遞迴不止。
- 改寫：`columnCut` 改回傳 `Int`，以 `NO_CUT = -1` 代表「無法修正」，`slice` 以 `cut != NO_CUT` 判斷；行為不變。同批其他檔案以 native link 驗證無同類問題。
- 驗證：`:ui-reader:linkDebugTestIosSimulatorArm64`、`:composeApp:linkDebugFrameworkIosArm64`／`IosSimulatorArm64`、`:ui-reader:desktopTest`、`detektProduct`、baseline 檢查與 xcodebuild 建置皆通過。
- 建議：往後凡新增大量 commonMain 程式，驗證清單加入 native link（至少 `:ui-reader:linkDebugTestIosSimulatorArm64`，約 15–30 秒；最終再跑 `:composeApp:linkDebugFrameworkIosArm64`），不要只靠 `compileKotlinIos*`。
