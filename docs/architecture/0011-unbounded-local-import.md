# 0011 — 本機 TXT／EPUB 不限大小匯入（有界記憶體、可取消、可續傳）

- 狀態：實作中（S0–S7、S5b（TXT 與 EPUB 部分）完成，2026-11-25；大型 metadata 改存 blob（§6.2）完成，2026-11-25；S8 使用者體驗完成，2026-11-26（桌面與 iOS／Android 的實機驗收見記錄末的「需要實機確認」）；S9 尚未開始；實作紀錄見 §6.1，使用者決定見 §7）
- 日期：2026-11-24
- 分支：`feat/local-chapter-split`（0009、0010 與本計畫都尚未 commit）
- 範圍：本機匯入的 TXT 與 EPUB 不再受「整份檔案放進記憶體」的限制。記憶體用量與檔案大小無關，只與「單章大小」「單一 XHTML 文件大小」「書的章數」有關；速度可以慢。涵蓋 TXT 無上限、EPUB 無上限（含 ZIP64 與串流 inflate）、大型富文字 EPUB、大檔書的維護流程（重新分章、升級為富文字、改回 EPUB、EPUB 轉換）、長時間匯入的使用者體驗（進度、取消、續傳、Android 前景服務）。
- 前置：0009（章節計畫與多 unit 書）、0010（富文字閱讀與 R8 的 `-Xmx` 驗收做法）
- 原始分析：2026-11-24 的設計草稿（file:line 盤點與架構）；本文件已逐項對照目前工作樹，修正的地方見 §2.9
- 使用者決定（2026-11-24，全文見 §7）：範圍做到底（S0–S9）；維護流程對大檔書也要做串流版，不是關閉；長時間匯入前景執行並可取消，中斷後可續傳，Android 另有前景服務；備份接受超額 body 被省略但必須清楚告知；保留原始 EPUB 封存檔（blob 大小改 `Long`）；64 MiB 以下的檔案走完全不變的舊路徑，大檔規則凍結並標版本

## 1. 目標與非目標

### 1.1 目標行為

- 使用者可以匯入任意大小的 TXT 或 EPUB（磁碟放得下為限）。匯入過程的 Java／Kotlin heap 用量**不隨檔案變大**：TXT 在 `-Xmx96m`、EPUB 在 `-Xmx128m` 下都要成功（§5）。
- 匯入慢可以。進度可見（階段名稱加位元組數或章數），隨時可取消，取消後不留下書、receipt 或暫存檔。
- 匯入被中斷（App 被系統殺掉、當機、使用者取消）後，再次匯入同一個檔案時，已經發佈的章節 receipt 直接重用，不從頭重做。
- Android 在背景繼續執行（前景服務加通知）；iOS 要求停留在前景。
- 64 MiB 以下的檔案**完全不變**：id、plan digest、manifest、blob digest 逐位元組與今天相同。
- 大檔書匯入後，閱讀、搜尋、進度、翻譯、TTS、註解的行為與一般書相同（它們本來就以 unit 為單位，§3.7）。
- 大檔書也能重新分章、升級為富文字、改回 EPUB 排版、EPUB 轉換；這些維護流程的記憶體用量同樣有界。
- 大檔書備份時，放不進備份額度的 body 被省略（只備份 metadata，還原後重新匯入原檔補回），並且明確告訴使用者哪些書的 body 沒有進備份。

### 1.2 非目標

- 超過 2^31−1 個 UTF-16 單位的文字（約 21 億字元）：`TextSplitChapter.startUtf16` 與 `canonicalUtf16Length` 是 `Int`，要超過必須改 schema，本計畫不做（§3.11）。
- 超過 10,000 章的書（`MAX_TEXT_SPLIT_CHAPTERS`）。
- 單一 XHTML 文件超過 32 MiB 時的富文字：該書不提供富文字（§3.6）；**EPUB 版面的單份文件上限是 8 MiB（渲染器），更大的文件不能用 EPUB 版面讀**，所以這種書匯入時受控拒絕（2026-11-25 更正，見 §6.1「0012 第一批修正」）。單一文件 ≤ 32 MiB 的富文字在 `-Xmx128m` 下可匯入（0012 第二批修正）。
- 備份檔超過 2 GiB（`PortableContentBackupV2` 的 `≤ Int` 限制，另案）。2026-11-25：檔案／串流型的備份來源放寬到 1 TiB，整份放進記憶體的 `encode()` 仍是 2 GiB（§6.2.7）。
- iOS 的長時間背景執行：沒有可靠的方案，只要求前景加續傳。
- 不改 domain schema、不遷移既有書。舊版 App 仍讀得到大檔書的計畫與 manifest（沒有 body 時無法補回，因為舊版沒有大檔模式）。**2026-11-25 更正**：為了支援 metadata 超過 1,600 萬字元的 EPUB（5 萬份文件、10 萬 entry），新增 representation `epub_spine_external` 與 metadata blob，資料庫在存入這種書時標記為格式 6、備份改寫格式 3，舊版 App 讀不了這些（受控拒絕）；既有書與今天匯入得了的書不變，也不遷移（§6.2）。
- 本計畫不改閱讀器的呈現與分頁。

## 2. 現況盤點（2026-11-24，對照目前工作樹）

工作樹有大量未 commit 的變更，行號會漂移；表中的行號是 2026-11-24 工作樹的位置，改動後請以符號名稱為準。與原草稿不同之處在 §2.9。

### 2.1 Picker → bytes

| 位置 | 假設 |
|---|---|
| `domain/.../contract/ImportedDocumentReader.kt`（`ImportedDocumentLimits`） | `maxBytesPerFile` 與各副檔名上限都必須 ≤ `Int.MAX_VALUE`（S1 之前）；`readBoundedImportedBytes` 依宣告大小配置 `ByteArray(expectedSize)` |
| `domain/.../contract/ContentContracts.kt:8-18` `ImportedDocumentSource` | `Long byteSize`、`read(offset: Long, byteCount: Int)`、`close()`：**已經是隨機存取**。`ImportedDocument.contents`（`:37-51`）是相容用的整份實體化（≤ Int） |
| `feature-reader/.../local/LocalContentManager.kt:739-750` | TXT 上限 `LOCAL_PAGE_MAX_BYTES` 64 MiB、EPUB 512 MiB；S1 之前**只有 EPUB 在 `randomAccessExtensions`**，TXT 一律整份讀進記憶體 |
| `composeApp/src/androidMain/.../MainActivity.kt:545-568` | EPUB 用 `AndroidUriImportedDocumentSource`（只開一個 `FileChannel`，`:573` 起）；TXT 走 `readBoundedImportedBytes`（S1 之前） |
| `composeApp/src/iosMain/.../IosAppServices.kt:726-757` | TXT 用 `readIntoMemory`；隨機存取的檔案先 `copyToImportSnapshot`，**整份複製到 tmp，S1 之前沒有檢查剩餘空間** |
| `composeApp/src/desktopMain/.../DesktopAppServices.kt:228-245` | 同 Android；S1 之前的 `DesktopPathImportedDocumentSource` **每次 `read` 都重開 `FileChannel` 並 stat 兩次**，以 64 KiB 讀一個多 GB 的檔案要開檔數萬次 |
| 全 repo | S1 之前查無任何磁碟剩餘空間檢查 |

### 2.2 雜湊與 identity

| 位置 | 內容 |
|---|---|
| `LocalTypedContentController.kt:312-316` | TXT 用 `copyBytesAndDigest`（`:1008-1030`，要求 ≤ Int、配置整份 `ByteArray`，邊複製邊算雜湊）。EPUB 用 `sha256Hex`（**已是串流**）。id = `"local-${format.name.lowercase()}:sha256:$digest"` |
| `LocalTextResolver.kt:151-157` + `LocalStoredText.kt:57` | `baseImportIdOfText`：對**整份 canonical 文字**做 SHA-256（轉換後的書與重新切章用） |
| `TextSplitPlan.kt` | `#split-v1:<canonicalJson 的 sha256>`（`SPLIT_IMPORT_ID_MARKER` 在 `:264`）；`TextSplitChapter.startUtf16: Int`（`:50`）；章數上限 `MAX_TEXT_SPLIT_CHAPTERS = 10_000`（`:259`） |
| `EpubRichText.kt:27` | `epub-rich-v1:<封存檔 sha256>` |
| `TextAcquisitionService.kt` | 章節 seed 來自該章 canonical UTF-8 文字的 digest 加出現次數（`:541-548`）；block id 來自章內段落 digest（`:567`）；manifestId 來自 blob digest 加編碼（`:369-375`、`:604`）。blob id 由 `LocalAcquisitionIdentityDeriver.blobId`（`AcquisitionModels.kt:139`）從 target、路徑、digest 推導，**是決定性的**（續傳的前提，§3.8） |

### 2.3 解碼

| 位置 | 假設 |
|---|---|
| `TextAcquisitionService.kt:128, 137` | `maximumSourceBytes` = 64 MiB，且必須 ≤ Int；`:306/311`、`:441/447`：原始位元組與 canonical UTF-8 大小都要 ≤ 上限 |
| `:59-125` `StrictTextDecoder.decode(ByteArray)` | 整份解碼；再對整份字串做 `requireValidTextCharacters`（`:114`）、`normalizeLineEndings`（`:117`，函式在 `:1436`，**又複製一份**） |
| `:204-251` `decodeTextSource`、`decodeTextSourceOfferingEveryReading` | 自動模式下 UTF-8 失敗時 GB18030 與 Big5 **兩個 reading 都整份解碼**；`:952` 比對整份文字是否相等；`:1098` `previewStartOf` 比較整份字串 |
| `:1059` | `LEGACY_SCORE_SAMPLE_CHARS = 256 * 1024`：評分只取前 256K 字元，**可以串流重現** |
| `jvmCommonMain/.../LegacyTextDecoder.jvm.kt`、`iosMain/.../LegacyTextDecoder.ios.kt` | JVM 整份 `CharsetDecoder.decode(ByteBuffer.wrap(bytes))`；iOS `NSString(data:encoding:)` 整份 |

### 2.4 切章

| 位置 | 假設 |
|---|---|
| `TextOutline.kt:94` `detectTextOutline(text: String)` | 全文。`collectCandidates`（`:155`）逐行局部讀取，但候選清單沒有上限 |
| `TextOutline.kt:515-530` `sizeFallbackEntries` | 每段 `fallbackSectionChars = 15_000`（`:67`），且 `sections.size < maximumEntries - 1`（`:524`）：**1 GB 沒有章名的檔案切出 9,999 段 15K，最後一段約 1 GB** |
| `TextSplitPlan.kt:119` `validateAgainst(String)`、`:187` `fromOutline(outline, text: String)`；`LocalTypedContentController.kt:990` `detectedSplitPlan` | 全文 |
| `LocalTextSplitStaging.kt:53-57` | 計畫太大（`TextSplitTooLargeException`）時退回單一 unit。**大檔不能這樣退回** |
| `LocalTextSplitQuestions.kt` | 前後文行是局部讀取（`substring`），但參數是 `String` |
| `TextAcquisitionService.kt:304` `acquire` | 單一 unit：整份 `buildBlocks` 加 `textLines` 清單 |
| 同檔 `:435-517` `acquireSplit` | 逐章計算 digest 與 blocks，但 `drafts` 留住**全部章節的 `TextBlock`**（`:455-473`），`:550` 對全文 `substring` |

### 2.5 發佈與 commit

| 位置 | 假設 |
|---|---|
| `InMemoryContentBlobStore.kt:44-47` | blob 上限 ≤ Int；`:1153` 預設 `DEFAULT_MAXIMUM_BLOB_SIZE_BYTES` 64 MiB |
| `SqlDriverContentBlobStore.kt`、`ContentFoundationRuntime.kt:145` | 正式環境用預設的 64 MiB |
| `ContentBlobStore.kt:359-394` `read()` | 整份讀入，且 ≤ Int；先累積 chunk 清單再拷貝，**峰值約 2 倍**。`:400` `verify()` 也整份讀入 |
| `AppPrivateContentBlobFiles.kt:352-363` | 檔案型 stage 是串流寫入，大小用 `Long`（好）。`FileStage.append` 在 `:352` |
| `LocalTypedContentController.kt:882-897` `commitNew` | 一個 batch 帶全部 attachments；`ContentTransactions.kt:524` 註明 batch 會 deep-snapshot 全部 manifest |
| `ContentFoundationRuntime.kt` `publications.find()` | 讀出整本書含全部 manifest。呼叫點：`LocalTypedContentController.kt:723`（`keepCommitted`）、`:744`（`reusablePublication`）、`:758`、`:808`、`:972`（啟動時的 `legacyProjectionCandidates`）。**`findOutline`／`findUnit` 已存在**（0009 S1，`:946` 用 `findUnit`），可直接取代 |
| `ContentCommitFingerprint.kt` | 增量雜湊，不受影響（單一 manifest ≤ 4M 字元） |
| `ContentManifest.kt:968, 976` | `MAX_CONTENT_METADATA_JSON_CHARS = 4_000_000`；`MAX_STORABLE_TEXT_BLOCKS = 36_000` 是**每份 manifest（每章）**的 block 上限（一個 block 的 JSON 至多 99 字元），不是全書上限 |

### 2.6 EPUB

| 位置 | 假設 |
|---|---|
| `EpubAcquisitionService.kt:242` | 封存檔 ≤ 512 MiB（`EpubArchiveLimits.maximumArchiveBytes`） |
| `:253-254` | **封存檔與每個 entry 都要 ≤ blob 上限（64 MiB）**：這是目前實際的上限 |
| `:287`、`:1126-1149` `digestArchive` | 已是串流（好） |
| `:297` | `Sha256.hex(entry.unsafeBytes())`：整個 entry 先展開再算雜湊 |
| `:367`、`:729` `publishArchive` | 把封存檔存成一個 blob（`claimOrPublish`） |
| `EpubAcquisitionService.kt:45-51` `archiveBytes` | 相容用的整份實體化 |
| `EpubArchive.kt:96-100` | 預設 `extract` 整份實體化（≤ Int） |
| `EpubArchive.kt:113-138` | `BoundedEpubArchiveExtractor` 每個 entry 先完整展開一次做驗證，之後算 digest 與發佈各再展開一次，**同一 entry 共展開 3 次** |
| `:139-171` `readVerifiedEntry`、`:424` `readCompressedBody` | 整份壓縮資料加整份展開結果 |
| `:179-204` | `EpubArchiveLimits`：封存檔、單一 entry、展開總量、壓縮後 entry 都限制 ≤ Int；`maximumEntries` 預設 10,000（上限 100,000，`:191`） |
| `:308-311`、`:338-341` | 遇到 ZIP64 直接拒絕（`ZIP64 EPUB archives are unsupported`） |
| `iosMain/.../EpubArchiveInflater.ios.kt:28` | 輸出 `ByteArray(expectedSize)` 整份 |
| `EpubRichText.kt:73-106` | `RichBook`：整本書的 `text`、`layout`、`anchorOffsets`，加上 lazy 的 `projectedText`（`:97`，**又一份全文**） |
| `EpubRichText.kt:337-342` `extractRichBook` | **先把所有 spine 文件讀成 `String` 清單**再建書；`:269` 比對 `plain.text != rich.projectedText`（兩份全文） |
| `RichBookBuilder.kt:15-19` | `maxBlocks` 2M、`maxTextChars` 24M；`EpubPlainText.kt:459` `MAX_EXTRACTED_TEXT_CHARS` 24M |
| `RichEpubSource.kt:28-36` | 從提問到使用者回答之間，整個 `RichBook` 一直留著 |
| `LocalEpubReadingProbe.kt:86, 106` | probe 時 `prepare` 一次，`archivePictures` 又整份 `prepare` 一次 |
| `LocalTypedContentController.kt:460` | `plan.validateAgainst(source.book.text)` |

### 2.7 維護流程與閱讀器

| 位置 | 假設 |
|---|---|
| `LocalStoredTexts.kt:37-86` `read()` | 把所有 unit 串成一個 `StringBuilder`（`:58`）。用於重新切章（`LocalTextResplitter.kt:62`）、升級（`LocalEpubRichUpgrader.kt:63`）、改回 EPUB（`LocalRichEpubReverter.kt:54`） |
| `LocalStoredEpubs.kt:137-140` `readArchive` | 整份 `ByteArray`，給 `EpubStagingInput.kt:146` 的 EPUB 重新切章用；`:213` `readingOf` 用所有已存資源重建整個 `RichBook`（轉換、升級、改回都會用到），`:266` 逐資源 `blobStore.read` |
| `LocalTextMigration.kt:114, 216, 314` | **32 MiB 上限針對「EPUB 自動轉換」的封存檔**（`DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES`），不是 TXT |
| `LocalTypedContentLoader.kt:77, 121` | 閱讀器一次只開**一個 unit**，把該 unit 的 blob（和版面 blob）整份讀成 `String`／`ByteArray`。所以「每章大小」才是閱讀時的記憶體關鍵 |
| `FoundationFullTextIndexReconciler.kt:382, 423` | 全文索引每次讀一個 unit 的 blob（`readCancellable`，≤ Int） |
| `EpubSemanticDocument.kt:497`、`EpubRenderer.kt:626` | 每次整份讀一個資源 |

### 2.8 備份與同步

| 位置 | 假設 |
|---|---|
| `PortableContentBackupV2.kt:1184` | 備份檔總上限 `DEFAULT_MAX_ARCHIVE_BYTES` 512 MiB；`:293` 必須 ≤ Int |
| 同檔 `:656` | blob 放不進剩餘額度時，以 `BackupV2OmissionReason.ARCHIVE_LIMIT` **省略該 body**（只備份 metadata），記在 `omittedAttachments`；UI 端的消費者是 `ui-settings/.../PortableContentBackupV2UiController.kt` |
| 同檔 `:741-761`、`:422` | 驗證是串流（好）；`readFully` ≤ Int |
| `feature-sync` | 查不到任何讀取 blob body 的程式；`ContentBlobSyncJobTable` 只負責排隊。**body 是否真的會上傳、上傳端有沒有大小假設，無法驗證**（§6） |

### 2.9 對原草稿的校正

- **TXT 的 GB18030／Big5 檔實際上限約 42.7 MiB，不是 64 MiB**（S0 量測發現）：一個 64 MiB 的 GB18030 檔解碼成約 96 MiB 的 canonical UTF-8（中文 2 位元組變 3 位元組），超過 `maximumSourceBytes` 64 MiB，被 `Canonical UTF-8 text exceeds the configured size limit` 拒絕，與 heap 無關。這類檔案今天匯入不了，所以沒有舊 id，可以歸入大檔模式（§3.1）。
- **64 MiB 的 UTF-8 中文 TXT 在 `-Xmx256m` 與 272m 下匯入失敗**（`Java heap space`），288m 起成功（S0 量測，§6.1）。草稿只是推測。
- 行號校正：`TextSplitChapter.startUtf16` 在 `TextSplitPlan.kt:50`（草稿 `:49`）；章數上限 `MAX_TEXT_SPLIT_CHAPTERS` 在 `:259`（草稿 `:258`）；`ContentBlobStore.verify` 在 `:400`（草稿 `:397`）；`ContentManifest.kt:968` 是 `MAX_CONTENT_METADATA_JSON_CHARS`，不是章數上限（章數上限在 `TextSplitPlan.kt:259`）。`EpubAcquisitionService.kt` 的 `:295` 已移到 `:297`。
- 草稿的「block 總預算約 64K」要和 `MAX_STORABLE_TEXT_BLOCKS = 36,000`（**每章**）分開看：後者是每份 manifest 的儲存上限，前者是為了讓 commit 路徑記憶體有界而設的**全書**預算（§3.3 規則 6）。
- `find()` 的取代方案不必新增 API：`findOutline`／`findUnit` 已經存在（0009 S1）。
- 草稿所有其他 file:line（§2.1–§2.8 表中未特別標出的）經逐項對照，位置在 ±5 行內，符號與描述相符。

## 3. 設計

### 3.1 分流與相容性（核心）

```
document.byteSize <= LEGACY_IN_MEMORY_LIMIT (64 MiB) 且舊路徑成功      → 現有路徑，完全不動
document.byteSize >  LEGACY_IN_MEMORY_LIMIT，或舊路徑因大小拒絕        → 大檔模式（新路徑）
```

- 64 MiB 以下、今天能匯入的檔案走舊路徑，所以 id、plan digest、manifest 都逐位元組相同。
- 超過 64 MiB 的檔案過去從未成功匯入，不存在任何舊 id，大檔模式可以定義新規則。
- 舊路徑因 canonical 大小超限而拒絕的檔案（例如 50 MiB 的 GB18030，§2.9）同樣沒有舊 id，歸入大檔模式。分流條件是檔案位元組與解碼結果的決定性函數，同一個檔案永遠走同一條路。
- **S2 實作的分流規則**（逐字定義；實作紀錄見 §6.1 S2）：令 `L` = 舊路徑上限（`LEGACY_TEXT_LIMIT_BYTES`，64 MiB），`raw` = 檔案位元組數，`canonical(r)` = 以讀法 `r` 解碼並正規化換行後的 UTF-8 位元組數。
  1. `raw > L` → 大檔模式。
  2. `raw ≤ ⌊2L/3⌋`（44,739,242 位元組）→ 舊路徑。canonical 文字至多是檔案的 1.5 倍（GB18030、Big5、UTF-16 的 2 位元組字元至多變 3 位元組的 UTF-8），所以一定放得進。
  3. 其餘（`⌊2L/3⌋ < raw ≤ L`）→ 第 1 趟掃描（只讀檔）決定：令 `r*` 為「不問使用者時 `decodeTextSource` 會解碼的讀法」（使用者已選編碼時為該讀法；`LargeTextScan.decodedReading`），`canonical(r*) > L` → 大檔模式，否則舊路徑。這正是舊路徑會以 `Canonical UTF-8 text exceeds the configured size limit` 拒絕的條件；沒有任何讀法有效時走舊路徑（它自己丟出原因）。

  同一個檔案加同一個編碼選擇永遠得到同一條路；今天能匯入的檔案（`raw ≤ L` 且 `canonical(r*) ≤ L`）永遠走舊路徑，逐位元組同今天。
- **大檔模式的規則一旦上線就凍結並標版本**（`LARGE_TEXT_RULES_VERSION`，寫進文件與 golden 測試）。否則同一個檔案再次匯入會得到不同的 plan digest，書庫裡就多一本。版本記在哪裡（不改 schema）在 S3 決定：優先放進 `TextSplitPlan` 既有的 `source`／版本欄位。
- 等差分測試（S2／S3）證明新路徑在 64 MiB 以下的語料上輸出完全相同後，**可以**選擇讓全部檔案都走新路徑，但不是必要的，本計畫不做。

### 3.2 輸入層（S1，已完成）

- TXT 也加入 `randomAccessExtensions`：三個平台本來就有 `ImportedDocumentSource` 的實作，TXT 自動改走隨機存取；`LocalTypedContentController` 本來就以 64 KiB 為單位從 `document.source` 讀，不必改。
- `ImportedDocumentLimits` 新增 `maxRandomAccessBytesPerFile: Long`；隨機存取副檔名的上限（含 `maxBytesByExtension` 裡的項目）可以超過 `Int.MAX_VALUE`，其他上限仍要放得進記憶體。`readBoundedImportedBytes` 對超過 Int 的宣告大小丟出明確錯誤，不會溢位。**S1 不調高任何上限**：TXT 仍是 64 MiB、EPUB 仍是 512 MiB，放寬屬於 S2 以後。
- 桌面版 `DesktopPathImportedDocumentSource` 改成像 Android 那樣，整個匯入期間只開一個 `FileChannel`，大小檢查改用已開啟 channel 的 `size()`；`close()` 釋放。
- `expect fun availableBytes(path: String): Long?`（`core`，`dev.shinsou.kmp.files`）：Android 用 `StatFs`、iOS 用 `NSURLVolumeAvailableCapacityForImportantUsageKey`（退路 `NSFileSystemFreeSize`）、桌面用 `FileStore.usableSpace`；路徑尚不存在時問最近的現有上層目錄。平台答不出時回傳 null，**null 永遠不擋匯入**（讓寫入本身去發現）。
- `requireStorageForImport(name, requiredBytes, availableBytes)`（`domain`）：空間不足時丟出 `InsufficientStorageException`（`ImportedDocumentReadException` 的子類，帶 `requiredBytes`／`availableBytes`），訊息點名檔案並說明需要與剩餘的容量；需要量含固定 16 MiB 的保留（資料庫、receipt 與 blob 的寫入）。
- iOS 的 `copyToImportSnapshot` 先檢查剩餘空間，然後才複製。
- 匯入暫存目錄 `<contentBlobDir>/import-scratch`（`ImportScratchDirectory`，`data-content`）：匯入開 session、向 session 要檔案、結束時刪除；`sweepStale()` 在**沒有 session 開著時**清空整個目錄，由 `ContentBackgroundWork.startOutboxDiscarder()` 的啟動工作呼叫，所以當機或被殺後留下的檔案會在下次啟動被清掉，而匯入中的 session 不會被誤清。目錄在第一個檔案建立時才建立，建構時不做 I/O（建構發生在第一個 frame）。blob 的 recovery 只掃 `objects` 與 `staging`，不會碰這個目錄。

### 3.3 TXT 大檔模式流程（S2–S4）

**第 1 趟（只讀檔，不寫入）：雜湊、驗證、判定編碼**

- 以 1 MiB 為單位依序讀檔，用 `HashingSink.sha256` 算雜湊。輸入位元組相同，得到的 `local-plain_text:sha256:` id 與舊路徑一致。
- 同時用增量解碼器跑三個 reading：嚴格 UTF-8（或依 BOM 的 UTF-16）、GB18030、Big5。每個 reading 只記錄：是否合法（含 NUL 與孤立 surrogate）；前 256K 字元的樣本（`commonHanScore`、`mixesUnrelatedScripts`、`isMostlyCommonHan` 都只看這個範圍，結果與舊路徑完全一致）；兩兩之間第一個不同字元的位置與其後 120 字的預覽（取代 `:1098` 與 `:952`）。三個 reading 逐字元同步比對，緩衝區有上限。
- 產生的 `TextDecodingOutcome` 與舊版語意相同，但 `decoded` 不是 `String`，而是「之後可以重新解碼的描述」。提問與回答之間的 `LocalResolvedTextCache` 不再留住全文。
- 增量解碼器：JVM 用 `CharsetDecoder`（`REPORT` 模式，跨塊保留未完成位元組）；iOS 的 `NSString` 不能增量解碼，在 common code 寫 GB18030（1／2／4 位元組）與 Big5（1／2 位元組）的**字元邊界掃描器**，在邊界切塊後逐塊解碼（兩者都是無狀態編碼）。**需驗證**：iOS 逐塊解碼與整份解碼是否逐字元相同（S2 的 iOS simulator 測試）。

**第 2 趟：解碼並寫入暫存檔**

- 用選定的編碼串流解碼；CR／CRLF 正規化時，`\r` 落在塊邊界要帶到下一塊；寫入 `import-scratch` 下的 UTF-16LE 檔（第 i 個字元在位移 2i，O(1) 隨機存取）；同時計算 canonical UTF-8 大小、canonical 文字的 SHA-256（`baseImportIdOfText` 要用）、總字元數。
- 總字元數 > `Int.MAX_VALUE` 時明確拒絕（§3.11）。
- `PagedText : CharSequence`：以 okio `FileHandle` 隨機讀取；頁大小 64K 字元，LRU 64 頁，約 8 MiB；`subSequence`、`substring` 依需要讀出。

**第 3 趟：偵測與計畫**

- `detectTextOutline`、`TextSplitPlan.fromOutline`、`validateAgainst`、`isBareVolumeBefore`、`buildTextSplitQuestion`、`TextSplitEditor` 的參數從 `String` 改成 `CharSequence`。演算法不動，舊路徑傳入 `String`，行為完全相同；`String` 專用的 API 換成對應的 `CharSequence` 版本。
- **大檔模式額外規則**（只在大檔模式生效，凍結並標版本）：
  1. 候選上限：`collectCandidates` 的候選數超過 200,000（每個約 100 B，約 20 MB）時偵測失敗，改用依大小切段。
  2. 沒有章名時動態決定段長：`fallbackSectionChars = max(15_000, ceil(totalChars / 8_000))`，避免 `sizeFallbackEntries` 把剩下的全部塞進最後一段。上限用 8,000 而不是 10,000，因為 outline 的 JSON 估計約 10,000 × 330 加計畫本身約 0.6M，會逼近 `MAX_CONTENT_METADATA_JSON_CHARS` 的 4,000,000。
  3. 每章上限：canonical UTF-8 ≤ 8 MiB。超過的章在段落邊界再切成數段，仍用 `HEADING` 種類，標題加「(2)」「(3)」。這只是資料，不改 schema，舊版 App 也能讀這份計畫 JSON（新增 `CONTINUATION` 種類則舊版 `fromCanonicalJson` 讀不懂，不採用）。**只有一行、沒有任何換行的巨大段落**只能在字元邊界硬切，並需確認閱讀器接受。
  4. 計畫太大時**不退回單一 unit**（`LocalTextSplitStaging.kt:53-57` 現在會退回），改為自動加大段長再試，比照 `LocalTextMigration` 的 `MIGRATION_SECTION_CHARS` 遞增做法。
  5. 大檔模式禁止單一 unit 的 `acquire`。
  6. block 總預算（見第 4 趟）。

**第 4 趟：逐章計算與發佈**

- 第 4a 輪（先算，不寫入）：每章從 PagedText 讀出 `String`（≤ 上限），計算 digest、seed、UTF-8 大小、block 數。只保留小型 draft（seed、digest、大小、標題、block 數），**不保留 `TextBlock` 清單**。然後用 block 數算 `requireGraphFitsTheStore`，並呼叫一次 `authorizeOfflineStore`。這保留了「寫入前整張圖已驗證完」的不變式。
- 第 4b 輪：再讀一次每章，重算 blocks，用 `forEachUtf8Chunk` 串流寫進 stage；每章發佈後記錄 receipt（續傳用，§3.8）。
- **全書 block 預算**（大檔模式）：全書約 64K 個 block，依章長比例分配；每章 block 上限 = `max(1, budget × 章長 / 總長)`，沿用 `mergedBlockRanges`，且不超過每章的 `MAX_STORABLE_TEXT_BLOCKS` 36,000。這樣全部 manifest 約 10–20 MB，**commit 路徑可以不改**（`commitNew` 一個 batch 加 deep snapshot）。不設預算：1 GB 中文有數百萬段落，manifest 物件會超過 500 MB。代價：block 是閱讀位置與全文索引文件的單位，粒度變粗，搜尋結果只能定位到約 5K 字的範圍（已由使用者接受，§7）。
- 替代方案「commit 從磁碟逐筆讀取 manifest」（改 `ContentCommitBatch`、validator 與 SQL 寫入）工程大、風險高，**不採用**。
- `find()` 的呼叫點（§2.5）改用 `findOutline`／`findUnit`，避免一本大書每次啟動、每次 reuse 檢查都解碼全部 manifest。
- **已驗證（S4）**：會。`ContentPublicationMutation` 的整份 publication（含全部 manifest）在 commit 路徑被序列化三次（深拷貝成一個 JSON 字串、指紋的 `JsonElement` 樹加位元組緩衝、SQL 每個 unit 一列），所以「commit 路徑不改」不成立；S4 改了其中兩處與批次的拷貝（見 §6.1 S4）。

### 3.4 Blob 層（S5）

- 正式環境的 blob store 上限從 64 MiB 調高：檔案型 stage 原本就支援 `Long`；`InMemoryContentBlobStore` 初始化時 `≤ Int` 的檢查只保留給純記憶體 store，有檔案持久化的 store 改用 `Long` 上限。這是 EPUB 封存檔超過 2 GiB 的前提，也讓原始封存檔 blob 能保留（§7）。
- **調高上限之前一定要先稽核 `read()` 的呼叫端**，否則原本丟 `SizeLimitExceeded` 的地方會直接 OOM。新增 `readBounded(ref, maxBytes)`（超過丟受控例外），或要求呼叫端改用 `openRead` 串流。要逐一處理：`LocalTypedContentLoader.kt:77, 121`、`LocalStoredTexts.kt`、`LocalStoredEpubs.kt:140, 266`、`EpubSemanticDocument.kt:497`、`ImageSequenceRenderer.kt:41`、`TextImageRenderer.kt:36`、`FoundationFullTextIndexReconciler.kt:382, 423`、`ContentBlobStore.verify`（`:400`）。
- TXT 大檔模式下每章 blob ≤ 8 MiB，本身不需要調高上限；調高是為了 EPUB 封存檔。

### 3.5 EPUB 封存檔層（S6）

1. **串流 inflate**：新增 `expect class RawInflater`。JVM 用 `java.util.zip.Inflater(nowrap = true)`，iOS 把現有 `z_stream` 迴圈改成增量呼叫。壓縮資料以 64 KiB 為單位從 source 讀取，取代 `readCompressedBody` 的整份讀入。CRC32 增量計算；增量 SHA-256 已有 `Sha256.Incremental`。
2. **合併展開次數**：`extract` 的驗證與 `prepare` 的 digest（`:297`）合併成一次展開，同時算 CRC、SHA-256、大小；發佈時再串流展開一次寫進 stage。每個 entry 從 3 次降為 2 次，記憶體只用到緩衝區。
3. **ZIP64**：解析 EOCD64 locator 與 record，以及 extra field 0x0001（大小與 offset）。不支援 multi-disk。所有 64 位元的值必須與 local header 一致，不一致就拒絕（fail closed）。
4. **上限**：`EpubArchiveLimits` 的 `≤ Int` 檢查（`:188-204`）改用 `Long`；保留壓縮比、entry 數、XML 上限這些防壓縮炸彈的限制；`maximumEntries` 預設 10,000 可放寬到 manifest 允許的 100,000。
5. **必須整份解析的 entry**：container 與 encryption 維持 `maximumXmlBytes`（4 MiB）；OPF、nav、NCX 在 4 MiB 以內整份解析，4 MiB 到 64 MiB（`maximumLargeXmlBytes`）改為串流解析（0012 第一批修正）。spine 的 XHTML 在大檔模式下**不再整份解析或整份放進記憶體**（0012 第二批修正：位元組逐塊解碼寫入暫存檔、tokenizer 以視窗讀取），富文字每份上限仍是 32 MiB；**EPUB 版面的每份文件上限是渲染器的 8 MiB**（`EPUB_RENDERER_MAX_DOCUMENT_BYTES`，閱讀器的 `readExactForRenderer` 整份讀入，匯入時依同一個常數檢查）。圖片、影音等資源只串流發佈，不展開到記憶體。（原文寫「超過 32 MiB 只能用 EPUB 版面閱讀」是錯的：EPUB 版面連 8 MiB 以上都打不開。）
6. 原始封存檔 blob **保留**（使用者決定），所以 EPUB 重新切章與備份等流程不必改資料模型。

### 3.6 富文字 EPUB（S7，最難的部分）

- **第 1 趟（只算統計，不留文字）**：逐份文件跑 `RichDocumentSink`，只累計 `DocumentStats`（固定版面、腳本、媒體、圖片比例、書寫方向判斷要用的資料）。全書層級的判定（`analyzeEpubForReading`、書寫方向）在這一趟後決定。
- **第 2 趟（建書並寫入暫存檔）**：`RichBookBuilder` 的 emitter 改成寫入暫存檔：文字寫入 PagedText；版面的 block、span、object 依全書位移寫入 layout 暫存檔，並建立每份文件的位移索引；記憶體只保留每份文件的範圍、anchors（上限約 500K，約 30–50 MB，需評估是否再降）、h1–h3 標題位置、圖片清單。`extractRichBook` 的 `documents` 清單（`:339`）改成每次只讀一份；「圖片名稱是否被引用」（`documents.any { name in it }`）改成讀每份文件時收集名稱集合。
- **純文字與富文字比對**（`:269`）：改成兩邊逐文件算串流 SHA-256 後比對，不必留住兩份全文。
- **計畫**：`planRichOutline` 的導覽、標題與偵測器三種來源都改用 PagedText 與 anchors。
- **逐章切版面**：`RichLayoutSlicer` 改成只從 layout 暫存檔讀出該章的區段；`RichSplitInput.offlineBytes` 也逐章計算。
- **`RichEpubSource`**（提問到回答之間）只留暫存檔 handle、計畫與判定結果。**probe 要避免第二次整份 `prepare`**（`archivePictures`，`LocalEpubReadingProbe.kt:106`）。
- `maxTextChars` 24M 與 `MAX_EXTRACTED_TEXT_CHARS` 24M 在大檔模式下放寬到 Int 天花板。
- **需驗證**：`HtmlTokenizer` 與 `RichDocumentSink` 能不能逐段餵入（目前假設只能整份文件解析，這也是「單份 XHTML ≤ 32 MiB」的由來）；`RichBookBuilder` 抽取時是否依賴尚未讀到的文件（書寫方向是全書層級決定的，第 1 趟的統計就是為此而設）。

### 3.7 閱讀器、維護流程（含串流版）

閱讀時**不需要**全書文字：閱讀器一次開一個 unit（`LocalTypedContentLoader.kt:77`），全文索引也是一次一個 unit，進度與搜尋以 unit 與 block 為單位。只要每章有上限（TXT 8 MiB；EPUB 是單份 XHTML 的上限），閱讀時的記憶體就與書的大小無關。

**需要全書內容的只有維護流程**。使用者決定：大檔書也要提供，且要串流版（S5b）：

| 流程 | 今天的讀法 | 串流版 |
|---|---|---|
| TXT 重新分章（`LocalTextResplitter`） | `LocalStoredTexts.read` 把所有 unit 串成一個 `StringBuilder` | 依 unit 順序從 blob（`openRead`）串流解碼、寫入 PagedText（同 §3.3 第 2 趟），沿用第 3、4 趟的偵測與發佈；`baseImportIdOfText` 改成串流雜湊（對串接後的 canonical 文字，值與整份雜湊相同，S5b 以差分測試證明） |
| EPUB 重新分章（`EpubStagingInput`） | `LocalStoredEpubs.readArchive` 回傳整份 `ByteArray` | 以 blob 的檔案讀取當作 `EpubArchiveSource`（隨機存取），搭配 S6 的串流 inflate；不再建立 `ByteArray` |
| EPUB 轉富文字（`LocalEpubRichConverter`）、升級（`LocalEpubRichUpgrader`，S10 文字書 → 富文字）、改回 EPUB（`LocalRichEpubReverter`） | `readingOf` 用所有已存資源重建整個 `RichBook`；升級與改回另用 `storedTexts.read` 整份文字 | 重建 `RichBook` 改成 S7 的暫存檔結構（PagedText 加 layout 檔）；「只有插入」的精確對照（0010 §3.10）改成兩邊串流比對；所需的 stored-text 與 stored-EPUB 讀取都走串流 |
| 自動遷移（`LocalTextMigration`） | 32 MiB 的 EPUB 封存檔上限（`DEFAULT_MAX_AUTO_CONVERSION_EPUB_BYTES`） | **大檔書不參與自動遷移**（它們匯入時就已分章；這條上限維持，避免背景工作吃資源）；使用者手動觸發的維護流程才走串流版 |

S5b 分兩段交付：TXT 的部分（stored-text 串流讀取、重新分章）在 S5 之後；EPUB 的部分（`readArchive` 改成 source、轉換、升級、改回）依賴 S6、S7，在 S7 之後。

`find()` 讀出全部 manifest 的代價（§2.5）：大檔書在啟動時的 projection、匯入時的 reuse 檢查都會付出。有 block 預算時尚可接受，但 S4 一律改用 `findOutline`／`findUnit`。

### 3.8 長時間匯入：執行方式、進度、取消與續傳（S8）

**前景執行加進度與取消**：匯入由使用者啟動，畫面顯示階段名稱（雜湊、解碼、偵測、逐章發佈、提交）加位元組數或章數；取消在每個 chunk 邊界生效（沿用現有 `cancellationCheckpoint`），取消後清除暫存檔與未提交的 receipt。

**續傳**（使用者決定）：第 4b 輪逐章發佈，每章的 blob 與 manifest id 由 `LocalAcquisitionIdentityDeriver` 從檔案 digest、計畫與章節內容**決定性地推導**（§2.2），所以中斷後再次匯入同一個檔案時：重新走第 1–3 趟（讀檔、解碼、偵測，這些是唯讀或寫暫存檔，成本是讀取），第 4b 輪對已發佈的章節以 `claimOrPublish` 重用 receipt（EPUB 路徑已這樣用，`EpubAcquisitionService.kt:367, 372`），只補寫缺的章節。續傳點是章節，不是位元組。**需驗證**：TXT 路徑目前的 receipt 在重新匯入時是否可被重用、以及未提交的 receipt 何時被 recovery 掃除（`BLOB_ORPHAN_MINIMUM_AGE_MILLIS` 7 天，`ContentBackgroundWork.kt`）；S4 以「中斷後重新匯入」的測試證明。

**Android**：前景服務（`foregroundServiceType="dataSync"`）加進度通知（可取消）。Android 14 起需宣告型別與 `FOREGROUND_SERVICE_DATA_SYNC` 權限；Android 15 對 `dataSync` 前景服務有時間上限（`onTimeout` 回呼；上限數值與行為**需實機確認**），逾時時停止並保留續傳狀態，使用者回到 App 後可以繼續。通知與服務文字須用使用者語言（8 語系）。
**iOS**：沒有可靠的長時間背景執行（`beginBackgroundTask` 約 30 秒）；匯入期間保持螢幕不休眠（已有 `setKeepScreenOn`），進入背景時提示使用者留在前景，被系統中止後下次匯入同一檔案即續傳。
**桌面**：前景執行，沒有額外限制。

**空間事前檢查**：匯入開始前與每個階段之間以 `availableBytes` 檢查（§3.11 的峰值估計），不足時給出 `InsufficientStorageException` 的明確訊息。

### 3.9 備份（S8 的提示部分）

使用者決定：大檔書的 body 超過備份額度時被省略（只備份 metadata），還原後再次匯入同一個檔案時，現有的 `commitStaged` 與 `restoreBody` 會補回 body。必須做到的是**清楚告知**：

- 備份完成的結果列出哪些書的 body 被省略（`omittedAttachments` 已有 `ARCHIVE_LIMIT` 原因，UI 端消費者是 `PortableContentBackupV2UiController`），訊息以書名與大小說明「這本書的本文太大，沒有放進備份；還原後請重新匯入原始檔案」。
- 還原後，被省略 body 的書在書庫與詳情頁有明確狀態，不是靜默打不開。
- 備份能否超過 2 GiB（`PortableContentBackupV2` 的 `:293`、`:422`、`:896` 的 `≤ Int`）是另一項工作，不在本計畫。
- 舊版 App 沒有大檔模式，無法重新匯入補回被省略的 body。

### 3.10 Identity 與相容性約束

1. **64 MiB 以下一律走舊路徑**，保證不變：TXT 檔案 id（檔案位元組的 SHA-256 加編碼後綴）；`epub-rich-v1:<sha>`、`local-epub:sha256:<sha>`；`#split-v1:` 與 `#epub-split-v1:` 的 digest；章節 seed、block id、manifestId。
2. 大檔模式的 SHA-256 輸入就是同一份檔案位元組，所以「檔案 id」本身的演算法與舊版一致。日後即使統一成同一條路徑，64 MiB 以下仍要以 golden 差分測試證明：同一語料兩條路徑輸出的 Publication、manifest JSON 與 blob digest 完全相同。
3. **大檔模式的計畫規則**（動態段長、每章上限再切、候選上限、block 預算）會改變 plan digest，所以必須凍結並寫進 0009／0010 的附錄。日後若要修改，像 `TEXT_OUTLINE_DETECTOR_VERSION` 那樣升版。也要確認 `LocalTextMigration` 的 `needsConversion` 不會把大檔書重切。
4. 既有書庫：沒有遷移、不改 schema（標題加「(2)」只是資料）。`TextSplitChapter.startUtf16` 維持 `Int`。
5. 跨裝置：舊版 App 讀得到 plan JSON（schema 沒變）；body 被省略時舊版無法補回（§3.9）。

### 3.11 「不限大小」實際上的意思（天花板）

| 天花板 | 數值 | 來源 |
|---|---|---|
| TXT 總字元數 | ≤ 2^31−1 個 UTF-16 單位：約 4.2 GB 的 ASCII、約 4.3 GB 的 GBK 中文、約 6.4 GB 的 UTF-8 中文 | `TextSplitChapter.startUtf16: Int`、`canonicalUtf16Length: Int`、`CharSequence.length`；要超過必須改 schema |
| 章數 | ≤ 10,000（實際約 8,000，受 outline 4M 字元限制） | `TextSplitPlan.kt:259`、`MAX_CONTENT_METADATA_JSON_CHARS` |
| 每章 | 大檔模式 ≤ 8 MiB UTF-8，超過就在段落邊界再切；單行巨大段落只能字元邊界硬切 | 閱讀器一次讀一整章；`MAX_STORABLE_TEXT_BLOCKS` 36,000 是每章 block 上限 |
| 1 GB 沒有章名的 TXT | 依大小切成約 8,000 段，每段約 12–40 萬字 | §3.3 規則 2 |
| EPUB | ZIP64 之後由磁碟決定；entry 數 ≤ 100,000，但持久化 metadata 讓一本書實際約 12,000 份 spine 文件或 23,000 個 resource（0012，§6.1）；單份 XHTML ≤ 32 MiB 才能做富文字、≤ 8 MiB 才能用 EPUB 版面；OPF／nav／NCX ≤ 64 MiB（≤ 4 MiB 整份解析，其餘串流）、container ≤ 4 MiB | §3.5 |
| 磁碟（TXT 1 GB GBK） | iOS 快照 1 GB + UTF-16 暫存檔約 1 GB + 章節 blob 約 1.5 GB，**峰值約 3.5 GB**，完成後剩約 1.5 GB | 需事前檢查（S1 已有 `availableBytes`，S2 起使用） |
| 磁碟（EPUB N GB） | iOS 快照 N + 封存檔 blob N + 展開後的資源約 N，**峰值約 3N**（保留原始封存檔，§7） | 需事前檢查 |
| 時間 | 預估每 GB 數分鐘：TXT 讀 4 趟，EPUB 每個 entry 展開 2 次；Android 中階機更慢（**未量測**，S9） | 進度、取消、續傳（§3.8） |
| 背景執行 | Android 前景服務；iOS 僅前景 | §3.8 |

另外，**今天的 64 MiB TXT 在 `-Xmx256m` 下就會失敗**（§6.1 的 S0 量測）；S0 的基準是比較的依據。

## 4. 階段

每個階段結束時跑 `./gradlew desktopTest testDebugUnitTest detektProduct`、`scripts/ci/check_baselines_shrink.sh HEAD` 與 `:composeApp:linkDebugFrameworkIosArm64`（Kotlin/Native 後端崩潰只在 link 才會出現，0010 R5b 補記），通過後才進下一階段。**測試一律使用合成內容**（S0 的決定性來源，不使用也不複製任何真實書籍）。

| 階段 | 內容 | 風險 | 測試與驗收 | 估計 |
|---|---|---|---|---|
| **S0 量測工具**（完成） | 決定性合成來源 `SyntheticTextSource(seed, byteSize, encoding, headingEvery, crlf)` 與 `SyntheticEpubSource(textDocuments, textBytesPerDocument, images, imageBytes)`：依 offset 產生位元組，不落磁碟（EPUB 為 STORED entry，CRC 初始化時算一趟）；沿用 `SHINSOU_PERF_HEAP`；`SHINSOU_PERF_LARGE=1` 標籤的大檔匯入量測；量現行 64 MiB TXT 與 EPUB 在 `-Xmx256m` 下的峰值 | 低 | 來源的決定性、嚴格解碼、ZIP 結構與 CRC；現行峰值的基準（§6.1） | 2–3 天 |
| **S1 輸入層**（完成） | TXT 改為隨機存取；`ImportedDocumentLimits` 加 `Long` 上限；桌面 source 只開一次 channel；`availableBytes` 的 expect 與三平台 actual；`InsufficientStorageException`；iOS 快照前先檢查空間；匯入暫存目錄與啟動清理 | 低 | 三平台 source；限制；空間不足的明確錯誤；暫存目錄生命週期；現有匯入行為與 id 不變 | 2–3 天 |
| **S2 串流解碼與 identity**（完成） | §3.3 第 1、2 趟：三個 reading 同步、樣本、預覽、雜湊；寫入暫存檔；`PagedText`；JVM 增量解碼器；iOS 邊界掃描與逐塊解碼；`LocalResolvedTextCache` 改留 handle；放寬 TXT 上限（只對大檔模式）；分流（§3.1）；開始使用 `availableBytes` 做事前檢查 | 中（iOS 解碼一致性） | **差分**：64 MiB 以下語料的 `TextDecodingOutcome`（候選、預覽、recommended、confident）與 id 和舊路徑相同；CRLF 與 BOM 落在塊邊界；GB18030 50 MiB 檔歸入大檔模式；iOS simulator 跑同一批測試 | 5–8 天 |
| **S3 偵測改用 CharSequence 加大檔規則**（完成） | §3.3 第 3 趟：型別改成 `CharSequence`；候選上限、動態段長、每章上限再切、計畫太大不退回單一 unit、禁止單一 unit；切章提問與編輯器改吃 PagedText；`LARGE_TEXT_RULES_VERSION` 的記錄位置 | 中 | **golden**：`String` 與 PagedText 跑出的 `TextOutline`、`TextSplitPlan.digest()` 相同；1 GB 無章名切出 ≤ 8,000 段；300 MB 單章被再切；規則版本的 golden | 4–6 天 |
| **S4 逐章發佈與續傳核心**（完成） | §3.3 第 4 趟：`acquireSplit` 改兩輪且不保留 blocks；全書 block 預算；大檔禁止單一 unit；`find()` 的使用點改 `findOutline`／`findUnit`；驗證 `ContentPublicationMutation` 是否再次序列化 manifest；驗證並實作 receipt 重用（§3.8） | 中 | **`-Xmx96m`：2 GB GBK 無章名、1.5 GB UTF-8 有 8,000 章，全程成功**；取消後沒有遺留 receipt 或暫存檔；中斷後重新匯入同一檔案只補寫缺的章；崩潰後 orphan 由 recovery 掃除 | 4–6 天 |
| **S5 Blob 上限與讀取稽核**（完成） | `readBounded`；正式 store 上限改 `Long`；所有 `read()` 呼叫端稽核（§3.4） | 中（漏改就是 OOM） | 契約測試：每個 `read` 呼叫端遇到超大 ref 都丟受控例外；`-Xmx64m` 下開啟 3 GB 書的任一章 | 4–6 天 |
| **S5b 維護流程串流版（TXT 部分）**（完成） | stored-text 串流讀取取代 `StringBuilder`；TXT 重新分章走 §3.3 的流程；`baseImportIdOfText` 串流雜湊；選單對大檔書照常開放 | 中 | 重新分章在 `-Xmx96m` 下對 2 GB 書成功；串流雜湊與整份雜湊值相同（差分）；進度、已讀、書籤、註解的換算與小書相同；失敗回滾並可重跑 | 4–6 天 |
| **S6 EPUB 封存檔層**（完成） | §3.5：串流 inflate、增量 CRC、驗證與 digest 合併、ZIP64、`Long` 上限、串流發佈封存檔；封存檔上限放寬（大檔模式） | 中高（安全性） | ZIP64 惡意樣本（大小不一致、offset 越界、壓縮炸彈、entry 數）；**3 GB 合成 EPUB 在 `-Xmx128m` 下匯入成 EPUB 版面**；64 MiB 以下輸出與舊版相同；保留原始封存檔 | 6–9 天 |
| **S7 富文字逐文件寫入暫存檔**（完成） | §3.6：兩趟抽取、emitter 與 layout 寫入暫存檔、串流比對、逐章切版面、probe 不再二次 `prepare`、`RichEpubSource` 輕量化 | **高**（0010 的抽取器與切片邏輯牽涉很多） | 0010 的 golden（64 MiB 以下 id、layout digest 不變，且仍走舊路徑）；**1 GB、450 章以上的富文字書在 `-Xmx128m` 下匯入** | 10–15 天 |
| **S5b 維護流程串流版（EPUB 部分，S7 之後）**（完成） | `readArchive` 改成 `EpubArchiveSource`；EPUB 重新分章、轉富文字、升級、改回 EPUB 的串流版（§3.7） | 中高 | 各流程在 `-Xmx128m` 下對大檔書成功；進度、已讀、書籤、註解換算與小書相同；改回與升級的往返；失敗回滾 | 5–8 天 |
| **S8 使用者體驗**（完成） | §3.8、§3.9：進度（階段名稱加位元組或章數）、取消、Android 前景服務加通知、iOS 前景提示、空間不足訊息的在地化（8 語系）、備份省略的提示與還原後狀態 | 中 | UI 測試；取消後清理乾淨；備份省略的訊息與狀態；前景服務的生命週期 | 6–9 天 |
| **S9 實機** | Android 256 MB heap 模擬器（`dalvik.vm.heapgrowthlimit`）、iPhone（Instruments 量 footprint 與 jetsam）；Android 前景服務逾時行為；參考 0010 R8 的清單 | — | 2 GB TXT、1 GB EPUB 的峰值與耗時 | 2–3 天，另需使用者實機驗收 |

S0–S5b（TXT）可以先上線：TXT 不限大小，EPUB 仍維持 64 MiB。S6 讓 EPUB 能以 EPUB 版面閱讀大檔；S7 才讓大檔 EPUB 能用富文字閱讀；S5b（EPUB 部分）在 S7 之後。總計約 58–88 人日（原草稿 43–65，增加 S5b 與續傳、前景服務）。

## 5. 記憶體驗收與效能預算

**驗收標準**（比照 0010 R8 的「`-Xmx` 能過與會 OOM 的界線」）：匯入任意大小的檔案時，TXT 在 `-Xmx96m`、EPUB 在 `-Xmx128m` 下都要成功；維護流程同。測試以 `SHINSOU_PERF_HEAP` 設定測試 JVM 的 heap。

**量測工具**（S0，`feature-reader/src/desktopTest/.../local/`）：

- `SyntheticLargeSources.kt`：`SyntheticTextSource`、`SyntheticEpubSource`（決定性、依 offset 產生、不落磁碟）；`SyntheticLargeSourcesTest` 是它們自己的測試（每次 CI 都跑）。
- `LargeImportMeasureTest`：預設用小文件（2 MiB 的 TXT、約 2 MiB 的書），讓工具本身每次 CI 都被測；`SHINSOU_PERF_LARGE=1`（或 `-Dshinsou.perf.large=true`）才用現行上限大小的文件（`SHINSOU_PERF_LARGE_MIB`，預設 64）。其他變數：`SHINSOU_PERF_LARGE_ENCODING`（`UTF8`／`GB18030`／`BIG5`）、`SHINSOU_PERF_LARGE_TEXT_PERCENT`（書中文字的比例）、`SHINSOU_PERF_LARGE_ASK=0`（不回答分章提問）、`SHINSOU_PERF_LARGE_EXPECT=success`（匯入失敗就讓測試失敗；後續階段的驗收測試都設這個）。每次執行把結果附加到 `build/reports/0011-perf.txt`。
- 取樣的峰值包含尚未回收的垃圾，是上界；以「在某個 `-Xmx` 下成功或 OOM」為準。

量測結果見 §6.1 的 S0。

## 6. 風險與回退

| 風險 | 說明 | 對策 |
|---|---|---|
| iOS 逐塊解碼與整份解碼不一致 | `NSString` 不能增量解碼，自寫邊界掃描器可能與整份結果不同，造成 canonical 文字與 id 不同 | S2 的差分測試（64 MiB 以下語料，逐字元比對）加 iOS simulator 測試；不一致就退回整份解碼並限制大小 |
| 大檔規則變動改變 plan digest | 同檔再匯入得到不同計畫，書庫多一本 | 規則凍結並標版本（§3.1）；golden 測試；升版只影響新匯入 |
| `read()` 呼叫端漏改 | 調高 blob 上限後，漏改處由受控例外變 OOM | S5 先稽核再調高；契約測試對每個呼叫端 |
| 富文字抽取器牽涉廣 | 0010 的抽取、切片、版面邏輯都假設整本在記憶體 | S7 放在最後；64 MiB 以下仍走舊路徑；0010 golden 當護欄 |
| ZIP64 解析的安全性 | 惡意封存檔以不一致的 64 位元欄位繞過限制 | fail closed；所有 64 位元值與 local header 比對；惡意樣本測試 |
| 長時間匯入的存活 | Android 前景服務逾時、iOS 被系統中止 | 續傳（章節為單位）；通知與提示；S9 實機驗證 |
| 暫存檔與磁碟耗盡 | 峰值約為檔案的 3–3.5 倍（§3.11） | `availableBytes` 事前檢查；暫存目錄 session 與啟動清理（S1 已做） |
| `feature-sync` 是否上傳 body 無法驗證 | 只找到排隊用的資料表；上傳端的大小假設未知 | S4 前讀完 `feature-sync` 的 body 路徑；結果記入 §6.1；若有上傳，大檔書的 blob 需另行處理 |
| `ContentPublicationMutation` 是否再次序列化 manifest | 若會，commit 的記憶體預估要加倍 | **已驗證，會**（§6.1 S4）；指紋與深拷貝改成逐 manifest 串流 |
| 全書 block 預算降低搜尋與位置粒度 | 約 5K 字一個 block | 已由使用者接受（§7）；只對大檔模式生效 |
| 維護流程的串流版工程量 | 轉換、升級、改回要重建 `RichBook` | 依賴 S7 的暫存檔結構；EPUB 部分排在 S7 之後（§4） |
| 工作樹未 commit | 0009、0010 與本計畫的程式都在未 commit 的工作樹 | 階段結束時由使用者決定何時 commit；不影響設計 |

**回退**：

- 大檔模式由分流點（§3.1）控制：關閉大檔模式等於回到「超過 64 MiB 拒絕匯入」，已匯入的大檔書不受影響（它們是一般的多 unit 書）。
- 暫存目錄只放可重建的檔案，刪除不影響任何書。
- 維護流程的串流版與舊版共用同一套結果驗證；若某個串流流程出問題，可個別對大檔書關閉該選單項目，不影響小書。

### 6.1 實作紀錄

#### S0 的結果（量測工具與現行峰值，2026-11-24）

**實作內容**

- `SyntheticTextSource`：由（seed、record 編號）決定每個 4,096 位元組的 record；record 由完整字元組成（UTF-8、GB18030、Big5 三種編碼，只用三者共有的 64+ 個常用字），行長數十字，以換行結尾，每 `headingEvery` 個 record 開頭放 `第N章 標題N`；`crlf` 控制換行；任意位元組大小（含短於換行的尾端）。隨機讀取不需要先讀前面的資料，記憶體只保留最後一個 record。
- `SyntheticEpubSource`：一個有效的 STORED 封存檔（本地標頭、資料、中央目錄、EOCD），entry 為 `mimetype`、`container.xml`、OPF、nav、N 份 XHTML 文件、M 張 PNG（`perfPng`，宣告尺寸的標頭加不可壓縮的填充）；每個 entry 的大小與 CRC 在初始化時一次算好，讀取時只重建該範圍涉及的那個 entry。
- `SyntheticLargeSourcesTest`（8 個測試）：任意 chunk 切法得到相同位元組；seed 決定內容；三種編碼各自嚴格解碼並保有標題；CRLF 每個換行都成對；任意大小含 0–3 位元組；EPUB 是有效 ZIP（`ZipFile` 逐 entry 驗證大小、CRC、STORED、`mimetype` 在第一個）；隨機讀取與整份讀取相同。
- `LargeImportMeasureTest`：用真實的 `LocalContentManager`、`BoundedEpubArchiveExtractor`、檔案型 blob 目錄（與 App 相同）匯入合成來源，並像 App 一樣回答分章提問；預設小文件，`SHINSOU_PERF_LARGE=1` 才量大檔（變數見 §5）。

**現行路徑的峰值（桌面 JVM，G1，`-Xmx` 由 `SHINSOU_PERF_HEAP` 設定；匯入的書皆為預設計畫）**

| 情境 | 結果 |
|---|---|
| TXT 64 MiB（精確等於上限）、UTF-8 中文、2,048 章，有回答分章提問 | `-Xmx256m` 失敗（`Java heap space`，約 0.5 秒時，取樣峰值 163 MB）；`-Xmx272m` 失敗；`-Xmx288m` 成功（約 9.7 秒）；320m、384m 成功 |
| 同上，不回答提問（`SHINSOU_PERF_LARGE_ASK=0`） | 界線相同：256m、272m 失敗；288m 起成功（約 8.6–9 秒） |
| TXT 64 MiB、GB18030 | **任何 heap 都失敗，原因不是記憶體**：`Canonical UTF-8 text exceeds the configured size limit`（解碼後約 96 MiB > 64 MiB）。實際上限約 42.7 MiB |
| TXT 40 MiB、GB18030（canonical 約 60 MiB）、1,280 章，不回答提問 | `-Xmx256m` 成功（約 6.2 秒，取樣峰值 253 MB），表示 256m 已接近該情境的界線 |
| EPUB 63 MiB 封存檔（40% 文字、163 份文件、38 張 1 MiB 圖片），回答提問（以富文字匯入） | `-Xmx96m` 成功（約 7.3 秒，取樣峰值 93 MB）；256m 同樣成功 |
| 同上，不回答提問（以 EPUB 版面匯入，blob 目錄 127 MB，含原始封存檔） | `-Xmx96m` 成功（約 12.3 秒，取樣峰值 82 MB） |
| EPUB 63 MiB 封存檔（90% 文字、368 份文件、約 1,900 萬字元），回答提問 | `-Xmx128m`、`160m` 失敗（`Java heap space`）；`192m` 成功（約 9.5 秒）；256m、512m 成功 |

**結論與對後續階段的影響**

- 現行的 64 MiB TXT 要 **≥ 288 MB heap** 才能匯入，在 256 MB heap 的手機上必然失敗；S4 的驗收（`-Xmx96m`，2 GB）比現況再收緊約 3 倍的 heap，同時檔案放大 30 倍。
- 現行 EPUB 的記憶體取決於**文字比例**，不是封存檔大小：圖片為主的書（40% 文字）在 96 MB 就能匯入（圖片逐個 entry 展開、只發佈）；文字為主的書要 192 MB。這代表 S6（封存檔層）的壓力主要來自「單一大 entry 與 ZIP64」，而 S7（富文字）才是文字量的壓力。
- 單次匯入的耗時：64 MiB 約 9 秒（TXT）、7–12 秒（EPUB），桌面 SSD；手機較慢（未量測，S9）。
- 取樣峰值包含垃圾，貼近 `-Xmx` 的數字不代表真實需求；界線以成功與失敗為準。量測在 G1 下進行，Android ART 與 iOS 的回收行為不同（S9 實機驗證）。

#### S1 的結果（輸入層，2026-11-24）

**變更**

- `domain/.../contract/ImportedDocumentReader.kt`：`ImportedDocumentLimits` 新增 `maxRandomAccessBytesPerFile`；隨機存取副檔名的上限可超過 `Int.MAX_VALUE`；`maxBytesFor` 對隨機存取副檔名套用它；`readBoundedImportedBytes` 對超過 Int 的宣告大小丟出明確錯誤；`ImportedDocumentReadException` 改為 `open`；新增 `InsufficientStorageException`、`IMPORT_STORAGE_RESERVE_BYTES`（16 MiB）與 `requireStorageForImport`。
- `feature-reader/.../local/LocalContentManager.kt`：`LOCAL_IMPORTED_DOCUMENT_LIMITS` 的 `randomAccessExtensions` 加入 `txt`；**上限不變**（TXT 64 MiB、EPUB 512 MiB、圖片 64 MiB）。
- `core`：新增 `dev.shinsou.kmp.files.availableBytes`（common 的 `nearestExistingPath` 加 `expect platformAvailableBytes`；Android `StatFs`、桌面 `FileStore.usableSpace`、iOS `NSURLVolumeAvailableCapacityForImportantUsageKey` 退路 `NSFileSystemFreeSize`）。
- `composeApp/src/desktopMain/.../DesktopPathImportedDocumentSource.kt`（新檔，自 `DesktopAppServices.kt` 移出並改寫）：整個匯入期間只開一個 `FileChannel`，每次讀取以已開啟 channel 的 `size()` 檢查檔案是否被改動，`close()` 釋放，關閉後再讀會重新開啟。
- `composeApp/src/iosMain/.../IosAppServices.kt`：`copyToImportSnapshot` 先 `requireStorageForImport(name, expectedSize, availableBytes(snapshotDirectory))` 才複製。
- Android：`MainActivity` 的 `AndroidUriImportedDocumentSource` 本來就只開一個 channel，TXT 因 `LOCAL_IMPORTED_DOCUMENT_LIMITS` 的改動自動使用它，無程式變更。
- `data-content`：新增 `ImportScratchDirectory` 與 `ImportScratchSession`（`blob/ImportScratchDirectory.kt`）；`ContentFoundationRuntime.importScratch`（blob 目錄下的 `import-scratch`，沒有 blob 目錄時為 null）；`ContentBackgroundWork.startOutboxDiscarder()` 的啟動工作先呼叫 `sweepStale()`。

**行為影響（已接受）**

- iOS：以「原檔就地開啟」匯入的 TXT 現在會先被複製成快照（最多 64 MiB 的暫時磁碟，匯入結束或失敗時刪除），因為隨機存取需要一份不會在讀取中改變的檔案；先前 TXT 是在協調讀取內整份讀進記憶體。picker 本身已是複本的模式不受影響。
- 桌面：讀取不再每次檢查路徑，檔案在匯入中被取代（換成另一個 inode）時，匯入繼續讀原本開啟的那份，而不是失敗；大小被就地改動仍會被偵測。
- 空間不足的訊息目前是英文（與 `ImportedDocumentReadException` 其他訊息一致）；`InsufficientStorageException` 帶 `requiredBytes`／`availableBytes`，S8 負責在地化（`ui-core` 的 i18n 目前由另一項工作修改，S1 不碰）。
- `ImportedDocumentLimits` 的建構子新增的參數放在最後並有預設值，既有呼叫端不受影響。

**測試**

- `domain/.../contract/ImportedDocumentLimitsTest.kt`（5 個）與 `ImportStorageCheckTest`（5 個）：隨機存取上限可超過記憶體、預設值、需放進記憶體的上限仍受檢查、大小檢查不配置、超過 Int 不讀進記憶體；空間足夠、未知不擋、不足時的訊息（檔名、需要量、剩餘量）、GiB 顯示、空白名稱。
- `core/.../files/AvailableStorageTest.kt`（桌面，3 個）：現有目錄回報剩餘空間、不存在的路徑問最近的上層、桌面答案與 `usableSpace` 一致。（Android 的 `StatFs` 在單元測試環境未實作，所以不放 commonTest。）
- `data-content/.../blob/ImportScratchDirectoryTest.kt`（7 個）：建構時不建立目錄、session 關閉刪除自己的檔案、失敗時釋放、重複關閉、啟動清理在沒有匯入時清空、匯入進行中不清、目錄不存在不是錯誤。
- `composeApp/src/desktopTest/.../DesktopImportedDocumentSourceTest.kt`（7 個）：任意範圍、越界、只開一個 channel（檔案被刪除後仍可由已開啟的 channel 讀取）、檔案被改動、開啟前被換成不同大小、開啟前消失、關閉的語意。
- `feature-reader/.../LocalRandomAccessTextImportTest.kt`（3 個）：本機限制讓 TXT 走隨機存取且上限不變；TXT 由來源分塊讀取（每個位元組都讀到、沒有整份讀取）且匯入後被關閉；同一份位元組由來源或記憶體匯入得到同一本書（同一 publication）。

**驗證**：見「S0／S1 驗證結果」。

**留給 S2 的問題**

- 大檔模式的 id 規則：S2 要在分流點決定「舊路徑因 canonical 超限而拒絕」如何偵測（例外類型或預先掃描），並以測試證明同一個檔案永遠走同一條路。
- iOS 的 TXT 快照在 S2 之後是否仍必要：第 1 趟與第 2 趟各讀一次檔案，需要穩定的來源；或改為在協調讀取內完成第 1 趟再讀快照？先維持快照。
- `ImportScratchDirectory` 目前只被啟動清理使用；S2 的第一個使用者要決定檔案命名（現在是 `<session>-<n>.tmp`）與是否需要在 session 內記錄用途。
- `LocalContentManager` 還沒有取得 `importScratch`：S2 要由組合根傳入（`ShinsouComposition.kt` 目前由另一項工作修改，S1 沒有碰），或經由 `ContentFoundationRuntime`。
- 空間事前檢查在 Android 與桌面目前沒有呼叫端（只有 iOS 快照用到）；S2 的匯入開始處加入整體估計（§3.11）。
- 在地化：`InsufficientStorageException` 的訊息與其他匯入錯誤一併處理（S8）。

#### S2 的結果（串流解碼與 identity，2026-11-24）

**分流規則**（定義在 §3.1，這裡是實作與證明）

- 第 1 步只看位元組數（`textSizeRoute`）：`raw > 64 MiB` → 大檔；`raw ≤ ⌊2/3 × 64 MiB⌋ = 44,739,242` → 舊路徑（canonical 文字至多 1.5 倍，一定放得進，不讀檔）；中間帶（約 42.7 到 64 MiB）→ 第 1 趟掃描後由「不問使用者時會解碼的讀法」的 canonical 大小決定（`LargeTextScan.decodedReading`，不需要預覽或逐字比對）。使用者在編碼提問中選了讀法後，再以所選讀法重新判定（掃描結果保留在 `LocalResolvedTextCache`，不重掃）。
- 因此 GB18030 約 42.7 到 64 MiB 的檔案若 canonical 超過 64 MiB（今天以 `Canonical UTF-8 text exceeds…` 拒絕）歸入大檔，canonical 沒超過的（例如以 UTF-8 讀、或中文比例低的 GB18030）仍走舊路徑。UTF-8 檔 canonical ≤ 檔案大小，所以 ≤ 64 MiB 的 UTF-8 一律舊路徑。
- 證明（`LocalLargeTextImportTest`）：以可調的 `legacyTextLimitBytes` 把門檻降到小檔，對中文 UTF-8、GB18030、ASCII 三份合成語料，在「檔案大小 − 1、檔案大小、canonical − 1、canonical、兩者較大者 + 1」五個門檻下匯入：檔案與 canonical 都放得進時**一定成功且 publication 與真實門檻下匯入的結果相同**（扣除每次隨機的 blob id 與權利授權參照），否則一定是「尚未支援」的拒絕；另有「門檻剛好夠時的書與真實門檻的書相同」「不需要分流的檔案不寫暫存檔」。

**變更**

- `data-content/.../acquisition/`（新檔）：
  - `TextChunkDecoders.kt`：`TextChunkDecoder`（逐塊解碼，保留未完成的位元組）、`Utf8ChunkDecoder`（重用既有嚴格解碼，只在完整序列處切）、`Utf16ChunkDecoder`、`LegacyBoundaryScanner`（GB18030 的 1／2／4 位元組、Big5 的 1／2 位元組字元邊界）、`ScanningLegacyChunkDecoder`（邊界掃描加逐塊平台解碼）、`expect createLegacyChunkDecoder`；JVM actual 是 `CharsetDecoder`（REPORT 模式，跨塊保留未完成位元組），iOS actual 是 `ScanningLegacyChunkDecoder`（逐塊交給既有的 `NSString` 解碼）。
  - `TextCharPipeline.kt`：`ReadingCharPipeline`（無 NUL、無孤立 surrogate、CR／CRLF 跨塊正規化，並累計字元數與 canonical UTF-8 位元組數）、`Utf8PieceEncoder`（跨塊的 surrogate pair）。
  - `LargeTextScan.kt`：`scanLargeText`（第 1 趟）、`LargeTextScan.outcome／outcomeOfferingEveryReading／decodedReading`（與 `decodeTextSource`、`decodeTextSourceOfferingEveryReading` 同規則的 outcome）、`decodeToScratch`（第 2 趟）、`LargeDecodedText`、`textSizeRoute`、`LEGACY_TEXT_LIMIT_BYTES`。
  - `ReadingComparison.kt`：多個 reading 並行解碼，找第一個不同字元並收集預覽（取代 `previewStartOf` 與整份比對）。
  - `PagedText.kt`：`CharSequence` 加 `copyTo`／`substring`，okio `FileHandle`，64K 字元一頁、LRU 64 頁（約 8 MiB），`close()` 釋放 handle（檔案由匯入暫存 session 刪除）；`toString()` 只回描述，避免不小心把 GB 級文字變成字串。
- `TextAcquisitionService.kt`：嚴格 UTF-8／UTF-16 解碼抽出可指定範圍並追加到 `StringBuilder` 的版本（舊函式只是包裝，行為不變；順便把原本在 baseline 的 `decodeUtf8Strict` 複雜度降到門檻內，baseline 少一筆）；預覽邏輯抽成 `ReadingPreviewBuilder`（`previewOf` 與串流共用同一段程式）；`LegacyChineseTextDecoder` 與評分常數改 `internal`；`TextAcquisitionPolicy` 預設用 `LEGACY_TEXT_LIMIT_BYTES`。
- `ImportScratchDirectory.path`（問磁碟剩餘空間用）。
- `domain`：`ImportedDocumentLimits.acceptedBytes`；`requireImportedDocumentSize` 對隨機存取文件不套用 `maxTotalBytes`（那是「記憶體中同時持有」的批次上限，隨機存取文件不佔記憶體）。三個平台的 `acceptedBytes +=` 改用它（`MainActivity`、`DesktopAppServices`、`IosAppServices` 各一行）。
- `feature-reader`：
  - `LocalLargeText.kt`（新）：`LargeTextWork`（持有第 1 趟結果與暫存 session，第 2 趟解碼一次並快取）、`rejectLargeText`／`resolveLargeText`（分流、編碼提問、第 2 趟前以 `availableBytes` 加 `requireStorageForImport` 檢查 `字元數 × 2` 位元組的空間、字元數超過 `Int.MAX_VALUE` 明確拒絕）、`largeTextNotYetSupported`（S3／S4 接手的地方）。
  - `LocalTextResolver`：決定邏輯抽成與解碼方式無關的 `choose`（舊的 `resolve` 與新的 `resolveLarge` 共用同一份；舊路徑行為不變）；`LocalResolvedTextCache` 加 `largeWork` 與 `close()`（大檔只留 handle，不留全文）；`LocalTextImportQuestions.run` 在匯入結束時關閉 cache（刪除暫存檔）。
  - `LocalTypedContentController.prepare`：在讀入位元組之前先 `rejectLargeText`；新增 `legacyTextLimitBytes`（預設 64 MiB，測試可降低）並用於 `TextAcquisitionPolicy`。
  - `LocalContentManager`：TXT 上限 `LOCAL_TEXT_MAX_BYTES` = 8 GiB（再大的檔案在任何編碼下都不可能有 2^31−1 個字元以內），新增 `legacyTextLimitBytes` 參數。
  - `LocalStoredText.kt`：`baseImportIdOfTextDigest`、`baseImportIdFor(ofText, …)`（大檔以串流算出的 canonical SHA-256 取得 `baseImportIdOfText`，S3 使用）。
- `ShinsouComposition.kt` **不需修改**：`LocalContentManager` 已拿到 `contentFoundation`，暫存目錄經 `foundation.importScratch`（S1 起由 `contentBlobDirectory()` 衍生）取得，三個平台都已接好；沒有 blob 目錄的組態（測試）遇到大檔時明確拒絕。

**明確的「尚未支援」路徑**：大檔經過第 1、2 趟（含編碼提問）後，在 `rejectLargeText` 以 `LocalContentImportException`（訊息含檔名與「Importing a text this large is not supported yet.」）拒絕；不發佈、不留 receipt、暫存檔在匯入結束時刪除（測試涵蓋）。S3 在同一個位置接手：`resolveLargeText` 已經回傳 `LargeResolvedText(stableImportId, text: PagedText, supersededChapterUrls)`。

**行為影響（已接受）**

- 選檔器現在接受最大 8 GiB 的 TXT（先前 64 MiB）。超過 64 MiB 的檔案要讀兩趟（數秒到數分鐘）後才被「尚未支援」拒絕，S3／S4 完成前是比立即拒絕更慢的失敗；S3／S4 之前不要對外發佈。
- iOS 快照的空間檢查（S1）以檔案大小為準；第 2 趟另需 `字元數 × 2` 位元組的暫存空間，以 `availableBytes` 在第 2 趟前檢查。
- 所有讀法的 canonical 字元／位元組數都在第 1 趟算好，所以 `Canonical UTF-8 text exceeds…` 的拒絕變成分流條件，不再是錯誤。

**記憶體與時間（512 MiB 合成 TXT，桌面 JVM 21、G1、SSD；`SHINSOU_PERF_LARGE=1 SHINSOU_PERF_LARGE_MIB=512`，`LargeTextDecodeMeasureTest`；時間含合成來源的產生成本）**

| 文字 | 讀法 | `-Xmx` | 第 1 趟（雜湊、三個讀法、outcome） | 第 2 趟（解碼寫暫存檔） | 取樣峰值 | 備註 |
|---|---|---|---|---|---|---|
| 512 MiB GB18030、CRLF | GB18030（268,522,654 字元，canonical 795,547,706 位元組） | 96m | 5.4 秒 | 7.4 秒 | 66 MB | 暫存檔 512 MB（UTF-16LE） |
| 512 MiB UTF-8、CRLF | UTF-8（180,240,041 字元，canonical 533,599,125 位元組） | 96m | 6.2 秒 | 7.4 秒 | 57 MB | 暫存檔 343 MB |
| 同上 GB18030 | 同上 | 64m | 6.7 秒 | 8.6 秒 | 59 MB | 64m 也成功（界線比 96m 更低，沒有找到） |
| 同上 UTF-8 | 同上 | 64m | 6.4 秒 | 7.6 秒 | 51 MB | 同上 |
| 512 MiB GB18030 經 `LocalContentManager.importLocalDocuments`（第 1、2 趟加拒絕，含編碼提問路徑） | | 96m | 合計 13.0 秒 | | 91 MB | 拒絕後暫存檔已刪除、沒有發佈 |
| 512 MiB UTF-8 同上 | | 96m | 合計 13.8 秒 | | 92 MB | 同上 |

- 驗收（`-Xmx96m`、512 MiB 的 GB18030 與 UTF-8 通過第 1、2 趟）達成，而且 `-Xmx64m` 也成功：記憶體用量與檔案大小無關，主要是 1 MiB 的讀取塊、三個讀法各一個 1M 字元的解碼緩衝與 256K 字元的樣本。取樣峰值包含尚未回收的垃圾（接近 `-Xmx` 的數字是 G1 用滿堆才回收，不是需求）。
- 第 1 趟三個讀法都從頭並行解碼，無效的讀法在第一個錯誤時退出；三個讀法都有效的文字（例如純 ASCII）最慢，這裡的數字是合成中文文字的。兩趟合計每 GiB 約 25 秒（桌面）；手機的耗時留給 S9。
- 大檔的 canonical SHA-256 與 canonical 大小在第 2 趟順便算出（串流 SHA-256，`Sha256.Incremental`）；與整份 `Sha256.hex(text.encodeToByteArray())` 相同由 `LargeTextDecodingTest` 以小語料證明。

**需驗證項目的結果**

- iOS 上 GB18030 與 Big5 逐塊解碼與整份 `NSString` 解碼：iOS 模擬器上逐字元相同（`ChunkedLegacyDecodingTest`：合成語料、所有 lead／trail 組合、300 組隨機結構化位元組、4 位元組字元在每個位置被切開、塊大小 1 到 4096；`LargeTextDecodingTest` 的 outcome／文字／digest 差分）。**不需要退回整份解碼**。

**測試**

- `data-content/.../acquisition/LargeTextDecodingTest`（11）：21 份語料（ASCII、CRLF、UTF-8、BOM 的 UTF-8／UTF-16LE／UTF-16BE、GB18030、Big5、「GBK 也是合法 UTF-8」、長 ASCII 前綴後才不同、無效、NUL、孤立 surrogate、奇數 UTF-16、UTF-32 BOM、截斷的 UTF-8／GB18030、4 位元組字元被切開）× 4 種 hint 與「每種讀法都提供」× 塊大小 1、2、3、4、5、7、13、64、1000 與整份，`outcome`（候選、預覽、confident、recommended、解碼讀法、字元數、UTF-8 大小、**錯誤訊息**）與 `decodeTextSource` 相同；digest；第 2 趟的文字、canonical 大小與 SHA-256 與整份相同；CR 與 LF 落在不同塊；BOM 被切開；字元數超過 `Int.MAX_VALUE` 的明確拒絕；兩趟之間檔案被改動被偵測；沒有有效讀法時提早停止；差異在 70 萬字元之後；兩個讀法以不同速率讀同一段文字時的失衡保險。
- `ChunkedLegacyDecodingTest`（7）、`PagedTextTest`（5）：同上；頁邊界、超過快取的存取（往前、往後、散點）、關閉。
- `feature-reader/.../LocalLargeTextImportTest`（9）：分流規則、今天能匯入的檔案走舊路徑且書相同、門檻掃描（見上）、大檔提問與舊路徑相同（含「每個檔案都問」）、選定的編碼、無有效讀法時兩條路的訊息相同、拒絕後不發佈也不留暫存檔。
- `domain/.../ImportedDocumentLimitsTest`：隨機存取文件不計入批次記憶體總量。
- 以上的 data-content 測試**在 iOS 模擬器上也跑過**（`./gradlew :data-content:iosSimulatorArm64Test --tests '*LargeTextDecodingTest*' --tests '*ChunkedLegacyDecodingTest*' --tests '*PagedTextTest*'`）。

**留給 S3 的問題**

- `PagedText` 目前只有 `get`、`subSequence`、`substring`、`copyTo`；`detectTextOutline`、`TextSplitPlan.fromOutline`／`validateAgainst`、`isBareVolumeBefore`、切章提問與 `TextSplitEditor` 還吃 `String`，S3 改 `CharSequence` 時請用 `copyTo`／逐頁讀取，避免逐字元 `get` 的呼叫成本（`get` 沒有鎖）。
- `PagedText` 不是執行緒安全，由一個擁有者使用；`LocalResolvedTextCache` 在 `LocalTextImportQuestions.run` 結束時關閉（暫存檔刪除）。`prepare` 與提交都在同一次 `run` 的 attempt 內完成（`importIntoLibrary`），所以 S4 必須在 attempt 回傳之前讀完 PagedText；若 S4 要把發佈拆成多段（續傳），需要把 cache 的生命週期延長。
- 第 1 趟為了「每種讀法都提供」與預覽需要，三個讀法都並行解碼；之後可以改成「UTF-8 取樣後判斷不需要才不跑 legacy 讀法」（先看 UTF-8 的 256K 樣本，不是 mixes-scripts 且 askAlways 關閉時 legacy 讀法完全用不到），但無效時要重讀，S2 沒有做，換取單趟讀檔。
- 並行比對的失衡保險（兩個讀法讀同一段文字但位元組速率不同，差超過 8M 字元時視為「在目前位置不同」）只有單元測試覆蓋，沒有真實檔案觸發過；預覽在那個極端情況下會從該位置起算。
- `maxTotalBytes` 現在只計入「在記憶體中的文件」，所以一次選多本 512 MiB 的 EPUB 不再被批次總量擋下（磁碟由 `availableBytes` 管）；S6 若要限制總量需另外處理。
- 暫存目錄的空間檢查只在第 2 趟前做（`字元數 × 2`）；S4 的章節 blob（約 1.5 倍檔案）與 iOS 快照要併入 §3.11 的整體估計。
- 取消：第 1、2 趟與逐塊比對都在每個塊呼叫 `cancellationCheckpoint`；進度 callback（`scanLargeText` 與 `decodeToScratch` 的 `progress`）已有但沒有人接，S8 接 UI。
- 訊息仍是英文（「尚未支援」、字元數過多），S8 一併在地化。
- 大檔模式規則版本（`LARGE_TEXT_RULES_VERSION`）尚未建立：S2 只決定分流與解碼，不影響 plan digest；S3 的計畫規則才需要凍結。

#### S0／S1 驗證結果（2026-11-24）

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：通過（exit 0）。沒有需要單獨重跑的計時型測試失敗。第一次執行 detekt 抓到新檔 `DesktopPathImportedDocumentSource.kt` 的三個問題（`TooGenericExceptionCaught`、`MatchingDeclarationName`、`ThrowsCount`），已改寫為只攔截 `IOException`、檔名與類別一致、`read` 拆成 `fill` 與 `openChannel`，再跑全套通過。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過，detekt baseline 沒有增加（android 29 → 29、ios 35 → 35）。
- `./gradlew :composeApp:linkDebugFrameworkIosArm64 --console=plain --no-watch-fs`：通過（包含 `availableBytes` 的 iOS actual 與 `copyToImportSnapshot` 的空間檢查）。

#### S2 驗證結果（2026-11-24）

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：通過（exit 0，2 分 20 秒）。沒有需要單獨重跑的計時型測試失敗。第一次 detekt 抓到新檔的 `ReturnCount`、`CyclomaticComplexMethod`、`LongParameterList`、`UseRequire`、`ComplexCondition` 與 `LargeClass`（`LocalTypedContentController`，新增幾行就超過）：改寫成單一出口、把大函式拆開、`rejectLargeText` 與 `fallbackTitleOf` 移出類別；只有四個純資料承載的建構子與比對函式留下 `@Suppress("LongParameterList")` 並寫明理由，沒有新增 baseline 項目。
- iOS 模擬器：`./gradlew :data-content:iosSimulatorArm64Test --tests '*LargeTextDecodingTest*' --tests '*ChunkedLegacyDecodingTest*' --tests '*PagedTextTest*' --console=plain --no-watch-fs`：通過（11 + 7 + 5 = 23 個測試，0 失敗；程式重構後又跑一次，結果相同）。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過，detekt baseline 減少（unique 1218 → 1215、desktop 1134 → 1131、android 1067 → 1064；androidMainSourceSet 29 → 29、iosMainSourceSet 35 → 35；少的是 `decodeUtf8Strict` 的複雜度那一筆（一個 ID，各分析目標各計一次），拆開後在門檻內）。
- `./gradlew :composeApp:linkDebugFrameworkIosArm64 --console=plain --no-watch-fs`：通過。
- 記憶體驗收：見上表（`-Xmx96m` 與 `-Xmx64m`，512 MiB 的 GB18030 與 UTF-8）。

#### S3 的結果（偵測改用 CharSequence 加大檔規則，2026-11-24）

**型別變更（String 輸入的結果不變）**

- `detectTextOutline`、`textSizeSectionStarts`、`TextSplitPlan.fromOutline`／`validateAgainst`、`isBareVolumeBefore`／`isHeadingOnly`、`FenceTracker`、`buildTextSplitQuestion` 與其 `lineBefore`／`lineAfterHeading`／`firstLineFrom` 都改吃 `CharSequence`。`TextSplitEditor` 本來就不持有文字，不需要改。舊路徑的 `defaultSplitPlanner` 簽名維持 `String`。
- 存取模式：偵測器是逐行線性掃描，熱點是 `indexOf('\n')`、`firstNonBlank`／`lastNonBlankEnd` 與 `FenceTracker`。新增 `CharSequenceAccess.kt`（`indexOfChar`、`readChars`、`readText`），`PagedText.indexOf(char, start)` 直接掃快取頁的 `CharArray`（每頁一次讀取，不是每字元一次呼叫）；標題行與提問上下文用 `readText` 取一小段範圍。`PagedText.copyTo` 對「兩端的頁都不在快取、不超過 2,048 字元」的小範圍直接從檔案讀取，不為了幾十字元載入整頁、也不擠掉快取。其餘逐字元 `get` 只發生在每行的開頭與結尾空白判斷，已由 `lastPage` 快取，無鎖。
- golden（`LargeTextPlanTest`，commonTest，iOS 模擬器也跑過）：11 份語料（卷、特殊章名、行內卷名、Markdown 圍欄、純數字、前導文字、亂序、依大小、無結尾換行、空白、代理對）上 `String` 與 `PagedText` 的 `TextOutline`、`TextSplitPlan`、`digest()`、`textSizeSectionStarts` 完全相同；舊規則計畫的 `canonicalJson` 開頭與版本仍是 `detectorVersion:1`（既有的 `TextOutlineGoldenTest`、`TextSplitPlanTest` 等未修改且通過）。

**`LARGE_TEXT_RULES_VERSION = 1`（凍結；改任何值或步驟就升版，只影響之後匯入的大檔）**

- 記錄位置：**寫在計畫既有的 `detectorVersion` 欄位**，值 = `LARGE_TEXT_RULES_VERSION × 1000 + TEXT_OUTLINE_DETECTOR_VERSION`（目前 1001）。不新增 JSON 欄位，所以舊規則計畫的 JSON 與 digest 完全不變，舊版 App 讀得到大檔計畫（`detectorVersion` 本來就是任意非負整數）。`TextSplitPlan.largeTextRulesVersion`、`isLargeTextPlanVersion(detectorVersion)` 由此推得。`LocalTextMigration` 的 `planDetectorVersion < TEXT_OUTLINE_DETECTOR_VERSION` 對 1001 為假，大檔書不會被自動遷移重切。
- 規則（`LargeTextRules`，`LargeTextPlan.kt`）：
  1. 候選上限 `MAX_OUTLINE_CANDIDATES = 200,000`：`collectCandidates` 超過即放棄，整份文字視為沒有章名，依大小切段（`TextOutlineOptions.maximumCandidates`，預設 `Int.MAX_VALUE`，舊規則不受影響）。
  2. 動態段長 `max(15,000, ceil(totalChars / 8,000))`（`TARGET_FALLBACK_SECTIONS = 8,000`，`MIN_FALLBACK_SECTION_CHARS = 15,000`）。對照限制：`MAX_TEXT_SPLIT_CHAPTERS = 10,000`；`estimatedOutlineJsonChars` 每章約 330 加標題長，8,000 章約 2.64M 加計畫 JSON 本身，低於 `MAX_CONTENT_METADATA_JSON_CHARS = 4,000,000`。`Int.MAX_VALUE` 字元時段長 268,436，約 8,000 段。另修正 `sizeFallbackEntries` 的迴圈條件以 `Long` 計算，避免接近 `Int.MAX_VALUE` 時溢位。
  3. 每章上限 `MAX_CHAPTER_UTF8_BYTES = 8 MiB`（canonical UTF-8，BMP 內 1/2/3 位元組，代理對每半 2 位元組、一對 4）。超過的章只往前掃一次：在「仍使片段不超過上限的最後一個行首」切；整行就超過上限時在字元邊界硬切，**絕不切在代理對中間**（`validateAgainst` 對大檔計畫允許行中起點，但仍拒絕切開代理對）。續章標題為 `<標題> (2)`、`(3)`…（標題超過 200 字元時先截短，不留半個代理對），種類 `HEADING`，沿用卷名；沒有標題的章（前導文字、PART）的續章為 `PART`，並重新編號。切分是冪等的。
  4. 沒有「退回單一 unit」：計畫章數超過 10,000，或估計 outline 超過 `MAX_OUTLINE_ESTIMATE_CHARS = 3,400,000`（上限的 85%）時，改用純依大小切段、段長 ×`SECTION_GROWTH_FACTOR = 2` 重試，最多 24 次（`largeTextSplit`）。使用者自訂的計畫則在 `enforcingLargeTextRules` 以 `TextSplitTooLargeException` 拒絕，由既有的提問迴圈再問（最多 4 次）。
  5. 大檔禁止單一 unit：`largeTextSplit` 永遠回傳至少一個章節的計畫，且每章有上限；使用者選「整本一章」的計畫也會被每章上限切開。
  6. block 預算屬第 4 趟，留給 S4。
- 提問與編輯器：大檔的 `LocalTextSplitQuestion` 由 `rejectLargeText` 產生（`largeTextSplit` 加 `buildTextSplitQuestion`，內容只有起點與每章前後各一行，不具體化全文）；`detectorVersion` 帶 1001，所以編輯器產生的任何計畫（偵測、依大小、合併、改名）都標著大檔規則版本。依大小切段的選項改為 `largeTextSectionChoices(totalChars)`＝段長、2 倍、4 倍（每個至多約 8,000 段，而不是固定的 1 萬／2 萬／5 萬字元，那對 1 GB 文字會有 8 萬段）。使用者的答案先 `validateAgainst`（讀 PagedText），再 `enforcingLargeTextRules`。
- 大檔仍在規劃後以既有的「尚未支援」路徑拒絕（`largeTextNotYetSupported`），不發佈、不留 receipt、暫存檔在匯入結束時刪除（測試涵蓋）；S4 在 `rejectLargeText` 的最後一行接手，`largeTextSplit(text)` 與（有答案時）`enforcingLargeTextRules` 的結果就是它要發佈的計畫。

**測試**

- `LargeTextPlanTest`（12，commonTest）：上述 golden；舊規則計畫不變；有章名的大檔保有章名；段長函式的值；2,000 萬字元無章名文字（虛擬 `CharSequence`，不佔記憶體）的段數在 1,000 到 8,000 之間；200,001 個候選退成依大小切段而舊規則仍保留章名；9,000 章加長標題使 outline 估計過大而改用依大小重試；2,000 萬字元（60 MB）單章在段落邊界被切成 8 章以上、標題為「(2)」「(3)」、每章 ≤ 8 MiB；700 萬個表情符號（28 MB、無換行）在字元邊界切開且不切開代理對；`validateAgainst` 只對大檔規則接受行中起點；使用者計畫切分冪等並重編 PART 編號。
- `LocalLargeTextImportTest` 新增 2 個：大檔的切章提問與記憶體路徑的提問有相同的章節（只有 `detectorVersion` 與依大小的選項不同）；答案經檢查後才「尚未支援」，起點在文字之外的計畫被拒絕且不留暫存檔。
- iOS 模擬器：`./gradlew :data-content:iosSimulatorArm64Test --tests '*LargeTextPlanTest*' --tests '*PagedTextTest*' --tests '*TextOutline*' --tests '*TextSplitPlan*'` 通過。

**記憶體與時間（桌面 JVM 21、G1、`-Xmx96m`；`SHINSOU_PERF_LARGE=1 SHINSOU_PERF_LARGE_MIB=…`，`LargeTextDecodeMeasureTest.theLargeTextRulesCutTheDecodedTextInTheMemoryOfAPhone`；時間只含第 3 趟，不含合成來源與第 1、2 趟）**

| 文字（UTF-8，已解碼到暫存檔） | 情境 | 偵測加計畫 | 逐章量大小 | 章數 | 最長章 | 取樣峰值 |
|---|---|---|---|---|---|---|
| 512 MiB（1.81 億字元） | 很多章名 | 1.2 秒 | 0.6 秒 | 3,767 | 200,931 B | 83 MB |
| 同上 | 無章名 | 0.9 秒 | 0.6 秒 | 7,739 | 100,688 B | 80 MB |
| 同上 | 全文一章（約 515 MB） | 1.8 秒 | 0.6 秒 | 64 | 8,388,608 B | 83 MB |
| 1,024 MiB（3.63 億字元，UTF-16 暫存檔約 725 MB） | 很多章名 | 2.2 秒 | 1.2 秒 | 3,652 | 402,622 B | 86 MB |
| 同上 | 無章名 | 1.7 秒 | 1.2 秒 | 7,557 | 201,220 B | 81 MB |
| 同上 | 全文一章 | 3.8 秒 | 1.2 秒 | 128 | 8,388,608 B | 82 MB |

- 1 GiB 等級的無章名文字切出 7,557 段（≤ 8,000，≤ 10,000 的章數上限）；全文一章的 1 GiB 被再切成 128 章（每章恰為 8 MiB 上限）。取樣峰值包含尚未回收的垃圾，貼近 `-Xmx96m`，界線以成功為準；偵測本身只持有 `PagedText` 的 8 MiB 快取、候選清單與計畫。
- 「很多章名」的合成文字每 8 筆 record 一個章名，約 1.6 萬個章名，但輸出只有約 3,700 章：其餘被偵測器的既有規則（短章加低信心的修剪、連續性評分）濾掉，這是偵測器 v1 本來的行為。
- 300 MiB 單章再切：以 2,000 萬字元的虛擬文字在 CI 每次驗證，以 512 MiB 與 1 GiB 的全文一章在 `SHINSOU_PERF_LARGE=1` 下驗證。

**S3 驗證結果**

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：所有測試通過；第一次 detekt 抓到 `PagedText.indexOf` 與 `detectTextOutline` 的 `ReturnCount`，已改成單一出口後 `detektProduct` 通過（沒有新增 baseline 或 `@Suppress` 以外的豁免；`ChapterCutter.cutsOf` 有一個寫明理由的 `@Suppress("CyclomaticComplexMethod", "NestedBlockDepth")`）。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過（android 1067 → 1064、androidMainSourceSet 29 → 29、iosMainSourceSet 35 → 35）。
- `./gradlew :composeApp:linkDebugFrameworkIosArm64 --console=plain --no-watch-fs`：通過。

**留給 S4 的問題**

- 計畫的章節 `startUtf16` 可以不在行首（只有大檔、只有單行超過 8 MiB 的情況）；`TextAcquisitionService.acquireSplit` 的逐章讀取與 `splitPlan.validateAgainst(String)` 的呼叫端（`prepareResplit`、`stageRich` 等舊路徑）只處理 `String`，S4 的新路徑要用 `validateAgainst(PagedText)`。
- 全書 block 預算（§3.3 規則 6）與 `requireGraphFitsTheStore` 仍用 `drafts` 的 block 數估計；每章 8 MiB 的上限加 block 預算後，每章 manifest 的上限檢查要以預算為準。
- 大檔的書庫既有書判斷（`isUnsplitTitleKept`、`reusablePublication`）沒有在大檔路徑執行；S4 發佈前要補，且改用 `findOutline`／`findUnit`。
- 重新分章（S5b）對大檔書的 `TextSplitEditor` 提問要用同一組 `largeTextSectionChoices`；已發佈的計畫帶 1001，重新切時 `enforcingLargeTextRules` 會保留或升級它（`maxOf` 現有版本與目前版本）。
- 大檔計畫在提問與答案之間會重算一次偵測（約 1 到 4 秒，1 GiB）；若要省掉，可把 `LargeTextSplit` 放進 `LocalResolvedTextCache`。
- 「整本一章」在大檔上不是單一 unit（會被每章上限切開）；UI 的「不切章」選項對大檔的文案屬 S8。

#### S4 的結果（逐章發佈與續傳，2026-11-24）

**驗證的問題**

- **`ContentPublicationMutation` 會再次序列化 manifest：會。** 一本大書的 publication 帶著全部 manifest，commit 路徑對它做了：(1) `ContentCommitBatch` 建構時 `deepImmutableSnapshot()`：整份 `encodeToString` 成**一個 JSON 字串**再 `decodeFromString`（字串加 `JsonToStringWriter` 的陣列成長，約 manifest 本身的數倍）；(2) `contentCommitFingerprint` 把整份 publication `encodeToJsonElement` 成**一棵樹**再寫入 `CanonicalBuffer`（又倍增、`toByteArray` 再複製）；(3) SQL 每個 unit 一列各編碼一次（有界，需要）；另外 `attachments` 與 `publications` 各有一份深拷貝，加上 acquisition 結果本身共三份 manifest 物件。實測 `-Xmx96m` 下，S3 的「commit 路徑不改」在 64K block 預算下**OOM**（先在指紋、再在深拷貝、再在 journal 的 receipt 清單）。S4 的修正：指紋改成**逐 manifest 串流**（`PublicationWriter`：先算長度再寫，與舊演算法位元組完全相同，`ContentCommitFingerprintTest` 逐位元組比對 4 種 publication）；`ContentPublicationMutation.deepSnapshot()` 改成結構一次、manifest 逐個；`ContentCommitBatch` 新增 `snapshotGraph`（預設 true，只有大檔書的 `commitNew` 傳 false：圖是為這次 commit 做的、沒有別人持有，不再多複製兩份）。其餘 commit 行為與指紋不變。
- **feature-sync 是否上傳 body：沒有**（`feature-sync` 完全不碰 blob；`ContentBlobSyncJobMutation` 只有交易層寫入與 outbox discarder 清除，沒有消費者）。
- **TXT receipt 是否可重用：舊路徑不能**（`beginStage().seal()` 的 blob id 是 `nextBlobId()` 隨機，重匯入永遠是新 blob）；**大檔路徑可以**：章 blob 的 id 為 `LocalAcquisitionIdentityDeriver.blobId(target, 章的 logical path, digest, 大小, 媒體型別)`，決定性，發佈前先 `claimExistingVerified`，沒有才寫（`seal(expected)` 以預期的 `BlobRef` 封口）。receipt 本身是行程內的，中斷後不存在；durable 的是 blob。

**變更**

- `data-content/.../acquisition/LargeTextAcquisition.kt`（新）：`LargeTextPublisher`（`TextAcquisitionService.acquireLargeSplit`）、`LargeTextAcquisitionMetadata`（含 `publishedChapters`／`reusedChapters`）、`largeBlockCap`、`largeBlockRanges`。第 4a 輪逐章讀出（`CharSequence`／`PagedText.substring`）算 UTF-8 大小、SHA-256、seed、block 數，只留 `Draft`（小型記錄）；接著 `requireGraphFitsTheStore`（outline 精確編碼，manifest 以 block 數估計）與**一次** `authorizeOfflineStore`（總位元組），之後才寫第一個 blob；第 4b 輪再讀每章、做 blocks、claim 或串流發佈、組出 unit。失敗或取消只放掉 receipt（`releasePendingReceipts`），blob 留給下一次匯入。任一時刻只持有一章的文字與一章的 blocks。
- **規則 6（block 預算，`LargeTextRules.BLOCK_BUDGET = 65_536`，併入 `LARGE_TEXT_RULES_VERSION = 1`，凍結）**：每章 block 上限 = `max(1, 65536 × 章字元數 ÷ 全書字元數)`，不超過 `MAX_STORABLE_TEXT_BLOCKS`；段落多於上限就用 `mergedBlockRanges` 合併；**章內標題不切 block**（傳空清單：大檔章內的假標題多於上限時，舊函式會丟 `Text contains more chapters…`；章本身已是 unit）。全書 block 約 6.5 萬以內（取樣：7,281 章的 2 GiB 與 8,025 章的 1.5 GiB 都在上限內）。
- `TextSplitPlan.largeImportId`：大檔書的 import id 一律帶計畫（`<base>#split-v1:<digest>`），即使只有一章（只有降低門檻的測試會發生；一章的計畫用 `splitImportId` 會回到檔案本身的 id，與記憶體路徑的單 unit 書衝突）。
- `TextAcquisitionService.kt`：私有的 `paragraphRanges`／`mergedBlockRanges`／`utf8ByteSize`／`sha256Hex`／`forEachUtf8Chunk` 等改 `internal` 供新檔使用，舊路徑邏輯未動。
- `feature-reader`：`LocalLargeText.kt` 的 `rejectLargeText` 換成 `prepareLargeText`（→ `importLargeText`、`largePlan`、`stageLargeText`）：提問（`LocalTextSplitChoiceRequired`，在寫入前）、使用者計畫經 `validateAgainst(PagedText)` 與 `enforcingLargeTextRules`、`isUnsplitTitleKept`、`committedTitle`（`LocalCommittedTitles.kt`：只讀 outline 加逐 unit 的 `readUnit`，不再 `find()` 解碼整本；`keepCommitted` 同）、權利授權、`preparedCommit`。`legacyProjectionCandidates` 改逐 unit 讀。`LocalResolvedTextCache` 的生命週期不變：發佈在 `prepare` 之內完成，commit 只用記憶體中的 manifest。`readDocument`（`DocumentRead.kt`）從 `prepare` 抽出（detekt 複雜度）。
- **單一 unit 的 `acquire` 對大檔仍禁止**：大檔永遠走 `acquireLargeSplit`（每章 ≤ 8 MiB、至少一章的計畫）；`LargeTextPublisher` 拒絕任何章超過 8 MiB 的計畫。
- `LocalStoredTexts.read`／`hasRichUnit` 對大檔書（計畫帶大檔規則版本）直接回傳 null／false：維護流程（重新分章等）在 S5b 之前不對大檔書開放，也不會把整本串成 `StringBuilder` 而 OOM。（S5b（TXT 部分）已移除 `read` 的這道守門，改為串流讀取；`hasRichUnit` 對大檔書仍為 false，因為大檔書沒有版面。）

**取消與續傳（測試證明）**

- 取消（`CancellationException`）：receipt 全部放掉（`pendingReceiptCount == 0`）、沒有 stage、暫存目錄為空、沒有書；已發佈的 blob 留在 store。
- 再次匯入同一檔案：第 1–3 趟重做（唯讀或寫暫存），第 4b 輪對已存在的章 `claimExistingVerified`，只補缺的章；blob 總數等於章數（沒有重複），結果的 publication 與「從未中斷」的匯入完全相同（`LargeTextAcquisitionTest.anInterruptedImportIsContinuedNotStartedOver`，commonTest，iOS 也跑）。
- 行程被殺：`LocalLargeTextPublishTest.anImportThatWasKilledPartwayIsContinuedByTheNextRunOfTheApp` 在中途取消後關閉資料庫、以同一目錄開新的 foundation（receipt 不存在、blob 在磁碟上），重新匯入只寫缺的檔案（blob 檔案數驗證）。
- 孤兒：`recoverOrphanedBlobs` 第一輪發現（`discoveredCount = 8`），第二輪移除，blob 檔案清空。
- 其他匯入的 blob id 不同（id 含完整 import id，即檔案加計畫），所以不會借用別本書的章。

**測試**

- `data-content`：`LargeTextAcquisitionTest`（9，commonTest）、`ContentCommitFingerprintTest`（4，commonTest）；以上在 iOS 模擬器也通過。
- `feature-reader`：`LocalLargeTextPublishTest`（含閱讀位置：每個 block 的 locator 可還原、`locatorForOffset`、同章重開 block id 相同）；`LocalLargeTextImportTest` 的 S2／S3「尚未支援」改為真的匯入並檢查章節接起來等於 canonical 文字、暫存檔為空、選定的編碼、使用者計畫；既有「64 MiB 以下走舊路徑且書相同」測試（五個門檻）保持通過。
- `LargeTextImportAcceptanceTest`（`SHINSOU_PERF_LARGE=1`，預設小檔每次 CI 跑）：經 `LocalContentManager` 匯入（像 App 一樣回答分章提問），再用只持有一個 unit 的方式開第一章、中間一章、最後一章。

**記憶體與時間（桌面 JVM 21、G1、SSD，`-Xmx96m`；含合成來源產生；peak 為取樣值，含未回收垃圾）**

| 文字 | 結果 | 匯入耗時（第 1–4 趟加 commit） | 取樣峰值 | 章數 | blob 目錄 |
|---|---|---|---|---|---|
| 2,048 MiB GB18030、無章名、CRLF | 成功 | 93.5 秒 | 95 MB | 7,281 | 3,035 MB |
| 1,536 MiB UTF-8、約 8,000 章 | 成功 | 64.2 秒 | 95 MB | 8,025 | 1,536 MB |
| 256 MiB GB18030／UTF-8（同規則） | `-Xmx96m` 成功（29–44 秒）；`-Xmx72m` GB18030 成功、UTF-8（8,192 章）OOM | | | 7,843／8,192 | |

- 開章（第一、中間、最後；單章 11 萬至 19 萬字元）在 `-Xmx96m` 下 133–186 毫秒。
- `-Xmx96m` 的餘裕不大（72m 時 8,192 章的 UTF-8 失敗）：commit 一次持有全書的 manifest（約 6.5 萬 block、約 8,000 個 manifest，圖本身約 30 MB），這是 S4 沿用「commit 一個 batch」的代價。
- 磁碟峰值以 2 GiB GBK 為例：暫存檔約 2.1 GB、章 blob 約 3.0 GB，合計約 5 GB；完成後暫存檔刪除。

**驗證**

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：detekt 與所有測試通過，僅 `feature-sync` 的 `SyncV3KindSwitchTest.anOlderServerRefusingPackagesDoesNotWedgeTheOtherRecords`（`SQLITE_BUSY`，平行負載的計時型）與 `ui-reader` 的 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist` 在整批執行時偶爾失敗，單獨重跑皆通過。detekt 第一次抓到 `ReturnCount`、`LargeClass`（`LocalTypedContentController` 把 committed-title 邏輯移到 `LocalCommittedTitles`、讀檔移到 `readDocument`）、`TooGenericExceptionCaught`、`LongParameterList` 等，已改寫，沒有新增 baseline。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過（android 1067 → 1064、androidMainSourceSet 29 → 29、iosMainSourceSet 35 → 35）。
- iOS：`:data-content:iosSimulatorArm64Test --tests '*LargeTextAcquisitionTest*' --tests '*ContentCommitFingerprintTest*'` 通過；`:composeApp:linkDebugFrameworkIosArm64` 通過。

**留給 S5 以後的問題**

- 單章最壞情況（8 MiB 的 ASCII、每行一個字元）在 `-Xmx96m` 下 `textLines`／`paragraphRanges` 的物件數可能超過堆；合成與一般文字的章都在 20 萬字元以內，沒有測到。S8 可考慮對極端單行密度的章在 block 預算之外再限制行數。**（S5 已量測並修正：確實 OOM，改為不建段落清單，見 S5。）**
- commit 的記憶體仍與書的章數、block 數成正比（約 30 MB 的 manifest 圖）；若 S5 以後要放寬 block 預算或章數，需改成 commit 逐筆讀 manifest。
- 大檔書的維護流程（重新分章、備份的 body 省略提示）仍屬 S5b／S8；`LocalStoredTexts.read` 目前對大檔書回傳 null，UI 端「重新分章」對它不可用。**（重新分章已由 S5b（TXT 部分）完成；備份提示仍屬 S8。）**
- 取消回應：第 4a、4b 輪每個 chunk 都有 checkpoint，但進度 callback（`acquireLargeSplit` 的 `progress`）還沒有人接 UI（S8）。
- 續傳時 `claimExistingVerified` 會重新驗證已存在的 blob（讀一次，約為檔案大小）；5 GB 級的續傳還要多讀一遍 blob。
- 空間事前檢查：S4 只檢查第 2 趟的暫存檔；章 blob（約 1–1.5 倍檔案）尚未併入事前檢查（§3.11，S8）。**（S5 已併入，見 S5。）**
- 「由 `purgeLocalPublicationBodies` 清掉 body 的書再匯入同一檔」在舊路徑就會失敗（`prepareCopies` 要求殘留 manifest），大檔路徑繼承同一行為，不屬 S4。

#### S5 的結果（Blob 上限與讀取稽核，2026-11-24）

**變更**

- `ContentBlobStore`（`data-content/.../blob/ContentBlobStore.kt`）：`read(ref)` 的上限固定為 `MAX_IN_MEMORY_BLOB_READ_BYTES` = 64 MiB（也就是過去任何 store 的 blob 上限，所以舊行為逐位元組不變）；新增 `readBounded(ref, maxBytes)`（超過丟 `ContentBlobStoreException.ReadBoundExceeded`，**在開檔之前**，並以參照宣告的大小一次配置剛好大小的緩衝區，不再有「chunk 清單加整份複製」的 2 倍峰值）與 `readWithin(ref, maxBytes)`（呼叫端用的版本，≤ 64 MiB 時仍經 `read`，所以包裝 store 的測試替身看得到）；`verify(ref)` 改成**串流雜湊**（任何大小，不再先整份讀入）。
- 正式 store 上限：`SqlDriverContentBlobStore` 有 blob 目錄時預設 `FILE_BACKED_MAXIMUM_BLOB_SIZE_BYTES` = 1 TiB（只是擋住損壞參照的宣稱，實際由磁碟決定），沒有 blob 目錄（body 在 SQLite 欄位）仍是 64 MiB；`InMemoryContentBlobStore` 不再在建構時要求 ≤ Int，改為「只有純記憶體的 stage 受 `ByteArray` 大小限制」（有檔案的 stage 本來就是 `Long`）。
- **隱性依賴（稽核時發現）**：`EpubAcquisitionService.prepare` 用 `blobStore.maximumBlobSizeBytes` 當作「EPUB 封存檔與每個 entry 的上限」，所以調高 store 上限會讓 64 到 512 MiB 的 EPUB 走「整份讀進記憶體」的舊路徑而 OOM。改為 `EpubAcquisitionPolicy.maximumBodyBytes`（預設 64 MiB，`DEFAULT_MAXIMUM_EPUB_BODY_BYTES`），EPUB 在 S6 以前維持 64 MiB，S6 串流化之後再放寬。
- **commit 路徑**（S5b 的大檔重新分章撞到）：`ContentCommitValidator.validateRightsGrants` 對**書庫裡每一本書**呼叫 `findPublication` 才檢查權利授權，commit 的記憶體隨書庫的單元總數成長（書庫已有一本 8,025 章的書時，再 commit 另一本在 `-Xmx96m` 下 OOM）。改為只查授權所指的那一本（batch 內的優先，否則查已存的那一本）；檢查規則不變。
- 消費者的上限一律明確（見下表）；`LocalReadBounds`（`textUnitBytes`、`epubBytes`）讓測試把上限降到小數字，證明超過上限的 body 被受控地拒絕。
- 空間事前檢查（S4 的開放問題）：`LargeTextWork.decode` 的檢查從 `字元數 × 2`（暫存檔）改為 `largeTextDiskBytes` = `字元數 × 2 + canonical UTF-8 位元組數`（章節 blob 合計），3 GiB GBK 的實測 blob 目錄為 4,552 MB（約 1.5 倍檔案），與估計一致。
- 單章最壞情況（S4 的開放問題）：`largeBlockRanges` 不再先建出全部段落的 `TextRange` 清單，改為「先數段落、再走一遍只記下每個 block 的起訖」，輸出與原本逐位元組相同（`LargeBlockRangesTest` 以原本的 `paragraphRanges` 加 `mergedBlockRanges` 做差分：邊界案例、400 份隨機文字 × 8 種上限、1 到 40 段 × 1 到 45 的上限全組合）。

**呼叫端稽核（`ContentBlobStore.read()`／`verify()`／`openRead()` 的全部呼叫端）**

| 呼叫端 | 讀法 | 上限 | 超過時 |
|---|---|---|---|
| `ContentBlobStore.read()`（預設實作） | 整份 | 64 MiB | `ReadBoundExceeded`（`IllegalArgumentException` 的子類），不開檔 |
| `ContentBlobStore.verify()` | **串流雜湊** | 無 | 任何大小都可以驗證 |
| `LocalTypedContentLoader.load`（閱讀器開一章，`:77`） | `readLocalBody` | 64 MiB／單元（大檔書每章 ≤ 8 MiB） | `LocalContentUnavailableException`（「…too large to open here」），閱讀器的既有不可用畫面 |
| `LocalTypedContentLoader.readRichLayout`（`:121`） | `readWithin` | 8 MiB（`MAX_LAYOUT_BYTES`） | `IllegalArgumentException`，既有的 catch 記錄後以純文字顯示 |
| `LocalStoredTexts.readInMemory`（小書合併，`readUnitText`） | `readLocalBody` | 64 MiB／單元，合併後 ≤ 64 Mi 字元 | `LocalContentUnavailableException`；大檔書不走這條（改串流） |
| `LocalStoredTexts.readStreamed`（S5b 新增） | `openRead` 以 256 KiB 串流 | 無（磁碟） | — |
| `LocalStoredEpubs.readArchive`（`:140`） | `readLocalBody` | 64 MiB | `LocalContentUnavailableException`；EPUB 維護流程對大檔書保持關閉，見 S5b（EPUB 部分） |
| `LocalStoredEpubs` 逐資源讀取（`:266`） | `readLocalBody` | 64 MiB／資源 | 同上 |
| `FoundationFullTextIndexReconciler.readCancellable`（`:382`／`:423`） | `openRead` 整份（可取消） | 64 MiB（`MAX_SEARCH_BODY_BYTES`） | `ReadBoundExceeded`，由既有的 `catch (Throwable)` 記錄、清掉該單元的舊索引列，不影響其他單元 |
| `ImageRenderPageFactory.load`（`ImageSequenceRenderer.kt:41`） | `readWithin` | 64 MiB／頁 | `ReadBoundExceeded`（`IllegalArgumentException`），不開檔 |
| `TextImagePageFactory.load`（`TextImageRenderer.kt:36`） | `readWithin` | 32 MiB（原本就有 `require`） | `IllegalArgumentException`，不開檔 |
| `EpubSemanticDocument` 資源讀取（`:497`）與 `readSemanticBodyCancellable`（`:533`） | `readWithin`／`openRead` 整份 | 16 MiB（`MAX_EPUB_SEMANTIC_XHTML_BYTES`） | `require` 與 `ReadBoundExceeded`；原本的 `Int.MAX`／store 上限檢查改為這個明確上限 |
| `EpubRenderer.readExactForRenderer`（`:1002`） | `openRead` 整份 | 呼叫端傳入的 `maximumBytes: Int` | 原本的 `require` |
| `ExtensionContentConsumerV2`（`:655`） | `readWithin` | 64 MiB | `IllegalArgumentException` |
| `PortableContentBackupV2`（`:395`、`:742`）、`LocalPublicationBodies`（`:241`） | `openRead` 串流（`Long`） | 無 | — |
| `AppPrivateContentBlobFiles.verify`／`SqlDriverContentBlobDurability.verifyPayload`／`claimExistingVerified` | 串流雜湊 | 無 | — |
| `AppPrivateContentBlobFiles.read`、`readPayload`（內部） | 整份 | 只在 inline（SQLite 欄位，≤ 64 MiB）或「記憶體 stage 的重複檢查」使用，有檔案的 store 不會走到 | — |
| `EpubAcquisitionService.prepare`（隱性依賴，見上） | 以 store 上限當 EPUB 上限 | 改為 `policy.maximumBodyBytes` 64 MiB | `EpubAcquisitionException.InvalidArchive` |

**契約測試**

- `BlobReadBoundTest`（data-content，5）：參照宣稱 64 MiB+1、2 GiB+1、3 GiB、1 TiB 的 body，`read` 與 `readBounded` 都在開檔前丟 `ReadBoundExceeded`（store 一開檔就失敗，證明沒碰 body）；上限是呼叫端的，超過 Int 的上限是錯誤；範圍內整份讀出；`verify` 串流、缺少的 body 為 false；沒有檔案的 store 的記憶體 stage 仍受 `ByteArray` 限制。
- `FileBackedLargeBlobTest`（data-content desktop，3）：有檔案的 store 預設上限 1 TiB（可宣告 3 GiB 的 stage）、無檔案為 64 MiB；`SHINSOU_PERF_LARGE=1` 時寫入真實的 2,049 MiB blob，在 `-Xmx64m` 下 `verify` 為 true、`read`／`readBounded(Int.MAX)` 丟 `ReadBoundExceeded`、`openRead` 串流第一塊（10 秒）。
- `SearchBodyBoundTest`（data-content，2）、`OversizedBlobReadersTest`（feature-reader，3：文字內圖片、圖片序列的頁、`readWithin`）：宣稱 3 GiB 的 body，被受控拒絕，store 沒有被開啟或讀取。
- `LocalLargeTextResplitTest.aTextUnitOverTheBoundOfAReaderIsUnavailable…` 與 `aBookTooLargeToJoin…`：`LocalReadBounds` 降到 64／128 位元組，`load` 與 `storedTexts.read` 丟 `LocalContentUnavailableException`（含「too large」），範圍內正常讀出；大檔書的串流讀取不受這個上限影響。
- `LargeBlockRangesTest`（4）：block 範圍與舊實作逐位元組相同。

**記憶體與時間（桌面 JVM 21、G1、SSD；`SHINSOU_PERF_LARGE=1`，`LargeTextMaintenanceAcceptanceTest`；取樣峰值含未回收垃圾）**

| 驗收 | 結果 |
|---|---|
| 3,072 MiB GBK 無章名（7,111 章，CRLF）在 `-Xmx96m` 匯入 | 成功，154 秒，取樣峰值 94 MB，blob 目錄 4,552 MB |
| 同一本書換新的 JVM，`-Xmx64m` 開啟第一章、中間一章、最後一章與 30 個隨機章（33 章） | 成功，9.1 秒（約 275 毫秒／章，含 blob 完整驗證），取樣峰值 62 MB，最長 296,960 字元 |
| 2,049 MiB 的單一 blob，`-Xmx64m`：寫入、`verify`、`read` 被拒、`openRead` 串流 | 成功，10 秒 |
| 單章最壞情況（8 MiB 的 ASCII，每行一個字元等 5 種），`-Xmx96m` | 全部成功，每章 0.2–0.7 秒，取樣峰值 83–86 MB（最壞的是「每段一個漢字」的 35,697 個 block 與「空白行加空白字元行」）；`-Xmx64m` 也成功（取樣峰值 55–59 MB）。舊的 `paragraphRanges` 在 `-Xmx96m` 對 280 萬段的 8 MiB 章 **OOM**（以臨時測試量測，測試已移除），所以這個修正是必要的，不需要再收緊每章的 block 預算 |


#### S5b（TXT 部分）的結果（大檔書的維護流程串流版，2026-11-24）

**變更**

- `data-content/.../acquisition/StreamedCanonicalText.kt`（新）：`StreamedCanonicalTextWriter` 把一本書各 unit 的 canonical UTF-8 body 依序以 256 KiB 為單位串流解碼（嚴格 UTF-8，單元結尾被切開的序列是錯誤，不由下一個單元補完）、寫成暫存檔的 UTF-16LE（`PagedText` 的格式），同時對**原始 UTF-8 位元組**做增量 SHA-256；`finish()` 回傳 `StreamedCanonicalText`（`text: PagedText`、字元數、UTF-8 位元組數、`sha256Hex`）。記憶體只有一個 chunk 與一個解碼緩衝區，與書的大小無關。
- `LocalStoredText`：`text` 改為 `CharSequence`（小書仍是 `String`，大書是 `PagedText`），新增 `isLarge`、`canonicalSha256Hex`（串流算出的值，或小書的 `Sha256.hex`）、`baseImportId`（= `baseImportIdOfTextDigest(canonicalSha256Hex)`，與 `baseImportIdOfText(text)` 同值）、`inMemoryText`（大書丟 `LocalContentUnavailableException`）與 `close()`（刪除暫存檔）。
- `LocalStoredTexts.read`：**移除 S4 的守門**（大檔書回傳 null）。以 outline 判斷（計畫帶大檔規則版本）：大檔書走 `readStreamed`（逐 unit 以 `readUnit` 讀 manifest，不再 `find()` 整本；先以 `largeTextDiskBytes` 檢查磁碟；逐 unit 在 `DISPLAY` 權利閘門內串流；字元數與 manifest 核對；`requireUnitsMatchPlan`）；其餘仍是原本的 `StringBuilder` 合併（行為不變，另加「合併後不得超過 64 Mi 字元」的防線）。新增 `readInMemory`（大檔書回傳 null）。
- `LocalTextResplitter`：`storedTextOf`／`resplit` 負責關閉暫存檔；大書的方案先 `validateAgainst(PagedText)` 再 `enforcingLargeTextRules`（超過 8 MiB 的章被再切，章數或 outline 過大是 `TextSplitTooLargeException`，寫入之前）；`isUnchanged` 以 `resplitPublicationKey(source, plan)`（大書用 `largeImportId`）；`NewTextLayout` 與狀態換算吃 `CharSequence`；`NavigationCache` 把 `PlainTextNavigation`（持有章文字）限制為最近 4 章，避免數千則註解各自留住一章文字。
- `LocalTypedContentController.prepareResplit`：大書走 `prepareLargeResplit`，與 S4 的匯入共用 `stageLargeChapters`（`acquireLargeSplit`：4a／4b 兩輪、receipt 重用、取消）；書名沿用舊書。
- `LocalTextLibrary.splitQuestion`：大書以 `largeTextSplit`（候選上限、依大小切段的規則）偵測，已存的計畫（帶 1001）當作目前的切法，選項為 `largeTextSectionChoices`；問題建好後暫存檔就關閉。
- `LocalTextMigration.convert`：大書不轉換（`needsConversion` 本來就為假，這裡再加一道防線並關閉暫存檔）。
- `LocalEpubRichUpgrader`、`LocalRichEpubReverter`（EPUB 衍生的文字）改用 `readInMemory`，**仍對大檔書關閉**：EPUB 維護流程的串流版屬 S5b（EPUB 部分），在 S6、S7 之後。
- 「`LocalStoredTexts.read` 對大檔書回傳 null」這個 S4 的守門已不存在；選單對大檔書照常開放（`canResplit` 本來就沒有排除）。

**語義不變的證明**

- `LocalLargeTextResplitTest.aLargeTextIsCutAgainAsASmallOneIsWithItsReadingStateCarriedOver`：同一本書（24 章加序文）分別以真實上限（記憶體路徑）與降低的上限（大檔路徑）匯入，設定相同的狀態（章 1–6 已讀、章 3 書籤、章 9 內的閱讀位置、章 12 內的一則註解、一則跨越新切點的註解），以相同的方案重新分章；兩邊的 `LocalResplitResult`（章數、位置對應數、已讀數、書籤數、註解移動數與未移動數）、每章的已讀與書籤旗標、位置所在的章與絕對位移、註解移到的章與絕對位移、跨界的註解仍留在舊書、章名、接起來的全文、舊書離開書庫**完全相同**，且絕對值與原書一致（位置在 `內文 9-2`、註解在 `內文 12-3`）。
- 串流雜湊與整份雜湊：`theStreamedDigestIsTheDigestOfTheWholeTextAndTheIdOfTheSmallBook` 同一份 canonical 文字分別存成記憶體書與大檔書，`baseImportId` 相同且等於 `baseImportIdOfText(text)` 與 `local-plain_text:sha256:<檔案 SHA-256>`；`StreamedCanonicalTextTest`（data-content，4，iOS 也跑）以 1 到 100 萬位元組的各種 chunk 切法（包含切在 4 位元組字元中間）證明全文、字元數、UTF-8 大小與 `Sha256.hex(whole)` 相同，並證明非嚴格 UTF-8 與單元結尾被切開的序列被拒絕、取消檢查點每個 chunk 都呼叫。
- 其餘：同一方案再切一次為 `changed = false` 且不寫任何東西；新書仍是大檔書（計畫帶大檔規則版本，id = `largeImportId(文字摘要)`，檔案 id 與 UTF-8 檔的摘要相同）；不合文字的方案以 `LocalContentImportException` 拒絕且不留暫存檔；舊書離開書庫之前失敗，註解還給舊書，下次執行完成；問題含大檔的依大小選項與目前的切法。

**記憶體與時間（桌面 JVM 21、G1、SSD、`SHINSOU_PERF_LARGE=1`、`-Xmx96m`；`LargeTextMaintenanceAcceptanceTest.aLargeTextIsCutAgainInTheMemoryOfAPhone`）**

| 步驟（1,536 MiB UTF-8，8,025 章） | 耗時 | 取樣峰值 |
|---|---|---|
| 匯入（S4 的路徑） | 77.7 秒 | — |
| 切章提問（把書串流讀回暫存檔、用大檔規則偵測；`localTextSplitQuestion`） | 27.1 秒 | 92 MB |
| 重新分章（依大小的第二個選項，3,553 章；讀回暫存檔、4a／4b 兩輪、commit、狀態換算、舊書離開） | 50.5 秒 | 91 MB |
| 新書串流重新讀回並算整本摘要 | 14.4 秒 | 94 MB |

- 新書的整本摘要等於檔案本身的 SHA-256（`expectedDigest`）；閱讀位置的絕對位移與舊書相同（`progressMapped = 1`），前一半的章被標為已讀（888 章），暫存目錄為空，舊書不在書庫。
- 第一次執行在 `-Xmx96m` 於 commit 的 `validateRightsGrants` **OOM**：那裡對書庫裡每一本書呼叫 `findPublication` 再找授權對應的 acquisition，書庫已有一本 8,025 章的書時，再 commit 一本就超過 heap。修正見 S5（只查授權所指的那一本）。這個問題與重新分章無關，任何「書庫已有大書時再匯入第二本」都會遇到。
- 磁碟峰值（1.5 GiB UTF-8 中文）：暫存檔約 `字元數 × 2`（約 1 GB）加新書章 blob（約 1.5 GB），舊書的 blob 在舊書離開書庫後才由 `deleteUnreferencedNow`／recovery 回收，所以峰值約為檔案的 2.7 倍；事前檢查只算新增的暫存檔與新書 blob（舊書的 blob 已在磁碟上）。


#### S5／S5b（TXT）驗證結果（2026-11-24）

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：通過（exit 0，3 分 29 秒；`desktopTest` 2,868 個測試、3 個略過、0 失敗，`testDebugUnitTest` 1,832 個、0 失敗；沒有需要單獨重跑的計時型測試失敗）。第一次執行 detekt 抓到 `LongParameterList`（`LocalStoredText`、`LocalTypedContentController`，兩者各加 `@Suppress` 並寫明理由）、`SwallowedException`、`LoopWithTooManyJumpStatements`、`ThrowsCount`（`readBounded` 與 `readCancellable` 拆成 `requireReadableWithin`、`readExactly`、`fillCancellable`），已改寫；第一次的測試執行有一個測試失敗（`aTextUnitOverTheBoundOfAReaderIsUnavailable…` 的上限 128 位元組大於序文那一章），降為 32 位元組後通過。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過，baseline 減少（unique 1218 → 1214、desktop 1134 → 1130、android 1067 → 1063；androidMainSourceSet 29 → 29、iosMainSourceSet 35 → 35；少的是 `ContentBlobStore.read` 的 `ThrowsCount`，已從 `config/detekt/data-content/baseline-common.xml` 移除）。
- iOS 模擬器：`:data-content:iosSimulatorArm64Test`（`StreamedCanonicalTextTest` 4、`LargeBlockRangesTest` 4、`BlobReadBoundTest` 5、`SearchBodyBoundTest` 2、`LargeTextAcquisitionTest` 9、`ContentBlobStoreContractTest` 9）與 `:feature-reader:iosSimulatorArm64Test`（`OversizedBlobReadersTest` 3、`TextImageRendererTest` 3、`ImageSequenceRendererTest` 3）：全部通過。
- `./gradlew :composeApp:linkDebugFrameworkIosArm64 --console=plain --no-watch-fs`：通過（1 分 51 秒）。
- 大檔驗收（`SHINSOU_PERF_LARGE=1`）：見 S5 與 S5b 的表。

**留給 S6 以後的問題**

- **EPUB 的 64 MiB 上限還在**：`EpubAcquisitionPolicy.maximumBodyBytes`（`DEFAULT_MAXIMUM_EPUB_BODY_BYTES`）、`LocalReadBounds.epubBytes`（`MAX_LOCAL_EPUB_READ_BYTES`）與 `LocalStoredEpubs.readArchive` 的整份讀取，必須隨 S6 的串流 inflate、串流發佈一起放寬；S6 新增的任何整份讀取都要用 `readWithin`／`readBounded` 並寫進本文的稽核表，不得直接 `read()`。**（S6 已處理：`maximumBodyBytes` 預設 1 TiB，封存檔以 `openArchive` 的 lease 位移讀取，`LocalReadBounds.epubBytes` 只剩富文字讀單一 resource；S6 沒有新增任何整份 `read()`。）**
- **`openRead` 每次都完整驗證 blob**：檔案型 store 的 `openRead`（以及 `claimExistingVerified`）先把整個 blob 做 SHA-256 才給 lease。章節 blob ≤ 8 MiB 時成本可忽略（開一章約 275 毫秒），但 S6 的 3 GB 封存檔 blob、S5b（EPUB 部分）把封存檔 blob 當 `EpubArchiveSource` 隨機讀取時，每次讀一個 entry 都會重算 3 GB。需要「驗證一次、之後在同一個 lease 內隨機讀取」的路徑（例如 `openRandomAccess(ref)`：開啟時驗證一次，之後以位移讀取）。**（S6 已處理：`ContentBlobStore.openRandomAccess`，開啟時透過同一個 `FileHandle` 驗證一次，之後以位移讀取。）**
- **EPUB 維護流程（S5b EPUB 部分）仍關閉**：`LocalEpubRichUpgrader`、`LocalRichEpubReverter`、`LocalEpubRichConverter`、`LocalEpubResplitter` 讀的是 64 MiB 以下的 EPUB 與其文字；超過上限會得到 `LocalContentUnavailableException`。大檔 EPUB 要等 S6（封存檔層）與 S7（富文字暫存檔）才有，屆時在 S7 之後實作串流版。
- **commit 路徑的記憶體仍與書的章數成正比**（S4 已記錄，約 30 MB 的 manifest 圖）；S5b 又發現並修掉一處與書庫大小成正比的掃描（`validateRightsGrants`）。S6 以後新增的 commit 驗證不得再對「書庫全部書」做事。
- **切章提問與重新分章各自把書串流讀一遍**（約 27 秒加 50 秒，1.5 GiB）：提問建好後暫存檔就關閉，使用者回答後 `resplit` 再讀一遍並重新偵測；若要省掉，可把 `LargeTextSplit` 與暫存檔留在一個 session 內，屬 S8 的進度與取消 UI 一併處理（`readStreamed` 與 `acquireLargeSplit` 已在每個 chunk 呼叫取消檢查點，進度 callback 還沒有人接）。
- **磁碟峰值**：重新分章期間舊書、暫存檔與新書的章 blob 同時在磁碟上（1.5 GiB UTF-8 中文約檔案的 2.7 倍）；舊書的 blob 在舊書離開書庫後才回收。事前檢查只算新增的部分。
- **訊息仍是英文**：`ReadBoundExceeded`、`LocalContentUnavailableException`（「too large to open here」等）、空間不足，S8 一併在地化。
- **`PagedText` 的單一擁有者假設**：`LocalStoredText.text` 在 `withContext(dispatcher)` 之間循序使用，沒有並行存取；S8 若把進度與取消改成並行讀取，要重新檢查。
- 舊版 App 讀不到大檔書的重新分章結果以外的任何新資料：重新分章產生的書與匯入的大檔書格式相同（計畫帶 1001），沒有新欄位。

#### S6 的結果（EPUB 封存檔層，2026-11-25）

**變更**

- `data-content/.../acquisition/`（新檔）：
  - `RawInflater.kt`：`expect class RawInflater`（`setInput`／`inflate`／`isFinished`／`needsInput`／`remainingInput`／`close`）。JVM actual（`RawInflater.jvm.kt`）是 `java.util.zip.Inflater(nowrap = true)`；iOS actual（`RawInflater.ios.kt`）把原本一次吃完的 `z_stream` 迴圈改成逐次呼叫：`z_stream` 配置在 `nativeHeap`，壓縮輸入複製進 native 緩衝區（zlib 在呼叫之間持有輸入指標，Kotlin 陣列可能被搬動），輸出只在該次呼叫內釘住。惡意串流（保留區塊型別、LEN／NLEN 不符、距離超過起點、需要字典、被截斷）一律是 `IllegalArgumentException`，不會無窮迴圈或寫出界。
  - `Crc32.kt`：增量 CRC-32（`update` 任意切法）。
  - `ZipArchiveReader.kt`：ZIP 與 ZIP64 的容器層（原本在 `EpubArchive.kt`，改寫並拆出）：EOCD、EOCD64 locator 與 record、central record 與 extra field 0x0001、local header、entry 資料範圍、重疊檢查、串流展開（`expandZipEntry`）。每個對惡意封存檔的檢查都是一行 `requireArchive(條件) { 訊息 }`。
  - `blob/RandomAccessBlob.kt`：`RandomAccessBlobReadLease`（`byteSize`、`readAt(offset, byteCount)`）與其內部型別。
- `EpubArchive.kt`：
  - `EpubArchiveEntry` 改為串流 entry：不持有 body，每次讀取（`expand`、`bytesWithin(maximum)`、`sha256Hex()`）從封存檔重新 inflate，並在展開結束時核對宣告大小與 CRC-32。第一次完整展開順便算出 SHA-256 並**記住**（64 字元），所以 digest 那一趟就是驗證。`unsafeBytes()` 移除：所有整份讀取都帶明確上限（`bytesWithin`），超過直接 `InvalidArchive`，不讀。相容用的 `EpubArchiveEntry(path, bytes, compressedSize)` 仍持有有界 body（測試與外掛用）。
  - `BoundedEpubArchiveExtractor.extract` **不再展開任何 entry**：只讀 central directory（ZIP64 見下）與每個檔案 entry 的 local header，驗證後回傳串流 entry。驗證（CRC、大小）合併進 prepare 的 digest 那一趟（過去 extract 展開一次驗證、prepare 再展開一次算 digest、publish 再展開一次，共 3 次）。
  - `EpubArchiveLimits` 全為 `Long`（不再要求 ≤ `Int.MAX_VALUE`）；預設：封存檔與單一 entry 與壓縮後 entry 256 GiB、展開總量 512 GiB、entry 數 100,000（manifest 的上限）、壓縮比 200、XML 4 MiB（解析整份的 OPF、nav、NCX、container）、central directory 8 MiB（`maximumCentralDirectoryBytes`：記錄在整個匯入期間都在記憶體，單一名稱可達 4,096 字元，所以只限 entry 數不足以限制記憶體）。
  - `EpubAcquisitionPolicy.maximumBodyBytes` 預設 1 TiB（`DEFAULT_MAXIMUM_EPUB_BODY_BYTES`，再與 blob store 自己的上限取小：沒有 blob 目錄的 store 仍是 64 MiB，大 EPUB 在那裡以原訊息拒絕）；新增 `legacyBodyBytes`（`LEGACY_EPUB_BODY_BYTES` = 64 MiB，測試可降低）：EPUB 的封存檔與每個展開後 entry 都在其內、且**全部 entry 展開後合計不超過其 8 倍（512 MiB，舊 extractor 的總量上限，`legacyExpandedBytes`）**時走舊行為（富文字、文字轉換），否則只提供 EPUB 版面。
- `EpubAcquisitionService`：digest 用 `entry.sha256Hex()`；發佈用 `publishEntry`（`beginStage` → 逐片 `append`（64 KiB）→ `seal(expected)` → `publish`，失敗 `abort`），取代 `blobStore.put(reference, entry.unsafeBytes())`；封存檔本身原本就是串流發佈（`publishArchive`），保留不變。新增 `inspect(request)`（只解析 package 部件，不 hash 任何 entry，給「還沒匯入就想知道書名與導覽章節」的探測）與 `PreparedEpubAcquisition.offlineBytes`。`analyzeForReading`／`analyzePlainText` 對超過 `legacyBodyBytes` 的書直接回傳 `LayoutRequired(LARGE_BOOK)`／`Rich(TOO_LARGE)`，**不讀任何文件**。`mimetype` 先比大小再讀 20 位元組；container／OPF／nav／NCX 超過 4 MiB 不讀；CSS 在舊大小的書上限 64 MiB（與舊版相同），在較大的書上限 4 MiB。
- blob 層（S5 開放問題 2）：`ContentBlobStore.openRandomAccess(reference)`：**開啟時驗證一次，之後以位移讀取，不再整份重雜湊**。檔案型 store 的實作（`AppPrivateContentBlobFiles.openRandomRead`）先開檔，**透過同一個 `FileHandle` 驗證大小與 SHA-256**，再以同一個 handle 隨機讀取：驗證與讀取的是同一個 inode，驗證後被換掉的檔案不會被讀到，所以完整性保證不降。`InMemoryContentBlobStore` 的 lease 註冊在 `activeReaders`（回收與 crash 模擬會關閉它），純記憶體與 SQLite 欄位的 body 持有已驗證的複本。介面預設實作（包裝用的測試替身）在 ≤ 64 MiB 時用 `readBounded`。
- `feature-reader`：
  - `LocalStoredEpubs.readArchive`（整份 `ByteArray`，≤ 64 MiB）改為 `openArchive`：回傳 `StoredEpubArchive`（`EpubArchiveSource` 加 `close()`），背後是 `openRandomAccess`；`prepareEpubResplit` 在 `try／finally` 內使用。`LocalReadBounds.epubBytes` 只剩「富文字讀單一 resource」的用途（文件已更新）。`readingOf` 對超過 `legacyEpubBytes` 的書回傳 `LayoutRequired(LARGE_BOOK)`，轉換、升級、改回維持關閉（S7）。
  - 探測（`LocalEpubReadingProbes.probe`）：封存檔超過 64 MiB 時用 `inspect`（不 hash 任何 entry、不讀任何文件），分析結果固定為 `LayoutRequired(LARGE_BOOK)`；匯入對話框只提供「以 EPUB 匯入」，原因文字是新增的 `EPUB_LAYOUT_REASON_LARGE_BOOK`（九種語系），**不是錯誤**。沒有互動提問（`chooseTextSplit = null`）時直接以 EPUB 匯入。
  - 選檔器上限：EPUB 從 512 MiB 改為 `LOCAL_EPUB_MAX_BYTES` = 256 GiB（`DEFAULT_MAXIMUM_EPUB_ARCHIVE_BYTES`）。
  - 磁碟事前檢查：`requireRoomForLargeEpub`：大於 64 MiB 的 EPUB 在 `prepare`（還沒寫任何位元組）之後，以 `offlineBytes`（封存檔加每個展開後的 entry）對 `availableBytes` 檢查；剩餘空間未知不擋。
  - `legacyEpubBytes` 可由 `LocalContentManager`／`LocalTypedContentController` 注入（測試用，與 `legacyTextLimitBytes` 同做法）。
- `domain`／`ui`／`ui-core`：`LocalEpubLayoutReason.LARGE_BOOK`、`EpubLayoutRequirement.LARGE_BOOK`、`StringKey.EPUB_LAYOUT_REASON_LARGE_BOOK` 與八種語系的文字。
- 保留原始封存檔 blob（決定 5）：封存檔以 `publishArchive` 串流寫入並以 `seal(expected)` 核對 digest，本階段實測 4.8 GB 的封存檔保留後 `verify` 串流驗證通過且 digest 與來源獨立計算的 SHA-256 相同。

**每個 entry 的展開次數**

| entry | 展開 | 記憶體 |
|---|---|---|
| 二進位與大型 entry（圖片、影音、字型、不在導覽內的資源） | digest 那一趟 1 次（驗證加 SHA-256）；發佈 1 次 | 2 個 64 KiB 緩衝區 |
| package 部件（container、OPF、nav、NCX、CSS） | 解析時 1 次（digest 順便記下，不再雜湊）；發佈 1 次 | entry 本身（XML ≤ 4 MiB，CSS 見上） |
| ≤ 4 MiB 的標記文件（切章時的 `EpubUnitGraphs` 掃描引用） | digest 1、掃描 1、發佈 1（掃描結果每份文件只做一次） | ≤ 4 MiB |

過去每個 entry 3 次（驗證、digest、發佈），且每次整份在記憶體。

**安全（fail closed；測試見下）**

- 結構：EOCD 有飽和欄位（0xFFFF／0xFFFFFFFF）卻沒有 EOCD64 locator → 拒絕；locator 的磁碟數、總磁碟數、EOCD64 位移越界或不緊貼 locator → 拒絕；EOCD64 的大小必須剛好 44（不接受 extensible data）、磁碟數為 0、`entriesOnDisk` 等於總數；classic 記錄中**未飽和**的欄位必須等於 EOCD64 的值；central directory 必須剛好銜接在 EOCD64（無 ZIP64 時是 EOCD）之前；任何 64 位元值高位元為 1（超出 `Long`）→ 拒絕。
- central record 的 extra field 0x0001：只在有欄位飽和時讀，必須**恰好**含飽和的那些值（原始大小、壓縮大小、header 位移、磁碟號，依此順序）、長度精確、不得重複；磁碟號必須為 0；沒有 multi-disk。
- local header：簽章、旗標（加密、強加密、遮蔽標頭）、方法、檔名與 central 一致；**ZIP64 的 entry（或 local 大小飽和）的 local header 必須給出與 central 完全相同的壓縮大小、原始大小與 CRC-32**（local 飽和時值取自 local 的 ZIP64 extra field，兩個值都要在）。旗標第 3 位（資料描述符）的 ZIP64 entry：local 的值可以是 0 或飽和（占位），給了就必須等於 central；資料後面必須有**資料描述符**（可有簽章，大小為 8 位元組），其 CRC 與兩個大小必須等於 central，且描述符的範圍算進該 entry 的範圍（下一項）。非 ZIP64 的 entry（Java `ZipOutputStream` 的 DEFLATE entry 等）維持舊行為：資料描述符旗標時大小與 CRC 留給 central，不檢查描述符。
- 範圍：每個檔案 entry 的 local header 加壓縮資料（ZIP64 加描述符）必須落在封存檔內且**不得進入 central directory**；所有 entry 的範圍依位移排序後**不得重疊**（共用資料的 overlapping-entries 炸彈）。**ZIP64 的目錄 entry** 雖然不讀，也要通過同樣的位移與範圍檢查（非 ZIP64 的目錄 entry 維持舊行為，不檢查）。
- 中繼資料記憶體：central directory 的總大小 ≤ 8 MiB（在讀任何記錄之前檢查），所以 32,000 個 4 KiB 的名稱這種「每個都合法、合起來不合法」的封存檔在配置記錄之前就被拒絕。
- classic 與 ZIP64 的判定：EOCD 之前 20 位元組有 locator 簽章，**且** classic 記錄不是完整自洽（欄位飽和，或 central directory 沒有剛好結束在 EOCD）時才走 ZIP64；classic 自洽的封存檔，那 20 位元組只是最後一個 entry 註解的結尾，不會被誤認為 locator。
- 炸彈：宣告的單一 entry 大小、壓縮後大小、展開總量、entry 數、壓縮比（`maximumCompressionRatio`）都在**展開之前**（讀 central directory 時）檢查，被拒絕的封存檔除了結尾與 central directory 之外沒有讀任何 body（測試以讀取計數證明）。展開時實際輸出超過宣告大小即停：每次最多多要 1 位元組，所以「宣告 1,000 位元組、實際 2,000 萬位元組」的串流只輸出 ≤ 1,000 位元組就被拒絕；壓縮資料必須剛好用完（尾端多餘位元組、提早結束都拒絕）；CRC-32 與大小在展開結束時核對，不符時 stage `abort`（`seal(expected)` 的 digest 檢查另外擋下 prepare 與 publish 之間被改動的來源）。
- 不變：路徑正規化與重複路徑、加密旗標、方法限 stored 與 DEFLATE、目錄 entry 不得有 body。
- 發佈時的錯誤不被誤報：sink（寫 stage）丟出的例外（例如磁碟寫滿）原樣傳出，只有 inflater 自己判定串流損毀才是 `InvalidArchive`。
- 已知限制：壓縮比用宣告值計算（實際輸出另有「不得超過宣告」保護）；展開總量 512 GiB 與封存檔 256 GiB 是 `Long` 邊界，真正的限制是磁碟（匯入前檢查）；ZIP64 extensible data（EOCD64 大小不是 44）與 bzip2、LZMA 等方法一律拒絕，偏嚴。

**測試**

- `data-content/commonTest`（桌面與 iOS 模擬器都跑；ZIP 與 DEFLATE 由 `ZipTestSupport.kt` 的測試用寫入器手工產生，不依賴 `java.util.zip`）：`ZipArchiveTest`（21）：經典與 ZIP64 封存檔展開成相同 body 與 digest、切片 ≤ 64 KiB、CRC 不符、取消每片檢查一次、EOCD64 與 locator 的八種不一致、central 的 14 種越界與不一致、local 與 central 的 6 種不一致、資料描述符、多磁碟與加密與 bzip2 方法、共用資料與重疊與進入 central directory、宣告比例炸彈（只讀結尾）、實際大於宣告的串流、過短與尾端多餘與被截斷的串流、entry 數與大小與總量、**70,000 個 entry 的 ZIP64 封存檔**、**位移超過 4 GiB 的 entry**（稀疏來源，不佔磁碟）；`RawInflaterTest`（6）：stored 區塊與固定 Huffman 的重複匹配在各種輸入與輸出切法下相同、輸出不超過要求長度、三種惡意串流、被截斷、尾端位元組；`RandomAccessBlobTest`（3）。
- `data-content/desktopTest`：`EpubArchiveInflaterTest`（3，對照 JDK `Deflater` 的真實串流、各種切法）；`RandomAccessBlobFileTest`（4）：任意範圍、越界、檔案內容或大小被改後開啟即失敗、缺少的 blob 為 null、**500 次讀取只開一次檔、沒有第二趟 `source`**；`EpubStreamingDifferentialTest`（3）：**差分**：同一份 EPUB 以「每個 entry 展開進記憶體」（`ZipFile`，等同舊行為）與串流抽取器各 `acquire`／`acquireSplit` 一次，`publicationDraft`、metadata、所有 blob 的參照與內容完全相同（DEFLATE 加資料描述符、STORED、目錄 entry、空 entry）；`EpubLargeArchiveRulesTest`（4）：較大的書不讀任何文件、`inspect` 與 `prepare` 的 metadata 與導覽計畫相同、CSS 上限、body 上限在發佈前拒絕。
- `feature-reader/desktopTest`：`LocalLargeEpubImportTest`（5）：（上限降到 1 MiB）大書的提問只有 `LARGE_BOOK`、以 EPUB 匯入且封存檔完整保留；沒有提問時直接匯入；上限內的書不被告知太大；以 `LocalReadBounds(epubBytes = 1 KiB)` 證明封存檔不是整份讀入（4 MiB 的封存檔照樣依導覽切章）；`openArchive` 的位移讀取與關閉；`SyntheticBigEpubSourceTest`（1）：合成大書是 JDK `ZipFile` 讀得動的有效封存檔（經典與 ZIP64）；`LargeEpubAcceptanceTest`（1，`SHINSOU_PERF_LARGE=1` 才用真實大小）。

**Codex 審查（`codex review`，gpt-6.2-sol xhigh，範圍限 S6 的檔案）與處理**

審查提出 9 項，全部是真實問題，已修正並補測試：

| 等級 | 問題 | 處理 |
|---|---|---|
| P1 | ≤ 64 MiB 的封存檔可展開到超過舊的 512 MiB 總量，仍走「整本文件讀進記憶體」的富文字路徑 | `legacyExpandedBytes`（8 倍）併入「是否較大」的判定（服務與 `LocalStoredEpubs.readingOf`）；`EpubLargeArchiveRulesTest.aBookThatExpandsToMoreThanTheTotalOfBeforeIsNotReadAsText` |
| P1 | entry 數上限不足以限制 central directory 記錄的記憶體（名稱可達 4,096 字元） | `maximumCentralDirectoryBytes`（8 MiB），讀記錄前檢查；`aCentralDirectoryOverItsBudgetIsRefusedBeforeItsRecordsAreHeld` |
| P2 | ZIP64 的資料描述符旗標使 local 值與描述符完全不被檢查，描述符也不在範圍內 | 見上方安全規則；`aZip64EntryWithADataDescriptorIsReadAndItsDescriptorMustSayWhatTheCentralRecordSays` |
| P2 | ZIP64 目錄 entry 在驗證 local header 之前就被濾掉 | ZIP64 的目錄 entry 也做位移與重疊檢查；`aZip64DirectoryEntryIsHeldToItsOffsetAndPlaceThoughItIsNeverRead` |
| P2 | 磁碟事前檢查對重新切章（blob 已在庫內）也以整份封存檔加展開量計算 | 從 store 讀回的書（`EpubStagingInput.document == null`）略過檢查（只寫 metadata） |
| P3 | sink 的例外（磁碟寫滿）被轉成 `InvalidArchive` | 只轉換 inflater 呼叫本身的失敗；`aFailureOfTheSinkIsItsOwnAndNotAnInvalidArchive` |
| P3 | classic 封存檔最後一個 entry 的註解若含 locator 簽章會被誤判為 ZIP64 | 見上方判定規則；`aClassicArchiveWhoseLastEntryCommentHoldsTheBytesOfALocatorIsStillClassic` |
| P3 | 預設 lease 的 `readChunk` 在 `position + Int.MAX_VALUE` 溢位 | 先對剩餘量夾限；`theDefaultLeaseTakesAHugeChunkRequestAfterASmallOneWithoutOverflowing` |
| P3 | iOS inflater 緩衝區成長時先釋放舊的再配置，配置失敗會 double free | 先配置新的再釋放舊的 |

**驗收：大型合成 EPUB（`LargeEpubAcceptanceTest`，桌面 JVM 21、G1、SSD，`-Xmx96m`）**

`SyntheticBigEpubSource`：決定性、依位移產生、不落磁碟；STORED 的 entry 是計數器模式的偽隨機位元組（不可壓縮）；DEFLATE 的 entry 是「對一個 1 MiB 區塊做 full flush 壓縮後重複 k 次，再接一個最終空區塊」，這是合法的 raw DEFLATE 串流，所以匯入時用真正的 inflater 展開，而測試不必壓縮數 GB；另有 24 份真正壓縮的 XHTML 章節（每份引用一個大 entry，切章才會發佈它們）。ZIP64 結構（每個 entry 的大小與位移在 extra field、EOCD64 與 locator）。

| 封存檔 | entry | 匯入（探測、digest 那一趟、發佈、commit） | 取樣峰值 | blob 目錄 | 驗證保留的封存檔（串流） | 在 EPUB 閱讀器開章 |
|---|---|---|---|---|---|---|
| 547 MiB | 34 | 20.4 秒 | 62 MB | 1,292 MB | 0.5 秒 | 67 毫秒 |
| **3,101 MiB（3.25 GB）**：STORED 4 個共約 2.1 GiB，DEFLATE 2 個展開後約 2.2 GiB | 34 | **113.7 秒** | **62 MB** | 7,308 MB | 3.5 秒（72 MB） | 80 毫秒（68 MB） |
| **4,599 MiB（4.82 GB，超過 4 GiB，後面的 entry 位移 > 2^32）** | 34 | **179.7 秒** | **62 MB** | 10,835 MB | 5.1 秒（68 MB） | 83 毫秒（55 MB） |

- 全部在 `-Xmx96m`；取樣峰值包含尚未回收的垃圾，是上界。匯入的書是 24 章（每份導覽項一章）、35 個 blob（封存檔加 34 個 entry）、沒有遺留 receipt 或暫存檔；保留的封存檔 `verify` 為 true，其 digest 等於以另一條路徑（`MessageDigest`）對來源計算的 SHA-256。
- 開章：24 章中取第一章、含大 entry 的章與最後一章，以 `EpubRenderRequestFactory` 與 `EpubPublicationResourceResolver` 渲染文件並確認內容；章內引用的 6 個大 entry（STORED 與 DEFLATE，各 ≥ 384 MiB）要求時被 32 MiB 的單一回應上限**在開檔之前**以受控的 `IllegalArgumentException` 拒絕，沒有讀入（`EpubRenderer.readExactForRenderer` 與 `EpubSemanticDocument` 本來就是有界讀取，S5 已稽核）。
- 磁碟峰值：封存檔 blob 加所有展開後的 entry，約封存檔的 2.3 倍（3.25 GB → 7.3 GB 加上 iOS 的快照則再加一份）；§3.11 估計的 3 倍是上界。
- 時間約每 GB 封存檔 35 秒（桌面 SSD，不含合成來源自己的產生成本，已在內）；手機未量測（S9）。主要成本是對封存檔做兩次 SHA-256（來源檔的 id 與 `digestArchive`）、對每個 entry 一次 inflate 加 CRC 加 SHA-256、再一次展開寫入，以及封存檔本身與所有 entry 的寫入。
- `-Xmx64m` 也成功：547 MiB 的封存檔（同一組 entry 構成）匯入 20.5 秒，取樣峰值 55 MB。
- 小檔：`LargeEpubAcceptanceTest` 預設（CI）用 8 MiB 的封存檔與降低到 1 MiB 的上限，跑同一條路徑。

**留給 S7 以後的問題**

- **富文字讀大 EPUB 仍關閉**：超過 64 MiB（封存檔、任一 entry，或全部展開後超過 512 MiB）的書，探測固定回報 `LARGE_BOOK`（只提供 EPUB 版面），`readingOf`、轉換、升級、改回對它們也關閉。S7 要把 `extractRichBook` 改成逐份文件讀（`EpubArchiveEntry.bytesWithin` 已有明確上限，S7 用 32 MiB 當單份 XHTML 的上限，超過者不提供富文字；「仍能以 EPUB 版面匯入」只對 8 MiB 以內的文件成立，見 0012 第一批修正）；閱讀器端本來就有 8 MiB（渲染文件）與 16 MiB（語意文件）的上限，與匯入的 4 MiB XML 解析上限互不影響。
- **S5b（EPUB 部分）**：`prepareEpubResplit` 已經從封存檔 blob 的 lease 讀取（依導覽重新切章對大書可用，不再 `readLocalBody`）；EPUB 轉富文字、升級、改回要等 S7 的暫存檔結構。
- **`claimExistingVerified` 仍整份雜湊**：重新匯入同一個大檔（續傳）時，已存在的封存檔 blob 在 claim 時整份驗證一次（3 GB 約 3.5 秒到數秒，每次匯入一次）；`openRandomAccess` 的「驗證一次」解決的是「每讀一個 entry 都重雜湊」，不是 claim。若續傳的成本在手機上太高，可以在 foundation 層記住「這個行程已驗證過的 incarnation」。
- **磁碟峰值**：封存檔 blob 加所有 entry 展開後約 2.3 倍（實測）；iOS 另有選檔快照一份（S1），共約 3.3 倍；大書匯入前只對「這次要寫入的量」做檢查，不知道哪些 blob 已存在（重新匯入同一個檔案時會偏保守）。
- **commit 路徑的記憶體**仍與 entry 數成正比；entry 數上限 100,000，但 manifest 的 metadata 上限（4,000,000 字元）實際上把單一 EPUB 限制在約一兩萬個 resource，超過者在 preflight 以原本的訊息拒絕（ZIP64 的 70,000 個 entry 只在容器層測試，沒有走到 preflight 的匯入測試）。
- **每份標記文件的三次展開**（≤ 4 MiB，切章時的引用掃描）：若要降到兩次，要把引用掃描結果併進 digest 那一趟（entry 型別需要在展開時就知道是否要解析）。
- **訊息仍是英文**（`InvalidArchive` 的各種原因、`InsufficientStorageException`），S8 一併在地化；只有 `LARGE_BOOK` 的原因文字已有九種語系。
- 合成的 3.25 GB／4.82 GB 都是 STORED 加「重複區塊」的 DEFLATE；真實 EPUB 的 DEFLATE 壓縮比與 entry 分布不同，S9 用實機與真實規模的書（自備）量測。

#### S6 驗證結果（2026-11-25）

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：`desktopTest` 2,672 個、略過 3、`testDebugUnitTest` 1,867 個、`detektProduct` 全部通過；整批只有 `ui-reader` 的 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist`（S4 起已知的計時型測試）失敗，單獨重跑通過。第一次 detekt 抓到 `ThrowsCount`、`CyclomaticComplexMethod`、`ComplexCondition`、`TooGenericExceptionCaught`、`LargeClass`（`LocalTypedContentController`）、`LongParameterList`、`MatchingDeclarationName` 與 `RawInflater` 的 `UnusedPrivateProperty` 誤報：改為 `requireArchive` 一行一檢查、拆函式、把服務建立與空間檢查移出類別、actual 檔名改為 `RawInflater.*.kt`（沿用 `PlatformSha256` 的 `@Suppress` 說明）；只有 `ZipEntryRecord` 的建構子（central directory 一筆記錄的所有欄位）與兩處明確寫了理由的 `TooGenericExceptionCaught`（平台來源丟出任何例外都是封存檔無效）用 `@Suppress`。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過，baseline 減少（unique 1218 → 1201、desktop 1134 → 1119、android 1067 → 1052、iosMainSourceSet 35 → 33、androidMainSourceSet 29 → 29）：舊 `EpubArchive.kt` 的 `parseCentralDirectory`／`readCompressedBody`／`readVerifiedEntry`／`validateDeclaredZipLimits`／`readExact` 的 `ThrowsCount`、`CyclomaticComplexMethod`、四筆 `ComplexCondition`，與舊 iOS `platformInflateRawDeflate` 的兩筆都隨函式消失而移除。
- iOS 模擬器：`./gradlew :data-content:iosSimulatorArm64Test --tests '*ZipArchiveTest*' --tests '*RawInflaterTest*' --tests '*RandomAccessBlobTest*' --tests '*Epub*' --tests '*Blob*'`：通過（`ZipArchiveTest` 25、`RawInflaterTest` 6、`RandomAccessBlobTest` 4、`EpubSplitAcquisitionTest` 11、`ContentBlobStoreContractTest` 9 等）。iOS 的 `z_stream` 逐次呼叫版本與 JVM 版本通過同一批惡意串流與 ZIP64 測試。
- `./gradlew :composeApp:linkDebugFrameworkIosArm64 --console=plain --no-watch-fs`：通過。
- 大檔驗收（`SHINSOU_PERF_LARGE=1 SHINSOU_PERF_HEAP=96m`；3,101 MiB 在審查修正後又跑一次，114.2 秒、取樣峰值 62 MB，結果相同）：見上表。

#### S7 與 S5b（EPUB 部分）的結果（大型富文字 EPUB 與其維護流程，2026-11-25）

**設計落地**

- **兩趟抽取**（`LargeRichExtractor.kt`）：沿用 `RichDocumentSink`／`RichBookBuilder`，一次一份 spine 文件（≤ `largeRichDocumentBytes`＝32 MiB，超過回報 `TOO_LARGE`，該書不提供富文字；若有文件大於 EPUB 版面的 8 MiB，這本書連 EPUB 版面也不能匯入，見 0012 第一批修正）。第 1 趟只留每份文件的統計（`DocumentStats`、書寫方向、圖片與媒體計數）、「投影文字」（去掉富文字插入字元）的串流 SHA-256、以及「封面圖是否被某份文件以檔名提到」（逐文件檢查，取代掃描全部 HTML）；判定（固定版面、腳本、圖片為主、媒體為主、空書）都在寫任何檔案之前完成。純文字書與 `analyzeEpubAsPlainText` 的比對改為兩邊逐文件串流 SHA-256（`analyzeEpubAsPlainTextStreamed`）。第 2 趟把文字寫入 UTF-16LE 暫存檔（`PagedText`），把每份文件的版面（block、span、object、mark、table，位移為全書位移）寫入版面暫存檔並建立每份文件的索引（`LayoutScratch`）。
- **記憶體中只留**：每份文件的範圍、anchors（上限 15 萬）、連結（上限 10 萬，超過算 `ANCHORS_DROPPED`）、h1–h3 標題位置、圖片清單、插入字元的位置（`IntArray`）、每 4,096 字元一格的「可見字元」累計（規劃器的 `visibleChars` 不必逐字掃描）。投影文字（偵測器用）在需要時才物化成另一個暫存檔。每份文件的 block 上限 25 萬、span 上限 40 萬，超過是 `TOO_LARGE`。
- **共用而不複製**：`HtmlTextEmitter` 加 `drain()`（位置仍從全書起算）、`RichBookBuilder` 加 `blockBase`／`releaseDocument()`、`RichLayoutSlicer` 改吃 `SliceSource`（舊路徑 `WholeBookSliceSource`、大檔 `LargeRichBook.sliceSource()`，只讀該章涉及的文件，超過 layout 上限的章直接視為無 layout，與舊路徑結果相同）。`RichBookContent` 介面讓規劃器（`planRichOutline`，含導覽的巢狀規則、標題、偵測器）對 `RichBook` 與 `LargeRichBook` 共用同一份程式。
- **大檔規則（併入 `LARGE_TEXT_RULES_VERSION = 1`）**：富文字大書的每個計畫（導覽、標題、偵測器）都過 `enforcingLargeTextRules`（章 ≤ 8 MiB UTF-8，超過在行首再切，標題加「(2)」）；放不進 store 的導覽／標題計畫不提供，偵測器改用大檔偵測（候選上限、動態段長），仍放不進則依大小加倍重試，**永遠不退回單一 unit**。身分為 `largeImportId(epubRichBaseImportId(digest))`（計畫一律帶在 id 內，`planSuffixOf` 對大檔計畫同步改為 `largeImportId`）。**`largeImportId` 與 `splitImportId` 只在單章計畫不同**（兩章以上時兩者逐字相同，都是 `<base>#split-v1:<計畫摘要>`；單章時 `largeImportId` 仍帶計畫，`splitImportId` 回到檔案本身的 id）；大檔書的 id 與舊路徑不同，不是因為換了函式，而是因為計畫的 `detectorVersion` 帶了大檔規則版本，計畫摘要因此不同。64 MiB 以下（`isLarge` 為假）的書完全走舊路徑，id、layout digest、輸出不變。
- **逐章發佈與續傳**（`LargeTextPublisher` 擴充 `LargeRichInput`）：第 4a 輪量文字，再逐章切版面並記錄 layout 的大小與摘要、圖片索引，然後一次 `authorizeOfflineStore`（文字加 layout 加不重複的圖片）；第 4b 輪逐章再切、再編碼，layout blob 以決定性 id 發佈或 claim（續傳），圖片 claim EPUB 版本的 blob，沒有則串流發佈（`RichPackagePictures.publish`，不整份讀入）。取消或失敗只放掉 receipt。
- **probe 不二次 `prepare`**：`LocalEpubReadingProbes.probe` 一律只 `prepare` 一次；大書把 `PreparedLargeEpub`（服務加 prepared）留在 probe 裡，圖片、改以 EPUB 版面匯入（使用者保留版面）都從它繼續；`RebindableEpubArchive` 讓每次 attempt 以自己的取消檢查點讀取（每個 attempt 的協程在結束後就失效，實測會丟 `JobCancellationException`）。`RichEpubSource` 只持有 handle；`LocalEpubReadingCache.close()` 在匯入結束時刪除書的暫存檔。
- **匯入前空間檢查**：probe 檢查「文件位元組 × 3」的暫存空間；發佈前 `requireRoomForLargeRich`（所有 entry 加 2 倍文件位元組）。空間不足或沒有暫存目錄時，退回只提供 EPUB 版面（`LARGE_BOOK`）。
- **S5b（EPUB 部分）**：`LocalStoredEpubs.readingOf` 對大書改為逐文件讀 store 的 blob（`openRandomAccess` 驗證一次、`readWithin`、只讀圖片標頭），回傳 `StoredEpubReading`（可關閉）；轉換（`LocalEpubRichConverter`）、升級（`LocalEpubRichUpgrader`，舊文字與新書都可以在磁碟上，`sameText` 分塊比對，行對齊的退路因需整份載入，對大書回報無法對應）、改回 EPUB（`LocalRichEpubReverter`，改用串流讀取 `storedTexts.read`）與 EPUB 重新分章（`prepareEpubResplit` 本來就走封存檔 lease）都移除大書的守門。選單的「以富文字閱讀」對大書不先做兩趟分析（`canRead` 以非固定版面為準），問題與轉換各自重讀並在結束時關閉。`hasRichUnit` 對大檔書只看前 8 章（避免讀數千份 manifest）。

**語義不變的證明**

- `LargeRichExtractionTest`（data-content，commonTest，iOS 也跑）：對圖文、表格、ruby、清單、註腳、樣式、小說、偽標籤與九種直排變體，大檔抽取與整本抽取在判定、文字、文件範圍、圖片、書寫方向、投影文字與全部位移換算、標題、可見字元、三種計畫、以及每個章節 layout（`RichTextLayout` 的 data class 相等）完全相同；固定版面與漫畫在 pass 1 就判定且沒有寫任何檔案；暫存檔隨 session 刪除；文件超過上限回報 `TOO_LARGE`。
- `LargeRichAcquisitionTest`：逐章的文字 blob、layout blob（除了連結指向的 unit id）、圖片資源與舊路徑相同；圖片與 EPUB 版本共用且不重複存放；中途中斷後 receipt 全放掉，重跑只補缺的章並與完整匯入的 manifest id 相同；目標 id 不符被拒。
- `LocalEpubRichTextTest` 的 22 個情境改成抽象類別，分別以「整本」與「每本書都當成大書」（`legacyEpubBytes = 1`）各跑一次（`LocalEpubRichTextTest`、`LocalLargeEpubRichTextTest`，共 44 個）：匯入的三種提問、保留版面、重複匯入、改用其他來源的計畫、EPUB 轉換（狀態、已讀、書籤、註解）、S10 文字升級、改回 EPUB、直排書、layout 全失的章等，**兩邊斷言完全相同**（僅差：大書的計畫帶大檔規則版本；其最細的依大小切法是 15,000 字元；大書每次匯入只 `prepare` 一次，整本版是兩次）；每個情境結束後暫存目錄為空。
- 既有 S6 測試依新行為更新（大書被提供富文字，保留版面時仍以 EPUB 匯入；儲存的大書以 `ReadableLarge` 讀取並關閉）。

**驗收（桌面 JVM 21、G1、SSD，`SHINSOU_PERF_LARGE=1 SHINSOU_PERF_HEAP=128m`，`LargeRichEpubAcceptanceTest`；書為 `SyntheticEpubSource`：460 章，每章 60 KB 文字加一張 2.4 MB 圖，封存檔 1,104 MiB；取樣峰值含未回收垃圾）**

| 項目 | 耗時 | 取樣峰值 | 磁碟 |
|---|---|---|---|
| 橫排：匯入為富文字（probe 一次 `prepare`、兩趟、逐章發佈、commit），460 章 | 25.2 秒 | 126 MB | blob 目錄 1,105 MB（1,380 個 blob：每章文字、layout、圖片各一；暫存檔匯入後為空） |
| 橫排：開第一、中間、最後一章（含 layout 與圖片） | 65 毫秒 | 112 MB | — |
| 直排（`vertical-rl`、日文、`rtl`）：匯入為富文字，460 章 | 27.0 秒 | 127 MB | 同上 |
| 直排：開三章（書寫方向為 VERTICAL_RL） | 83 毫秒 | 76 MB | — |
| 轉換（先以 EPUB 版面匯入保留封存檔）：提問 | 4.6 秒 | 125 MB | — |
| 轉換為富文字 | 9.3 秒 | 125 MB | blob 目錄 2,236 MB（EPUB 加富文字，圖片共用不重複） |
| 改回 EPUB | **239.6 秒** | 126 MB | 暫存檔為空 |

全部在 `-Xmx128m` 成功。改回 EPUB 慢的原因是既有路徑：拆成 460 個 unit 的 EPUB 在 `reusablePublication`／commit 的 `attached` 檢查時，每個 unit 都把整份封存檔 blob（1.1 GB）驗證一次（約 460 次），與 S7 的抽取無關，列入給 S8 的問題。

**驗證**

- `./gradlew desktopTest testDebugUnitTest detektProduct --console=plain --no-watch-fs --continue`：全部通過，僅 `ui-reader` 的 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist`（已知計時型）在整批時失敗，單獨重跑通過。第一次 detekt 抓到 36 項（`ReturnCount`、`LongParameterList`、`TooGenericExceptionCaught`、`NoNameShadowing`、`LargeClass`、`ThrowsCount`、複雜度）：`stageRich` 拆到 `LocalRichStaging.kt`、`catch (Throwable)` 改成 `finally` 加旗標、其餘純資料承載的建構子與有早退出的判定以寫明理由的 `@Suppress` 處理；沒有新增 baseline。
- `scripts/ci/check_baselines_shrink.sh HEAD`：通過（unique 1218 → 1201、desktop 1134 → 1119、android 1067 → 1052、iosMainSourceSet 35 → 33、androidMainSourceSet 29 → 29）。
- iOS 模擬器：`:data-content:iosSimulatorArm64Test --tests '*LargeRich*'`、`:feature-reader:iosSimulatorArm64Test` 通過；`:ui-reader:linkDebugTestIosSimulatorArm64 :composeApp:linkDebugFrameworkIosArm64` 通過。

**blob 驗證只做一次（0012 問題 7，2026-11-25）**

- `AppPrivateContentBlobFiles` 現在記住本行程已驗證的 blob 檔案（`VerifiedBlobFingerprints`：標準檔名＋預期 SHA-256＋大小＋okio `lastModifiedAtMillis`，LRU 16,384 筆，約 2.5 MB，與書大小無關）。大小或 mtime 任何一項不同就完整重雜湊；失敗會忘記該項。這也處理了上面「`claimExistingVerified` 仍整份雜湊」的重複成本（同一行程內第二次不再雜湊）。
- 自己寫入的 blob 不再讀回雜湊：`seal` 只檢查大小與檔案身分，`publish` 的 `atomicMove` 後確認 size 與 mtime 與 seal 時相同才記為已驗證。其他來源第一次雜湊後，只有在雜湊前後 metadata 不變、且 mtime 距今 ≥ 2 秒（避開粗時間戳的 racy 視窗）才記住。
- `openRandomAccess` 租約的保證不變：永遠透過自己的 `FileHandle` 完整驗證，不使用快取；成功後才記住，讓提交檢查略過。
- 平台：只用 okio `FileMetadata`（桌面與 Android 為 `java.nio` 的 mtime，iOS 為 `NSFileModificationDate`）；沒有 mtime 的平台不快取（每次雜湊）。沒有 inode。殘餘風險：同一毫秒內同大小改寫且回填 mtime 無法由 metadata 偵測。
- 量測（`-Xmx128m`）：E1（4.5 GiB）EPUB 版面匯入 1,597 s → 139 s（heap 118 MB）；460 章 1.1 GB 改回 EPUB 239.6 s → 5.9 s（heap 124 MB）。測試：`VerifiedBlobFingerprintTest`。

**留給 S8 的問題**

- **進度與取消 UI**：探測（兩趟）、發佈的 `progress` callback 都已存在（`acquireLargeRich(progress)`、抽取的檢查點每份文件一次），尚無 UI 接線；各階段名稱與位元組數待 S8。
- **改回 EPUB 的 240 秒**：split EPUB 的 unit 各自驗證整份封存檔 blob。**（已處理，見下方「blob 驗證只做一次」。）**
- **單一文件的記憶體**：**（已處理，見下方「0012 第二批修正」。）** 原本一份 32 MiB 的 XHTML 在記憶體中同時有位元組與解碼後字串（約 100 MB）；現在位元組逐塊解碼寫入暫存檔，文件、文字與 layout 都不整份留在記憶體，剩下的常駐量是單一一行（一個 block）的字元與該文件的 block／span 草稿（上限 25 萬／40 萬）。
- **行對齊的退路**：升級舊文字時，若舊文字不是書現在給的文字，需要整份載入的 `LineAlignment`；大書直接回報無法對應（`LocalContentUnavailableException`），沒有串流版本。
- **選單**：大書的「以富文字閱讀」選項是樂觀提供（非固定版面即顯示），實際不能讀時要到提問才知道；訊息仍是英文，S8 一併在地化。
- **磁碟**：富文字匯入的暫存為文字×2 加 layout，另加章節 blob 與圖片；事前檢查是上界（每個 entry 加 2 倍文件位元組）。
- **合成資料**：驗收是合成的 STORED 圖片與單一格式文字，沒有真實 DEFLATE 壓縮比與深層 CSS；S9 用實機與自備書量測。Android／iOS 實機的 heap 與 jetsam 未量。

#### 0012 第一批修正（極端 EPUB 壓力測試的問題 1、10、2、3、4、6、8，2026-11-25）

完整的根因、修法與修後量測在 docs/reports/0012-extreme-epub-stress-results.md §7；這裡只記對本設計文件的更正與新增的規則。

- **更正：32 MiB 與 8 MiB**。富文字單份文件上限 32 MiB（`LARGE_RICH_DOCUMENT_BYTES`）與 EPUB 版面單份文件上限 8 MiB（渲染器，現在是共用常數 `EPUB_RENDERER_MAX_DOCUMENT_BYTES`）是兩個不同的上限。S6、S7 原本寫「超過 32 MiB 只能用 EPUB 版面閱讀」是錯的：8 MiB 以上的文件 EPUB 版面打不開（C4 的 100 MiB 單文件匯入成功但打不開、C4b 12 MiB 同）。現在：`EpubAcquisitionService.layoutBlocker(prepared)` 找出超過 8 MiB 的 XHTML／HTML spine 文件；有這種文件的書，詢問時不提供 EPUB 版面（`offersEpubLayout = false`）、沒有詢問的匯入改走富文字、兩者都不可行時以 `FILE_TOO_LARGE` 受控拒絕並說明文件、大小與上限；從 store 重新切章（書已在庫）不判定。
- **OPF／nav／NCX 的上限（取代 S6 的「維持 4 MiB」）**：≤ 4 MiB 整份解析（行為不變，64 MiB 以下既有書的 id 與 layout digest 不變）；4～64 MiB 串流解析（`StreamingXml.kt`），只收需要的欄位；nav／NCX 超過 64 MiB 略過該目錄（退回另一個目錄，再退回 spine 分章），OPF 超過 64 MiB 以 `XmlPartTooLarge` 拒絕並說明檔名、大小與上限。> 4 MiB 的目錄只保留前 20,000 個項目、標籤截到 200 字元。
- **持久化 metadata 的規則（取代 S6「commit 路徑的記憶體」那條的結論）**：整本當一個 unit 的預檢不再是致命的（`wholeBookRejection`），一本書的 metadata 以章節為單位儲存，每章的 manifest 仍受單一 row 的 400 萬字元限制，所有章節合計仍受 1,600 萬字元限制；`prepare()` 在雜湊任何 entry 之前先估算，超過就以 `PersistenceLimitExceeded` 受控拒絕並列出數量；一章的 manifest 超過一個 row 時，該章依 spine 文件切成多段（標題加「(2)」「(3)」…），而不是整本被拒。**沒有改儲存格式，也沒有調高任何上限**：備份把所有書的 manifest 放進單一 64 MiB 的狀態檔，調高單書上限會讓一本書吃掉備份額度，並使舊版 App 讀不了。10 萬 entry 的書需要改成「metadata 放 blob」，那會動到備份與同步格式，等使用者決定。**（2026-11-25 後續：使用者決定支援，已改成 metadata 放 blob，見 §6.2；今天匯入得了的書仍是這裡的規則與格式。）**
- **匯入失敗的原因分類與孤兒 blob**：`LocalContentImportException.reason`（`OUT_OF_MEMORY`、`FILE_TOO_LARGE`、`INVALID_FORMAT`、`INSUFFICIENT_STORAGE`、`UNKNOWN`），S8 依它顯示在地化訊息；失敗（非取消）的匯入以 `discardPendingReceipts` 立即移除沒被引用的 blob，取消仍保留（續傳）。
- **記憶體**：探測的 `prepare()` 結果（含整份封裝圖）由「保留 EPUB 版面」的匯入沿用，不再做第二次；選 EPUB 版面或富文字暫存完成後立即釋放探測；`ContentManifest.deepImmutableSnapshot()` 冪等；commit journal 的收據清單逐筆編碼。S6 的「commit 路徑的記憶體仍與 entry 數成正比」仍成立，但常數小很多：10,000 份文件的書在 `-Xmx128m` 下提交前的 heap 約 54（EPUB 版面）～74 MB（富文字）。

#### 0012 第二批修正（極端 EPUB 壓力測試的問題 5、9：單一文件串流化，2026-11-25）

完整的根因、修法、修後量測與差分測試在 docs/reports/0012-extreme-epub-stress-results.md §8；這裡記對本設計文件的更正與新增的規則。

- **富文字：單一文件的探測、抽取與切章不再把整份文件放進記憶體**（大檔模式，`LargeRichExtractor`）。位元組 → `StreamedDocumentDecoder`（與 `StrictTextDecoder.decode` 同一組規則：BOM 選編碼、UTF-32 拒絕、嚴格 UTF-8／UTF-16、NUL 與半個 surrogate 拒絕、CR／CRLF 正規化；以既有的 `Utf8ChunkDecoder`、`Utf16ChunkDecoder`、`ReadingCharPipeline` 逐塊進行）→ 寫入一個暫存檔（`PagedText`，整個匯入共用一個檔案，一次一份文件）→ `HtmlTokenizer` 改讀 `CharSequence`（`String` 或 `PagedText`），長文字以 64 K 字元為一塊交給 sink（`HtmlSink.textPart`，切在字元參照以外的地方）→ `HtmlTextEmitter` 寫出的文字以約 64 K 字元為一塊交給 `spill`（不再整份文件的字串）。≤ 1 MiB 的文件仍直接解成字串（行為與速度不變）。
- **emitter 判斷一行不再配置與行等長的陣列**：`HtmlTextEmitter.flushLine` 改成掃描加區間（`LineMap`，一個保留區間，或只有插入字元時的幾個區間），不再有 `BooleanArray`、`IntArray`（一行 1,600 萬字元原本要 100 MB 以上）；一行的字元存在 64 K 字元一塊的 `LineBuffer`（不會倍增複製）。輸出（文字、insertions、block、span、物件位置）與舊實作逐位元組相同，以舊實作當 oracle 的隨機差分測試證明。
- **layout 寫入**：`LayoutScratchWriter.appendDrafts` 直接從草稿編碼，不再先建一份 `RichBlock`／`RichSpan`；記錄邊編邊寫入檔案。`LayoutScratch` 對 ≤ 8 MiB 的記錄快取最後一份文件；`WindowCollector` 只取章節範圍內的 block。
- **何時走大檔模式（路由，需要使用者知道）**：除了封存檔、單一 entry 或展開總量超過 64／512 MiB 之外，**任一份 spine 文件超過 8 MiB**（`HELD_RICH_DOCUMENT_BYTES`，與渲染器上限同一個數字，`EpubAcquisitionPolicy.heldDocumentBytes`）也走大檔模式（`EpubAcquisitionService.isLarge`、`LocalStoredEpubs.isLarge` 同一條規則）。原因：> 8 MiB 的單一文件在舊的整份路徑下，128 MB heap 放不下（16 MB 的文件兩種模式都 OOM）。**影響**：這種書的富文字匯入 id 是大檔模式的（計畫帶大檔規則版本，計畫摘要不同；`largeImportId` 與 `splitImportId` 只在單章計畫不同），與先前在大 heap 裝置上以舊路徑匯入的同一個檔案不同（重新匯入同一個檔案會多一本）；文件都 ≤ 8 MiB 的書（所有 64 MiB 以下的既有書，除非有 > 8 MiB 的單一文件）的 id、plan digest、layout digest、抽取結果完全不變。這種書的 EPUB 版面本來就在第一批修正被擋下（渲染器打不開 > 8 MiB 的文件），所以 EPUB 版面的 id 不受影響。
- **EPUB 版面：匯入時不建 DOM**。`EpubUnitGraphs.scanMarkup` 改為 `StreamedMarkupReferences`：以既有的 `StreamingXmlParser` 一個元素一個元素地讀，只收 `href`／`src`／`data`／`poster`／`srcset`／`style` 屬性與 `<style>` 的 `url()`、`@import`，不保留任何元素。結果與原本建樹的結果相同（隨機文件差分測試）：不是 well-formed、超過 4 MiB（XML 部件上限）、超過 20 萬個元素（樹狀解析器的上限，串流用同一個數字）、宣告 UTF-8 以外的編碼，都得到「讀不了」，該章保留整本的 resource，與原本一致。UTF-16 的文件 ≤ 512 KiB 仍以樹讀取，更大者視為讀不了。
- **受控上限（沒有串流化的部分）**：一行（一個 block）的字元仍整行放在記憶體（`LineBuffer`，2 位元組／字元，CJK 的 32 MiB 單行約 22 MB）；屬性值與 `script`／`style` 內容各截到 1 Mi 字元、屬性名截到 1,024 字元（沒有正常文件有這麼長）；一份文件的 block 25 萬、span 40 萬、物件 10 萬仍是 S7 定的上限（超過是 `TOO_LARGE`）；一份文件的 layout 記錄在切章時仍整份解碼（≤ 25 萬 block、40 萬 span 約 50 MB）。
- **閱讀器端的語意抽取（搜尋、朗讀、註解）**（`EpubSemanticExtractor`，上限 16 MiB／20 萬元素／10 萬文字節點）：第二批修正時仍建整份 DOM，128 MB heap 下約 9 萬個文字節點以內可行，更大的在 OOM 之前沒有受控拒絕；**已在第三批修正改成串流（見下一節）**。

#### 0012 第三批修正（使用者對第二批「需要使用者決定」的回覆：語意抽取串流化、markup 合計路由、單行長度上限，2026-11-25）

完整的根因、修法、量測與差分測試在 docs/reports/0012-extreme-epub-stress-results.md §9；這裡記對本設計文件的更正與新增的規則。

- **語意抽取改成串流**（取代上一節最後一點）。`EpubSemanticExtractor` 不再建 DOM：位元組逐塊 → `StreamedDocumentDecoder`（與 `StrictTextDecoder.decode` 同一組規則）→ 拿掉第一個簡單的 `<!DOCTYPE …>` → 開頭的 XML 宣告編碼改為 UTF-8 → UTF-8 總量 ≤ 16 MiB → `StreamingXmlParser`（新增 `feedCharacters`）逐元素回報（新檔 `SemanticXmlStream`，公開 `SemanticXmlHandler`）；`EpubSemanticStreamExtraction` 以開啟中元素的堆疊結算文字節點、產生 `canonicalText` 與 block。常駐量只有輸出（≤ 500 萬字元、≤ 10 萬個文字節點）與堆疊，與文件大小脫鉤。**輸出與舊的 DOM 版本逐項相同**（舊版逐字複製成測試 oracle `ReferenceEpubSemanticExtractor`，對手寫樣本、直排變體、合成書與 3,000 份隨機文件、9 種編碼與各種切片做差分；邊界與限制同）。上限不變，超過者是受控拒絕（`IllegalArgumentException`），不是 OOM：128m、96m、64m 下，上限內（含 8 MiB 渲染器上限與 16 MiB 抽取器上限內）的文件都成功，37,968 筆密集文件（修前 128m OOM）現在在第 10 萬零 1 個文字節點受控拒絕。`EpubSemanticDocumentFactory` 改為從 `BlobReadLease` 逐塊讀、邊讀邊抽取並累計摘要，讀完才驗證摘要與大小，所以整份 body（最大 16 MiB）不再常駐；回傳型別、搜尋索引、朗讀、註解的呼叫端不變（它們都一次一份文件、結果有上限）。
- **何時走大檔模式（路由，取代第二批的規則）**：除了封存檔、單一 entry 或展開總量超過 64／512 MiB，或任一份 spine 文件超過 8 MiB 之外，**spine 文件合計超過 16 MiB（`HELD_RICH_MARKUP_TOTAL_BYTES`，`EpubAcquisitionPolicy.heldMarkupTotalBytes`）也走大檔模式**（`EpubAcquisitionService.isLarge`、`LocalStoredEpubs.isLarge` 同一條規則）。門檻由舊路徑（整本在記憶體）的量測決定：128m 能處理 24 MiB 的密集文件、32 MiB OOM，但 24 MiB 在 112m 已 OOM、16 MiB 在 112m 仍成功；取 16 MiB，128m 有 1/8 的餘裕（量測表在報告 §9.2）。4 × 7.99 MiB 與 16 × 3.99 MiB 的密集書在 128m 與 96m 都能匯入並開章。**id 會改變的書**：富文字匯入的計畫摘要（因而 id）改為大檔模式的（計畫帶大檔規則版本；`largeImportId` 與 `splitImportId` 只在單章計畫不同，兩章以上兩者相同），範圍是「每份 spine 文件各 ≤ 8 MiB、spine 文件合計 > 16 MiB、封存檔 ≤ 64 MiB 且各 entry ≤ 64 MiB 且展開總量 ≤ 512 MiB」的 EPUB（超過這些的本來就是大檔模式）；實際在使用者手上改變的是合計 16～24 MiB 的書（128m 以上的裝置曾以舊路徑匯入過）：重新匯入同一個檔案會多一本，書庫內舊書不動；書庫內同類 EPUB 版面書轉成富文字時也走大檔模式。**不變的**：EPUB 版面的 id、spine 文件合計 ≤ 16 MiB 的所有書的 id、plan digest、layout digest、抽取結果。
- **單行長度上限**：`LineBuffer`（`HtmlTextEmitter.MAX_LINE_CHARS`＝32 Mi 字元＝`LARGE_RICH_DOCUMENT_BYTES`）。一行在建構中超過上限時以 `EpubAcquisitionException.LineTooLong(href, chars, maximumChars)` 受控拒絕（`isLimitExceeded`，匯入原因碼 `FILE_TOO_LARGE`，訊息含文件、長度、上限）。量測：接近 32 MiB 的純 ASCII 單行（3,300 萬字元）在 128m、96m、80m 成功，64m OOM，所以上限不必低於文件上限；一個字元至少佔文件一個位元組，預設的文件上限（32 MiB）下它不會被觸發，是文件上限調高時的防線。
- 使用者接受維持的取捨（沒有改）：單文件 25 萬 block（40 萬 span）以上的受控拒絕、blob 驗證只做一次。

#### 大型 metadata 改存 blob 的實作（0012 問題 1、10 的後續，2026-11-25；設計見 §6.2）

修後量測與測試清單在 docs/reports/0012-extreme-epub-stress-results.md §10；這裡記改了哪裡。

- **domain**：`ContentManifest.kt` 新增 `ExternalEpubSpine`（`epub_spine_external`）與 `ContentManifest.hasExternalMetadata`，`referencedBlobs`、`validate`、`deepImmutableSnapshot` 各加一個分支；新增 `MAX_EPUB_PACKAGE_AUXILIARY_ENTRIES`（300,000，整本封裝圖的 OPF item＋nav point＋CSS 參照上限，原本共用 CSS 的 100,000，10 萬 entry 的書本身就超過）。新檔 `ExternalEpubSpineMetadata.kt`（envelope 編碼、stub、解碼與檢查、`resolve`）。`UnifiedReaderNavigationFactory.create` 與 `TypedReaderContentSession` 對 stub 受控拒絕（必須先還原）。
- **data-content**：新檔 `ExternalContentMetadata.kt`（`ContentBlobStore.readExternalSpine`、`resolveExternalMetadata`、`resolveRepresentation`）、`acquisition/ExternalSplitMetadata.kt`。`EpubAcquisitionService.kt` 改過的函式：`prepare`（呼叫 `needsExternalMetadata`，取代 `requireStorableMetadata` 的拒絕，設定 `PreparedEpubAcquisition.externalMetadata`）、`needsExternalMetadata`（由 `requireStorableMetadata` 改名）、`streamPackageDocument`（串流 OPF 的 item 上限改為 entry 上限）、`prepareSplit`（新格式的入口與退路 `externalFallback`）、新增 `prepareExternalSplit`／`withChaptersOfAtMost`／`buildExternalSplit`／`buildExternalUnit`／`chapterSpine`（`buildUnit` 改用它）、`publishSplit`（先發佈 metadata blob、再放掉整本的圖；結果的 metadata 改為 `identityOnly()`）、`requirePersistedGraphStringBudget`（拆出 `rawGraphChars`／`accountGraphStrings`）、`parsePackage`（拆出 `readPackageDocument`／`manifestItemOf`／`consistentManifest`／`spineTocOf`／`spineItemOf`，`mediaTypes` 改索引）、`parseNavigation`（entry 超過 40,000 時串流讀 nav）、`buildPackageGraph`／`buildRepresentation`／`buildMetadata`（`ParsedEpub.hrefOf`）、`readingBookOf` 與 `picturesOf`（`entriesByHref()`；`picturesOf` 可只取書用到的圖片）、`PreparedEpubAcquisition`（`externalMetadata`、`entriesByHref()`）、`PreparedEpubSplit`／`SplitMeasure`（`external`）。**沒有改**路由判斷（`isLargerThanLegacy`、`isLarge`、`analyze*`）。其他：`EpubUnitGraphs.kt`（索引改雜湊表與圖本身的 href、`firstDigestOf`）、`StreamingXml.kt`（`PackageDocumentReducer.reduced` 與 `ArrayMap`）、`BoundedXml.kt`（`XmlElement` 空內容共用）、`ZipArchiveReader.kt`（`ZipEntryRecord.rawPath` 與 UTF-8 相同時不另存；`asArchiveFailure` 讓 `OutOfMemoryError` 原樣傳出，原本被包成「EPUB source read failed」而誤報為格式錯誤）、`table/ContentCommitJournal.kt`（收據分部件）、`table/ContentAttachmentTables.kt`（格式標記）、`schema/ContentTransactionSchema.kt`（`EXTERNAL_METADATA_VERSION`、`readsUpTo`、部件表與 trigger）、`schema/SchemaMigrator.kt`（`SchemaComponent.readsUpTo`）、`transaction/SqlDriverContentTransactionStore.kt`（commit 傳 `inParts`）、`search/FoundationFullTextIndexReconciler.kt`（逐 unit 還原 stub）。
- **feature-reader**：`LocalTypedContentLoader`（`resolved`）、`LocalStoredEpubs`（`spineOf`）、`LocalEpubSiblings`、`LocalTypedChapters`、`LocalTypedContentController`（`epubSplitBudget`；選 EPUB 版面時重新讀檔前放掉探測的書文字）、`LocalContentManager`（`epubSplitBudget`，測試用）、`LocalEpubReadingProbe`（`splitBudget`、`EpubReadingProbe.releasePrepared`、`LocalEpubReadingCache.releaseReading()`）、`EpubStagingInput`（EPUB 版面暫存後 `releasePrepared`；富文字暫存前只取用到的圖片並放掉探測的 prepare）。
- **feature-library**：`PortableContentBackupV2.kt`（格式 3 的分派、上限放寬、容器版本 2、`BackupV2ArchiveManifest`／`BackupV2PortableState` 接受 3）、新檔 `PortableContentBackupV3.kt`；`BackupFormatException` 可帶 cause。
- **feature-plugin、ui-reader**：exhaustive `when` 各加 stub 的分支（擴充來源從不產生 stub；閱讀器拿到的永遠是還原後的 spine）。
- **測試工具**：`ExtremeEpubStressTest` 新增 `P100k`（100,000 entry）；`ExtremeStressHarness` 在 EPUB 版面開最後一章時記錄目錄（章數、最後一章的文件數與自己的目錄項目）；`ExtremeEpubSource` 的 OPF／nav 超過 1 MiB 時寫一次暫存檔再讀（產生器自己每讀一次就重建 6.5 MiB 的 nav 並倍增複製，量到的是產生器而不是匯入）。

#### S8 的結果（使用者體驗：進度、取消、續傳、前景服務、在地化、備份提示，2026-11-26）

不改匯入核心的行為與格式（id、layout digest、資料庫與備份格式都沒動）；核心只加了「回報」與「查詢」。驗證結果見本節末。

**進度（§3.8）**

- 新契約 `domain/.../contract/LocalWorkProgress.kt`：`LocalWorkKind`（匯入、重新分章、轉富文字、升級、改回 EPUB、備份、還原）、`LocalWorkPhase`（準備、讀檔、解碼、偵測章節、檢查書、擷取文字、儲存章節、收尾、整理備份、寫入備份、還原內容）、`LocalWorkProgress(phase, unit, done, total, resumedChapters)`。工作端只看 coroutine context 的 `LocalWorkReporterContext`，沒人聽就什麼都不做（背景轉換、同步、舊測試都不受影響）。
- **回報走既有的取消檢查點**，所以每個 pass 不必多一個參數：`feature-reader/.../ImportCheckpoint.kt` 的 `checkpointOf(context)` 取代各處的 `{ context.ensureActive() }`，同一個物件帶著 `LocalWorkProgressSession`；每個 pass 用 `checkpoint.progressSession()` 取回。接上的 callback：`scanLargeText(progress)`（讀檔，位元組）、`decodeToScratch(progress)`（解碼，位元組）、`acquireLargeSplit(progress, reused)` 與 `acquireLargeRich(progress, reused)`（儲存章節，章數與「接續上次」的章數）、EPUB 的 `RebindableEpubArchive.read`（檢查書與擷取文字的位元組）、偵測章節與收尾（只有階段名稱，沒有數字）。`LocalWorkProgressSession.addBytes` 每 256 KiB 才發一次，不會每個 chunk 都重畫。
- `LargeTextPublisher` 新增 `reused` 回呼（被續傳 claim 的章數）；`TextAcquisitionService.acquireLargeSplit`、`EpubAcquisitionService.acquireLargeRich` 帶過去。核心的輸出不變。
- **狀態與畫面**：`ui-core/.../work/LocalWorkTracker`（一個 process 一個，`shared`）持有目前的工作、執行它、處理取消；`ui/.../LocalWorkOverlay` 的卡片顯示標題（「正在匯入「書名」」）、階段名稱加進度（「讀取檔案 · 1.5 GiB / 3.4 GiB」、「儲存章節 · 第 12 / 340 章」）、進度條、取消鈕。**小檔不閃**：卡片在工作跑滿 1 秒才出現（`LOCAL_WORK_CARD_DELAY_MILLIS`），Android 的前景服務與 iOS 的 background task 也同一個延遲。匯入（More 頁）與書詳情頁的維護（重新分章、讀成富文字、升級、改回 EPUB）都經過 tracker；備份建立與還原也是（還原不可取消）。
- 同一時間只有一個長工作：進行中時「匯入」「重新分章」等入口不再啟動第二個。

**取消與續傳**

- 取消 = 取消 tracker 裡的 coroutine，走既有的取消路徑：書庫不變（`undo`）、暫存檔刪除（scratch 的 finally）、收據只放掉不刪 blob（續傳要用），已有測試證明（`LocalWorkProgressTest`）。
- 續傳核心在 S4；S8 讓它看得見：卡片在續傳時多一行「接續上次未完成的匯入（已有 N 章先存好了）」；完成後 snackbar 說「匯入完成。這次接續了上次未完成的匯入」；取消後 snackbar 說「已存好的章節會保留，再次匯入同一個檔案會從中斷處繼續」。
- **放棄續傳**：More 頁在有殘留時出現「未完成匯入的暫存資料」卡片（≥ 1 MiB 才顯示），寫明大小，按「捨棄」並確認後清掉。實作：`ContentFoundationRuntime.interruptedImportBytes / discardInterruptedImports`（以 `minimumAgeMillis = 0` 跑兩次 `planRecovery`＋`sweepRecovery`；進行中的匯入有收據、已掛載的書有 attachment、讀者開著的有 pin，三者都不會被動到）；`ContentCallbacks.interruptedImportBytes / discardInterruptedImports`；捨棄時取 import lock，不會和進行中的匯入互踩。

**平台**

- **Android**：`AndroidLocalWorkService`（`foregroundServiceType="dataSync"`，不 export，`START_NOT_STICKY`）＋`AndroidLocalWork`（用 `LocalWorkHosting` 監看 tracker：工作跑滿 1 秒才 `startForegroundService`，工作結束或取消就 `stopService`）。通知：標題、階段加進度、進度條、「取消」按鈕（PendingIntent 回到服務，呼叫 `LocalWorkTracker.requestCancel`），文字用使用者語言，約每 500 ms 重畫一次。App 到背景時工作繼續（工作在 App 的 coroutine，服務只保住 process）。**Android 15 的 dataSync 逾時**：`onTimeout(startId, fgsType)` 呼叫 `requestStopBySystem()`（工作乾淨停止，已存的章節保留）並 `stopSelf()`；畫面回來後 snackbar 說「系統中止了這項耗時的作業。再執行一次就會從中斷處繼續」。**通知權限**（Android 13+）：工作跑滿 1 秒時若沒權限就要求一次（與下載共用 `notificationsRequested`）；沒權限時服務照樣啟動，只是通知看不到；`startForegroundService` 被拒也只記 log，工作照跑。Manifest 宣告服務；`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS` 原本就有。
- **iOS**：`IosLocalWorkKeeper`：工作一開始就 `beginBackgroundTask`（到期的 handler 呼叫 `requestStopBySystem()` 收尾）並 `idleTimerDisabled = true`；結束時還原。卡片顯示「請讓 App 保持在前景直到完成。若中途中斷，再次匯入同一個檔案就會從中斷處繼續。」被系統中止後靠續傳。
- **桌面**：只有卡片（進度與取消），沒有額外限制。

**在地化**

- 所有匯入／維護相關的錯誤與狀態文字改由 `ui/.../LocalWorkFailureText.kt` 依**例外類型與 `reason` 原因碼**選擇，不顯示例外自己的英文訊息（它可能引用使用者的檔名）：`InsufficientStorageException`（含需要量與剩餘量，GiB 顯示；新增 `documentName`）、`ImportedDocumentTooLargeException`（新例外，由 `requireImportedDocumentSize` 丟出，帶檔名、大小、上限）、`LocalEpubDocumentTooLargeException`（新，帶文件、大小、上限、是否連富文字也不行）、`EpubAcquisitionException.LineTooLong`／`XmlPartTooLarge`、`TextSplitTooLargeException`、`LocalImportFailureReason` 四種、OOM，以及少數自己的固定訊息。其他沒有翻譯的訊息放在在地化的開頭之後（「無法完成操作：…」）。`AppMessages.showFailure` 先走這個。閱讀器開不了本機章節時也有在地化文字（`ReadBoundExceeded`、`LocalContentUnavailableException`）。
- 新增 67 個 `StringKey`，8 個語系（zh-TW、zh-CN、ja、ko、fr、de、es、pt）**全部有條目**，沒有英文 fallback（`LocalWorkTextTest` 檢查每個新 key 在每個語系都存在、不是英文原文）。翻譯品質：zh-TW、zh-CN 由本實作撰寫並照專案風格（中英與數字之間留空格）；ja、ko、fr、de、es、pt 是機器等級的翻譯，**建議母語者過一遍**。`EPUB_LAYOUT_REASON_LARGE_BOOK` 的文字改了（原本寫「大書尚未支援富文字」，S7 之後已不正確；現在只在空間不足時才出現）。
- 對「未來格式」的拒絕：備份容器或格式版本比這版新時，`PortableContentBackupV2UiController` 回報 `backup_v2_newer_format`，訊息「這份備份是由較新版本的 Shinsou X 建立的。請先更新 App 再試一次。」（已加進 `authoredMessages`，各語系有翻譯）；損毀的備份仍是原本的「格式或檢查碼驗證失敗」。資料庫的未來格式拒絕（`THIS_LIBRARY_WAS_LAST_OPENED_BY_A`）原本就在地化。

**備份省略提示（§3.9）**

- `BackupV2Inspection.booksWithoutText()`（feature-library）依 `omittedAttachments`（`ARCHIVE_LIMIT`、`BLOB_MISSING`、`BLOB_CORRUPT`；使用者自己選「不含本文」與權限拒絕不算）找出書名與本文大小，大的在前。
- 備份建立完成時：「不是每本書都完整收進這份備份」卡片，寫幾本、合計多大、列出前 8 本（其餘「還有 N 本」）、以及「還原後請重新匯入各書的原始檔案」。還原前的預覽有同樣的卡片。還原完成後再寫一次「有 N 本還原的書在此裝置上還沒有本文…」。
- **還原後書的狀態**：`ContentCallbacks.localBookNeedsReimport(mangaId)`（`LocalTypedContentController.isMissingBody`：acquisition 不是 AVAILABLE，或有 unit 沒有可讀的 body）；書詳情頁顯示紅色提示「這本書的本文不在此裝置上（備份時被省略了）。請重新匯入原始檔案才能閱讀。」；重新匯入同一個檔案後（`commitStaged` → `restoreBody`）提示消失，已有測試。
- 備份建立與還原都經過 tracker（卡片、備份可取消）。

**選單正確性**

- 大書的「以富文字閱讀」不再樂觀顯示：`ContentCallbacks.localRichTextBlocker(mangaId)`（`LocalStoredEpubs.richBlockerOfLarge`，不讀整本）能事先判定的三種——固定版面、有文件超過 32 MiB（`TOO_LARGE`）、磁碟空間不夠富文字的暫存檔（`LARGE_BOOK`）——選單改成停用的「以文字閱讀（無法使用）」並在下面寫原因（沿用 `EPUB_LAYOUT_REASON_*` 的文字）。只有讀過才知道的原因（圖片為主、腳本多）仍是在提問時才告知，不改。
- 「整本一章」：`LocalTextSplitQuestion.largeText`（大檔計畫版本為真）時，晶片改為「只依大小切分」並加一行說明「這份文字太大，無法放進單一章節：…切成每章至多 8 MiB」。
- 切章提問與重新分章各讀一遍的 session 重用：**已在「S8 補完」做完**；`PagedText` 的單一擁有者假設仍成立（session 以 take 整個交棒，持有期間沒人讀它）。

**測試**

- `ui-core`：`LocalWorkTrackerTest`（狀態、取消為結果、系統停止、失敗、呼叫端取消、不可取消的工作、`runUnlessBusy`）、`LocalWorkHostingTest`（前景服務／background task 生命週期：短工作不啟動、長工作啟動一次並在結束／取消／系統逾時停止、可再啟動）、`LocalWorkTextTest`（大小格式、階段與進度行、通知文字、**在地化資源完整性**）。
- `ui`：`LocalWorkFailureTextTest`（各例外類型與原因碼對應的 zh-TW／英文訊息，含 GiB 數字）、`LocalWorkOverlayTest`（卡片內容、續傳行、平台提示、取消鈕、短工作不顯示、長工作顯示並可取消）。
- `ui-library`：`MangaDetailResplitTest` 加停用項目與原因、重新匯入提示。`ui-settings`：`ImportNoticesTest`（殘留資料卡片與確認捨棄、備份省略提示的三個時機）、`ContentPortabilityUiControllerTest`（未來格式與損毀的區別、各語系有翻譯）。`feature-library`：`PortableContentBackupV2Test`（省略的書名與大小、使用者自選不含本文不算遺失）。
- `feature-reader`：`LocalWorkProgressTest`（大檔匯入各階段依序回報且位元組到檔尾、章數到全部；**取消後書庫不變、沒有收據與暫存檔、殘留可見；再匯入同一檔案回報續傳並得到相同的書**；放棄殘留後從頭開始；對書庫裡的書不動；大檔的切章提問帶 `largeText`；固定版面大書的停用原因）、`LocalTypedContentControllerTest`（還原後缺本文的書要重新匯入，匯入後解除）。
- `composeApp`：`AndroidLongWorkServiceManifestTest`（manifest 宣告、權限、`onTimeout`、`START_NOT_STICKY`、取消動作）。專案沒有 Robolectric；Android 的 `Service` 與通知類別很薄，生命週期的決策都在 `LocalWorkHosting`（有測試）。

**S8 補完（四項原先列為「沒做」的，2026-11-26）**

1. **切章提問與重新分章的 session 重用**：新 `SplitSessions`（`feature-reader/.../SplitSessions.kt`）。大書的提問（TXT：`LocalStoredText`，內含暫存檔的 `PagedText`；EPUB：`LocalEpubRichBook`，探測結果在磁碟上）建好後不關閉，留在一個 session 裡給回答用；回答（`resplitLocalText`、`convertLocalEpubToText`）直接取走，不再把整本串流讀一遍。**同一時間只有一個 session**，生命週期有界：回答取走、提問被取消或離開詳情頁（新契約 `ContentCallbacks.discardSplitQuestion`，UI 的對話框 dismiss 與頁面 dispose 會呼叫）、另一個提問、逾時（預設 10 分鐘，`splitSessionTimeoutMillis`）、App 被殺（既有的啟動時 scratch 清掃）都會關閉並刪暫存檔；小書不留。回答時以發佈 key 與 store 現況確認那是同一本書（key 即內容身分，同 key 同文字），不符就丟掉重讀。**`PagedText` 單一擁有者**：session 只在提問建完之後才 `hold`，回答用 `take` 整個交棒，持有期間沒有任何人讀它；計時器的釋放與 take 都在同一個 mutex 下，以 entry 身分比對，已被取走的不會被關。**差分測試**（`SplitSessionReuseTest`）：重用與全新讀取得到逐位元組相同的 publication（id、plan、章節，去掉每次隨機的 blob 與 grant id）；另測 dismiss、第二個提問取代第一個、逾時、不切的回答、小書不留、EPUB 大書。**量測**（`LargeTextMaintenanceAcceptanceTest`，1.5 GiB UTF-8、8,025 章、`-Xmx96m`；環境變數 `SHINSOU_PERF_NO_SPLIT_REUSE=1` 可關掉重用）：重新分章（回答）**42.7 s → 25.7 s（約 −40%）**，提問 26.0 s／27.1 s（不變，它仍要讀一次），峰值 heap 95／93 MB；重新分章剩下的時間是驗證計畫與發佈 3,553 章，不是讀取。
2. **其餘英文主機層訊息**：`ImportedDocumentReadException` 加 `kind`（`ImportedDocumentReadKind`：讀不了、開不了、讀取中檔案被改、大小未知、不是一般檔案、太大無法整份讀入、provider 資料不符）與 `documentName`，domain、Android、iOS、桌面的 21 個丟出處都帶上；`ui/.../LocalWorkFailureText.kt` 依它在地化。再補：有檔名的固定訊息（不支援的檔案或圖片類型、圖片是空的、為某書選的分章無效、「無法匯入或儲存某書」）、需要共用資料庫、ZIP／CBZ 不可用、分章被問太多次、`LocalContentUnavailableException` 的幾則、`ReadBoundExceeded`。壓縮檔與圖片的限制訊息補上原因碼。新增 19 個 key（8 語系全有）。**完整性測試** `LocalWorkMessageCoverageTest`：掃描 feature-reader 原始碼裡每個 `LocalContentImportException`／`LocalContentUnavailableException` 的訊息字面值（把 `$名稱` 填上），沒有原因碼的一律必須被翻成使用者語言，不能只剩英文或「無法完成操作：英文」。
3. **詳情頁旗標自動重新檢查**：`LocalWorkTracker.finishedCount`（每個工作結束就加一，不論完成、取消、系統停止或失敗）；`ui/.../LocalBookFlags.kt` 的 `rememberLocalBookFlags` 在頁面開啟與每次 count 變動時重新取「可重新分章、文字動作、無法以文字閱讀的原因、需要重新匯入」，詳情頁因此在匯入原檔、轉換、升級、還原結束後立刻更新（提示消失／選單項目出現），不必重進頁面。測試：`LocalBookFlagsTest`（完成後旗標更新、取消與失敗也會重看、非本機書不查）、`LocalWorkTrackerTest`。
4. **還原可取消**：還原分兩段。**提交點之前**（讀取、驗證、授權、把本文暫存發佈）可取消：`PortableContentBackupV2RestoreCoordinator` 回報階段與位元組進度（`PREPARING` → `RESTORING_BACKUP`（已寫的本文位元組）→ `FINISHING`），取消時 `discardStaged` 放掉並刪除這次發佈但尚未掛載的 blob 與重試用的收據（失敗仍保留供重試，只有取消才清）；書庫、快照、annotation 都沒動。**進入最終提交前**呼叫 `enterPointOfNoReturn`（新增在 `LocalWorkReporter`，`LocalWorkProgressSession.pointOfNoReturn()`）：tracker 以 compareAndSet 讓「取消」與「進入提交」互斥，已要求取消就拒絕進入（還原在此停止並清理），已進入就拒絕之後的取消，並把狀態的 `cancellable` 設為 false；進度卡片因此拿掉取消鈕並寫「目前是最後一步，已無法取消」（`WORK_CANNOT_CANCEL_NOW`）。UI controller 在取消時回到「檢視」階段（封存檔還在，可再還原）、`restoreCancelled = true`，備份畫面顯示「已取消，沒有任何變更」，不算失敗；畫面離開不會取消還原，只有使用者按鈕會。測試：`PortableContentBackupV2RestoreCoordinatorTest`（暫存階段取消後 publication、快照、收據、blob 全回到原狀；提交前一刻被拒絕進入也清乾淨；階段順序與位元組總數）、`ContentPortabilityUiControllerTest`（取消後可再還原、進入提交後取消被拒）、`LocalWorkTrackerTest`（兩個競態方向）、`LocalWorkOverlayTest`。

**驗證結果（S8 與補完，2026-11-26）**：`./gradlew :data-content:desktopTest :feature-reader:desktopTest :composeApp:desktopTest :ui-reader:desktopTest :feature-library:desktopTest :feature-sync:desktopTest :ui-core:desktopTest :ui:desktopTest :ui-library:desktopTest :ui-settings:desktopTest :domain:desktopTest testDebugUnitTest detektProduct :composeApp:linkDebugFrameworkIosArm64 :ui-reader:linkDebugTestIosSimulatorArm64 :data-content:iosSimulatorArm64Test :feature-reader:iosSimulatorArm64Test :composeApp:assembleDebug` 全部通過；唯一一次失敗是已知的計時測試 `NovelReaderOffsetRequestTest.longTextJumpAskedForBeforeTheFirstPagesExist`，單獨重跑（`:ui-reader:desktopTest --rerun`）通過。`scripts/ci/check_baselines_shrink.sh HEAD` 沒有新增 baseline（唯一發現 1218 → 1198，desktop 1134 → 1116，android 1067 → 1049，iosMainSourceSet 35 → 33）。過程中修了一個既有測試的前提：`LocalLargeTextResplitTest.theQuestionOfALargeTextOffers…` 原本斷言「提問後暫存檔就沒了」，現在提問會保留給回答，改成斷言保留、dismiss 後才清掉。

**需要實機確認**：Android 14／15 的前景服務實際啟動、通知與取消鈕、`onTimeout` 的時間與行為（S9）、Android 13+ 的通知權限對話框；iOS 的 background task 實際可用秒數與被中止後的續傳；桌面的卡片位置。

### 6.2 大型 metadata 改存 blob：設計（0012 問題 1、10 的後續，2026-11-25）

使用者決定（2026-11-25）：要支援章節檔或 entry 極多的 EPUB（5 萬份 spine、2 萬份 spine、10 萬個 ZIP entry），接受因此改動備份與同步格式、舊版 App 讀不了新格式。本節是設計與取捨；實作紀錄與量測在 §6.1「大型 metadata 改存 blob 的實作」與 docs/reports/0012-extreme-epub-stress-results.md §10。

#### 6.2.1 問題（為什麼原本要拒絕）

一本以 EPUB 版面保存的書，每章一個 unit，每個 unit 的 manifest 內嵌該章的整份封裝圖（resources 的 `BlobRef`、OPF manifest item、spine document、nav point、CSS 依賴），每份 spine 文件約 1.2～2.9 K 字元 JSON（每章還重複 OPF、nav、container 等基本資源）。5 萬份文件的書合計 6,000 萬～1.5 億字元。單一 row 的上限（`MAX_CONTENT_METADATA_JSON_CHARS` 400 萬）其實不是問題（每章只有自己的那一段），問題是**合計**：`publications.find()` 一次解碼整本、blob store 的 attachment ledger 把每個 manifest 常駐記憶體、commit 的 batch 與 journal 帶全部、備份把所有書的 manifest 兩次放進兩個 64 MiB 的 JSON 檔。所以第一批修正以 1,600 萬字元（`DEFAULT_EPUB_SPLIT_TOTAL_METADATA_CHARS`）為一本書的上限，超過就早期受控拒絕。

#### 6.2.2 格式：每章一個 metadata blob，row 只留參照與摘要

- **何時用（路由，決定性）**：`EpubAcquisitionService.prepare()` 在雜湊任何 entry 之前，用第一批修正就有的估算（`estimatedMetadataChars`）判斷：估算 > `max(maximumTotalChars, maximumRowChars)`（預設 1,600 萬）時 `PreparedEpubAcquisition.externalMetadata = true`，以前是在這裡拒絕。另外，估算在上限內、但照舊的內嵌切法切不下去而且整本也放不進一個 row 的書（以前同樣被拒）也改用新格式（`prepareSplit` 最後的退路）。兩者都是檔案內容的決定性函數，同一個檔案永遠走同一條路；**今天匯入得了的書一律走原本的內嵌格式**，匯入 id、split plan、manifest、layout digest、資料庫 row 逐位元組不變（P2a／P2b 這種靠合併章節放進 1,600 萬字元的書也不變）。
- **row 裡的 stub**：章節 manifest 的唯一 representation 是新的 `ExternalEpubSpine`（`@SerialName("epub_spine_external")`，domain/.../ContentManifest.kt），欄位：`representationId`、`archive`（封存檔的 `BlobRef`）、`metadata`（metadata blob 的 `BlobRef`，media type `application/vnd.shinsou.epub-spine+json`）、`resources`（該章封裝圖裡每個 resource 的 `BlobRef`，依圖中順序、去重、不含封存檔）、`documentCount`、`resourceCount`、`metadataFormat`（1）。manifest 本身仍是 `ContentManifest`（schemaVersion 1），manifestId、unit key、unit 標題、ordinal、`declaredSizeBytes`（含 metadata blob）照舊由同一套 identity 推導。
- **仍內嵌的欄位與理由**：publication／acquisition 的 outline（標題、unit 清單、`splitPlanJson`）完全不變；每章的 `BlobRef` 清單仍內嵌在 stub 裡。**取捨**：blob 的引用圖（attachment 的 ref ledger、blob store 的記憶體 ledger、GC 的守門、備份收哪些 body、刪書時放掉哪些 blob、sync body job）全都以 `manifest.referencedBlobs` 為唯一來源；把 `BlobRef` 也移出 row 就得再造一套「blob 擁有 blob」的引用圖並逐一改這些消費者（GC 寫錯就是刪掉使用者的資料），所以只把 `BlobRef` 以外的部分（約 80%：href、OPF item、spine document、nav point、CSS）移出。代價是每個 resource 約 200 字元留在 row 裡：5 萬份文件的書約 1,000 萬字元散在數千個 row，每個 row 遠低於 400 萬。
- **metadata blob 的內容**：`{"format":"dev.shinsou.kmp.epub-spine-metadata","version":1,"spine":{…}}`，`spine` 是該章完整的 `ContentRepresentation.EpubSpine`（與內嵌格式 row 裡會有的一模一樣，同一套 id）。編碼器設定與內容儲存相同，是 spine 的純函數（`ExternalEpubSpineMetadata.encode`）；blob id 由切章後的 target、邏輯路徑 `shinsou-internal://epub-spine-metadata/<章 seed 的 SHA-256>`、內容摘要、大小、media type 推導（`plannedBlobRef`），所以同一個檔案、同一個計畫永遠得到同一個 blob（中斷後再匯入會找到已寫入的 blob，續傳）。一個 blob 至多 16 MiB（`ExternalEpubSpineMetadata.MAX_BYTES`）。
- **章的大小**：新格式的書每章至多 2,000 份 spine 文件（`MAX_EXTERNAL_CHAPTER_DOCUMENTS`），開一章時解碼的 metadata 有上限（2,000 份約 2.6 MB JSON）；超過的章依 spine 文件均分（標題加「(2)」「(3)」，與第一批修正的 `splittingChapter` 相同），計畫已有 10,000 章時先兩兩合併再切。stub 的 row 超過 400 萬字元或 metadata 超過 16 MiB 時同樣切；outline 超過一個 row 時兩兩合併。不再有「所有章節合計」的上限：一本書的 metadata 總量由 entry 數（≤ 100,000）決定。
- **nav 項目**：> 4 MiB 的 nav／NCX 仍只讀前 20,000 個項目（第一批修正的規則，沒有改）；之後的 spine 文件落在最後一章，依上一點切成 ≤ 2,000 份的部分，標題是編號。

#### 6.2.3 讀取路徑（按需載入）

- **開章**：`findUnit` 只讀該 unit 的 row（stub）；`LocalTypedContentLoader` 遇到 `ExternalEpubSpine` 時以 `ContentBlobStore.readExternalSpine` 讀**這一章的** metadata blob（在 DISPLAY 權限下），還原成一般的 `EpubSpine` 交給閱讀器。閱讀器、渲染器、語意抽取（搜尋、朗讀、註解）看到的型別與內嵌格式相同，不必改。讀不到或驗證失敗時是「本章 metadata 遺失或損毀」的受控錯誤，不會拿到別章的資料。
- **目錄**：書的目錄是 unit 清單（publication outline 的 unit，至多 10,000 個、row ≤ 400 萬字元），與內嵌格式相同、不讀任何 metadata blob；章內目錄（nav point）只在開那一章時從該章的 blob 取得。所以開目錄、讀到最後一項時，5 萬項的 metadata 從不同時在記憶體。outline 本身仍是一次讀入（≤ 10,000 項、數 MB），沒有改成分頁：它的大小由章數上限決定，與文件數無關。
- **清單與同步**：章節清單的 item 數（`LocalTypedChapters`）用 stub 的 `documentCount`；同步的 content kind 用 stub 的 `kind`（EPUB_SPINE）；EPUB 兄弟判斷（同一檔案的富文字與 EPUB 版）用 stub 的 `archive` 摘要。這些都不讀 blob。
- **搜尋索引**：`FoundationFullTextIndexReconciler` 一次一個 unit 讀它的 metadata blob 再索引；讀不到的 unit 視同 body 遺失（不索引、移除舊列）。
- **維護流程**（重新分章、轉富文字、升級、改回 EPUB）：`LocalStoredEpubs` 讀每個 unit 時還原 spine，所以這些流程看到的是同一份資料；但「整本書」的流程（`readBook`、`readingOf`）會把所有章的 spine 都讀進記憶體，記憶體與 prepare 同級（殘餘風險，§6.2.9）。

#### 6.2.4 完整性

- metadata blob 與其他 body 一樣是內容定址的：blob store 讀取時檢查 SHA-256 與大小（不符是 `CorruptBlob`）。
- 解碼再檢查一次是「這個 stub 的」spine：envelope 的 format 與版本（較新的版本以「format 2; this version reads 1」受控拒絕）、representation id、封存檔、resource `BlobRef` 清單（順序與內容完全相同）、文件數與 resource 數；任何不符都是 `IllegalArgumentException`，不會回傳不一致的資料。
- 發佈時再做一次決定性檢查：metadata blob 在 `publishSplit` 重新產生，大小與摘要必須等於切章時算的，否則中止（不會寫入與 stub 不一致的 blob）。
- 備份格式 3 的每個部件都有 SHA-256 與大小，manifest 有自己的摘要；還原時逐一驗證（§6.2.7）。

#### 6.2.5 刪書與 GC

metadata blob 在 stub 的 `referencedBlobs` 裡，所以它和其他 body 走同一套引用圖：attachment 的 ref ledger 有它、blob store 的 ledger 保護它、`purgeLocalPublicationBodies` 放掉 unit 的 manifest 時它在 `removedBlobs` 裡、`deleteUnreferencedNow` 與 age-gated recovery 依同樣的守門回收（被別的 manifest 引用、被讀者釘住、有收據的都保留）。沒有新的 GC 規則。匯入失敗（非取消）時 `discardPendingReceipts` 一併移除 metadata blob 的收據與 blob。

#### 6.2.6 commit、journal 與崩潰復原

- **順序**：`prepareSplit` 只量測（逐章建圖、編碼、算摘要、丟掉，只留 stub 與該章的 seed 和 closure，也就是它被切成的 href 清單），不寫入；切章用的整本索引（`EpubUnitGraphs`）在它結束時就沒有人引用。`publishSplit` 先把所有 metadata blob 依序由 seed 與 closure 重新產生（`unitGraphOf`，與切章時的圖相同，摘要不同就中止）並發佈，然後放掉產生它們的東西（`ExternalSplitMetadata.release`），再把 prepare 保留的整本封裝圖與宣告換成只剩封裝文件與第一份文件的精簡版（`PreparedEpubAcquisition.shedForPublishing`；之後這份 prepare 不能再被沿用，探測快取看到 `shed` 就重新 prepare），最後發佈封存檔與被引用的 entry。所有收據在同一個 commit 被消費；commit 之前當機，留下的是沒有引用的 blob，由 recovery 回收（與內嵌格式相同）；續傳時 `claimOrPublish` 以決定性的 blob id 找到它們。
- **journal**：一個 commit 的收據清單原本是一個 row（≤ 1,600 萬字元），5 萬個 body 的收據約 2,300 萬字元，而且整份字串要先在記憶體裡。含 stub 的 commit 改成：主 row 的 `receipt_descriptors_json` 是 `{"receipts":[],"parts":N}`，收據每 2,000 筆一個 row 寫在新表 `content_transaction_commit_receipt_parts(commit_id, part, receipts_json)`（逐部件編碼，不整份留在記憶體）；`findCommit` 讀主 row 時依 `parts` 讀回。沒有 stub 的 commit 照舊一個 row（逐字相同）。新表與「刪 commit 時一併刪部件」的 trigger 在每次開啟時以 `CREATE … IF NOT EXISTS` 建立（與 lookup index 相同做法：不改任何既有 row，舊版 App 不讀它，有它也無妨）。
- **格式標記**：同一個 SQL transaction 裡，寫入第一個含 stub 的 attachment 時把 `content_transaction_schema.format_version` 從 5 改成 6；交易回滾時標記一起回滾（注入失敗的測試證明）。

#### 6.2.7 版本與相容

| 項目 | 版本 | 本版讀 | 本版寫 | 舊版讀到新格式 |
|---|---|---|---|---|
| 內容資料庫（`content_transaction_schema`） | 5；含 stub 時 6 | 5、6（`SchemaComponent.readsUpTo`） | 新資料庫 5；第一次存入 stub 時改 6，之後維持 6 | 啟動時 `SchemaTooNewException`：「The content data is format 6; this version reads up to 5」，App 要求更新，**不讀也不改任何 row**；沒有大書的資料庫維持 5，舊版照常開 |
| manifest | `ContentManifest` schemaVersion 1；新 representation `epub_spine_external` | 兩者 | 只有新格式的書寫 stub | 不會發生（資料庫先被擋）；若單獨讀到 row，kotlinx 解碼失敗（未知子類），不會誤讀 |
| metadata blob | envelope `version` 1 | 1 | 1 | 舊版不讀；本版讀到較新的版本受控拒絕 |
| 內容備份 | 格式 2（容器版本 1）；格式 3（容器版本 2） | 2、3 | 書庫有 stub，或超過格式 2 的任一上限（狀態檔 64 MiB、manifest 64 MiB、entry 100,000）時寫 3，其他照舊寫 2（逐字相同） | 容器版本檢查：「Content backup container version is unsupported」，在讀任何部件之前拒絕 |
| 同步（SyncV3 wire） | 不變 | — | — | 不受影響：同步紀錄從不帶 manifest |

- **新版讀舊資料**：舊資料庫（5）、舊備份（格式 2）、舊同步資料都走原本的程式路徑，沒有遷移步驟（新格式只用於新匯入的大書）；格式 6 不需要遷移任何 row。
- **降回舊版**：只在資料庫存過大書之後受影響（被拒，資料不動）；刪掉大書不會把標記降回 5（保守：不必判斷所有 row 是否都已不是 stub）。

**內容備份格式 3 的結構**（`PortableContentBackupV3.kt`）：`manifest-v3.json`（格式、時間、部件清單與各自的大小與 SHA-256，加自身摘要）、`metadata/portable-state-v3.json`（portable state，publication 只有 outline，沒有 manifest）、`metadata/units/NNNNN.json`（unit 與它的 manifest，每部件約 8 MiB，一個 unit 只在一個部件）、`index/entries-NNNNN.json`（body entry 的描述，每部件 20,000 筆）、`index/attachments-NNNNN.json`（收進備份的 attachment key 與被省略者及原因），以及與格式 2 相同的 `blobs/<id>.bin`。entry 上限 1,000,000（格式 2 是 100,000）。讀取時（`inspect`）逐一驗證部件與 body 後，組回與格式 2 相同的結構（完整的 state、格式 3 的 archive manifest），還原流程（`PortableContentBackupV2RestoreCoordinator`）不變。檔案／串流型的備份來源上限從 2 GiB 放寬到 1 TiB（`MAX_SUPPORTED_ARCHIVE_BYTES`）；整份放進 `ByteArray` 的 `encode()` 仍受 2 GiB 限制。預設的備份額度仍是 512 MiB，超過額度的 body 依原設計省略並告知。

**同步**：SyncV3 的紀錄是 work 的身分（`local:<publication uuid>`）、書庫欄位、閱讀位置與歷史（unit uuid 加 locator）、書籤等，**從不帶 manifest 或封裝圖**；上傳 body 的 job 只排隊、不讀 metadata。所以 wire 格式與版本不必改：大書以與一般分章 EPUB 相同的紀錄同步（content kind 是 `novel`，由 stub 的 kind 判斷）。這是決定「同步格式不升版」的理由；測試證明紀錄的形狀與序列化往返不變。

#### 6.2.8 匯入的記憶體（-Xmx128m）

新格式只解決「存」；5 萬份文件的書在 128 MB heap 下要能「匯入」，還需要匯入過程本身不與文件數成正比地膨脹。這批的做法（都只改 metadata 的解析與持久化部分，不改路由）：

- prepare：OPF 的縮減樹改成共用名稱與小陣列 map（`PackageDocumentReducer`、`XmlElement` 空內容共用空集合），樹在 manifest item 建好後即釋放（`readPackageDocument`）；href 每個 path 只建一次（`ParsedEpub.hrefOf`）、media type 共用；`mediaTypes` 的 O(n²) 搜尋改成索引；ZIP 中央目錄的原始檔名與 UTF-8 相同時不另存。5 萬份文件（每份 2 KB）時 prepare 保留的 heap 86 → 60 MB、耗時 98 → 19 秒；切成 5,015 章後連 stub 一起 72 MB。
- 切章：逐章建圖、編碼、丟掉，只留 stub；`EpubUnitGraphs` 的索引改用圖本身的 href 字串、雜湊表、單項清單；chapter seed 的摘要由索引取得（原本每章搜尋所有 entry，O(章 × entry)）。
- 發佈與提交：metadata blob 由每章的 seed 與 closure 重新產生（不保留整本的索引），發佈後把 prepare 的整本封裝圖與宣告換成精簡版；EPUB 版面暫存完成後放掉探測保留的 prepare；富文字暫存時只取書用到的圖片後放掉探測的 prepare；選 EPUB 版面時在重新讀檔之前放掉探測的書文字；含 stub 的 commit 只帶 package 的身分 metadata，journal 分部件。

#### 6.2.9 殘餘風險與限制

- **記憶體餘裕很小**：C1、C7（5 萬份）在 128m 的取樣峰值 126～127 MB。加入 `shedForPublishing` 與「由 closure 重新產生」之前，EPUB 版面在 5 次執行中有 2 次 OOM（探測的目錄偵測、發佈時重新產生 metadata）；之後 C1、C7 各 2 次都成功，但沒有大量重複，不能排除偶發 OOM（OOM 時受控回報、書庫不變）。10 萬 entry 的書在 128m 沒有達成（報告 §10）。prepare 保留的整本封裝圖（每份文件約 1 KB 物件）仍與 entry 數成正比，要再降需改成不建整本 domain 物件的精簡索引，牽涉路由與探測，這批沒有做。
- **維護流程**對新格式的書會把所有章的 spine 讀進記憶體（§6.2.3），記憶體與 prepare 同級。
- **同一個檔案的兩種格式**：只有原本會被拒絕的書才用新格式，所以沒有「同一本書以前內嵌、現在改 stub」的情況；但若日後調整估算常數，靠近門檻的書會換格式（id 不變，因為 id 不依格式）。
- **資料庫標記不會降回**：存過大書的資料庫，刪掉大書後舊版仍無法開啟。
- **備份**：格式 3 還原時仍把所有 stub 與 outline 組回記憶體（大小與 stub 成正比，數 MB～數十 MB）；備份內容超過預設 512 MiB 額度時 body 依原設計省略。
- **nav 截斷**：> 4 MiB 的 nav 只讀前 20,000 項，之後的章是編號標題。
- **iOS／Android 實機**未量測（只有桌面 JVM）。

## 7. 已決定（2026-11-24，使用者決定）

原草稿 §6 的八個開放問題已全部由使用者決定；其中第 2、4、6、7 項**推翻了原草稿「先不開放、先不做」的建議**。

1. **範圍**：做到底，S0–S9 全部（TXT 不限大小、EPUB 不限大小含 ZIP64 與串流 inflate、大型富文字 EPUB、使用者體驗）。
2. **維護流程**（重新分章、升級為富文字、改回 EPUB、EPUB 轉換）：對大檔書也實作串流版，**不是關閉**（草稿原建議 S5 先不開放）。見 §3.7 與階段 S5b。
3. **長時間匯入**：前景執行加進度與取消；被中斷的匯入在再次匯入同一檔案時，已發佈的章節 receipt 重用（續傳）；Android 另有前景服務加通知，讓匯入在背景繼續。iOS 要求前景（§3.8）。
4. **備份**：接受超過備份額度的 body 被省略（只備份 metadata，重新匯入原檔補回 body）；必須清楚告知使用者（§3.9）。是否支援超過 2 GiB 的備份是另案。
5. **原始 EPUB 封存檔保留**：blob 大小改 `Long`（§3.4）；不保留會需要把 `packageGraph.archive` 改成選填，是 domain schema 變更，舊版 App 會拒絕 manifest。
6. **64 MiB 以下的檔案走完全不變的舊路徑**（id、plan digest、manifest 逐位元組相同）；大檔模式的規則凍結並標版本（§3.1、§3.10）。
7. **大檔書的 block 預算**：全書約 64K 個 block，搜尋與閱讀位置的粒度約數千字（§3.3）。
8. **超大單章的切法**：標題加「(2)」「(3)」，不新增章節種類（舊版相容）。
9. **軟性上限**：不設；空間不足時以事前檢查與明確訊息處理（§3.2、§3.8）。

### 待確認（實作過程中解決並記入 §6.1）

- `feature-sync` 是否真的會上傳 blob body：**已查（S4）**，沒有。`ContentBlobSyncJobMutation` 只由 `data-content` 的交易層寫入與 `ContentOutboxDiscarder` 清除，全 repo 沒有任何讀取 blob body 或消費這些工作的程式；`feature-sync` 完全不碰 blob。上傳端若日後出現，大檔書的 8,000 個 body 需另行評估。
- `ContentPublicationMutation` 是否再次序列化 `units[].manifestRevisions`：**會**，見 §6.1 S4。
- TXT 路徑的 receipt 在重新匯入時是否可重用：**舊路徑不行**（blob id 隨機），**大檔路徑可以**（blob id 由匯入決定性推導，`claimExistingVerified`），見 §6.1 S4。
- `HtmlTokenizer` 與 `RichDocumentSink` 能否逐段餵入（S7）；`RichBookBuilder` 抽取時對尚未讀到的文件的依賴（S7）。
- iOS 上 GB18030 與 Big5 逐塊解碼是否與整份 `NSString` 解碼逐字元相同（S2）。
- Android 15 `dataSync` 前景服務的逾時行為（S9）。
- 各平台串流 inflate 與多趟讀取在每 GB 下的實際耗時（S9）。

## 8. 壓縮檔內的書與一次匯入多個檔案（2026-11-27）

動機：`docs/reports/0013-real-novel-import-results.md` §4.11——Google Drive 匯出的 `.zip` 裡是 TXT／EPUB，原路徑只把 ZIP 當 CBZ 圖片集，結果對使用者說「檔案可能已損毀」。使用者核可的需求：ZIP 裡的每一本 TXT／EPUB 各自成為一本書；一次選多個檔案；整批當作一個工作追蹤；單檔匯入的行為不變。

### 8.1 ZIP 是漫畫還是書（`classifyZip`，`feature-reader/.../LocalZipBooks.kt`）

只看 ZIP 的 central directory（不讀任何 entry 的資料）。每個檔案 entry 依副檔名分類（大小寫不拘、任何資料夾深度）：

| 類別 | 條件 | 處理 |
|---|---|---|
| 書 | `.txt`、`.epub` | 各自一本 |
| 圖片 | `.jpg .jpeg .png .webp .gif .avif .heic .bmp` | 漫畫頁（見下） |
| 巢狀壓縮檔 | `.zip`、`.cbz` | **不解開**，列入「略過」 |
| 不支援 | `.7z .rar .tar .gz …` 與 `.doc .docx .pdf .mobi .azw3 .fb2 .rtf .odt …` | 列入「略過」 |
| 雜訊（直接忽略，不列入任何統計） | 不安全的名稱（絕對路徑、`..`、控制字元）、0 位元組、任一層以 `.` 開頭（`.DS_Store`、隱藏資料夾）、`__MACOSX`、`desktop.ini`、`Thumbs.db`、`~$` 開頭的 Office 鎖檔、其他沒人在乎的副檔名（`.url`、`.md`…） | 忽略 |

判斷規則（寫死、有測試）：

1. **沒有書、有圖片** → 漫畫（一個 CBZ，行為與以前完全相同，走原本的 `extractArchivePages`）。
2. **沒有書、也沒有圖片** → 這個 ZIP 是一個失敗，原因碼 `ARCHIVE_NO_SUPPORTED_CONTENT`，訊息「壓縮檔中沒有可匯入的書籍或圖片。」（取代誤導的「可能已損毀」）。
3. **有書** → 預設匯入書、忽略散落的圖片（封面、插圖），**唯一例外**是漫畫附說明檔：沒有 EPUB、**有效**圖片 ≥ 3 張、且每個 TXT ≤ 64 KiB（`ZIP_NOTE_TEXT_MAX_BYTES`，約三萬中文字，readme／譯者的話的尺寸）→ 仍視為漫畫（不弄壞帶 readme.txt 的真 CBZ）。
4. **不再有「無聲消失」**（審查第一輪 #12）：漫畫分支裡，大於 2 KiB（`ZIP_NOTE_QUIET_MAX_BYTES`）的說明 TXT 列入「略過」，原因 `NOTE_TEXT`（「漫畫頁面旁的文字檔（未匯入）；若是書請另外單獨匯入」）——「三張插圖＋一篇短篇」因此看得到短篇被略過，而不是整個消失；只有**具說明檔名稱**且 ≤ 2 KiB 的（一行署名、連結）才安靜忽略（審查第二輪 L2：名稱判斷 `isReadmeName`，**整個檔名**（不含副檔名、不分大小寫、忽略空白與標點、結尾的數字）必須剛好是說明檔名稱：`readme`／`read me`／`readme_first`、`說明`／`说明`／`使用說明`、`簡介`、`info`／`nfo`、`license`、`credits`、`版權`／`聲明`等；第三輪起不再用「含有」判斷，`愛的說明書.txt` 是書名而不是說明檔）；其他任何 TXT——不論多短、檔名是否像說明——一律列入「略過」，所以「三張插圖＋一篇 1 KiB 的短篇」不再無聲消失。少於 3 張圖片的 ZIP（封面＋插圖＋短篇）走規則 3 的書分支，短篇就是那一本書。巢狀 ZIP／`.cbz` 與不支援的類型在漫畫分支也列入「略過」（`NESTED_ARCHIVE`／`UNSUPPORTED_TYPE`），與書分支一致；有問題的圖片項目（符號連結、資料重疊、標頭不符、重複路徑）列為 `INVALID_ENTRY`，其他頁照常。`.cbz` 永遠是漫畫，不分類。

### 8.2 讀 ZIP 與解出一本書（記憶體有界）

- **`ZipBookArchive`**（`data-content/.../ZipBookArchive.kt`，公開）建在 S6 的 `ZipArchiveReader` 上：同一套 central directory 解析、ZIP64、本地標頭與中央紀錄一致檢查、串流 inflate（兩個 64 KiB 緩衝）、CRC-32 與大小驗證。差別是以 `ZipNames.LENIENT` 讀 central directory：**一個怪 entry 不會讓整個壓縮檔被拒**——不安全名稱、重複名稱、加密、不支援的壓縮方式都只是「有 `problem` 標記的 entry」，真的要讀它的位元組時才拒絕（那一本失敗，其他書照常）。
- **限制沿用**（`LOCAL_ZIP_LIMITS = EpubArchiveLimits(maximumEntries = MAX_ARCHIVE_ENTRIES)`）：entry 數 ≤ 10,000（與 CBZ 相同）、central directory ≤ 8 MiB、單一 entry 與解開總量沿用 EPUB 的上限、壓縮比 ≤ 200（炸彈檢查，宣告值先驗、串流時再驗）、不支援多碟與加密。超過任一項 → 整個 ZIP 失敗（`FILE_TOO_LARGE`／`INVALID_FORMAT`）。
- **全封存檔索引與逐項交叉檢查**（審查第一輪 #6、第二輪 M2）：`ZipBookArchive.open` 讀完 central directory 後，**先對每一筆紀錄建索引**再讓任何人讀它：讀它的本地標頭，與中央紀錄逐項比對（名稱位元組、旗標、壓縮方式、**CRC-32 與大小**；資料描述子旗標的項目其本地值可為 0）。**實體區段與「能不能匯入」分開算**（`ZipEntryRegions.kt`）：凡本地標頭找得到的紀錄（含目錄、符號連結、重複路徑、不安全名稱、標頭不符者）都有區段「本地標頭＋名稱＋extra＋資料＋資料描述子」，所有區段依位置排序找**重疊**（含「兩筆中央紀錄指向同一本地項目」的共用資料炸彈），所以一個正常檔案與任何一筆被排除的紀錄共用位元組時，正常檔案也會被標記（原本被排除的紀錄不進重疊檢查，漏掉）。**資料描述子**（旗標 bit 3）：資料之後解析並與中央目錄比對 CRC 與兩個大小；有無簽章 `PK\7\8` 由位元組判斷、以「CRC／大小與中央紀錄相同」的那一種版式為準；**寬度只在大小是 ZIP64 時才是 8 位元組**（中央紀錄的大小欄位飽和，或本地標頭有 ZIP64 extra／本地大小飽和），只有「位移」是 ZIP64（中央紀錄的位移欄位飽和）的項目仍是 4 位元組的描述子——舊版把這兩件事混為一談。描述子缺漏或與中央目錄不符（CRC、大小）→ 該項目被標記 `DESCRIPTOR_MISMATCH`（摘要原因同 `ARCHIVE_ENTRY_CORRUPT`），描述子長度計入該項目的區段；**描述子不在時**（資料後面直接就是下一個本地標頭）該項目的區段止於資料尾、只有它被標記，下一個項目不受牽連（第三輪 #4；以前把猜的描述子長度算進區段而連帶拒絕下一本），真正的重疊（資料伸進別人的標頭）仍照舊標記。再標記 **Unix 符號連結**（外部屬性高 16 位元的檔案型別為連結，其「資料」只是目標路徑字串；審查第二輪 L1：**不再問建立端是哪種主機**——FAT／NTFS 主機的工具有時也把 Unix 模式複製進去，同樣的位元在 Unix 主機被擋、在 FAT 主機卻當成正常本文是不一致的；DOS 風格的屬性字〔只有低 16 位元〕這裡是 0，仍是檔案。已用 Info-ZIP、7-Zip、Windows 檔案總管、macOS 封存工具、Python `zipfile`、Java `ZipOutputStream` 建的封存檔確認可讀）與**重複路徑**（同路徑每一份都標記：不知道指的是哪一份，所以都不取）。只有出問題的項目被標記（`ZipBookEntryProblem`：`SYMLINK`、`DUPLICATE_PATH`、`OVERLAPPING_DATA`、`HEADER_MISMATCH`，另有既有的 `UNSAFE_PATH`、`ENCRYPTED`、`UNSUPPORTED_METHOD`），要讀它的位元組才拒絕，其他項目照常。書分支的結果：該本失敗，原因 `ARCHIVE_ENTRY_SYMLINK`／`ARCHIVE_ENTRY_DUPLICATE`／`ARCHIVE_ENTRY_CORRUPT`（摘要各有本地化說明），其他書照常匯入。EPUB 所用的嚴格讀取器不加本地值比對（EPUB 的寫入端太多）。
- **ZIP 專用路徑規則與檔名編碼**（審查第一輪 #11）：ZIP 項目名只用來顯示、排序與取書名，**從不當輸出路徑**，所以規則比 EPUB（名稱是 URI）寬：`%`、空白、括號、`#`、組合字元、emoji 等檔案能用的字元都可以（`進度100%.txt`）；反斜線視為分隔符（Windows 工具）；仍然擋 `..`／`.`／空段、絕對路徑、磁碟機代號、NUL 與其他控制字元、孤立代理字元、超長（`canonicalLenientZipPath`）。EPUB 路徑規則不變。名稱解碼順序：**Info-ZIP Unicode Path 延伸欄位（0x7075）**——版本 1、其 CRC-32 是中央紀錄名稱欄位位元組的 CRC、內容是合法 UTF-8 才採用（名稱被改而欄位沒更新者 CRC 對不上，不用）→ 合法 UTF-8 → GB18030／Big5／CP437 三選一。三選一的規則（審查第二輪 L1，`decodeLenientZipName`）：中文讀法必須是該碼表的合法序列、含表意文字、沒有私用區或取代字元；**若 CP437 的讀法是「西文字」**（每個高位元組都是帶重音的拉丁字母，且其後不接 Big5 第二位元組才會用的 ASCII 標點 `@[\]^_\`{|}~`，也不是「每個高位元組後面都是 ASCII 字母」的 Big5 讀法），中文讀法還要通過「常用字比罕用字至少 2:1」與「不是每個表意文字都緊貼拉丁字母」（`ñana` 的 Big5 讀法 `兀na`、`ñoño` 的 `寸寸` 不再被當成中文；`über`、`façade/ñoño` 仍是 CP437）；**CP437 讀起來不像西文字時（框線、希臘字母、數學符號——中文名稱的位元組在 CP437 的樣子），任何合法的中文讀法就採用，即使字很罕用**（GBK `龘.jpg` 不再變成 `²ô.jpg`）。兩者都像中文時取表意字多者、平手取 GB18030（已知限制：很短、只有一兩個字的中文名可能被讀成另一種中文碼表，Big5 與 GBK 無法區分；一個表意文字緊貼拉丁字母的 Big5 名稱如 `abc中.txt` 會被當成 CP437）。**使用者覆寫**（審查第二輪 L1，已核可）：`ZipNameEncoding`＝自動／UTF-8／GBK／Big5／Shift_JIS／CP437，由 `importLocalBatch(…, zipNameEncoding)` 傳到 `ZipBookArchive.open(…, nameEncoding)`；覆寫套用在每個**沒有 UTF-8 旗標（bit 11）、沒有有效 Unicode Path 欄位**的名稱，不合該編碼的名稱仍照「自動」讀；UI 見 §8.7。

- **解出一本書**：`unpackZipBook` 把 entry 串流寫進 `ContentFoundationRuntime.importScratch`（匯入既有的暫存目錄，session 結束即刪）的一個檔案，先以 `requireStorageForImport` 檢查空間，再以 `OkioFileImportedDocumentSource`（隨機存取）包成 `ImportedDocument`，交給**既有**的 TXT／EPUB 匯入路徑（編碼偵測、`splitByDefault` 切章、EPUB 的 rich／layout 規則、`LocalTextImportQuestions` 的編碼提問全部原樣）。同一時間只存在一本解開的書；匯入完成、失敗或取消後（`NonCancellable`）立刻刪除。整個壓縮檔從不進記憶體：挑檔時 `zip` 改為隨機存取（`LOCAL_IMPORTED_DOCUMENT_LIMITS.randomAccessExtensions`、上限 256 GiB，`cbz` 仍是 512 MiB 的整份讀入）。
- **取消在「解開完成」與「交接」之間**（審查第一輪 #3）：`unpackZipBook` 開了暫存檔與 session 後，`withContext` 回到呼叫端前仍可能因取消丟掉回傳值；呼叫端的 `finally` 還沒建立，檔案與 session 就漏了（session 開著，`sweepStale` 因此跳過）。現在走與 `preparedOffCaller` 同樣的交接模式（`unpackedOffCaller`）：解開完成就記進 handoff，沒交到呼叫端就在這裡 `close`（刪檔、放 session），取消照常往上拋。測試在解開完成之後、回傳之前注入取消（`cancellingBetweenTheEndOfTheUnpackAndTheHandoffLeavesNeitherFileNorOpenSession`）。暫存目錄的清理（審查第二輪 M4）不再看年紀：**以擁有者是否還活著判斷**——檔名帶 session 名稱，`openSession` 到 `close` 之間該 session 登記在程序內的登記簿（以目錄路徑為鍵，同一目錄的第二個實例也看得到）；`sweepStale` 只刪**沒有活著的 session 擁有的**東西（前一個程序留下的、已關閉者的殘檔），**永遠不刪活著 session 的檔案**——匯入再久（等使用者回答編碼問題超過一天、處理超大書）也不會被掃掉；開啟、發出路徑（`newFile`）、關閉、清理共用同一把鎖，所以清理不會在 `newFile` 與 `close` 之間插進來，也不會與正在關閉的 session 同時刪同一批檔案，`sweepStale` 不再回傳 null（永遠回傳刪除數）。沒人關的 session（目前沒有任何地方會丟掉 session：會丟的地方都已用交接模式）的檔案留到程序結束，下次啟動由清理處理。
- **漫畫（CBZ 與圖片 ZIP）不再整檔載入**（審查第一輪 #5）：ZIP 被判成漫畫後，頁面是同一份索引裡的圖片項目（垃圾項目、`__MACOSX`、隱藏檔、不安全路徑、有問題的項目都被略過而不是讓整包失敗），以 `LocalImagePageSource.streamed`（頁面不保存位元組：每次要讀時從封存檔串流展開，檢查大小與 CRC）交給既有的圖片序列匯入，雜湊一次、發佈一次，**同時只有一頁在記憶體**；封存檔不再 `document.contents` 讀兩次、不再寫暫存檔給 okio 開。`.cbz` 與單檔匯入走同一條（`ArchivePages`）；頁面的識別名稱維持舊的 `page-N-/路徑`（所以舊版匯入的同一份 CBZ 重匯仍是同一本書）；頁數、單頁 64 MiB、總計 512 MiB 的上限不變。**`.cbz` 與 `.zip` 一樣在三個挑檔器都是隨機存取**（審查第二輪 M1：`LOCAL_IMPORTED_DOCUMENT_LIMITS.randomAccessExtensions` 加入 `cbz`，單檔上限仍是 512 MiB，不計入批次的記憶體總量；以前 `.cbz` 挑檔時整份配置成位元組陣列）。測試：桌面挑檔器 `readPickedFiles` 在 `SHINSOU_PERF_HEAP=128m` 讀 192 MiB 的 `.cbz`（`DesktopComicArchivePickerTest`），以及 `.cbz` 單檔匯入與批次匯入在 `-Xmx128m`（`aCbzLargerThanTheHeapImportsPageByPageThroughTheSingleFileAndTheBatchImport`）。**舊名稱的識別**（審查第二輪 M1）：頁面識別名稱含頁序與頁名，而舊版以 Okio 讀名稱（一律當 UTF-8，非 UTF-8 的位元組變成 U+FFFD）、以該名稱的自然順序排頁；現在 CP437／GBK 等名稱讀成原字，同一份 CBZ 重匯的 key 會變成另一本。所以 `ArchivePages.legacyPages()` 也算出舊版會給的名稱與順序（用 Okio 本身解碼，與舊版完全一致；名稱與順序相同的 UTF-8 封存檔回傳 null，不多做一次），`prepareImageSequence` 先查新識別，找不到再以舊識別查，找到就沿用那一本（兩種識別共用同一批頁面雜湊，不多讀一次檔案）。沒有內容庫的平台（頁面存成檔案）仍把頁面整本讀進記憶體，與以前相同。合成的 192 MiB 漫畫 ZIP（24 頁 × 8 MiB）在 `-Xmx128m` 通過（`LocalZipBooksMemoryTest`）。
- **路徑安全**：entry 名稱只用來顯示與取書名，**從不當成輸出路徑**（輸出是匯入自己產生的暫存檔名），所以 `../x.txt`、`/abs.txt` 即使被選為書也寫不出去；它們在分類時就被當雜訊忽略（測試：`LocalZipBooksImportTest`）。
- **-Xmx128m**：17 個真實壓縮檔（最大 12.3 MiB）與合成的「3 個 24 MiB TXT 的 ZIP」（`LocalZipBooksMemoryTest`，另有 3 個散檔批次的對照）都在 128m 通過。每章約 12,000 字的合成書約 700 章，與真實的 19 MiB 書（623 章）同級；章數極端密集（每章約 1,300 字、24 MiB 約 6,000 章）的書在 128m 下第二本會因書庫與資料庫的常駐資料而 OOM，192m 通過——散檔批次（沒有 ZIP）同樣如此，所以不是 ZIP 的成本。（第一輪審查 #9 之後的更正：這段推測不對，真正的原因見 §8.6。）

### 8.3 批次匯入（`ContentCallbacks.importLocalBatch`、`LocalBatchImport`）

- **入口**：三個平台的挑檔器本來就可多選（Android `OpenMultipleDocuments`、iOS `allowsMultipleSelection`、桌面 `isMultipleMode`），UI 不必改選檔。More 頁在「選了不只一個檔案，或選了一個 `.zip`／`.cbz`」時走批次（`isBatchImport`；`.cbz` 自第三輪起也是，為了讓摘要的檔名編碼覆寫對它也有效）；**只選一個非 ZIP 的檔案走原本的 `importLocalDocuments`，行為不變**（包含 TXT 的切章預覽提問、單檔失敗直接丟例外）。
- **挑檔逐檔回報**（審查第一輪 #4）：多選時挑檔層不再因為其中一個檔案讀不了（超過單檔上限的 EPUB、檔案消失、無法開啟）而整批丟例外：`ShinsouAppServices.pickLocalFileResults` 回傳每個檔案的 `PickedDocument.Read`／`Rejected(name, error)`（Android、iOS、桌面共用 `readEachPicked`；審查第二輪 M3：iOS 就地開啟的原檔會讀成 App 私有快照，快照在 dispatcher 區塊內**逐檔登記**，取消落在區塊回傳之後、`pickLocalFileResults` 收到值之前時，`finally` 把每一份都關掉〔刪快照〕，不再留到下次啟動；Android／桌面的文件是延遲開檔、沒有檔案，仍以同樣的登記＋`closeReadDocuments` 收尾描述子〕：被拒的檔案不計入批次總量上限、前面讀好的在取消或非檔案性失敗時會關閉）。被拒的檔案以 `LocalImportFailure` 記進**同一份**批次 log（摘要照常顯示本地化原因，如「檔案太大」），其餘有效檔案照常匯入；只選一個檔案且讀不了時仍丟出原例外（行為不變）；`pickLocalFiles` 保留為「全有或全無」的舊 API（`readOrThrow`）。
- **規劃**（`LocalBatchImport.plan`）：檔案依自然順序，ZIP 內的書依路徑的自然順序；散放的圖片檔合成**一本**漫畫（與舊行為相同），排在最後。ZIP 在這一步只讀 central directory；讀不了的 ZIP（損毀、超限、沒有可匯入內容）在它的順位上變成一個失敗項，編號不亂。總數 N 在開始時就知道。
- **執行**：一本一本匯入，**每一本是獨立的單位**：持有 `importMutex` 只有那一本的時間（本與本之間放開，還原與背景轉換不必等整批），自己的 `LibraryWrites`，失敗或取消只 `undo` 這一本；完成的本不會被後面的失敗帶走（與 `importLocalDocuments` 的「全有或全無」相反）。一本失敗（任何 `Throwable`，含 OOM）記錄到 log 後繼續下一本；取消（`CancellationException`）停止其餘，已完成的留在書庫。
- **TXT 不問切章**（已由 §8.11 取代：呼叫端有給 `chooseTextSplit` 時批次逐本詢問；沒給時仍是這個行為）：批次的 `LocalTextImportQuestions` 沒有 `chooseSplit`，用偵測器的建議計畫自動切；使用者之後可在書的詳情頁重新分章。編碼提問仍保留（使用者可跳過該檔，記為「略過」）。
- **進度**：整批是 tracker 裡**一個** `LocalWorkKind.IMPORT` 工作，所以 Android 前景服務與 iOS background task 本來就涵蓋整批（`LocalWorkHosting` 看的是 tracker 狀態，不是單本）。每一本以 `BatchLocalWorkReporter` 包住 context 中的 reporter，在每個進度上蓋 `batchIndex/batchTotal/batchName`（`LocalWorkProgress` 新增三個欄位，預設 0）；卡片與 Android 通知的標題變成「第 i/N 本：<名稱>」（ZIP 內的書名稱為 `壓縮檔 › 路徑`），其下的階段與數字是**該本**自己的。N = 1 時仍用原本的「正在匯入「名稱」」。
- **重用已有的書**（審查第一輪 #10）：批次不問使用者，也沒有自己對這本書的偏好，所以**先以來源摘要找書庫裡已有的版本，沿用它的表示法**，只有新書才套批次預設。EPUB：書庫已有同一檔的富文字（或舊版的純文字）→ 直接是那一本（`LocalTextSplitRequest.reuseHeld` → `LocalEpubReadingProbes.heldTexts`），不再另建一份保留版面的出版品；已有的是版面版則原本的重用規則就適用。TXT：同一檔（含編碼）已用使用者自己選的切章計畫匯入 → 以任何計畫尾碼找到該書並沿用（`heldTextOf`），不重切；內容庫中該檔是未切分的舊書也維持原規則。測試：單檔以富文字匯入 → 含同檔的 ZIP／直接選取批次 → 書庫仍只有一本（`aBookInABatchThatWasImportedAsRichTextBeforeIsReusedAndNoSecondTitleIsMade`、`aTxtImportedAloneWithAPlanOfTheUsersOwnIsTheSameTitleWhenAZipHoldsItAgain`）。限制：走「大型文字」串流路徑的 TXT（> 64 MiB）計畫本來就寫進 id，這一步沒有涵蓋。
- **結果**：呼叫端傳入 `LocalBatchImportLog`，匯入邊跑邊填（`imported`、`failed`〔名稱＋例外〕、`skipped`〔名稱＋原因：不支援的類型、巢狀壓縮檔、使用者跳過、說明文字、有問題的項目、重複〕、`total`），**計的是實際成為書的出版品**：兩個輸入解析到同一本書（同一檔兩次、ZIP 內外各一份）時，書庫一本、摘要第二個列為「略過：這一批已匯入過（同一本書）」（`DUPLICATE`），不再說成功兩本；先前批次就已在書庫的書重匯仍算「匯入」（回到同一個 id，見 §8.4）。**後面的書取代前面的書時，摘要以書庫現況為準**（審查第二輪 L2）：同一個 TXT 兩次以不同編碼匯入（第二次是更正）時，第二本取代第一本（第一本離開書庫），每本結束後 `LocalBatchImportLog.retainImported` 只保留仍在書庫裡的結果，所以書庫一本、摘要也說一本成功。例外若不是本地化訊息涵蓋的（暫存寫入的 `IOException` 等），摘要顯示本地化的通用訊息，**不再顯示底層英文與路徑**。所以取消時呼叫端仍拿得到已完成的內容。畫面在結束時顯示摘要對話框（`LocalImportSummaryDialog`）：成功／失敗／略過各幾個，失敗逐項寫名稱與本地化原因（`localWorkFailureText`），略過逐項寫原因，超過 40 項截斷。批次只成功一本且沒有失敗或略過時直接開那本書、不彈對話框。取消時 snackbar 說明已匯入幾本會留在書庫；有失敗仍顯示摘要。
- **訊息**：新增 12 個 `StringKey`（批次標題、摘要、略過原因、壓縮檔沒有可匯入內容、壓縮檔內的檔案加密或壓縮方式不支援、取消時的說明），第一輪審查再加 7 個（符號連結、重複路徑、資料不一致三種失敗原因；說明文字、有問題的項目、這一批已匯入過三種略過原因；通用的未知失敗），9 個語系（zh-TW、zh-CN、en、ja、ko、fr、de、es、pt）都有；`LocalImportFailureReason` 新增 `ARCHIVE_NO_SUPPORTED_CONTENT`、`ARCHIVE_ENTRY_UNSUPPORTED`、`ARCHIVE_ENTRY_SYMLINK`、`ARCHIVE_ENTRY_DUPLICATE`、`ARCHIVE_ENTRY_CORRUPT`，`LocalImportSkipReason` 新增 `NOTE_TEXT`、`INVALID_ENTRY`、`DUPLICATE`（`LocalWorkMessageCoverageTest` 要求每個丟給使用者的英文訊息都有在地化或原因碼）。

### 8.4 被中斷的批次（程序被殺、當機、Android 15 逾時）

不新增任何持久化的「批次佇列」——批次的狀態不跨程序。結果：

- **已完成的書留在書庫**（每本在自己的 commit 後就是正式的書）。
- **正在匯入的那一本**：書庫列沒寫（commit 與書庫列在同一個交易），所以沒有半成品；已發佈的章節 blob 與收據照 S8 的設計留著（id 由檔案 digest 與計畫決定性推導），解開的暫存檔在下次啟動由 `importScratch.sweepStale()` 清掉（前一個程序的 session 已不存在，見 §8.2 以擁有者活著與否判斷）。
- **重新匯入同一個 ZIP**：解出的位元組相同 → digest 相同 → 已完成的書得到**同一個**出版品與書庫列（不會重複；`importingTheSameZipAgainFindsTheBooksAlreadyThereAndAddsNoSecondTitle` 測試），被中斷的那一本接續上次已存的章節（卡片的「接續上次」行），其餘的書照常匯入。代價是已完成的書要再讀一遍與驗證（不重寫）。
- 使用者主動取消、Android 15 的 `onTimeout`（`requestStopBySystem`）走同一條路：已完成的留下、當前那本回復、其餘不匯入，畫面顯示已匯入幾本與失敗項目；使用者重選同一個 ZIP 即可補上其餘。

### 8.5 沒做的事

- 7z、RAR、巢狀 ZIP 不解（會列在摘要的「略過」，7z 單檔選取仍是「不支援的檔案類型」）；DOCX 不支援。
- 批次中途不能「略過這一本」，只能取消整批。
- 批次的 TXT 一律用自動計畫（書庫已有同一檔者沿用其計畫，§8.3）；沒有「全部用同一個編碼」的選項（編碼不明時仍逐本詢問）。
- 檔名編碼：自動猜測之外有使用者覆寫（§8.7）；覆寫只影響之後選取的 ZIP（已匯入的書不改名，重匯同一份得到同一本書）；CP437 與 Big5／GBK 在極短的名稱上仍無法完全區分。
- 走大型文字串流路徑的 TXT（> 64 MiB）在批次中不重用使用者先前選的計畫。
- iOS／Android 實機未測：只在桌面 JVM 與三平台編譯過。

### 8.7 ZIP 檔名編碼：覆寫與支援的 ZIP 工具（審查第二輪 L1，2026-11-27）

- **UX（最小設計）**：批次結束的摘要對話框在「批次裡有 ZIP 的名稱需要靠碼表讀」（`LocalBatchImportLog.legacyNames`：名稱含非 ASCII、壓縮檔沒有宣告 UTF-8〔無 UTF-8 旗標、無 Unicode Path 欄位〕，**即使位元組剛好是合法 UTF-8 也算**，第三輪 #6）或使用者已選過編碼時，多一段「壓縮檔內的檔名看起來是亂碼？改用其他編碼重新讀取：」，列出 自動／UTF-8／簡體中文（GBK）／繁體中文（Big5）／日文（Shift_JIS）／西歐（CP437）六個按鈕（目前使用的有 ✓）。按下去：關掉摘要，並以該編碼**再次開啟檔案選擇器**（`LocalImportActivity.retryWithNameEncoding` → More 頁的 `LaunchedEffect` 取走後呼叫同一條匯入流程，帶 `zipNameEncoding`）。沒有新的設定頁、不持久化（只影響這次重新選取的檔案）；已匯入的書以位元組摘要識別，重新選同一份 ZIP 不會重複匯入。9 個語系都有 8 個新字串（`IMPORT_NAME_ENCODING_*`）。
- **Shift_JIS**：JVM／Android 用 `windows-31j`（CP932）、iOS 用 `NSShiftJISStringEncoding`（`ZipNameShiftJis`）；只用在使用者選了它的時候，自動模式不猜日文。
- **支援／確認過的 ZIP 工具**：Info-ZIP（`zip`）、7-Zip、Windows 檔案總管（無 UTF-8 旗標時為系統碼表，簡中 GBK、繁中 Big5、日文 CP932）、macOS 封存工具（UTF-8）、Python `zipfile`、Java `ZipOutputStream`、Go `archive/zip`（資料描述子＋ZIP64 的寬／窄版式）。符號連結只認外部屬性高 16 位元的檔案型別（見 §8.2），無論建立端主機。
- **仍然不做**：自動偵測日文／韓文碼表；對舊 ZIP 內的書名重新命名；一次設定「永遠用某編碼」。

### 8.6 128 MiB 批次 OOM 的根因（審查第一輪 #9，2026-11-27）

現象：`SHINSOU_PERF_HEAP=128m` 與其他測試類別（`LocalLargeText*`、`LargeTextImport*`）同一個 JVM 跑時，3 本各 24 MiB 的 ZIP 與散檔案例在第 1～3 本 OOM；單獨跑通過。量測（強制 GC 後的常駐堆積、`jdk.OldObjectSample` 的 GC root 路徑、`jcmd GC.class_histogram`）找到兩個獨立的原因：

1. **已完成的匯入把整本書的文字留在記憶體裡**（批次內的真實保留）：第 1 本完成、第 2 本開始時，常駐堆積比第 1 本開始前多約 22 MiB（24 MiB 的 CJK 文字解成約 16 MiB 的 `String`），書結束後才釋放。路徑：`PreparedTypedImport.commitContent`（閉包）→ `ContentAcquisitionResult` → `TextAcquisitionMetadata.canonicalText`；而 `PreparedTypedImport` 被執行緒堆疊上一個過時的區域變數槽位（協程 resume 迴圈的 frame，直譯器不會清掉已死的區域變數）指著，直到下一本也完成才被蓋掉。修正：`PreparedTypedImport.abandon()`（`importIntoLibrary` 每次都會呼叫）結束後放掉三個閉包，所以即使還有東西指著這個已結束的匯入，也指不到書的文字。量測：第 2 本開始前 41 → 25 MiB（基線 19～21 MiB）。回歸測試：`severalLargeTextsPickedTogetherImportAtASmallHeap` 在每本開始前 GC 後量常駐堆積，要求第 2、3 本開始時不比第 1 本多 10 MiB 以上。
2. **記憶體內 TXT 路徑解碼的尖峰是檔案的 4 倍**（OOM 發生的地方：`StringBuilder` 的 `inflate`）：`decodeUtf8Strict` 把 `StringBuilder` 開成「位元組數」個字元，遇到第一個 CJK 字元時由 Latin-1 轉成 UTF-16，需要 2 × 位元組數的新陣列，舊的還沒放（24 MiB 的檔案：檔案 25 MB ＋ 舊陣列 25 MB ＋ 新陣列 50 MB ≈ 100 MB），再加 `normalizeLineEndings` 的整份複製。單獨跑時剛好塞得下；與別的類別同 JVM 時基線多出數 MiB（類別載入、Kover 覆蓋率資料）就 OOM。修正：先數出 UTF-16 長度（由前導位元組）以精確大小開 builder；沒有 `\r` 的文字不再複製，有的以精確大小一次寫出。尖峰（估算）約 100 → 60 MB。

沒有改走串流路徑：串流路徑（> 64 MiB）的出版品 id 帶著計畫，同一檔在兩條路徑得到不同的書，閾值改小會讓既有書庫的重匯變成重複；上面兩項修正已讓 24 MiB 的書在 128m 有足夠餘裕。

驗證：多類別（`LocalZ*`＋`LocalLargeText*`＋`LargeTextImport*`）以 `SHINSOU_PERF_HEAP=128m` 在隔離的工作樹副本重複執行，見 `docs/reports/0013` §9.2。

### 8.8 第三輪審查（2026-11-27）：資料描述子缺漏、跨程序暫存、檔名編碼覆寫、說明檔名稱

- **資料描述子缺漏不連累下一本**（#4，`ZipEntryRegions.kt`）：有描述子旗標但資料後面沒有描述子時，該項目的區段止於資料尾，只有它是 `DESCRIPTOR_MISMATCH`；以前把猜的描述子長度（12／16／20／24 位元組）算進區段，伸進下一個本地標頭，下一本也被標成 `OVERLAPPING_DATA`。真正的重疊（宣告的資料大小伸進別人的標頭）仍照舊標記。
- **跨程序的暫存清理由 OS 檔案鎖決定**（#5，`ImportScratchDirectory` ＋ `ScratchFileLock`〔expect／actual：JVM／Android `FileChannel.tryLock`、iOS `flock(LOCK_EX|LOCK_NB)`〕）：session 的第一個檔案之前先建立並鎖住 `<session>.lock`，直到 `close` 才放。`sweepStale` 對每個沒有「本程序活著」的 session 試取它的鎖：取得 → 擁有者已結束（被殺也一樣，OS 在程序結束時放鎖）→ 連同檔案與鎖檔一起刪；取不到 → 另一個程序的活 session，整組不動。沒有鎖檔的殘檔（舊版留下的）照舊刪。鎖檔被別的程序的清理在「建立之後、上鎖之前」刪掉的競態：上鎖後確認檔案還在，不在或鎖被占用就換新的 session 名稱重來。程序內登記簿與鎖保留。桌面的單一實例鎖在 macOS 不涵蓋，所以同一資料目錄的第二個程序是可能的；iOS 的小工具不共用此目錄。測試：`ImportScratchTwoProcessTest` 開兩個 JVM（一個活著、一個被 `destroyForcibly`），第三方清理後活的檔案還在、死的被掃，活的正常結束後目錄為空。
- **檔名編碼覆寫一致**（#6）：單一 `.cbz` 也走批次（`isBatchImport`），所以摘要的覆寫對它有效；覆寫入口（`legacyNames`）改為「任一名稱含非 ASCII 且壓縮檔沒有宣告 UTF-8」，位元組剛好是合法 UTF-8 的 CP437 名稱也算；摘要只在「一本成功」且名稱是**真的猜了碼表**（`guessedNames`：位元組不是合法 UTF-8）時取代直接開書——合法 UTF-8 的無旗標名稱仍直接開書（猜錯的機率極低），摘要在其他情況（多本、失敗、略過）本來就出現。重選沿用原匯入的選項（`LocalImportActivity.importOptions`：同步本文、總是詢問 TXT 編碼）。重選與自動得到同一本書，取決於 CBZ 以原始封存位元組／原始名稱識別（見 0013 §9.E 與本輪發現 2）；測試 `LocalZipBooksRound3Test`。
- **說明檔名稱只認整個檔名**（#8）：`isReadmeName` 不再用「含有」；略過原因的文字改為「漫畫頁面旁的文字檔」，9 個語系都改。
- **真實書籍批次要求逐 ZIP 驗收**（#9，`RealBookBatchImportTest`）：`SHINSOU_REAL_BOOKS_MODE=accept`（設了 `SHINSOU_REAL_BOOKS_EXPECTATIONS` 時的預設）每個 ZIP 都要有期望行，書名、略過與失敗的**完整名稱與數量**都要吻合（不再用雙向子字串）；期望檔裡的檔案不在目錄中也失敗；通過時印 `ACCEPTANCE PASS`。沒有期望檔的 `discover` 只做盤點：列 `BOOKS_INVENTORY`、寫 `*.zipbooks.tsv`、印 `ACCEPTANCE NOT RUN`，不再印 `BOOKS_OK`。

### 8.9 第四輪審查（2026-11-27）：CBZ 來源證據的索引、資料庫格式 7、備份格式 3（發現 1、3、4、8）

使用者決定：舊版 App 不必讀新資料（與大型書格式的決定相同），舊版遇到新資料要**乾淨地拒絕**，新版沒有限制。

- **來源證據** `Acquisition.sourceEvidence`（可空；為空不寫入）：封存的原始名稱位元組加頁面摘要的雜湊（`ImageSequenceIdentity.rawSourceId`），與檔名編碼無關。寫入條件：名稱不是 UTF-8、名稱含 U+FFFD，以及下面兩種「靠證據才分得開」的情況（現行鍵被另一個封存占用、可能是舊版書的第二份）。UTF-8 名稱的一般 CBZ 沒有任何變化。
- **證據索引**（資料庫表 `content_source_evidence(evidence, publication_id)`，`WITHOUT ROWID`、主鍵 `(evidence, publication_id)`、外鍵 `ON DELETE CASCADE`；`PublicationStore.findBySourceEvidence`）：寫 publication 的同一個交易維護（`ContentPublicationTables.writeSourceEvidence`），`deletePortableGraphRows` 與 `deletePublicationReplicaRows` 也清。匯入新漫畫以索引查證據、只讀命中的書，不再 `allOutlines()`（以前在交易鎖內解碼整個書庫的 outline）。舊資料庫（表不存在）第一次開啟時由已存在的 acquisition 補建索引（`createSourceEvidenceIndex`）。
- **資料庫格式 7**（`ContentTransactionSchema.SOURCE_EVIDENCE_VERSION`）：與格式 6（外部 metadata，§6.2）同一種「用到才標記」：第一個帶證據的 acquisition 寫入的同一個交易把 `content_transaction_schema.format_version` 升到 7（開啟時補建索引發現有舊證據也標記），`readsUpTo = 7`。舊版（讀到 6）開啟時 `SchemaTooNewException`「format 7，up to 6」，在讀任何 row 之前拒絕；沒有帶證據書的資料庫維持 5（或 6），舊版照常能開。沒有改成「每個資料庫一律升 7」：絕大多數使用者沒有這種 CBZ，不必讓他們不能降版。
- **備份格式 3**：狀態含帶證據的 acquisition 時一律以分段格式（format 3，container version 2）寫出（`BackupV2PortableState.hasSourceEvidence`），只讀 format 2 的舊版以 container 版本拒絕，而不是在 JSON 欄位上解碼失敗；沒有帶證據的書庫仍是 format 2，逐位元組不變。還原走 `REPLACE_PORTABLE_GRAPH`，同一個寫入路徑，索引與格式標記一併重建。
- **同步 v3** 不帶證據（本輪由另一條線處理，見 0013 §9.H）。
- **量測**（`SourceEvidenceIndexTest.theLookupDoesNotGrowWithTheLibrary`，合成書庫 5,000 本：每本 1 個 unit，其中每 50 本是 200 章的切分小說，每 100 本有證據；JVM／SQLite JDBC，本機）：舊作法（`allOutlines()` 後過濾，每次匯入一次）約 100 ms；索引查詢＋讀命中的那一本約 4 ms，與書庫大小無關（查詢是索引搜尋）。

### 8.10 第四輪審查（2026-11-27）：暫存身分、本文標題線索與同步、覆寫入口、CBZ 略過、驗收（發現 2、5、9、10、11）

- **暫存目錄以真實路徑為身分，不重開已持有的鎖檔**（發現 2）：`ImportScratchDirectory` 的程序內登記簿改以真實路徑（`canonicalDirectoryKey`：存在的最長前綴取 `canonicalize`，符號連結解開）為鍵，所以同一個目錄的別名（符號連結）看到同一批活著的 session。JVM 的 `ScratchFileLock` 另有程序內「已持鎖」集合（鍵：真實路徑與檔案鍵〔inode〕）：JVM 的檔案鎖是**每程序、每檔案**的，對已被本程序鎖住的檔案再開一個 channel、`tryLock` 失敗後關掉它，會連擁有者的鎖一起放掉（macOS 上可重現：別名掃描之後，另一個 JVM 掃掉了活著的 session）；現在已持有的檔案**根本不再被開第二次**。iOS 的 `flock` 是每個**開啟的檔案描述**的：第二次 `open` 得到自己的描述，`flock(LOCK_EX|LOCK_NB)` 與擁有者衝突而失敗，關掉它不影響擁有者的鎖，所以不需要程序內集合（只編譯、未在 iOS 上執行）。測試：`ImportScratchTwoProcessTest.aSweepThroughASymlinkAliasInTheSameJvm…`（別名掃描回傳 0、檔案仍在、第二個 JVM 掃描也回傳 0）。
- **本文的標題線索跟著計畫存起來**（發現 5；使用者決定：**保留檔名線索**）：`TextSplitPlan.titleHint`（可空；為空不寫入）記下「找章節時用的書名」。它說的是章節**怎麼找到的**，不是章節**是什麼**，所以**不計入 `digest()`**（摘要是去掉線索後的規範 JSON 的雜湊）：同樣的章節不論檔名都是同一本書；沒有線索的舊計畫 JSON 與摘要逐位元組不變（黃金測試不動），既有書庫照常讀，沒有線索視為舊行為（以書的儲存標題找）。每條「重新找章節」的路徑都用存起來的線索，不用當下的書名或檔名：重新切分預覽（`LocalTextLibrary.detectedSplitOf`）、背景轉換（`LocalTextMigration`）、重匯預覽（`splitQuestion` 用已存計畫的線索）、閱讀器目錄（`TypedReaderContentSession.tocTitleHint` ← 載入器依該單位的計畫取線索 → `UnifiedReaderSlot.tocTitleHint`；不再傳 `Manga.title`）、使用者編輯過的計畫（`LocalTextSplitQuestion.titleHint` → `TextSplitEditor` 重建計畫時帶回）、大文字（`largeTextSplit(…, titleHint)` 與 `enforcingLargeTextRules`）。還原（備份）原樣帶回計畫 JSON。`ContentTransactions` 比對既有計畫時忽略線索（同樣章節、不同線索不是衝突）。
- **同步 v3 帶「這本書怎麼做出來的」**（發現 5(b)）：`local:<uuid>` 書庫記錄多一個欄位 `source`（值為 JSON 物件，欄位名稱與大小都在伺服器的檢查範圍內：欄位名 `^[a-z][A-Za-z0-9]{0,63}$`、一筆記錄的欄位 ≤ 16 KiB，不必改伺服器）：`{"v":1,"unsplit":true}`（沒切分的書）或 `{"v":1,"digest":"<計畫摘要>","hint":"<書名線索>","plan":"<規範計畫 JSON>"}`（`plan` 只在 ≤ 6,000 字元時附上；較大的計畫只送摘要與線索，收方用文字與線索重算，摘要相同才採用）。**版本**：值內的 `v`；收方遇到不認得的版本或讀不懂的值就忽略（不當資料、不報錯）；舊版 App 不讀這個欄位也不動它（`records.md` 規定未列出的欄位原樣保留），所以不會被弄壞，只是得不到這個功能（使用者決定舊版不必支援）。送方：`SyncPromoter.promoteLocalLibraryExtras` 在 `local:` 記錄的 title／author／contentKind 旁加上（`SyncLocalSource.of`）。**收方**：書還沒匯入的 `local:` 記錄照舊停在 `local_content_missing`；`SyncV3Service.waitingLocalSources()` 把它們的 `source` 交給匯入端（`LocalContentManager(syncedSources = …)`，由 `ShinsouComposition` 接上），匯入時 `heldTextChoice`／大文字的 `storedLargePlan` 在本機沒有這份檔案的任何書時，找「用這份檔案的基底 id 加上該計畫的後綴能得到那個出版品鍵」的來源（與找本機已存計畫同一個判斷：`publicationKeyFor(base + suffix) == key`），找到就用它的計畫（送來的完整計畫，或用線索重算且摘要相符者）；沒切分的來源則強制不切。結果：同一個檔案不論檔名，在另一台裝置匯入得到**同一個出版品鍵、同樣的章節 id**，之後的同步週期（或 `retryPendingRemote`）把停著的書庫／歷史／進度記錄套上去。找不到相符的來源（計畫被使用者調整過且太大、偵測器版本不同）時照沒有同步的方式匯入。限制：兩台裝置**各自先匯入**同一個檔案（沒有經過同步）得到兩本書，不會被合併；CBZ／EPUB 不帶來源（EPUB 的計畫不依書名，CBZ 的身分見 §8.9，且名稱證據不上傳）。
- **格式標記**：計畫 JSON 多了 `titleHint` 欄位，舊版的計畫讀取器不認識它（不容許未知鍵）。含線索的計畫與來源證據一樣「用到才標記」：第一個帶線索的計畫寫入時把內容資料庫標為格式 7（`ContentPublicationTables.writeSourceEvidence`，同 §8.9 的 `SOURCE_EVIDENCE_FORMAT_SQL`；舊版開啟時 `SchemaTooNewException`），含線索的狀態備份以格式 3 寫出（`BackupV2PortableState.hasSourceEvidence` 同時看線索，`splitPlanJsonCarriesTitleHint`）。沒有新的版本號：疊在 §8.9 的 7／3 上。
- **覆寫入口**（發現 9）：`legacyNames`（無旗標的非 ASCII 名稱，包含位元組剛好是 UTF-8 的）的單本批次仍直接開書，但多出一則快訊「這個檔案內的圖片檔名可能不是用正確的編碼讀取。」與按鈕「以其他編碼重新讀取檔名」（`AppMessages.showWithAction`），按下去顯示摘要，摘要的六個編碼按鈕照舊。名稱真的被猜的（`guessedNames`）仍以摘要取代開書。**請求由全域層處理**：`LocalImportNameEncodingRetry`（`ShinsouApp` 內）而不是 More 頁；請求在選擇器**真的要開啟**那一刻（`startLocalImport` 的 `onPickerStarting`）才放掉，而不是在判斷時；有別的長工作在跑時請求保留、對使用者說一次（`IMPORT_NAME_ENCODING_WAITING`），工作結束後自動開啟；啟動中（`nameEncodingRetryLaunching`）不會重複要求。判斷是純函式 `nameEncodingRetryStep`（有測試）。三則新字串在 9 個語系都有。
- **CBZ 的略過清單**（發現 10）：`cbzSkipped` 把 CBZ 裡沒進漫畫的東西全部列出（TXT 依說明檔規則：只有短的說明檔名稱靜默；EPUB 與巢狀壓縮檔 → `NESTED_ARCHIVE`；不支援的類型；有問題的圖片 → `INVALID_ENTRY`），以前只轉送 `skipped`（巢狀／不支援）。
- **真實書籍驗收**（發現 11）：`RealBookBatchImportTest` 讀期望檔時拒絕未知的種類（`book`／`skip`／`fail`／`waive`），書改以**壓縮檔內的完整路徑**比對（`LocalBatchImportLog.importedFrom` 記每個匯入的出版品來自哪個項目）並比對數量；`accept` 模式下**期望檔是唯一的豁免來源**（`waive` 行；設了 `SHINSOU_REAL_BOOKS_EXPECTED_FAILURES` 直接報錯而不是被忽略）。

### 8.11 批次中的分章預覽（2026-11-27，iPhone 驗收回報）

問題：多選或選 ZIP 走批次，TXT 不顯示分章預覽，EPUB 也不會問，並且非互動的 EPUB 會以版面 EPUB 暫存（`prepareNewEpub` 的 `offerText` 需要 `interactive`），所以沒有轉成標準閱讀器（富文字）格式。

行為（使用者決定）：
- `importLocalBatch` 新增 `chooseTextSplit`（預設 null：同步、還原與既有測試不變）。UI 傳入 `LocalImportActivity.chooseTextSplit`。批次中每一本 TXT／EPUB（直接選的或在 ZIP 內的）依序顯示與單檔相同的預覽；EPUB 預設為富文字，與單檔一致。
- 批次的預覽多一個按鈕「其餘都用自動分章」（`LocalTextSplitQuestion.offersApplyToRest` → `LocalTextSplitChoice.applyToRest`）：目前這一本用預設計畫（等同按「重設」後匯入），其後每一本都不再詢問（`LocalTextImportQuestions` 記住這個答案）。其後的 EPUB 仍成為富文字、用預設計畫（新旗標 `LocalTextSplitRequest.preferRich`：非互動但偏好富文字）；只有必須保留版面的書才以 EPUB 版面匯入（既有的版面必要判斷）；其後的 TXT 用偵測到的章節。
- 在批次中取消預覽只略過那一本（`LocalImportCancelledByUser` 在 `LocalBatchImport.runBook` 轉成 `USER_SKIPPED`，該本已寫的資料由 `importBook` 的 `undo` 取回），其餘繼續；單檔取消仍取消整個匯入。
- 編碼提問不變。

書庫已有的書（§8.3 重用規則、reports/0013 §9.G）：**不問、沿用**。單檔匯入對這類書的行為不一：已有富文字的 EPUB 不問；已有舊純文字或版面版的 EPUB 與已有計畫的 TXT 會問（預覽以既有計畫為預設）。批次維持原本的語意，以確保身分測試與「不重複建立」：`heldEpubText` 在 `reuseHeld` 時不再因 `ask` 而略過（書庫已有富文字／純文字就直接是那一本，也不問升級）；TXT 在 `reuseHeld` 且已有儲存計畫時不問、以該計畫匯入（一般與大型文字路徑皆然）；書庫已以版面持有的 EPUB 維持版面（`prepareNewEpub` 的 `keepsHeldLayout`），不會因為被詢問而轉成富文字、變成另一本。只有書庫沒有的書才被詢問。

**審查修正（2026-11-27，reports/0013 §9.K）**：
- **「其餘」旗標在該本匯入成功後才生效**：`LocalTextImportQuestions.run` 在 `runRound` 回傳非 null 後才設 `applyingToRest`；作答只設該輪的 `Round.applyToRest`。儲存檢查丟出 `TextSplitTooLargeException` 時該本重問（`previousPlanTooLarge`）並清掉該輪旗標。預覽在預設計畫估算超過儲存上限時停用「其餘都用自動分章」。必須保留版面的 EPUB 提示（`LayoutRequiredNotice`）在批次中同樣提供這個按鈕（`keepEpubLayout = true` 加 `applyToRest = true`）。
- **舊版純文字正文遺失**：書庫對該檔案只有舊版純文字、且其正文遺失（僅還原中繼資料）時，匯入被拒絕（`LocalImportFailureReason.HELD_BODY_MISSING`）：批次記為失敗並繼續，不升級、不建立第二本；有詢問者的單檔匯入同樣在提問前拒絕。沒有詢問者的單檔匯入維持 §8.3（不重用）。
- **等待作答不持有匯入鎖**：`importBook` 仍持鎖做整本，但 `importTypedDocument` 把 `MutexLockGap` 交給 `LocalTextImportQuestions.run`：問題（編碼、分章）在放掉鎖的狀態下等待，回答後以不可取消的方式重新取得鎖再重試該次嘗試（提問都在寫入之前，且僅在 `library.changes.isEmpty()` 時放鎖，所以沒有半成品可被他人看到；書庫身分在重試時重新檢查）。暫存寫入、提交與回復都仍在鎖內。單檔匯入走同一條路徑，同樣受益；單檔一次選多個文件且前面的已寫入時不放鎖（維持原樣）。

**再審查修正（2026-11-28，reports/0013 §9.L）**：
- **放鎖等待後的答案要對照書庫現況**：提問時記下書庫對該檔案的持有狀態（`LocalTextSplitChoiceRequired.heldState`，TXT 為其儲存計畫的鍵加「單一單元是否沿用」，EPUB 為富文字／舊版純文字／版面版的鍵與各自是否無正文）。作答的重試帶 `LocalTextSplitRequest.answeredAgainst`，重新取得鎖後以同一函式重算；不同就丟 `LocalTextSplitAnswerStale`，`LocalTextImportQuestions` 丟棄計畫、版面與升級的答案，從最新狀態重走（上限 4 次）。批次（`reuseHeld`）重走時書庫已有該書就沿用既有身分、不再問；**互動單檔**重走時依最新狀態：有既有計畫的書再問一次（預覽預設為既有計畫）、已有單一單元或富文字的書直接沿用、無正文的富文字以它自己的計畫補回。狀態沒變時行為與以前相同（使用者改過的計畫照用）。
- **快取只存檔案資料**：`LocalResolvedTextCache` 只存各解碼提示的解碼結果（`TextDecodeMemo`，位元組解出什麼），`ResolvedText`（匯入身分、要取代的其他讀法）每次嘗試重算，因此等待期間改變的標題不會留在快取裡。大型文字本來就每次重算。
- **EPUB 版本的解析在版面判斷之前**：`stageEpubAsRich` 開頭先解析書庫持有的版本（含版面版）。規則統一：**只有「無正文的舊版純文字」是唯一持有版本時才拒絕**（`HELD_BODY_MISSING`），互動單檔在版面提示之前就拒絕；與無正文的可補回富文字（或任何富文字／版面版）並存時，被選中的版本走自己的計畫路徑，不問、不升級，無正文的純文字不提出升級。
- **失敗的轉換只回復自己的變更**：轉換器、升級器、重新分章、還原為 EPUB 的 `finally` 以 `LibraryWrites.undoSince(mark)` 只回復本次嘗試寫的紀錄，同一次單檔匯入前面已寫的 TXT 保留；整體失敗或取消時外層 `undo` 仍回復全部。
- **「其餘」旗標隨結果回傳**：`LocalTextImportQuestions.run` 回傳 `LocalTextImportAnswer(result, applyToRest)`，`LocalBatchImport.importBook` 在 supersede 收尾寫入成功後才套用（`applyToRestFrom`）；該本在收尾失敗、被回復並記為失敗時，旗標不生效，下一本照常預覽。
- **介面**：`ChapterSplitPreview` 以 `produceState<Boolean?>(null, editor)` 取得「預設計畫放得下」，估算完成且確定放得下才啟用「其餘都用自動分章」。
