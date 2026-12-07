# 0012 極端 EPUB 壓力測試計畫

- 狀態：規劃（2026-11-25），尚未實作
- 前置：0011（無上限匯入）S6 完成；富文字的情境依賴 S7、維護流程依賴 S5b（EPUB 部分）
- 範圍：1 GB 以上、含複雜圖示、大量圖片、極多目錄項目等極端 EPUB，在桌面 JVM、Mac、iPhone、Android 上的匯入、閱讀與維護流程

## 1. 目標與通過標準

每個情境只有兩種可接受的結果：

1. **成功**：書匯入了，章節能開，降級方式符合預期，例如超大圖片顯示成佔位圖、超過 10,000 章時合併章節。
2. **受控拒絕**：在動到書庫之前就停下，顯示說明原因的訊息；暫存檔清乾淨，書庫不變。

以下情況一律算失敗：

- OOM、閃退、ANR，或卡住沒有進度超過 60 秒；
- 半套書留在書庫；
- 暫存檔或 orphan blob 沒清掉；
- 磁碟用量超過預估；
- 開章或開目錄的時間超出下表。

| 指標 | 門檻 |
|---|---|
| 匯入時的 heap | 桌面 `-Xmx128m` 成功（沿用 0011 §5）；裝置上不被系統殺掉 |
| 磁碟峰值 | ≤ 封存檔大小 × 2.5（0011 S6 量到 2.3 倍）；iPhone 另加選檔複本 |
| 開章（冷） | 桌面 p95 ≤ 300 ms；手機 p95 ≤ 1 s |
| 開目錄（5 萬項） | 首屏 ≤ 1 s，捲動不掉幀到肉眼可見 |
| 翻頁穿過圖片密集章 | 不 OOM；圖片快取在記憶體壓力下釋放 |
| 失敗後重試 | 同一檔案再匯入可成功，或得到同樣的受控拒絕 |

## 2. 現有工具與已知上限

**已有的產生器**：`feature-reader/src/desktopTest/.../SyntheticLargeSources.kt` 的 `SyntheticEpubSource`。

- 依 offset 產生位元組，不落磁碟；
- 只有 STORED entry；
- 一份 nav、每章一份文件、PNG 圖片，可選直排。

S7 的 `LargeRichEpubAcceptanceTest` 用它跑 460 章、每張 2.4 MB 圖片。它沒有涵蓋：

- DEFLATE；
- 複雜圖示（SVG、外字圖、字型）；
- 巢狀或巨量目錄；
- 單一超大文件；
- 惡意結構。

**本計畫會撞到的上限**（每個情境都要確認撞到時是「降級」還是「拒絕」，而且有對應的訊息）：

| 上限 | 值 | 位置 |
|---|---|---|
| OPF、nav、container、單一樣式表整份解析 | 4 MiB（`maximumXmlBytes`） | `EpubArchive.kt:226`、`EpubAcquisitionService.kt:1701` |
| 中央目錄 | 8 MiB | `EpubArchive.kt:233` |
| entry 數 | 100,000 | `EpubArchive.kt:220` |
| 壓縮比 | 200 | `EpubArchive.kt:224` |
| 章數 | 10,000（`MAX_TEXT_SPLIT_CHAPTERS`） | — |
| 大綱候選 | 200,000 | — |
| 目錄巢狀 | 64 層 | `MAX_NAVIGATION_NESTING` |
| XML 深度 | 256 | `MAX_XML_DEPTH` |
| 語意區塊 | 100,000 | `MAX_EPUB_SEMANTIC_BLOCKS` |
| 全書 block 預算 | 65,536 | `BLOCK_BUDGET` |
| 富文字圖片 | 32 MiB、6,000 萬像素、長邊縮到 2,048 | `RICH_IMAGE_MAX_*` |
| CSS `@import` 深度 | 4 | — |

**預期風險**（T1 要先確認）：

- **單一 spine 文件 32 MiB（S7）。** 超過時整本只提供 EPUB 版面；接近上限時 heap 約 100 MB，貼近 `-Xmx128m`（S7 回報）。
- **改回 EPUB 很慢（S7 實測 460 章 240 秒）。** 每個 unit 都驗證一次整份封存檔，章數更多時會更慢，G 的維護流程要記錄耗時。

- **5 萬項目錄的 nav 一定超過 4 MiB。** 要確認是整本拒絕，還是退回 NCX、spine 或標題分章。真實的大型合集（例如百卷漫畫小說合集）就會長這樣；如果現在是整本拒絕，算缺陷。
- **中央目錄的 8 MiB 上限。** 10 萬個 entry、路徑長一點（約 84 bytes 以上）就會超過，會先於 entry 數上限撞到。

**磁碟**：這台 Mac 目前只剩約 25 GiB。

- 桌面 JVM 測試用 offset 產生的來源，不寫原始檔；但匯入後的 blob 仍會落地，一次約 1–2.5 倍書的大小。
- 要給裝置用的實體檔一次只產生一本，用完就刪。刪除前會先問你。

## 3. 產生器設計（T0）

新增 `ExtremeEpubSource`，放在 `SyntheticLargeSources.kt` 旁邊的新檔，不改 S7 正在用的 `SyntheticEpubSource`。

- **規格驅動**：`ExtremeEpubSpec` 描述 spine、nav、NCX、圖片、樣式、字型、封存檔怪癖，加上 `seed`。同一份 spec 產生的位元組完全相同（決定性）。
- **依 offset 產生**：沿用現有做法，初始化時逐個 entry 算一次大小與 CRC，只保留每個 entry 的 metadata，讀取時才重建內容。
- **DEFLATE**：
  - 每個 entry 可選 STORED 或 DEFLATE。
  - DEFLATE 的 entry 在初始化時壓一次，只記壓縮後大小與 CRC；讀取時重壓，並快取最後一個 entry。
  - 文字用低重複度的散文，讓壓縮比落在 2–4，接近真實書。
- **輸出實體檔**：`StressEpubWriter` 依 spec 串流寫到 `/tmp/shinsou-stress/<scenario>.epub`，並寫一份 `<scenario>.json` 記錄 spec 和預期結果。由 Gradle 任務 `:feature-reader:writeStressEpub -Pscenario=<id>` 呼叫。
- **內容來源**：全部是程式產生的文字與圖片，不使用任何真實書籍內容。
- **自我驗證**：
  - 小尺寸版本用 `java.util.zip.ZipFile` 和 0011 的 `ZipArchiveReader` 兩邊讀，結果要一致；
  - 若本機有 `epubcheck`，跑一次合法情境，只在本機、不進 CI。

## 4. 情境矩陣

「大」表示 ≥ 1 GB。每個情境都標出預期結果：成功、降級或拒絕。

### A. 大量圖片

| ID | 內容 | 預期 |
|---|---|---|
| A1 | 大：1,000 章、60,000 張 15–25 KB 的 JPEG／PNG（插圖、章首圖） | 成功；entry 數 6 萬，中央目錄 < 8 MiB |
| A2 | 大：300 章、每章 1 張 3–4 MB 高解析 JPEG | 成功；縮到長邊 2,048 |
| A3 | 單張 600 MB 的 PNG entry | 降級：佔位圖（超過 32 MiB），其他章正常 |
| A4 | 像素炸彈：40 KB 的 PNG 宣告 30000×30000；1×200000 的細條；`width`／`height` 屬性 10 萬 px | 降級：佔位圖；不配置像素緩衝 |
| A5 | 格式大雜燴：調色盤、16-bit、交錯、alpha PNG；漸進式、CMYK、EXIF 旋轉 JPEG；動態 GIF；WebP；AVIF；BMP；TIFF；截斷檔頭；副檔名與 media-type 不符；引用不存在的圖 | 每種都是成功或佔位圖，沒有閃退（iOS CF、Android BitmapFactory、Skia 三條解碼路徑都要測） |
| A6 | 同一張圖被 10,000 處引用 | 只存一份 blob；快取命中，記憶體不線性成長 |
| A7 | 純圖片章（每章 50 張全頁圖，類漫畫），不是 fixed-layout | 成功；翻頁穿過 200 張圖片不 OOM |

### B. 複雜圖示

| ID | 內容 | 預期 |
|---|---|---|
| B1 | 行內 SVG 圖示：每段 3 個、全書 200 萬個 `<svg>`，含 `<use>`、`<defs>`、漸層、`viewBox` 極端值 | 成功（或依 0010 規則降級成替代文字）；不超過語意區塊上限時不丟字 |
| B2 | 惡意 SVG：billion laughs 實體展開、`<use>` 循環引用、外部 `href`（http、file）、`<script>`、`<foreignObject>` | 不展開實體、不連網、不執行；該圖降級 |
| B3 | 外字圖：每 20 個字插一個 16×16 的 `<img class="gaiji">`，橫排與直排各一本 | 成功；行內對齊正確；直排時不旋轉 |
| B4 | `data:` URI：每份文件內嵌 5 MB 的 base64 圖片 | 成功或降級；不把整份 base64 放進記憶體以外的地方兩次 |
| B5 | 圖示字型：200 個 `@font-face`、IDPF／Adobe 字型混淆（`encryption.xml`）、壞字型 | 成功；字型失敗時改用系統字型 |
| B6 | 大量 ruby、縱中橫、割注 | 成功；直排版面正確 |

### C. 極多目錄

| ID | 內容 | 預期 |
|---|---|---|
| C1 | 大：50,000 個平面 nav 項目、50,000 份 spine 文件（nav 約 6 MiB） | **風險**：nav 超過 4 MiB。期望退回 NCX 或 spine；章數 ≤ 10,000 時合併 |
| C2 | 部、卷、章、節四層，共 20,000 個葉節點；nav 3.5 MiB | 成功；依 0010 的「最深且公平的一層」規則選層 |
| C3 | 巢狀 80 層（超過 64） | 截斷到 64 層或改用較淺的一層，不拒絕整本 |
| C4 | 單一 900 MB 的 XHTML，nav 有 8,000 個 `#fragment` 指進同一份文件 | S7 規定一份文件上限 32 MiB：預期只提供 EPUB 版面（`TOO_LARGE`），要確認訊息清楚；另做一本 30 MiB 單一文件加 8,000 個 fragment 的版本，驗證富文字切章 |
| C5 | nav 與 NCX 不一致；href 重複、斷鏈、指向 `linear="no"`；標籤長 10 KB，含 emoji、RTL、控制字元 | 成功；標籤截到 160 字；斷鏈略過 |
| C6 | `page-list` 10 萬項、landmarks | 成功；不影響分章 |
| C7 | 只有 NCX、沒有 nav（EPUB 2），NCX 6 MiB | 同 C1 |

### D. 結構極端

| ID | 內容 | 預期 |
|---|---|---|
| D1 | 一段 30 MB、沒有任何標籤的長段落（文件 32 MiB 上限內） | 成功；以區塊預算切開；記錄 heap（S7 估一份 32 MiB 文件約佔 100 MB，`-Xmx128m` 可能過不了） |
| D1b | 每份文件恰好 32 MiB、block 25 萬、span 40 萬（S7 的單文件上限） | 量出界線；結果決定是否把單文件上限降到 16 MiB |
| D2 | DOM 深度 10,000（超過 256） | 該文件受控降級或拒絕，訊息清楚 |
| D3 | 一章 100 萬個短 `<p>` | 成功；語意區塊上限的降級方式符合 0010 |
| D4 | 10,000 列的表格；巢狀 50 層的清單 | 成功 |
| D5 | 5 MB 樣式表、5 萬個選擇器、`@import` 循環、病態選擇器（`* * * * * a`） | 成功；CSS 比對不出現平方級耗時（記錄耗時） |
| D6 | 10 萬個註腳連結與 anchor | 成功；註腳跳轉正常 |
| D7 | 橫排與直排混排的章節 | 成功 |

### E. 封存檔

| ID | 內容 | 預期 |
|---|---|---|
| E1 | 4.5 GB、ZIP64、全部 DEFLATE | 成功（補上 S6 只測過 STORED 的缺口） |
| E2 | 使用 data descriptor（bit 3）的 entry | 成功，或依 S6 規則受控拒絕 |
| E3 | 重複的 entry 名稱；`mimetype` 不在第一個或被壓縮；目錄名稱大小寫衝突 | 依 S6 規則 |
| E4 | entry 恰好 100,000 個與 100,001 個；中央目錄恰好 8 MiB 與多 1 byte | 前者成功，後者受控拒絕（邊界測試） |
| E5 | DRM 加密內容（`encryption.xml` 宣告非字型資源） | 受控拒絕，訊息說明是 DRM |
| E6 | 壓縮比 199 與 201 的 entry | 邊界：前者成功，後者拒絕 |

### F. 執行環境

| ID | 內容 | 預期 |
|---|---|---|
| F1 | 磁碟只剩所需的 0.9 倍 | 匯入前就拒絕，訊息附需要量與剩餘量 |
| F2 | 磁碟在匯入途中被別的程式吃滿 | 受控失敗並回滾 |
| F3 | 匯入到一半殺掉 App，再匯入同一檔案 | 續做，只補缺的章（0011 續傳） |
| F4 | iOS 匯入中切到背景 5 分鐘 | 依 S8 設計繼續或可續做 |
| F5 | Android 匯入中鎖螢幕、切 App（S8 前景服務） | 不被殺；通知顯示進度 |
| F6 | 同時匯入兩本大書 | 依序或並行都可，但不能 OOM |

### G. 閱讀與維護

每本成功匯入的大書都跑一遍以下流程：

- 開第一章、最後一章、中間隨機 20 章；
- 開目錄並捲到底；
- 從目錄跳到最後一項；
- 連續翻 500 頁；
- 存進度、加書籤、加註解，關掉再開，確認都還在；
- 維護流程（S5b EPUB 部分完成後才能跑）：
  - 重新分章；
  - 轉富文字，再改回 EPUB；
  - 升級；
  - 備份（確認超過預算的本文被省略，並有提示）；
- 刪書，確認磁碟空間回收、沒有 orphan blob。

## 5. 量測方式

- **桌面 JVM**：
  - 測試以 `SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=<id>` 開啟，預設跳過，不進 CI。
  - 沿用 0011 的 `PerfReport`，記錄是否成功、取樣 heap 峰值、耗時、磁碟峰值（掃 blob 目錄）、開章 p50／p95。
  - 每個情境再以 `-Xmx96m` 跑一次，找出界線。
- **Mac App**：用 `/usr/bin/footprint` 或 `vmmap --summary` 取樣實體記憶體。
- **iPhone**：
  - 實體檔用 `xcrun devicectl device copy to` 放進 App 的 Documents，或從「檔案」App 選取；
  - 記憶體看 Xcode Debug Navigator 或 `MetricKit`；
  - 確認沒有被 jetsam 殺掉（`devicectl` 取 crash log）。
- **Android**：
  - `adb push` 到 `/sdcard/Download`；
  - 記憶體用 `dumpsys meminfo dev.shinsou...`，每 2 秒取樣；
  - 用 `logcat` 看 OOM、ANR、LMK；
  - 等手機（R5CX14XWC2P）連上才能做。
- **結果**：寫進 `docs/reports/0012-extreme-epub-stress-results.md`，每個情境一列：平台、結果、heap 或 RSS 峰值、耗時、磁碟峰值、開章 p95、備註。

## 6. 執行階段

| 階段 | 內容 | 依賴 | 估計 |
|---|---|---|---|
| T0 | `ExtremeEpubSpec`、`ExtremeEpubSource`（含 DEFLATE）、`StressEpubWriter`、Gradle 任務；產生器自我測試 | 無（新檔，不和 S7 衝突），但建置會和 S7 搶 Gradle，建議 S7 完成後再開始 | 2–3 天 |
| T1 | 桌面 JVM 矩陣：A–E 全部（富文字情境需 S7），F1、F3、F6；邊界情境改成一般單元測試進 CI（小尺寸） | T0、S7 | 3–4 天 |
| T2 | 只回報 T1 找到的缺陷與修正建議，**等你確認後才修** | T1 | — |
| T3 | Mac App 上手動跑大書（A1、A2、B3 直排、C1、C2、E1），以及 G 的閱讀流程 | T1 | 1 天 |
| T4 | iPhone 與 Android：挑 A1、A7、B3、C2、E1、F3、F4、F5；配合 S8（前景服務、續做介面）和 S9（實機驗收） | S8 | 2 天 |
| T5 | 維護流程（G 的後半） | S5b（EPUB 部分） | 1 天 |

**建議順序**：S7 → T0、T1 → T2（回報） → S8 → T3、T4 併入 S9 → T5。理由：

- T1 找到的拒絕情境（例如 C1 的 nav 上限）會影響 S8 要寫哪些在地化錯誤訊息，所以 T1 放在 S8 前面；
- 裝置測試需要 S8 的前景服務和續做介面才有意義。

## 7. 待決事項

1. **C1／C7：nav 或 NCX 超過 4 MiB 時的預期行為。**
   - 建議：大檔模式下，nav 與 NCX 改成串流解析（只收 href 和 label，標籤截斷），上限放寬到 64 MiB；超過才退回 spine 分章。
   - 這是程式改動，等 T1 確認現況後再決定。
2. **E4：中央目錄 8 MiB 是否放寬。** 10 萬個 entry、平均路徑 60 字元時會超過。建議改成與 entry 數成比例，例如每個 entry 256 bytes，上限 32 MiB。
3. 實體測試檔都放在 `/tmp/shinsou-stress/`，不進 repo；用完刪除前先問你。

## 8. 與外部規格（GPT 版 `epub-stress-test-spec.md`）的整合

使用者提供了一份 GPT 擬的測試規格，共 IMG、TBL、TXT、CSS、EPUB、PERF、ERR 七類，約 130 項。以下是它和本計畫的對照、採納方式與衝突。

### 8.1 兩份規格的分工

- **GPT 版偏向「渲染相容性」**：圖片、表格、文字、CSS 能不能正確顯示。本計畫偏向「極限與記憶體」：多大、多少、多深會不會 OOM、拒絕得對不對。兩者互補，GPT 版全部收進來。
- **Shinsou 有兩種閱讀方式，預期結果要分開寫：**
  - **EPUB 版面**（原始排版，由 WebView 顯示）：CSS 類（CSS-01～21）、`float`、多欄、MathML、fixed layout 應盡量照原書顯示。
  - **富文字**（0010 抽取成語意區塊，自己排版）：只支援 0010 定義的子集。Flexbox、Grid、`position`、`transform`、`z-index`、CSS 背景圖、多欄、MathML 等，**預期是「忽略但不丟字、不閃退」**，不是照原樣顯示。每個 CSS／排版案例的 `manifest.json` 都要分別寫兩種模式的預期。
- **本計畫有、GPT 版沒有的項目，保留**：
  - heap 與 RSS 門檻（§1）；
  - Shinsou 的實際上限邊界（§2，例如 nav 4 MiB、單文件 32 MiB、10,000 章、中央目錄 8 MiB、壓縮比 200）；
  - 安全類：壓縮炸彈、SVG 實體展開與外部連線、DRM；
  - 匯入中斷續做、磁碟不足、背景執行、前景服務（F 類）；
  - 維護流程與刪書回收（G 類）。

### 8.2 GPT 版會撞到 Shinsou 上限的項目（預先標出預期結果）

| GPT 項目 | 規格 | Shinsou 現況 | 預期／風險 |
|---|---|---|---|
| IMG-02 | 16K 圖（15360×8640 ≈ 1.33 億像素） | 富文字上限 6,000 萬像素 | 富文字顯示佔位圖；EPUB 版面看 WebView |
| **IMG-03** | 1440×60000（8,640 萬像素） | 超過 6,000 萬像素 | **缺陷風險：條漫在富文字模式顯示成佔位圖** |
| **IMG-03** | 1080×30000（3,240 萬像素） | 長邊縮到 2,048，寬只剩約 74 px | **缺陷風險：條漫能顯示但看不清楚。** 長圖應依「顯示寬度」解碼並分塊（tile），而不是只限長邊；T1 要先在 Mac 上截圖確認 |
| IMG-04 | 30000×1080 | 同上，高只剩約 74 px | 同上 |
| PERF-03 | 單一 XHTML 50、100 MB | 大書單文件上限 32 MiB | 只提供 EPUB 版面；10 MB 走富文字 |
| PERF-04 | 100 萬個 DOM 節點 | 語意區塊 10 萬、全書 block 預算 65,536 | 依 0010 降級；確認不丟字 |
| PERF-05 | 500 層 DOM | XML 深度 256 | 受控拒絕或降級，訊息清楚；50、100 層要成功 |
| EPUB-03 / PERF-02 | 10,000 份 XHTML | 章數上限 10,000 | 恰在邊界：另做 10,001 份的版本 |
| EPUB-05 | 20 層 TOC | 巢狀上限 64 | 成功 |
| EPUB-06 | 10,000 個導航項目 | nav 約 1 MiB，在 4 MiB 內 | 成功；另以 C1（5 萬項）測超過 4 MiB |
| EPUB-04 | 5 萬個 manifest item | entry 上限 10 萬、中央目錄 8 MiB | 成功；檔名長時看中央目錄 |
| EPUB-14 | 檔名 200 字元以上 | 中央目錄上限 8 MiB；entry 名稱上限 4,096 | 成功 |
| ERR-15 | 不支援的壓縮方式 | S6 只接受 STORED、DEFLATE | 受控拒絕 |

### 8.3 生成器：兩套並用

GPT 版建議 Python + Pillow + `zipfile` + EPUBCheck。評估如下：

- **適合 Python 的部分**：需要「真實內容」的檔案，包括各種圖片格式、色彩空間、EXIF、條漫長圖、表格、文字排版、CSS、malformed 檔；以及要放到 iPhone、Android 實機的實體檔。Pillow 產圖比在 Kotlin 裡手寫 PNG／JPEG 編碼器容易得多，也能跑 EPUBCheck。
- **適合 Kotlin（§3 的 `ExtremeEpubSource`）的部分**：2 GiB、5 GiB 以及 heap 門檻測試。依 offset 產生、不落磁碟，能在 `-Xmx128m` 的測試 JVM 裡直接匯入。這台 Mac 只剩約 25 GiB，5 GiB 的實體檔加上匯入後的 blob（約 2.3 倍）就要約 17 GiB，不能多本同時存在。

**做法**：

- Python 生成器放在 `scripts/stress-epub/`，只放程式碼，不放產出；
  - 在 `/tmp/shinsou-stress/venv` 建立虛擬環境安裝 Pillow，不動系統的 Python；
  - 以 `python3 -I` 執行；
  - 產出寫到 `/tmp/shinsou-stress/out/`，附 `manifest.json` 與 `SHA256SUMS`。
- EPUBCheck 是 Java 程式（本機已有 Java），jar 下載到 `/tmp/shinsou-stress/tools/`，只驗證正常樣本。
- 所有內容都是程式產生的：圖片是帶 ID、解析度、格式、方向標籤的幾何圖樣，文字是合成散文。**不使用任何真實書籍內容。**
- 「預期渲染參考結果」：每個案例都做人工比對的代價太高。先只為 `baseline`、`table-complex`、`image-formats` 三本，在 Mac App 上截取兩種模式的參考圖，存在 `/tmp/shinsou-stress/reference/`；其餘案例只檢查「成功、降級或拒絕」的判定與不閃退。

### 8.4 採納後的輸出清單與順序

依 GPT 版第一階段的順序，加上本計畫的高風險項目：

| 順序 | 檔案 | 生成器 | 對應項目 | 重點 |
|---|---|---|---|---|
| 1 | `image-webtoon.epub`（500 MB） | Python | IMG-03、IMG-04 | **先確認長圖缺陷**（§8.2） |
| 2 | `image-heavy.epub`（1 GiB） | Python | IMG-01、IMG-09、IMG-10、A1、A6 | 圖片快取、記憶體回收 |
| 3 | `image-resolution.epub`（200 MB） | Python | IMG-02、IMG-05、IMG-07、IMG-16～18、PERF-07、A4 | 像素炸彈、色彩空間、EXIF |
| 4 | `table-complex.epub`（10 MB） | Python | TBL-01～23 | 合併儲存格、巢狀、跨頁 |
| 5 | `table-heavy.epub`（100 MB） | Python | TBL-03、TBL-04、TBL-24、PERF-06 | 10 萬個儲存格 |
| 6 | `mixed-1gb.epub` | Python | 綜合 | 實機用 |
| 7 | 大型 nav／巢狀目錄（C1～C3、C7） | Kotlin | EPUB-05、EPUB-06 | nav 超過 4 MiB 的現況 |
| 8 | `mixed-2gb`、`mixed-5gb`（ZIP64、DEFLATE） | Kotlin | PERF-12、E1 | heap 門檻 |
| 9 | `malformed/*.epub` | Python | ERR-01～20、E 類 | 每份只有一種異常 |
| 10 | 其餘（`text-layout`、`css-layout`、`font-heavy`、`fixed-layout`、`mixed-layout`、`large-spine`、`large-dom`、`baseline`、`image-formats`） | Python | TXT、CSS、EPUB 類 | 相容性 |

§6 的階段調整為：

- T0 同時做 Kotlin 與 Python 兩套生成器；
- T1 跑桌面 JVM 加 Mac App 的截圖比對；
- 其餘階段不變。
