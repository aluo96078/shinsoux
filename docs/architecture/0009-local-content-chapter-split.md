# 0009 — 本機 TXT／EPUB 真正拆章

- 狀態：實作完成，待實機驗收（S0–S10，2026-11-24；結果見 §6，限制與後續見 §7）
- 日期：2026-11-24
- 分支：`feat/local-chapter-split`
- 範圍：本機匯入的 TXT 與 EPUB 改成「一本書、多個 unit、多筆書庫章節」，行為與本來就分好章的書相同；含匯入前預覽、既有書自動遷移、EPUB 拆章
- 前置：同分支上已完成的大綱偵測器（`TextOutline*.kt`）與閱讀器目錄（`ReaderToc.kt`），以及 Gemini 4 Neon 複核找到的 8 項問題
- 使用者決定（2026-11-24）：既有書**升級後自動遷移**；**EPUB 也拆**；匯入 TXT **先預覽確認**再寫入

## 1. 目標行為

匯入後在書庫看到的是一本有 N 章的書：

- 詳情頁列出 N 章，可排序、標記已讀、加書籤。
- 閱讀器的上一章／下一章、章末轉場、章節清單都照一般書的方式運作。
- 進度、歷史、註解、翻譯、全文搜尋都以章為單位。
- 同一個檔案在另一台裝置匯入，未調整過的章節得到相同的章節身分，進度同步對得上。

## 2. 現況與限制（2026-11-24 盤點）

| 面向 | 現況 |
|---|---|
| 匯入管線 | `ContentAcquisitionResult` 以 `.single()` 取 acquisition／unit／manifest／representation；`LocalTypedContentController` 約 15 處假設單一 unit；`LocalImportRights`、`LocalPublicationBodies` 也是單 unit |
| id 推導 | `LocalAcquisitionIdentityDeriver` 的 `unitId`／`representationId`／`manifestId`／`resourceId`／`blobId` 只吃 (target, format)，沒有章序 |
| 書庫投影 | `persistTyped`／`typedCompatibilityChapter` 只寫一章（`chapterNumber=1.0`、`sourceOrder=0`）；`ShinsouRepository.upsertMangaWithChapter*` 是單章 API；manga URL 取 `chapterUrl.substringBeforeLast('/')`，即 `local://typed/v1/<pub>/<acq>` |
| 上下章 | `buildReaderChapterNavigation` 依書庫章節列排序：`sourceOrder` 遞減、`chapterNumber` 遞增 |
| 每章狀態 | 註解、全文索引、翻譯（`workKey=publicationId`、`chapterKey=unitId`）本來就以 unit 為鍵；進度、已讀、書籤、歷史綁書庫 chapter id |
| 資料模型 | publication 圖只允許不可變擴充：既有 unit 不能改、不能移除 |
| 讀取成本 | `foundation.publications.find()` 會解碼整本所有 unit 與 manifest；沒有單一 unit 的讀取 API |
| 同步 | 本機書的本文不同步；v3 只同步 library 記錄（`local:<publicationUuid>`）與以 unit uuid 為鍵的進度；另一台裝置要自己匯入檔案 |
| 備份 | `PortableContentBackupV2` 直接還原 legacy snapshot 與 publication 圖，不重新推導；archive manifest 上限 8 MB |
| 現成範本 | `ShuYueTransactionalImporter` 一次 commit 建 N 個 unit、各自 PlainText，投影端 `ShuYueCompatibilityProjectionCoordinator` 用 `encodeTypedLocalPublicationUrl` 加每 unit 一章 |
| 疑似既有問題 | 本機書 manga URL 的 `pub/acq` 形式讓 `SyncIdentity.workOf` 與 `LibraryContentType` 判不出來（讀碼推斷，未實測）；ShuYue 的 `sourceOrder=ordinal` 與遞減慣例相反，待確認 |

## 3. 設計

### 3.1 分章計畫（`TextSplitPlan`）

偵測器的輸出不直接當身分，先變成一份可調整、可保存的分章計畫：

```
TextSplitPlan(
  detectorVersion: Int,
  chapters: [SplitChapter(startUtf16, title, level)],   // 已排序，第一章從 0 開始
  userAdjusted: Boolean,
)
```

- 匯入預覽時，使用者對偵測結果的調整（取消、強制設為標題、改名、合併）都改的是這份計畫。
- 計畫的正規化 JSON 存在 `Acquisition.splitPlanJson`（null 時不寫入 JSON，舊資料不受影響），備份會一起帶走，之後重新分章也以它為起點。`Publication` 沒有適合的 metadata 欄位，而計畫描述的正是這個 acquisition 底下的 unit。代價是：兩章以上的書寫入後，舊版 App 無法解析這個 acquisition（例如舊版還原新版備份）。只有一章的計畫不儲存。
- 卷（VOLUME）在第一版不成為獨立 unit：卷名併入其下各章的顯示標題（例如「第一卷 · 第三章 決戰」），unit 的 `title` 只存章名，卷名另存。

### 3.2 身分推導

- **publication**：`stableImportId` 加上分章計畫的 digest，例如 `<原 stableImportId>#split-v1:<planDigest>`。同一個檔案用同一份計畫，在任何裝置都得到同一個 publication key；計畫不同就是另一本書，改用既有的「取代」機制。
- **unit**：`H(含分章計畫的 stableImportId, chapterContentDigest, occurrence)`，其中 `chapterContentDigest` 是該章原文的 SHA-256，`occurrence` 處理內容完全相同的章。同一個檔案加同一份計畫，在任何裝置都得到相同的 unit id。
  - 2026-11-24 修訂：原設計讓 unit id 與計畫無關，但 SQL 的 `content_units.unit_id` 是全域主鍵，同一個檔案的兩種分章版本會互相衝突，遷移時新舊兩本無法並存。同步的進度也以 unit uuid 為鍵，共用 uuid 會把兩本書的進度混在一起。因此 unit id 改為納入計畫，換計畫就換 unit id；重新分章與遷移本來就依 offset 換算狀態，沒有實際損失。
  - block id 仍與計畫無關（不是主鍵，全文索引的文件 id 已含 representation id）。
- **representation／manifest／resource／blob**：`LocalAcquisitionIdentityDeriver` 新增章節參數（以 unit id 為種子），每章一份 PlainText、一個 blob。
- **偵測器版本**：`TEXT_OUTLINE_DETECTOR_VERSION` 寫進計畫。偵測器改版只影響之後的新匯入；已存在的書不會因為 App 更新而換身分。

### 3.3 儲存形狀

一個 publication → 一個 acquisition（`AcquisitionOrigin.LocalText`）→ N 個 unit（帶 `ordinal`）→ 每 unit 一份 manifest、一個 PlainText、一個 blob。與延伸小說和 ShuYue 相同，閱讀器、翻譯、註解、索引不需要分辨「拆出來的章」。

- 一次 `ContentCommitBatch` 寫入 N 個 attachment 與 N 個 receipt，比照 ShuYue。
- 新增單一 unit 的讀取 API（publication outline 加上指定 unit 與其 latest manifest），讓 `load`、`isCommitted` 等不再解碼整本。
- 容量：10,000 章時 acquisition JSON 估約 2.7M 字元，上限 4M。分章計畫上限維持 10,000 章，並在匯入前先做 JSON 預算檢查，超過就拒絕並提示使用者合併章節。

### 3.4 書庫投影

- manga URL 改用 `encodeTypedLocalPublicationUrl`（只含 publication）。啟動修復把舊的 `pub/acq` 形式 row 改寫成新形式，沿用 `findProjectedManga` 既有的舊形式相容邏輯。
- 每個 unit 一筆章節：`chapterNumber = i + 1`、`sourceOrder = N − 1 − i`（0 代表最新，符合 `ReaderNavigation` 的遞減排序）、`name` 為顯示標題。
- `ShinsouRepository` 新增多章版本的寫入 API：在同一個交易裡寫 manga 與全部章節，並保留「內容仍存在才寫入」的條件。
- 啟動修復與 `legacyProjectionCandidates` 支援多 unit。

### 3.5 匯入預覽

1. 解碼完成後執行 `detectTextOutline`，結果以預覽頁呈現：章數、長度分布、每章標題，以及可疑項（亂序、重複、過短、過長、信心低）的標示。
2. 使用者可以取消某個標題（內文併入上一章）、改名、在兩章之間合併；沒有任何標題時，可以選擇依字數分段或整本一章。
3. 按下確認才建立分章計畫並 commit。取消預覽時不寫入任何東西。
4. 預覽頁也用在「重新分章」：詳情頁提供入口，從目前的計畫開始調整，確認後以 3.6 的遷移流程換成新版本。

### 3.6 既有書自動遷移

升級後在背景依序處理每一本單 unit 的本機 TXT：

1. 以目前版本的偵測器產生分章計畫（`userAdjusted = false`），建立新的多章 publication 並 commit。
2. 狀態換算：
   - 舊進度是整本的絕對 UTF-16 offset，換成「新章節 + 章內 offset」，寫進新章的 History 與 locator。
   - 已讀：舊書已讀則全部已讀；否則進度所在章之前的章標為已讀。
   - 書籤：標在進度所在章。
   - 書架分類：沿用既有取代機制（`removeFromLibrary` 會把分類移給新 row）。
   - 註解：依 offset 換算到新章與新 block；換算不了的保留在舊書。
   - 翻譯快取：舊的整本翻譯不搬，新章第一次開啟時重新翻譯。
3. 舊書取消收藏但不刪除，與編碼取代的做法相同，避免啟動修復把它投影回來。
4. 每一本是獨立、可重試的工作，以 publication key 記錄完成狀態，中斷後從下一本繼續。失敗的書維持原樣，並記錄原因。
5. 偵測結果只有一章的書不遷移。

遷移完成前，舊書照常可讀。

**實作備註（S4，2026-11-24）**

- **共用機制**：自動遷移與詳情頁「重新分章」都走 `LocalTextResplitter`，輸入是單 unit 或已分章的本機 TXT 加一份新計畫。舊書的正規文字由各 unit 的 blob 依序串接，並以儲存的計畫核對每章起點，核對不符就失敗。
- **新書身分**：舊書不保存原檔，推不回原始 import id，所以新 publication 的 base id 取正規文字的 SHA-256（`local-plain_text:sha256:<digest>`）。UTF-8 且換行為 LF 的檔案，這個值等同匯入時的 id，與另一台裝置新匯入的結果一致；其他檔案（舊式編碼、CRLF）則得到以文字為準的穩定 id，不與新匯入的同檔案對應。
- **完成紀錄**：以「舊書已取消收藏」為準，不另寫資料表。順序固定為 commit 與書庫列 → 狀態換算 → 舊書退場。換算全部單調（已讀與書籤只會設成真、閱讀位置只在不比現有的舊時寫入、閱讀時間只在新章尚無歷史時累加），所以中斷後重跑只會補完。重跑時新 publication 已存在就直接沿用。
- **失敗**：換算或退場失敗時，新書取消收藏（publication 保留，與匯入的回滾一致），舊書不動。自動遷移每本記錄嘗試次數（`KeyValueStore`，鍵為舊書 publication key），連續失敗 3 次後標為略過；偵測結果不到兩章的書記為「不需遷移」，偵測器版本變動才會重新評估。
- **偵測計畫太大**：依序改用 1 萬、2 萬、5 萬、10 萬、20 萬、50 萬字的長度切分，取第一個放得進內容庫的。
- **開啟中的書**：閱讀器開著的書本次略過，下次啟動再處理（它的進度會寫到即將退場的舊書列）。
- **進度**：舊 History 的 `lastLocator` 取得整本的絕對 offset，落到包含它的新章，章內 offset 與 blockId 以新章節的 block 重算；`lastPageRead` 設 0（頁碼屬於舊版面）。已分章的書每章的 History 各自換算。
- **已讀**：單 unit 舊書已讀則全部已讀，否則完全在進度之前的新章已讀；已分章舊書則新章已讀若且唯若與它重疊的舊章全部已讀。書籤標在該舊章進度所在的新章，沒有進度則標在第一個重疊的新章。
- **註解**：範圍落在同一新章內的註解（同 id）搬到新章 scope 與章內 offset，quote 的前後文裁到章內並重算 occurrence；跨章的留在舊書並計入結果。
- **不搬**：翻譯快取、追蹤（Track）紀錄、本文同步的開關。書的筆記、顯示旗標與加入日期會帶到新書。

### 3.7 EPUB 拆章

**可行性實測（S5 步驟 0，2026-11-24）**

- **結論：採「裁剪 package 圖」**。每章的 EpubSpine 只放自己的 spine 區間，加上它的文件實際依賴的資源閉包；`EpubPackage.validate` 與閱讀器（render request、資源解析、語意文件與 CFI）都照常通過，不需要放寬任何驗證。
- **數字**（合成 EPUB：200 份 spine 文件、307 個資源；測試 `EpubSplitSpikeTest`）：

  | 方案 | 每章 manifest JSON | 200 章合計 |
  |---|---|---|
  | 不拆（單一 unit，現況） | 308,452 字元 | 308,452 字元 |
  | 拆章 + 裁剪 package 圖（採用） | 平均 7,312 字元 | 1,462,452 字元（約 4.7 倍於不拆） |
  | 拆章 + 每章帶完整資源清單（備案） | 平均 258,811 字元 | 51,762,290 字元（約 35 倍於裁剪） |

  備案單行雖不超過 4,000,000 的單列上限，但整本合計遠超過 `find()` 一次解碼可接受的範圍，所以不採用；它只留作逐章的自動退路。
- **blob 共用已確認**：拆章後資源、blob 的 id 仍由「未拆分時的 target」推導（不含分章計畫），所以各章共用同一批 blob：`claimOrPublish` 以固定 id 認領，提交批次允許多個 attachment 引用同一個 blob（只要求 receipt 以 blobId 唯一）。測試確認：同一本書先匯入未拆版本再匯入拆章版本，blob 數量不變；舊的單 unit 書與拆章後的新書共用全部本文，遷移不複製任何位元組。

**章的劃分**（`EpubSplitPlan`，`EpubSplitPlan.fromPackage`／`fromRepresentation`）

- 導覽優先用 EPUB 3 nav，其次 NCX，取第一份能切出 2 章以上的。每個指向「線性（linear）spine 文件」的導覽項目從該文件開始一章，到下一個項目之前結束；指向同一文件的多個項目合併為第一個項目的名稱。
- `linear="no"` 的文件不開新章，附在它前面那一章（開頭就是非線性文件時併入第一章）。第一個項目之前若有線性文件，成為「開頭」章（`LEADING`，標題留空，由 `LocalChapterNaming` 命名）。
- 巢狀導覽：先用最上層項目，只有它們能切出 2 章以上才採用，否則用全部項目（攤平）。為此 `EpubPackageNavigationPoint` 新增 `level`（巢狀深度，最上層為 null、不寫入 JSON，舊資料與扁平導覽的儲存內容不變）。
- 沒有可用導覽（或只有 1 章）：線性文件超過 2 份時每份文件一章（`PART`，由 UI 命名「第 n 部分」），小於 4 KiB 的文件併入後面的章避免碎片；否則維持單一 unit。
- 計畫以 `EpubSplitPlan` 的正規化 JSON 存在 `Acquisition.splitPlanJson`（與 TXT 計畫同一欄位，以 `origin` 區分；null 不寫入）。

**身分**

- publication：`stableImportId = <檔案 import id>#epub-split-v1:<planDigest>`，只有 1 章時就是檔案本身的 import id（與未拆分匯入同一本）。
- unit：以「拆章後的 target + 章節 seed（spine 區間 + 該章第一份文件的內容 SHA-256）」推導；representation、manifest 同理。spine 文件 id 以拆章後的 target 與文件在整本 spine 的位置推導。resource／blob id 仍由未拆分 target 推導（共用）。

**容量預算**：每章 manifest 與 publication outline 各不得超過 4,000,000 字元（內容庫單列上限），所有章的 manifest 合計不得超過 16,000,000 字元。合計超過時，把相鄰的章兩兩合併（前一章的標題）直到放得下；單列就放不下時合併也沒用，直接當作單一 unit（由原本的單 unit 流程回報上限）。某一章的文件讀不懂（不是格式正確的 XML、行內 CSS 無法解析）或裁剪後驗證不過時，只有那一章退回完整資源清單。

**閱讀器**

- 每章是一份獨立的 EpubSpine，閱讀器、翻譯、註解、索引都不需要知道它來自拆章。章內的相對連結、CSS／字型／圖片都在裁剪後的資源集合裡。
- CFI 的 spine 步驟（`/6/<2×(索引+1)>!`）是章內索引，所以每章從 `/6/2!` 開始；進度（progression）屬於文件，不受影響。
- 章內導覽（`epubTocItems`）只列出該章的導覽項目，少於 2 項時整個目錄隱藏。
- **指向其他章的連結**：不在這一章的 publication 裡，渲染器的導覽政策（`EpubBrowserDocumentState.navigationTarget`）回傳 null，連結被取消，不會當掉也不會載入。第一版選擇「忽略」；之後可改成開啟目標章（需要連結到章節與錨點的對照，併入 S6 的目錄錨點導覽一起做）。

**遷移與重新分章**

- 自動遷移（`LocalTextMigrator`）也處理「單一 unit、沒有計畫」的 EPUB：先用儲存的導覽判斷有沒有 2 章以上（不讀封存檔），有才重新讀出封存檔、以與新匯入完全相同的流程切章（計畫以重新解析的結果為準，所以與另一台裝置新匯入的結果相同，含巢狀導覽）。新書與舊書共用 blob，舊書取消收藏但保留。
- 狀態換算（`LocalEpubStateMapper`，單調、可重跑）：舊進度以文件所在 spine 索引找到新章；CFI 的 spine 步驟改寫成章內索引，進度、頁碼與頁數、引文、時間不變。CFI 不是這本書產生的形式時，改放在該文件開頭並計為「近似」（`progressApproximated`）。已讀：舊書已讀則全部已讀，否則整章在進度之前的章已讀；書籤標在進度所在章；註解範圍落在同一章內的搬到新章（改寫 CFI），跨章的留在舊書。
- 詳情頁的「重新分章」按鈕對「尚未拆分、導覽有 2 章以上的 EPUB」直接依目錄重新分章，沒有預覽或選項；已拆章的 EPUB 不再提供入口（沒有「合併／改名／重設為目錄」，列為後續）。
- EPUB 匯入沒有預覽問題，因為劃分依據是作者提供的導覽。

### 3.8 同步與跨裝置

- 未調整過的書：兩台裝置用同版偵測器匯入同一個檔案，得到相同的 publication key 與 unit id。
- 調整過的書：另一台裝置預設不會套用同一份計畫，所以 publication key 與 unit id 都不同，進度不會跨裝置對上。第一版接受這個限制；之後可以把分章計畫當成輕量記錄同步（以檔案 digest 為鍵），讓另一台裝置匯入時套用。
- 修正 2 節提到的 `SyncIdentity.workOf`／`LibraryContentType` 對本機書 URL 判斷不到的問題（manga URL 改形式後應該自然解決，需要補測試確認）。

### 3.9 備份與還原

- 備份帶走分章計畫（TXT 與 EPUB 都在 `Acquisition.splitPlanJson`）與所有 unit，還原時不重新偵測；書庫列（章節、歷史、已讀、書籤、分類）由 legacy snapshot 原樣還原，註解由內容庫還原。
- 還原後的啟動修復（`repairTypedContentLegacyProjection`）與背景遷移不重複投影、不復活已退場的舊書：退場舊書的書庫列隨 snapshot 回來且已取消收藏，兩者都以此為準（S6 測試涵蓋）。
- 還原 S0–S5 之前版本寫的備份（單 unit、title URL 為 `pub/acq`）：snapshot 與內容庫照舊還原，啟動修復把 title URL 改寫成 publication URL，背景遷移再把單 unit 的 TXT／EPUB 轉成多章。
- 還原端 `entries.singleOrNull { path }` 的 O(N²) 查找改成索引（`buildBodyPublishPlans`）；備份端每則註解掃全部候選也改成以 unit 為鍵的索引。
- **1 萬章的上限（S6 決定）**。實測 1 萬章 TXT（每章 13 個段落）：封存 manifest 19.1 MB、portable state 14.9 MB、10,001 個條目、封存檔 35.7 MB。條目數（上限 100,000）與 state（上限 64 MB）有餘裕，但 manifest 超過原本的 8 MB，**一本合法的書因此無法備份**。原因：封存 manifest 的每筆 attachment 都內嵌該 unit 的完整 manifest（含全部 `TextBlock`），與 portable state 內的 publication 圖重複。
  - 決定：把 `MAX_MANIFEST_BYTES` 提高為 64 MB，其他上限不變。理由：兩者都隨「總段落數」線性成長（約每段 100–150 位元組），不隨章數；manifest 約為 state 的 1.3 倍，所以 manifest 64 MB 時 state 約 50 MB，仍在 64 MB 內，兩個上限一起涵蓋「1 萬章、每章約 40 個段落」的極端情況。manifest 與 state 都是整份讀入再解碼，64 MB 級的書在桌面測試堆（512 MB）內可還原；手機的記憶體預算以此為上界，超過的書會得到明確的「太大」錯誤，而不是記憶體不足。
  - 沒有採用的做法：串流或拆分 manifest JSON、或讓 attachment 只存引用。它們要改備份格式（舊版 App 本來就無法還原含多章書的新版備份，見 3.1，但新版必須繼續讀舊備份），工作量與風險高於這次收益；列為後續（§7）。
- 還原到舊版 App 不支援：多章的書寫入後，舊版無法解析該 acquisition（3.1），不在範圍內，也不另外提示。
- 效能：還原與備份的時間隨章數線性成長（1 萬章還原約 38 秒，見 §6 表）。

### 3.10 純文字型 EPUB 以文字閱讀（S10）

使用者決定（2026-11-24）：純文字的 EPUB 允許選擇「當成 TXT 處理」（只取內容，之後完全走 TXT 的章節偵測、分章、預覽與純文字閱讀器）；有圖片或特殊排版的 EPUB 維持 EPUB 路徑。

- **判定**（`EpubPlainText.kt`，`analyzeEpubAsPlainText`，純函式）。是純文字的條件：
  - spine 文件不含 `img`／`image`／`svg`／`video`／`audio`／`object`／`embed`／`iframe`／`math`／`table`／`canvas`／ruby（`ruby`、`rt`、`rp`、`rb`、`rtc`，避免丟失注音）；
  - manifest 除了 xhtml／html、css、ncx、nav、字型（以及 opf、一般 xml）以外沒有圖片、audio、video 或 media overlay（`application/smil+xml`）；
  - 不是 `page-progression-direction="rtl"`、不是 pre-paginated（固定版面）、沒有垂直 `writing-mode`（任一 css 檔、`<style>`、行內 style）。
  - **封面（擇一並記錄）**：封面圖若沒有出現在任何 spine 文件內文，且被 manifest 標為 `cover-image`、或檔名／id 以 `cover` 開頭，視為仍是純文字；封面頁（第一個 spine 文件，沒有任何文字、只有單一圖片）也容忍。轉換後**不保留封面**。
  - **指向不存在資源的 `<img>`**（`src` 解不到 manifest 內的圖片、遠端網址、空的）不算圖片：它在 EPUB 閱讀器也不會顯示任何東西（網路被擋）。calibre 轉出的網文常有這種殘留（實測的 book.epub 就有兩個 `src` 是一整句文字的 `<img>`）。`data:` 圖片、解得到的圖片、`svg` 都算圖片。
- **文字抽取**。以寬鬆的 HTML 掃描器（不是嚴格 XML 解析器：舊 EPUB 常有 `&nbsp;` 這類具名 entity）依 spine 順序讀每個文件：block 元素（`p`、`div`、`h1–h6`、`li`、`blockquote`、`pre`、`section`…）與 `br` 各成一行，行內空白折疊（保留全形空白 U+3000 的段首縮排），解碼 HTML entity（數字與常用具名），略過 `head`／`script`／`style`／註解，CDATA 當純文字；`h1–h6` 前後各留一個空行（給偵測器的 blankBefore／blankAfter），其餘段落以單一換行分隔，文件之間直接銜接。結果是 UTF-8、LF 的文字，同一本書在任何裝置得到相同文字。`TEXT_OUTLINE_DETECTOR_VERSION` 與 TXT 黃金測試不受影響。
- **身分**。文字版 EPUB 的 base stableImportId = `epub-text-v1:<EPUB 檔案位元組的 SHA-256>`（`epubTextBaseImportId`）；多章時加 `#split-v1:<planDigest>`，與 TXT 一樣；只有一章就是 base id 本身。與 EPUB 版（`local-epub:sha256:…`）是兩本書。重新匯入並選文字時，經 `LocalTextResolver.baseImportIdFor` 與 TXT 同樣的比對（含「重新分章後以文字摘要為 base」的書），找到既有文字版書，不產生重複。書名用 `LocalEpubTitles`（佔位的 `dc:title` 改用檔名）。**沒有新增 acquisition 欄位**：文字版是一般的 `LocalText` 書，來源格式只反映在 base id 前綴；備份、還原、搜尋、同步都不需要分辨它。
- **匯入流程**。互動匯入（有 `chooseTextSplit`）時，純文字型 EPUB 與 TXT 同一個預覽對話框：加一列閱讀方式〔以文字閱讀（依章節標題分章）〕（預設，顯示 TXT 的分章預覽）與〔保留 EPUB 排版〕（隱藏分章清單，答案帶 `keepEpubLayout`）。非純文字型 EPUB、與不互動的匯入（同步、還原、測試）維持 EPUB 路徑，不顯示選擇。文字少於兩章也會問（使用者仍可保留 EPUB 排版）。
- **既有 EPUB 書轉換**（`LocalEpubTextConverter`）。書籍詳情 ⋮ 選單的「改以文字閱讀」，先顯示分章預覽；沿用 resplitter 的機制：新書 commit → 狀態對應 → 舊書退場，失敗回滾（含註解還原）、寫入序列化（同一個 `LocalLibraryMaintenance` 佇列）、不做啟動時自動遷移。判定與文字由儲存的 spine 文件 blob 讀出（不開封存檔；分章 EPUB 取各章 spine 區間串接）。匯入流程選了文字、而書庫已有同檔案的 EPUB 版（未分章或預設導覽分章的 key）時，改走這個轉換，不另建新書。
- **狀態對應**（`LocalEpubTextStateMapper`，單調、可重跑）。
  - 進度：舊 History 的 `ReadingLocator.Epub`，以章內文件索引加上該章 `firstSpineIndex` 得到 spine 文件，再依文件內 `progression` 換成文字偏移（落在該文件的文字範圍內），落到包含它的新章與章內偏移；`lastPageRead` 設 0，閱讀時間只在新章尚無歷史時累加。這是近似：progression 是文件進度，不是字元位置。
  - 已讀：新章完全落在「已讀舊單元的文字範圍」內（相鄰範圍合併；比較時略過章前章後的空行）才算已讀；舊書只有一個單元且未標已讀時，閱讀位置之前的文字視為已讀（與 S5 把單一 unit EPUB 依導覽分章時相同）。書籤標在該舊單元閱讀位置所在的新章，沒有進度則標在該單元文字起點所在的章。
  - 註解與書籤型註解：以 quote 在「起點所在文件的文字」內找（先用 quote 本身的前後文，找不到就取最接近 progression 估計位置的相同文字），找到且完整落在同一新章才搬（同 id、新 scope、章內偏移、以新章文字重建 quote）；找不到文字、起訖不在同一文件、或跨新章的**留在舊書原樣**，計入 `annotationsUnmapped` 並記一筆 log。舊書不刪除、只退場，所以沒有任何資料遺失。
  - 失敗回滾所需的修正：狀態對應會改寫新書的 manga 列（備註、顯示旗標、加入日期），而 `LocalLibraryRollback.undo` 只在列與當初寫入時完全相同才還原；過去 TXT／EPUB 重新分章在對應後失敗時，新書會留在書庫與舊書並存。三個 resplitter 現在都在對應後（與失敗時）以 `LibraryWrites.refreshed` 更新變更紀錄。

## 4. 階段

每個階段結束時跑 desktop 測試、`detektProduct`、Android 與 iOS 編譯，通過後才進下一階段。

| 階段 | 內容 | 主要模組 |
|---|---|---|
| S0 | 修 Gemini 複核的 8 項（偵測器 P1／P2 優先），定版偵測器 v1 並補身分穩定性測試 | data-content、ui-reader |
| S1 | 多 unit TXT 匯入：`TextSplitPlan`、身分推導加章節參數、`TextAcquisitionService` 依計畫切成 N 份、`ContentAcquisitionResult` 與 commit 支援多 unit、單一 unit 讀取 API | data-content、feature-reader |
| S2 | 書庫投影：publication URL、多章寫入 API、`sourceOrder`／`chapterNumber`、啟動修復、舊 URL 改寫、同步身分修正 | feature-reader、data-repository、sync |
| S3 | 匯入預覽 UI 與重新分章入口（含取消、改名、合併、依字數分段） | ui-*、feature-reader、ui-core i18n |
| S4 | 既有 TXT 自動遷移（背景、可重試、狀態換算） | feature-reader、data-repository |
| S5 | EPUB 拆章與 EPUB 遷移（已完成，2026-11-24） | data-content、feature-reader |
| S6 | 備份還原、全文索引、儲存統計、同步驗證、1 萬章效能與容量測試（完成，2026-11-24；實機驗收未做） | feature-library、data-content、composeApp |
| S10 | 純文字型 EPUB 可選擇當成 TXT 處理（判定、抽取、匯入選擇、既有書轉換）；EPUB 閱讀器控制列喚出修正（完成，2026-11-24；實機驗收未做） | data-content、feature-reader、ui、ui-library、ui-core |

S0～S2 完成後，新匯入的 TXT 就已經是真正的多章書，預設不經預覽直接用偵測結果；S3 起才加上預覽。

## 5. 待確認與風險

- ~~裁剪後的 EPUB package 圖能否通過 `EpubPackage.validate`~~：已驗證（S5，2026-11-24）。可以，不需放寬；200 份文件／307 個資源的書，裁剪版 200 章 manifest 合計 1.46M 字元，完整資源清單版為 51.8M 字元，採裁剪（見 3.7）。
- ~~每章 manifest 都帶完整封存檔 blob 的參照，`declaredSizeBytes` 因此每章都計入整份封存檔的大小；若之後的配額統計把各 unit 的 `declaredSizeBytes` 相加，EPUB 會被重複計算~~：S6 盤點，目前沒有任何地方把各 unit 的 `declaredSizeBytes` 相加；新增 `distinctBlobBytes()` 作為之後統計的唯一入口（§6 S6）。
- ShuYue 投影的 `sourceOrder = ordinal`（遞增）與本分支的遞減慣例相反（S2 確認），未在本分支修正（§7）。
- 自動遷移一次處理大量書時的耗時與電量；Android 背景限制下改成前景啟動時分批進行。
- 遷移後舊書的翻譯快取不再使用，佔用的空間是否要清理（第一版不清，列入之後的工作）。

## 6. 實作結果

各階段的結果（2026-11-24）。

| 階段 | 結果 |
|---|---|
| S0 | Gemini 複核的 8 項修正完成，偵測器（`TextOutline*.kt`）定版為 v1，並以黃金檔與身分穩定性測試固定輸出（同一檔案在任何裝置得到同一份計畫） |
| S1 | `TextSplitPlan`（正規化 JSON 存在 `Acquisition.splitPlanJson`）、身分推導加入章節參數、`TextAcquisitionService.acquireSplit` 一次切成 N 個 unit／manifest／blob；`ContentAcquisitionResult` 與 commit 支援多 unit；新增單一 unit 的讀取 API（`findOutline`／`findUnit`），開章不再解碼整本 |
| S2 | 書庫投影：manga URL 改為 publication URL，每個 unit 一筆章節（`chapterNumber = i + 1`、`sourceOrder` 遞減）、多章寫入 API、啟動修復支援多 unit 並把舊 `pub/acq` URL 改寫成新形式；`SyncIdentity.workOf` 對本機書可判得出來 |
| S3 | 匯入前預覽（`LocalImportSplitDialog`、`TextSplitEditor`：取消、改名、合併、依字數分段）與詳情頁「重新分章」；取消預覽不寫入任何東西 |
| S4 | 既有單 unit TXT 的背景自動遷移（`LocalTextResplitter`／`LocalTextMigration`）：進度、已讀、書籤、分類、註解換算；舊書取消收藏但保留；每本獨立可重試，連續失敗 3 次後略過 |
| S5 | EPUB 依導覽拆章（裁剪 package 圖，各章共用同一批 blob）、章內 CFI 改寫、EPUB 的自動遷移與重新分章 |
| S6 | 見下 |
| S10 | 見「S10 的結果」 |

### S6 的結果

1. **備份與還原**。分章的 TXT 與 EPUB 連同書庫列、歷史、已讀、書籤、註解、分類往返後，每章可開、上下章可走、計畫保留；啟動修復與背景遷移不重複、不復活退場的舊書；S0–S5 之前的備份（單 unit、`pub/acq` URL）可還原，修復改寫 URL 後遷移接手。還原端與備份端的線性查找改成索引。**1 萬章的 TXT 原本無法備份**（封存 manifest 19.1 MB，超過 8 MB），上限改為 64 MB，決定與理由見 3.9。另外發現並修正：1 萬章的匯入原本會失敗（「Content transaction payload is too large」）——commit 日誌（`ContentCommitJournal`）每章記一筆收據與擁有者，總長超過單列 4,000,000 字元的上限，日誌列改用自己的上限 16,000,000。
2. **儲存／配額統計**。盤點結果：沒有任何程式把各 unit 的 `declaredSizeBytes` 相加（儲存設定畫面沒有逐書的 blob 統計）；各處的位元組數都是「每個不同的 blob 一次」：匯入前的 offline-store 授權（TXT 為各章 blob 的總和、EPUB 為封存檔加資源各一次，一次授權）、備份封存（共用的 blob 只有一個條目、`archiveBytes` 只加一次）、還原的逐 blob 授權、還原書的逐 unit 授權。新增 `Iterable<ContentManifest>.distinctBlobBytes()` 與 `Publication.distinctBlobBytes()` 作為之後任何統計的唯一入口（`LocalImportRights` 已改用）。測試：分章 EPUB 的各章宣告大小加總大於不同 blob 的總和，且不同 blob 總和等於商店實際持有的位元組數與授權詢問的數字；備份封存的條目位元組數等於不同 blob 總和。
3. **全文索引**。分章書每章都建索引（一章一個 representation）；命中的 `locator.scope.unitId` 是該章的 unit，`offset` 是章內位置。對帳器改為「先取大綱、再逐 unit 讀一列」（新增 `PublicationStore.readUnit(outline, unitKey)`），不再解碼整本書的所有 manifest，也不會每讀一個 unit 就重新解碼大綱。已退場的舊書由 `excludedPublications` 排除並從索引移除（組合根以「未收藏的本機書」計算），遷移結束後排程一次對帳，所以沒有重複命中；重新分章後舊書同樣退場、新章重新索引。書庫畫面的 `publicationContentKinds` 原本對每次開啟都解碼整個內容庫，現在本機 TXT／EPUB 直接由大綱的來源判定。
4. **效能**：見下表。修正的熱點：整本解碼（對帳、內容種類）、備份的線性查找、1 萬章的 commit 日誌上限。未修正的熱點：每個 blob 的 SQLite 寫入（匯入、遷移、還原都是逐 blob 發布，桌面 JDBC 驅動每個單獨語句都開新連線，約每章 1–2 ms），列為後續。EPUB 遷移仍把封存檔整份讀入記憶體（不能串流：擷取器吃整個位元組陣列）；為了不在背景吃光堆積，自動遷移略過超過 32 MiB 的封存檔（原為 64 MiB，S7 調降；記為「不需遷移」，詳情頁的重新分章仍可手動轉）。
5. **同步**。驗證：分章的本機書只有一筆 `library`（`local:<publication uuid>`）、一筆 `progress`／`history`，其 `unitRemoteId` 是最近讀的那一章的 unit uuid（讀第 3 章再讀第 5 章，位置跟著移動）；本機書的章節沒有 `unit` 紀錄（本機書本來就不同步每章已讀狀態）；遷移退場的舊書取消收藏後，`library` 紀錄變成已刪除，新書的紀錄為有效。
6. **清理**。盤點 `units`／`acquisitions`／`manifestRevisions` 上的 `.single()`／`singleOrNull()`：都是「本機圖只有一個 acquisition」的斷言（先以 `singleOrNull` 篩選過）、未拆章 EPUB 的遷移來源，或多 unit 時刻意走 acquisition 層級的授權（`LocalImportRights.stagingScope`），沒有需要改的；沒有暫時或除錯程式碼，沒有 `Tmp*Test`。

S6 的驗證：全部模組的 desktop 測試 2,415 項（3 項略過）與 Android 單元測試 1,576 項皆通過；`detektProduct` 無新增基準項目（基準總數 1,218 → 1,216）；Android 與 iOS（模擬器、裝置）編譯通過；Kover 合併行覆蓋率 79.0%，`koverVerifyDesktop` 通過。

### S7 的結果（Gemini 第二輪複核，12 項）

1. **註解不再先於舊書退場搬走**（`LocalTextResplitter`／`LocalEpubResplitter`）。狀態對應仍在舊書退場之前做（退場是完成記錄，重跑要能接續），但改為記下每一則被搬走的註解（`MovedAnnotations`），run 沒有走到舊書退場（失敗或取消）時，與新書的 `undo` 一起以 compare-and-set 還原；中途被使用者改過的註解不覆蓋。
2. **重新匯入已遷移的檔案不再讓舊書復活**（`LocalTypedContentController`）。「商店裡已有未分章的書就原樣保留」改為還要該書仍在書庫（`isInLibrary`）；已退場的舊書視為不存在，走一般分章匯入（TXT 的預設計畫與預覽問題、EPUB 的 `reuseUnsplit`）。
3. **開啟檢查的 TOCTOU**（`LocalTextMigration`）。`resplit(..., openedMeanwhile)` 在狀態對應前與舊書退場前各再問一次 `openTitles()`；已被打開就丟 `LocalTitleOpenedException`，既有的 finally 回滾新書與註解、舊書不動。遷移器把它記為 `deferred`，不算失敗、不消耗嘗試次數，下一輪再處理。
4. **背景遷移的寫入序列化**。`LocalLibraryMaintenance.libraryWriteDispatcher`（`LocalContentManager` 以 `limitedParallelism(1)` 提供）既是遷移每次書庫寫入的執行處，也是 UI `ShellUserActions` 的 store 序列（經 `HolderEnvironment.storeDispatcher` 共用同一個實例），所以遷移的寫入與使用者的匯入、重新分章、備份還原等 store 動作排在同一條佇列；遷移原本傳 no-op 的 `LibraryWrites({ it() }, …)`。
5. **以 base import id 比對已匯入的讀法**（`LocalTextResolver`）。不再為其他編碼解碼整份文字並跑分章規劃：split 書的 publication key 是「檔案在該編碼下的 import id ＋ 計畫摘要」，而每本 split 書都存著自己的計畫，所以以各讀法的 base id 加上已存計畫的 `#split-v1:<digest>` 直接比 key。使用者調整過的分章因此也能被另一種編碼的重新匯入取代（`defaultSplitPlanner` 不再傳進 resolver）。限制：以重新分章產生的書，其 base id 是正規化文字的摘要（非檔案位元組），本來就比對不到其他編碼的檔案，這一點與修正前相同。
6. **EPUB 依賴閉包**（`EpubUnitGraphs`）：保留的 manifest 項目的 `fallback` 與 `media-overlay` 目標連同其可達資源一併保留（`application/smil+xml` 納入掃描）；`srcset` 改以任意空白字元切分候選。
7. **旗標寫入用過期快照**（`LocalTextStateMapper.mapFlags`）：改為函式內重新讀取新書列，與 EPUB 版一致。
8. **記憶體**：`prepareResplit` 不再 `encodeToByteArray()`（解碼過的文字給定時，來源位元組只用在大小檢查）；EPUB 自動遷移上限 64 → 32 MiB（TXT 的單檔上限是匯入端的 `maximumSourceBytes` = 64 MiB，背景遷移沒有另設上限：讀整份文字約為位元組數的 2 倍 UTF-16，64 MiB 的 TXT 在低階 Android 上仍是風險，列為後續）；備份 manifest 上限 64 MB 維持：`inspect` 本來就在讀取前檢查條目大小，`BackupV2ManifestCodec.decode` 超限改丟 `BackupFormatException`（可回報，原為 `IllegalArgumentException`），並在複製進解析緩衝區之前檢查；manifest 通常是 KB 到數 MB，1 萬章的書為 19.1 MB，64 MB 約為 3.3 倍餘裕，解碼時位元組陣列加 okio 緩衝約兩份，物件圖另計。
9. **重新分章的載入狀態**（`ShinsouAppPanes`、`MangaDetailScreen`）：從按下到預覽出現（或 EPUB 切完）都在 `resplitting` 內；重複點擊被忽略，選單項目停用並顯示進度圈。
10. **提示文字中性化**：`CONVERTED_X_TEXTS_TO_CHAPTERS` 九個語系都不再寫死 TXT。
11. **預覽的容量估算**（`LocalImportSplitDialog`）：`exceedsStorage()` 改在 `Dispatchers.Default` 執行並防抖 150 ms，不再於每次編輯時在主執行緒序列化整份計畫 JSON；估算結果若落後一次編輯，超限的計畫仍會在匯入時被 `TextSplitTooLargeException` 擋下並重新詢問。
12. **EPUB 依字數分段的編號**（`EpubSplitPlan.thinned`）：合併後的 PART 重新連號 1, 2, 3…（原本是各組第一段的編號，會跳號）。`partNumber` 在計畫 JSON 裡，所以只有超過 1 萬段而被合併的計畫的摘要會變（beta 階段、極罕見）；`TEXT_OUTLINE_DETECTOR_VERSION` 與黃金測試不受影響。另外 `LocalContentManager.migrationPlanner` 由 `internal var` 改為建構參數。

### S8 的結果（iPhone 實機回報的三個問題，2026-11-24）

1. **重新匯入已遷移的 TXT 產生重複書**。根因：遷移的新書以 `baseImportIdOfText`（正規化文字的摘要）為 base，而檔案匯入以檔案位元組的摘要為 base；檔案若為 CRLF、帶 BOM 或非 UTF-8，兩者不同，所以 publication key 不同（實機的 `cdd65736` 舊書遷移成 `ed5e3118`，重新匯入成 `dfa2f9c6`；以原檔重跑已確認 `ed5e3118` 可由文字摘要重現）。舊未分章書沒有保存檔案的 import id（key 是它的 UUIDv5，無法反推），所以不能讓遷移沿用原 base。修法（`LocalTypedContentController.importIdBase`）：檔案匯入決定計畫後，若文字摘要 base 下的分章書已在內容庫，就以它為 base，因此匯入找到既有的遷移書（保留進度、不寫新列）；沒有才用檔案自己的 id。這也涵蓋「重新分章」產生的書與其他編碼的讀法。已經重複的書（實機的 id 2 與 id 3）不自動處理：之後再匯入會導向有進度的 id 2；建議使用者把沒有進度的 id 3 從書庫移除（取消收藏），內容不必刪。若要自動去重，可比對兩本的計畫摘要與文字摘要後，把進度併到有歷史的那本，這是破壞性操作，未實作。
2. **無法進入書籍詳情、繼續閱讀一直轉圈**。以實機資料重建內容庫（同一份 TXT 經舊匯入與遷移，產生與實機相同的 publication、單元與定位 id）重現：開章（`loadReaderChapter`）與還原定位各約 10 ms，遷移、啟動修復都不會卡住或重試，共用的 `limitedParallelism(1)` 佇列上沒有任何等待 `importMutex` 的 store 動作，沒有死結。實際的瓶頸是 `ExtensionContentConsumerV2.extensionLibraryBinding`：開啟本機書的詳情頁（`TitleNavigationController.routeOf`）與書庫每張封面（`rememberTypedLocalBindings`，且在每次進度寫入後對沒有綁定的列重做）都用 `publications.find` 讀整份 publication，798 章的書要解碼全部單元與 manifest（實機內容庫約 33 MB 的單元列），桌面每次約 130 ms，手機慢一個量級，且整段持有內容庫的交易鎖，開章（`findUnit`）排在後面；詳情頁要等這個查詢回來才會打開。修法：改讀 outline（桌面 5 ms，只需要 acquisition 的來源）；另外 `ContentFeatureRuntime` 的註解權限檢查（每次開章都跑）改為只讀註解所在的那個單元（`findUnit`）。沒有找到可重現的無限等待，若手機上仍卡住，需要裝置端日誌才能確認。
3. **EPUB 目錄項目被拒（「EPUB directory entry contains a body: META-INF/」）**。根因：`EpubArchive.parseCentralDirectory` 要求目錄項目 `compressedSize == 0 && expandedSize == 0`；許多工具（Java `ZipOutputStream` 也是）把目錄寫成 deflate 的空串流（2 位元組）。修法：目錄項目只要 `expandedSize == 0` 且 `compressedSize` 不超過 16 位元組就接受；目錄項目不會被讀取（`extract` 先濾掉，本地標頭與 CRC 檢查只對檔案做），所以不影響後續。

### S9 的結果（iPhone 實機：書名亂碼、EPUB「無法開啟 EPUB 資源」且無法退出，2026-11-24）

1. **無法開啟 EPUB 資源**。根因不在本分支，也與分章無關：`EpubBrowserView.ios.kt` 的 WKContentRuleList 規則 `^(https?|wss?|ftps?|file|filesystem|blob):.*` 使用了 WebKit 內容封鎖器不支援的 `|` 與 `( )`，`compileContentRuleListForIdentifier` 永遠回報「Compiling failed」，`failPending` 因此回呼 `onError`（該頁尚未載入，所以畫面全白），任何 EPUB（分章與否）在 iOS 都打不開。JVM／K/N 的匯入、單元圖、資源解析與語意抽取都已用實機資料驗證無誤；是把實機資料放進 iOS 模擬器重現出同樣的畫面並在 log 看到 `Content Rule List compiling failed` 才定位到。修法：規則拆成每個 scheme 一條（`EpubNetworkBlockRules.kt`，`^https?:` 等），識別名升為 `external-network-v3`；測試檢查規則 JSON 不含 WebKit 不支援的語法，並以模擬器重建確認書可開啟。
2. **錯誤畫面無法退出**。根因：EPUB 預設隱藏工具列（`ReaderScreenState.bind` 對 prose 內容 `controlsVisible = false`），喚出工具列只靠瀏覽器內的點擊（`onReaderTap`）；頁面未載入時沒有任何點擊會送出，錯誤橫幅又只是文字，所以沒有返回鈕。修法：`EpubUnifiedContentReader` 在請求建立失敗、或瀏覽器在第一次量測版面前回報錯誤時顯示 `EpubLoadFailurePanel`（原因、重試、關閉），關閉經 `UnifiedReaderRenderState.onClose` → `handleReaderBack()`；重試重建 render request 與瀏覽器。測試：`EpubLoadFailurePanelTest`。
3. **書名**。OPF `dc:title` 為佔位值（32／40／64 位純 hex、UUID、空白、Unknown 等、與 `dc:identifier` 相同）時，`LocalTypedContentController.preparedCommit` 改用匯入檔名（`LocalEpubTitles`）。publication key 由 import id（檔案摘要）決定，與標題無關，既有書的身分不變；已匯入的舊書標題不會被改，需重新匯入（或改名）才會換。測試：`LocalEpubTitlesTest`、`LocalCalibreEpubImportTest`（以合成的 calibre 形狀 EPUB：根目錄 OPF、hex 標題、單一「Start」NCX、manifest 與 spine 反序、META-INF/ 空 deflate 目錄項目）。

#### 規模測試（全尺寸：`SHINSOU_PERF_FULL=1`；預設為 1,000 章／200 個 spine 文件）

測試用 JVM 為 Gradle 預設堆（512 MB）；峰值是每 10 ms 取樣已用堆積的最大值（含尚未回收的垃圾，是上界）。機器：Apple 晶片 MacBook，桌面 JDBC SQLite。

| 情境 | 步驟 | 時間 |
|---|---|---|
| TXT 10,000 章 | 匯入預覽問題建構（偵測＋問題） | 122 ms |
| | 匯入（預設計畫，經 `LocalContentManager`） | 20.7 s |
| | 開第 1／5,000／10,000 章 | 118／83／79 ms |
| | 書庫快照＋詳情資料（篩章＋排序＋上下章） | 11 ms |
| | 啟動修復（無需修復／整個書庫列不在） | 52 ms／414 ms |
| | 遷移一本 1 萬章的單 unit 書 | 24.8 s |
| | 峰值堆積 | 370 MB |
| | 全文索引：首次對帳／第二次（全部已最新）／內容未變的略過 | 82.2 s（59,995 份文件）／12.8 s／0 ms，峰值 371 MB |
| | 備份：建立／編碼＋解碼＋驗證／還原 | 1.3 s／3.1 s／37.9 s（manifest 19.1 MB、state 14.9 MB、10,001 條目、封存檔 35.7 MB） |
| | 詳情畫面排序／閱讀器導覽（1 萬章） | 7 ms／6 ms |
| EPUB 2,000 個 spine 文件（每章一個導覽點） | 匯入 | 10.3 s |
| | 開第 1／1,000／2,000 章 | 17／16／16 ms |
| | 啟動修復（無需修復） | 9 ms |
| | 遷移一本單 unit 書 | 9.1 s |
| | 峰值堆積 | 339 MB |

測試：`LocalChapterScalePerfTest`（feature-reader）、`PortableContentBackupV2ChapterScaleTest`（feature-library）、`LocalSplitSearchIndexTest`（composeApp）、`LocalSplitChapterOrderTest`（ui-library）。

### S10 的結果（EPUB 控制列喚出、純文字型 EPUB 以文字閱讀，2026-11-24）

**1. EPUB 閱讀器無法穩定喚出設定欄**

喚出控制列的唯一路徑是「在 WebView 內單擊中間區域 → 回傳 `TOGGLE_CHROME`」（`ReaderScreenState.bind` 讓 prose 內容預設隱藏控制列）。讀碼找到的缺陷（沒有實機：iOS 的第一項是依 UIKit 文件語意推論、未在裝置上重現，需實機確認）：

1. **iOS：點擊辨識器與 WebKit 自己的辨識器互斥**（`EpubBrowserView.ios.kt:177`、`:681`、`:699`）。`UITapGestureRecognizer` 加在 `WKWebView` 上但沒有 delegate；UIKit 預設兩個辨識器不能同時辨識，WebKit 內容視圖的點擊／連結／文字選取辨識器若先辨識成功，這個辨識器就被判失敗，單擊沒有送出，結果依時機與點到的元素而不穩。修法：`IosEpubTapHandler` 成為 `UIGestureRecognizerDelegateProtocol`，`shouldRecognizeSimultaneouslyWith` 回傳 true，並設為辨識器的 delegate。
2. **三個平台：頁面還不能回答時，點擊被靜默丟掉**（iOS `:455`、Android `:547`、desktop `:464`）。文件載入中、設定變更重排中（改字級、閱讀模式會讓 `documentReady` 暫時為 false）、或 JS 回傳失敗／過期，點擊直接 `return`，中間區域也不會切換；載入慢或失敗時，控制列（與關閉鈕）完全喚不出。修法：新增 `epubBrowserFallbackTapAction`（`EpubBrowserView.kt:632`，共用 30%／70% 常數 `EPUB_TAP_CENTER_START／END`），頁面不能回答、或回答失敗時，中間區域仍由原生端直接送出 `TOGGLE_CHROME`，左右翻頁區不猜。
3. **三個平台共用的點擊腳本，有選取時整個吞掉點擊**（`EpubBrowserView.kt:664`）。有文字選取時回傳 `IGNORED`，而平台會不會先清掉選取是競態，所以同一次點擊有時切換、有時沒反應；選取文字後也無法喚出工具列按「註解」。修法：有選取時，中間區域仍回 `TOGGLE_CHROME`（不碰選取），只有左右翻頁區才忽略。
4. **共用腳本把沒有 `href` 的 `<a>` 當成連結**（`EpubBrowserView.kt:672`）。calibre／Kindle 轉出的書常有 `<a id="x"/>` 當錨點，或把整段包在無 href 的 `<a>`；點在其內會被判為連結而忽略。修法：只有帶 `href` 的 `a`／`area` 才算連結。

檢查過、沒有問題：Compose 端（`handleBrowserAction → onReaderTap → ReaderScreenState.handlePageAction → toggleControls`）、`UIKitView` 之上沒有會搶觸控的 Compose 元素（控制列隱藏時 `AnimatedVisibility` 不在組合中）、`ReaderControls` 的外層 `Box` 沒有 pointerInput。Android 的 `GestureDetector.onSingleTapConfirmed` 路徑同樣受 2、3、4 影響，已一併修（Android `EpubBrowserView.android.kt:547`、desktop `EpubBrowserView.desktop.kt:464`）。測試：`EpubBrowserContractTest.middleTapZoneAlwaysTogglesChromeEvenWithSelectionOrWithoutDocument`（腳本形狀與備援函式；沒有 JS 引擎可在單元測試跑腳本，也沒有可行的 iOS 手勢測試）。

**2. 純文字型 EPUB 以文字閱讀**（設計見 3.10）

| 項目 | 位置 |
|---|---|
| 判定與抽取 | `data-content/.../acquisition/EpubPlainText.kt`（`analyzeEpubAsPlainText`、`epubTextBaseImportId`）；`EpubAcquisitionService.analyzePlainText`、`navigationSplitPlan` |
| 匯入選擇 | `LocalTypedContentController.prepare`（互動匯入時 EPUB 先試文字版）、`EpubStagingInput.kt`（`prepareEpub`、`stageEpubAsText`）、`LocalEpubTextProbe.kt`（解析與判定只做一次，快取到使用者回答）、`LocalTextImportQuestions`（`keepEpubLayout`）、契約 `LocalTextSplitQuestion.offersEpubLayout`／`LocalTextSplitChoice.keepEpubLayout` |
| 預覽 UI | `LocalImportSplitDialog.kt`（`EpubReadingChoice`）；字串 6 個 key × 8 語系 |
| 既有書轉換 | `LocalEpubTextConverter.kt`（`LocalEpubTextConverter`、`LocalEpubTextStateMapper`）、`LocalStoredEpubs.readBook`／`plainTextOf`、`LocalTextLibrary`、`LocalContentManager`（`canConvertLocalEpubToText`／`localEpubTextSplitQuestion`／`convertLocalEpubToText`）、`MangaDetailScreen`（⋮ 選單「改以文字閱讀」）、`ShinsouAppPanes` |
| 匯入遇到已有 EPUB 版 | 控制器丟 `LocalEpubTextConversionRequired`，`LocalContentManager.convertHeldEpub` 在同一個匯入的交易與鎖內轉換 |

設計取捨：

- 判定用嚴格清單，但「指向不存在資源的 `<img>`」不算圖片（否則實測的網文 EPUB 會被判為有圖片）。
- 文字版 EPUB 不保留封面；沒有新增 acquisition 欄位。
- **匯入時判定與既有書判定可能不同**：已匯入的分章 EPUB 每章只保留它依賴的資源，manifest 內沒被任何文件引用的圖片已不在其中，所以匯入時因孤兒圖片被判有圖片的書，轉換時可能被判為純文字（孤兒圖片本來就不顯示，轉換不損失內容）；反過來不會發生。
- 書籤與註解的對應靠 quote 找文字；EPUB 的 quote 若含 EPUB 才有的空白或跨段換行就找不到，留在舊書。進度對應是近似（文件進度換字元位置），誤差是同一文件內的一小段。
- 已讀的規則在舊書只有一個單元時，多了「閱讀位置之前視為已讀」（與 S5 的 EPUB 依導覽分章一致），超出原規格的字面（只用已讀單元）。

**book.epub 實測**（`/tmp/epub-repro/book.epub`，2.4 MB，32 個 spine 文件、沒有圖片資源，僅 2 個 `src` 為一句文字的 `<img>`；版權小說，只在本機以暫時測試驗證，測試已刪除，未進 repo）：判定為純文字；抽取 1,887,760 字元；`detectTextOutline` 36 ms 得 **476 章**（開頭 1 + `Chapter 1`–`Chapter 450` + `Epilogue 1`–`Epilogue 25`），前幾個為「（開頭）、Chapter 1、Chapter 2、Chapter 3、Chapter 4」，最後三個為 `Epilogue 23`–`25`；**25 章有可疑旗標**（全是 LOW_CONFIDENCE）。經 `LocalContentManager` 匯入：問題 `offersEpubLayout = true`，預設計畫匯成 476 章、書名取檔名（原 `dc:title` 是 32 位 hex 的佔位值），再匯入一次得到同一本書（1 個 publication）；選「保留 EPUB 排版」得到 32 章的 EPUB 版，與文字版並存（2 個 publication）。

測試：`EpubPlainTextTest`（抽取、entity、head／script／style、鬆散 HTML、pre、各種特殊排版與資源的拒絕、封面、指向不存在資源的圖片、空與不可讀）、`LocalEpubAsTextTest`（9 項：提供選擇與身分、書名、重複匯入不產生重複書、保留版面／有圖片／不互動維持 EPUB、既有書轉換與狀態對應、只有純文字 EPUB 可轉換、匯入遇到書庫內已有 EPUB 版改走轉換、保留版面不改變、失敗回滾並可重跑）、`LocalImportSplitPreviewTest`（閱讀方式選擇）、`MangaDetailResplitTest`（選單項目）、`LocalEpubTextBookTest`（composeApp：備份還原往返、已退場的 EPUB 不復活；全文索引每章一份、退場的 EPUB 不索引）。同步：文字版是 `LocalText` 書，與 TXT 同一條路（既有 `SyncV3LocalSplitBookTest` 涵蓋，未另加）。

S10 的驗證：全部模組 desktop 測試 2,469 項（3 項略過）與 Android 單元測試 1,599 項皆通過；`detektProduct` 無新增基準項目（基準總數 1,218 → 1,216，與 S9 相同，`check_baselines_shrink.sh HEAD` 通過）；`:composeApp:compileKotlinIosSimulatorArm64` 通過（含 `UIGestureRecognizerDelegateProtocol` 的實作）。另外把 `LocalCalibreEpubImportTest` 的一個既有的時間競態修掉（它組兩次 zip，zip 寫入器依時鐘蓋時間戳，跨秒時兩次的位元組不同而得到兩本書）。

## 7. 已知限制與後續

- **ShuYue 的 `sourceOrder`**：`ShuYueCompatibilityProjectionCoordinator` 寫 `sourceOrder = ordinal`（遞增），與本分支的遞減慣例相反；未在本分支修正，需要另開並確認閱讀器與詳情頁對 ShuYue 書的實際行為。
- **跨章的 EPUB 連結**：指向其他章的連結被取消（3.7）；之後要建立「連結到章節與錨點」的對照，改成開啟目標章。
- **EPUB 的章內片段**：EPUB 只以文件為單位拆章，一份文件內的多個導覽錨點不會拆成多章；已拆章的 EPUB 沒有合併、改名或重設為目錄的入口。
- **分章計畫不同步**：調整過的分章不會跨裝置套用（3.8）；之後可把計畫當成以檔案 digest 為鍵的輕量記錄同步。本機書的章節沒有 `unit` 同步紀錄（每章已讀、書籤不跨裝置）。
- **翻譯快取清理**：遷移或重新分章後舊書的翻譯快取不再使用，佔用的空間未清理。
- **章內搜尋的範圍**：EPUB 閱讀器的書內全文搜尋以 unit 為範圍，拆章後只搜目前這一章；全書搜尋（`searchForeground`）可跨章，但目前沒有把命中開到另一章的畫面。
- **備份格式**：封存 manifest 的每筆 attachment 內嵌完整 manifest，與 portable state 重複；之後的格式版本可改成只存引用並以串流讀寫，上限就不必隨總段落數成長。還原到舊版 App 不支援（多章的書舊版無法解析）。
- **逐 blob 的寫入成本**：匯入、遷移、還原都逐 blob 發布並各自寫一列（約每章 1–2 ms，1 萬章 20 秒量級）；之後可把同一個 acquisition 的 blob 發布合成一個 SQLite 交易（需要同時回復記憶體內的 blob 帳本）。全文索引首次對帳 1 萬章要 82 秒，在背景以低優先權進行。
- **EPUB 遷移的記憶體**：整份封存檔讀入記憶體再擷取；背景自動遷移略過超過 32 MiB 的封存檔（S7 由 64 MiB 調降），手動重新分章沒有這個限制。
- **實機驗收**：本分支只在桌面測試與 Android／iOS 編譯上驗證；Android 與 iOS 實機的匯入預覽、遷移、還原與 1 萬章書的流暢度尚未驗收。
- **純文字型 EPUB 以文字閱讀（S10）**：文字版不保留封面與 EPUB 版面；舊書轉換時，書籤型與註解型標記只有「quote 在文件文字中找得到、且完整落在同一新章」的會搬，其餘留在舊書（EPUB 本身仍在內容庫，只是退場）。進度對應以文件內 progression 估計字元位置，是近似。沒有「改回 EPUB」的入口（EPUB 版仍在內容庫，重新匯入並選「保留 EPUB 排版」會找到它，若它仍在書庫）。匯入時的純文字判定與已匯入書的判定可能不同（見 S10 的取捨）。
- **EPUB 控制列喚出（S10）**：iOS 手勢辨識器互斥的根因是依 UIKit 語意推論，尚未在實機重現與驗收；頁面載入中、重排中與 JS 失敗時只備援中間區域，左右翻頁區在頁面可回答前不動作。
