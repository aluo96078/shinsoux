# 0012 極端 EPUB 壓力測試：T0／T1 桌面 JVM 結果

- 日期：2026-11-25
- 範圍：docs/architecture/0012 的 T0（Kotlin 產生器）與 T1（桌面 JVM 矩陣）。只量測與回報，**沒有修改任何產品程式碼**。
- 環境：Mac（Darwin 27）、JDK 21、Gradle 9.4.1、測試 JVM 預設 `-Xmx128m`（`SHINSOU_PERF_HEAP=128m`），D1b 另跑 `-Xmx96m`。
- 原始數據：`feature-reader/build/reports/0012-stress.txt`（每次執行附加一筆，含 cause chain 與堆疊）。

## 1. 新增的測試工具（只有 desktopTest 與 build 的測試環境變數）

| 檔案 | 內容 |
|---|---|
| `feature-reader/src/desktopTest/kotlin/dev/shinsou/kmp/local/ExtremeEpubSource.kt` | `ExtremeEpubSpec`、`ExtremeEpubSource`：依 offset 產生、決定性；STORED、DEFLATE（初始化壓一次只記大小與 CRC，讀取時重壓，只保留最後一個 entry 的壓縮游標，往回讀會重啟）、DEFLATE 的「stored block」快速模式（不可壓縮內容，如圖片，供 4.5 GiB 使用）；classic／ZIP64 end／ZIP64 full 三種封存形式（AUTO 依大小與 entry 數決定）；可設定 spine 文件數與大小、文件種類（散文、帶 id 的章節、30 MB 無標籤長段落、極高密度 block／span）、nav（平面、四層、80 層鏈、fragment 全指向第一份文件、標籤長度與樣式、斷鏈、重複）、NCX（含只有 NCX 的 EPUB 2）、page-list、圖片、額外 entry、中央目錄補到指定位元組、壓縮比探針 |
| `.../ExtremeEpubSourceTest.kt` | 一般單元測試（進 CI，約數秒）：三種 ZIP 形式下 `java.util.zip.ZipFile` 與專案 `BoundedEpubArchiveExtractor`（內部是 `ZipArchiveReader`）逐 entry 比對大小、壓縮大小、位元組；任意 chunk／倒著讀結果一致；各種 nav 形狀可被 XML 解析；**E4**：entry 恰好 100,000 成功、100,001 受拒；中央目錄恰好 8 MiB 成功、多 1 byte 受拒；10 萬個約 62 字元檔名先撞中央目錄上限；**E6**：壓縮比 199 成功並真的能展開、201 受拒 |
| `.../ExtremeStressHarness.kt` | 量測工具：結果分類（成功／降級／受控拒絕／失敗）、耗時、取樣 heap 峰值（含未回收垃圾，是上界）、內容目錄磁碟峰值（掃目錄，取樣間隔 ≥ 0.3 秒，是近似值）、開章 p50／p95（第一、最後、隨機 20 章，seed 固定）、測後 scratch／blob／暫存目錄、拒絕時書庫是否不變、OOM 與 cause chain |
| `.../ExtremeEpubStressTest.kt` | gated 測試（`SHINSOU_PERF_EXTREME=1`、`SHINSOU_STRESS_SCENARIO=<id,…|all>`），每個情境以富文字與 EPUB 版面各匯入一次；`SHINSOU_STRESS_MODES=RICH|EPUB` 只跑一種；`SHINSOU_STRESS_WRITE=<id>` 把該情境的書寫成實體檔（取代計畫中的 `writeStressEpub` Gradle 任務，未建立 Gradle 任務） |
| `.../StressEpubFileImportTest.kt` | gated：`SHINSOU_STRESS_FILE=<path>`，以富文字與 EPUB 版面各匯入一次並開章，記錄同樣的指標；已用自己產生的小檔（S0，0.8 MB）驗證可用，檔案只讀不改不刪 |
| `feature-reader/build.gradle.kts` | 只加了 `inputs.property`，讓 `SHINSOU_STRESS_*`、`SHINSOU_PERF_EXTREME` 變更時 Gradle 不會把測試判為 UP-TO-DATE 而略過 |

品質檢查：`./gradlew :feature-reader:desktopTest`（不帶 gated 變數）通過；`./gradlew detektProduct` 通過；`scripts/ci/check_baselines_shrink.sh HEAD` 通過（沒有新增 baseline，數字只減不增）。

## 2. 結果表

欄位：開章 p95 為成功匯入後開 ≤ 22 章的 p95（毫秒）；「—」表示沒有成功匯入。heap 為取樣峰值（MB，含垃圾）；磁碟為內容目錄（blob＋scratch）取樣峰值（MB）。拒絕時書庫皆不變、scratch 為 0、暫存目錄已刪（除非備註另有說明）。

| 情境 | 平台 | -Xmx | 模式 | 結果 | 耗時 | heap 峰值 | 磁碟峰值 | 開章 p95 | 備註 |
|---|---|---|---|---|---|---|---|---|---|
| S0 冒煙（12 份文件，巢狀 nav） | 桌面 JVM | 128m | 富文字／EPUB | 成功／成功 | 1.2 s／0.3 s | 56／58 | 1／2 | 46／24 ms | EPUB 版面的章數是頂層 nav 項目數（2） |
| C1 5 萬 nav＋5 萬文件（1.06 GB） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 3.8 s | 116 | 0 | — | 先在 **OPF（5.1 MiB）** 超過 4 MiB 被拒，沒走到 nav（6.4 MiB）；訊息 `Invalid EPUB XML at OEBPS/content.opf: EPUB XML exceeds the configured size limit` |
| C1n 5 萬 nav 項目＋3,000 文件（nav 6.8 MiB，其餘很小） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 0.6 s | 92～100 | 0 | — | 整本拒絕，沒有退回 spine 分章；訊息沒有大小也沒有建議 |
| C7 只有 NCX、5 萬文件 | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 3.7 s | 77～80 | 0 | — | 同 C1，OPF 先被拒 |
| C7n 只有 NCX、4 萬項、3,000 文件（NCX 6.5 MiB） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 0.6 s | 93～99 | 0 | — | 同 C1n，訊息指向 `OEBPS/toc.ncx` |
| C2 四層、2 萬葉（22,110 項，nav 3.1 MiB，2 萬文件） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 27～29 s | 122～125 | 0 | — | `EPUB persisted metadata exceeds the persistence limit`；拒絕發生在整本解析完之後，heap 逼近上限 |
| C3 巢狀 80 層（80 份文件） | 桌面 JVM | 128m | 富文字／EPUB | 成功／成功 | 1.7 s／0.9 s | 102／60 | 1／2 | 42／23 ms | 80 章全保留，沒有截到 64 層（可接受） |
| C4b 一份 30 MiB＋8,000 fragment | 桌面 JVM | 128m | 兩種 | **失敗（OOM）** | 1.4 s／0.9 s | 108／102 | 0 | — | 探測階段整份解碼成字串；見問題 5。降低尺寸的界線見 §3 |
| C4 一份 100 MiB＋8,000 fragment | 桌面 JVM | 128m | 兩種 | **降級後無法開章** | 5.2 s／4.1 s | 80／95 | 204 | 開章失敗 | 問詢回報 `LAYOUT_REQUIRED／TOO_LARGE`，只提供 EPUB 版面，匯入成功（磁碟 2.0 倍），但唯一一章打不開（`EPUB renderer resource exceeds the per-response limit`）；見問題 4 |
| C5 標籤 10 KB＋emoji/RTL＋斷鏈＋重複（含 U+0085） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 0.3 s | 81～86 | 0 | — | `EPUB navigation point is not bounded and printable`；拆解見 C5a～C5h |
| C5a 300 項、標籤 10 KB | 桌面 JVM | 128m | 富文字／EPUB | 成功／成功 | 3.2 s／4.2 s | 84／118 | 6／22 | 16／14 ms | 標籤截到 160 字未驗證 |
| C5b／C5b1～4 emoji、RTL、bidi override、零寬字元 | 桌面 JVM | 128m | EPUB | 成功 | 1.5～2.3 s | 60～86 | 9 | 5～11 ms | 另外四種各自與合併都成功 |
| C5c 每 7 項一個斷鏈、每 5 項重複目標 | 桌面 JVM | 128m | 富文字／EPUB | 成功／成功 | 2.3 s／2.2 s | 85／89 | 6／11 | 9／14 ms | 富文字 300 章（改用標題分章）；EPUB 版面 207 章（斷鏈略過） |
| C5d nav 標籤含 U+0085 | 桌面 JVM | 128m | EPUB | 受控拒絕 | 23 ms | 48 | 0 | — | 整本拒絕；見問題 3 |
| C5e 標籤內有換行、tab、縮排 | 桌面 JVM | 128m | EPUB | 受控拒絕 | 17 ms | 45 | 0 | — | 整本拒絕；見問題 3 |
| C5f 只有標籤前後的換行與縮排 | 桌面 JVM | 128m | EPUB | 成功 | 2.5 s | 65 | 9 | 7 ms | 前後空白會被修剪 |
| C5g／C5h 標籤中間一個換行／一個 tab | 桌面 JVM | 128m | EPUB | 受控拒絕 | 24 ms | 45 | 0 | — | 整本拒絕；見問題 3 |
| C6 page-list 10 萬項（nav 5.2 MiB） | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 28 ms | 76～89 | 0 | — | 計畫預期成功（「不影響分章」），實際整本被 4 MiB 限制拒絕；見問題 2 |
| D1 一段 30 MB 無標籤長段落 | 桌面 JVM | 128m | 兩種 | **失敗（OOM）** | 0.5 s | 90～95 | 0 | — | 界線：8,000,000 bytes 兩種都成功（heap 124；4,000,000 bytes 時開章 79／128 ms）；16,000,000 bytes 兩種都 OOM |
| D1b 4 份 250,000 block／400,000 span 的文件（各 33 MB） | 桌面 JVM | 128m | 兩種 | **失敗（OOM）** | 2.9／3.5 s | 126／127 | 0 | — | 界線見 §3 |
| D1b 同上 | 桌面 JVM | 96m | 兩種 | **失敗（OOM）** | 1.7／1.0 s | 88／84 | 0 | — | 界線見 §3 |
| P2a 10,000 份 XHTML | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 7.5 s | 110 | 0 | — | `EPUB persisted metadata exceeds the persistence limit`；見問題 1 |
| P2b 10,001 份 XHTML | 桌面 JVM | 128m | 兩種 | 受控拒絕 | 7.6 s | 114～118 | 0 | — | 同 P2a；10,000 與 10,001 沒有差別，因為先撞到別的上限 |
| PN 3,250 份 XHTML（每份 2 KB） | 桌面 JVM | 128m | 富文字／EPUB | 成功／成功 | 27 s／40 s | 119／126 | 46／61 | 71／46 ms | 3,500 份開始被拒（見問題 1） |
| E1 約 4.5 GiB（4,592 MB）、ZIP64、全部 DEFLATE，600 章含 600 張圖 | 桌面 JVM | 128m | **富文字** | **成功** | 127 s | 118 | 4,704（1.02 倍） | 28 ms | 600 章、1,800 個 blob，匯入後 scratch 0、暫存目錄已刪 |
| E1 同上 | 桌面 JVM | 128m | **EPUB 版面** | **成功** | **1,597 s（26.6 分）** | 118 | 9,249（**2.01 倍**） | 16 ms | 磁碟在 ≤ 2.5 倍門檻內；耗時見問題 7 |
| E4 entry 100,000／100,001；中央目錄 8 MiB／+1 | 桌面 JVM（單元測試） | 預設 | — | 邊界正確 | < 1 s | — | — | — | 100,000 成功、100,001 受拒（`bounded, non-empty entry set`）；8 MiB 成功、多 1 byte 受拒（`central directory exceeds`）；10 萬個約 62 字元檔名先撞中央目錄 |
| E6 壓縮比 199／201 | 桌面 JVM（單元測試） | 預設 | — | 邊界正確 | 3.8 s | — | — | — | 199 成功且實際可展開；201 受拒（`compression-ratio`） |

### 沒有測到或不能判斷的項目

- 「卡住超過 60 秒沒有進度」沒有量測（測試沒有進度回報可觀察；只設了 45 分鐘整體逾時，沒有觸發）。
- 開章是匯入後同一個 JVM 的第一次，樣本最多 22 個；p95 對這個樣本數只是近似。
- C5 的「標籤截到 160 字」、nav 與 NCX 不一致、`linear="no"` 沒有驗證。
- nav 超過 4 MiB 但同時有大小合格的 NCX 時是否改用 NCX：沒有測（產生器目前讓 nav 與 NCX 描述同一份目錄）。
- 失敗後重試、F 類（磁碟不足、中途殺掉、並行匯入）不在這次範圍。

## 3. 界線掃描（128m 與 96m，每筆是獨立 JVM）

單一文件大小與標記密度對 heap 的影響（整本只有該情境所述的文件）：

| 情境與參數 | 128m 富文字 | 128m EPUB 版面 | 96m 富文字 | 96m EPUB 版面 |
|---|---|---|---|---|
| D1b 密集 block／span，每份文件 records（每筆 133 bytes，4 份文件） | 50,000（6.6 MB）成功；70,000 OOM | 20,000（2.7 MB）成功；25,000 OOM | 30,000 成功；50,000 OOM | 15,000 成功；20,000 OOM |
| D1 單一無標籤長段落（bytes） | 8,000,000 成功；16,000,000 OOM | 8,000,000 成功；16,000,000 OOM | 未掃 | 未掃 |
| C4b 單一有 id 的文件＋8,000 fragment（MiB） | 4 成功（55 s、8,001 章、heap 124）；8 OOM（**提交階段，82 s**）；12 OOM | 4、8 成功；12 匯入成功但**打不開**；20 OOM | 未掃 | 未掃 |

結論：計畫問的「是否把單文件上限降到 16 MiB」——在 128m 下 16 MB 的文件已經兩種模式都 OOM，**16 MiB 不夠**；富文字（含大量 fragment 切章）要穩定通過需要降到約 4 MiB，密集標記的文件要看元素數（約 5 萬個 block 為界），EPUB 版面最好把單文件限制在 ≤ 8 MiB（和渲染器相同，見問題 4）。

## 4. 發現的問題

以下都沒有修；請確認要修哪些、方向後再動手。

### 問題 1（高）：spine 文件超過約 3,250 份的 EPUB 兩種模式都無法匯入，計畫的「10,000 章」邊界根本到不了（**已修，見 §7；5 萬／2 萬份文件與 10 萬 entry 的後續見 §10**）

- 現象：P2a（10,000）、P2b（10,001）、C2（2 萬）整本拒絕：`EPUB persisted metadata exceeds the persistence limit`；PN 掃描：2,000／2,500／3,000／3,250 份成功，3,500／4,000 份被拒（`EPUB manifest metadata exceeds the persistence limit`），6,000 份以上改由另一道檢查擋下。文件大小無關，每份文件約佔 1.2 KB 的持久化 JSON。富文字與 EPUB 版面都一樣。
- 附帶：C2 的拒絕發生在整本解析之後，耗時 27～29 秒、heap 峰值 125／128 MB，離 OOM 只差一點。
- 重現：
  - `SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=P2a ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain`
  - 界線：`SHINSOU_STRESS_PN=3250`（成功）、`SHINSOU_STRESS_PN=3500`（拒絕），情境 `PN`。
- 根因：`MAX_CONTENT_METADATA_JSON_CHARS = 4_000_000`（`domain/src/commonMain/kotlin/dev/shinsou/kmp/domain/content/ContentManifest.kt:968`）同時卡 manifest 附件與 publication 的 JSON 長度（`data-content/.../acquisition/EpubAcquisitionService.kt:928`、`:930`）以及 `requirePersistedGraphStringBudget` 的字串預算（`EpubAcquisitionService.kt:953`、`:963`，在 `:738`、`:912` 被呼叫）；上限與章數上限 10,000 不一致，而且在最後一步才檢查。
- 修正建議：(a) 在解析 spine 前先用 spine／manifest 項目數預估並提早拒絕，訊息附上項目數與上限；(b) 把 manifest 拆成多筆（依 unit 或固定項目數分頁）而不是一份 4 MB JSON；或 (c) 至少把章數上限與這個預算對齊，使用者看到「目前最多約 3,000 份文件」而不是「persisted metadata」。

### 問題 2（高，計畫 §7.1／§7.2 的現況確認）：OPF、nav、NCX 超過 4 MiB 時整本拒絕，不退回 spine 分章；page-list 也會讓整本被拒（**已修，見 §7**）

- 現象：
  - C1：5 萬份 spine 文件的 OPF 就是 5.1 MiB（每份文件至少約 100 bytes），在 nav 之前就被拒。實際最多約 4 萬份文件。
  - C1n／C7n：nav 6.8 MiB／NCX 6.5 MiB（文件只有 3,000 份）整本拒絕，沒有退回 NCX 或 spine；訊息 `Invalid EPUB XML at OEBPS/nav.xhtml: EPUB XML exceeds the configured size limit`，沒有實際大小、上限、也沒有告訴使用者可以怎麼辦。
  - C6：page-list 10 萬項讓 nav 達 5.2 MiB，整本被拒；計畫預期成功且不影響分章。
  - 拒絕時書庫不變、scratch 為 0、耗時 0.03～3.8 秒，行為是乾淨的。
- 重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=C1n ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain`（C1、C7、C7n、C6 同理）。
- 根因：`maximumXmlBytes = 4 MiB`（`data-content/.../acquisition/EpubArchive.kt:226`），在 `EpubAcquisitionService.kt:473`、`:1701` 以整份 DOM 解析的方式套用，超過就拋 InvalidPackage，沒有降級路徑。
- 修正建議：照計畫 §7.1：大檔模式下 nav／NCX 改成串流解析（只收 href 與截斷的標籤），上限放寬到 64 MiB，超過才退回 spine 分章；page-list 與 landmarks 不要計入分章用的 nav 解析（或單獨截斷）；OPF 同樣要串流或放寬；訊息補上實際大小與上限。

### 問題 3（中）：nav 標籤中間有換行、tab 或 C1 控制字元就整本拒絕（**已修，見 §7**）

- 現象：標籤 `第1章\n標題1`、`第1章\t標題1`、含 U+0085 的標籤，整本拒絕：`EPUB navigation point is not bounded and printable`（C5d、C5e、C5g、C5h）。標籤前後的空白與換行（C5f）會被修剪所以成功；emoji、希伯來文、bidi override、零寬字元、10 KB 長標籤都成功。排版整齊的 nav 在長標題換行時會長這樣，計畫 C5 預期「成功；標籤截到 160 字」。
- 重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_MODES=EPUB SHINSOU_STRESS_SCENARIO=C5g ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain`（C5d、C5e、C5h 同理；對照 C5f、C5b）。
- 根因：`data-content/.../acquisition/EpubAcquisitionService.kt:1604`：`label.any(Char::isISOControl)`（`\n`、`\t` 都是 ISO control），為真就拋 `:1607` 的 `InvalidPackage`，而不是正規化。
- 修正建議：先把標籤內的空白與控制字元（`\n`、`\t`、C1）折成單一空格再檢查，只在長度超過上限時截斷（計畫的 160 字）；href 與 id 才維持嚴格。這是整本被拒的風險，建議優先。

### 問題 4（高）：8 MiB 以上的 spine 文件可以成功匯入，但章節打不開（**已修，見 §7**）

- 現象：C4（100 MiB 單一文件）匯入成功（EPUB 版面，磁碟 2.0 倍），問詢也只提供 EPUB 版面（`TOO_LARGE`），但開唯一一章失敗：`EPUB renderer resource exceeds the per-response limit`。C4b 掃描中 12 MiB 的文件同樣匯入成功、打不開，8 MiB 可以開（284 ms）。S6 的註解與計畫寫的是 32 MiB，實際渲染器的文件上限是 8 MiB。
- 重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=C4 ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain`；12 MiB 版本：`SHINSOU_STRESS_C4B_MIB=12 SHINSOU_STRESS_MODES=EPUB SHINSOU_STRESS_SCENARIO=C4b`。
- 根因：`EpubRenderMemoryPolicy.maximumDocumentBytes` 預設 8 MiB（`feature-reader/src/commonMain/kotlin/dev/shinsou/kmp/reader/EpubRenderer.kt:83`、`:111`），在載入文件本體時以 `require(reference.byteSize <= maximumBytes)`（`EpubRenderer.kt:1004`、`:1009`）拒絕；匯入端（問詢與 EPUB 匯入）沒有對應檢查，使用者會得到一本打不開的書。
- 修正建議：匯入時就檢查每份 spine 文件是否超過渲染器上限，超過時在問詢訊息明確說明並讓使用者取消，或把渲染器文件上限提高並改成串流回應；兩邊的上限要來自同一個常數。

### 問題 5（高）：單文件大小上限 32 MiB 在 128m 下達不到，OOM 與文件大小無關，取決於解碼後文字與元素數（**已修，見 §8**）

- 現象：見 §3。30 MiB 的普通散文文件（C4b）、30 MB 無標籤長段落（D1）在**探測階段**（兩種模式都會做）OOM；密集標記的文件（D1b）在 EPUB 版面匯入時，單份 2.7～3 MB 就會 OOM（128m），富文字約 6.6 MB。這代表即使把上限降到 16 MiB 也不夠（16 MB 的無標籤段落就 OOM）。
- 重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=C4b ./gradlew ...`（30 MiB）；`SHINSOU_STRESS_SCENARIO=D1b`、`SHINSOU_PERF_HEAP=96m` 與 `SHINSOU_STRESS_D1B_RECORDS=<n>` 掃描。
- 根因：
  - 探測：`RichBookEnvironmentImpl.decodeLenient`（`data-content/.../acquisition/RichBookEnvironmentImpl.kt:101`）→ `StrictTextDecoder.decode`（`TextAcquisitionService.kt:99`）→ `decodeUtf8Sequence`（`TextAcquisitionService.kt:1426`）把整份文件解碼進一個 `StringBuilder`；呼叫鏈 `RichBookEnvironmentImpl.readDocument:24 ← EpubRichText.kt:415（extractRichBook）← :319（analyzeEpubForReading）← EpubAcquisitionService.kt:512 ← feature-reader/.../LocalEpubReadingProbe.kt:135 ← EpubStagingInput.kt:86`。
  - EPUB 版面：`EpubUnitGraphs.scanMarkup`／`readXml`（`EpubUnitGraphs.kt:100`、`:110`）以 `BoundedXmlParser`（`BoundedXml.kt:313`、`:485`、`:552`）建整份 DOM，呼叫自 `EpubAcquisitionService.buildUnit`（`EpubAcquisitionService.kt:730`），記憶體正比於元素數。
- 修正建議：以元素數與解碼後字元數（不只位元組數）設上限；探測階段只讀前段或串流；`scanMarkup` 改用串流標記器只收 `href`／`src`／`url()`；把富文字單文件上限降到約 4 MiB、EPUB 版面降到 ≤ 8 MiB（配合問題 4），超過就在問詢明確降級。

### 問題 6（中）：OOM 被包成 `LocalContentImportException`，而且提交階段 OOM 後留下孤兒 blob（**已修，見 §7**）

- 現象：
  - 所有 OOM 的使用者訊息只是 `Unable to import typed document “…”: Java heap space`（cause chain：`LocalContentImportException ← LocalContentImportException ← OutOfMemoryError`），外層看起來像受控錯誤。
  - C4b（8 MiB 單文件＋8,000 fragment 切成 8,001 章，富文字）在**提交階段** OOM（82 秒後）：公開庫列、publication 都是 0，但 blob 數 **16,002 個**留在 blob 儲存（約 9 MB），沒有被回滾清掉。
- 重現：`SHINSOU_STRESS_C4B_MIB=8 SHINSOU_STRESS_MODES=RICH SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=C4b ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain -i`。
- 根因：包裝在 `feature-reader/src/commonMain/kotlin/dev/shinsou/kmp/local/LocalContentManager.kt:427`（`withFailureReason`）與 `:695`；OOM 發生在 `ContentCommitJournal.encodeJournal`（`data-content/.../table/ContentCommitJournal.kt:64`，序列化 `PersistedReceiptDescriptor`，`:142`），由 `insertCommit`（`:36`）把 16,002 個 receipt 描述一次序列化成單一字串。
- 修正建議：commit journal 分段或串流寫入，或限制單次提交的 receipt 數；OOM 路徑要確保 blob 回滾（或至少在下次啟動的 orphan 掃描中清除，需另行驗證）；不要把 OOM 包成一般匯入錯誤訊息，給使用者「書太大」的明確文字。

### 問題 7（低，效能觀察）：EPUB 版面匯入 4.5 GiB 要 26.6 分鐘，富文字只要 2.1 分鐘（**已修，見下方「問題 7 的修正」**）

- 現象：E1 EPUB 版面 1,597 秒、磁碟 2.01 倍（在門檻內）、heap 118 MB；富文字 127 秒。匯入 20 分鐘後的執行緒傾印顯示主執行緒在提交階段重新讀取並驗證所有 blob（約 9 GB）。
- 重現：`SHINSOU_STRESS_MODES=EPUB SHINSOU_STRESS_TIMEOUT_MIN=90 SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=E1 ./gradlew ...`（需 ≥ 15 GiB 可用空間，程式內有檢查）。
- 根因（以堆疊判斷，沒有逐段計時）：`SqlDriverContentTransactionStore.stageAttachments`（`data-content/.../transaction/SqlDriverContentTransactionStore.kt:730`）→ `InMemoryContentBlobStore.validateAtomicAttachmentsLocked`（`InMemoryContentBlobStore.kt:666`）→ `isIntact`（`:806`）→ `AppPrivateContentBlobFiles.verify`（`AppPrivateContentBlobFiles.kt:378`），對剛寫入的 blob 再做一次完整雜湊。
- 修正建議：本次匯入剛寫入且已驗證過摘要的 blob 在提交時略過重新雜湊（或只抽樣驗證）；這和 S7 實測「改回 EPUB 很慢」同類。

**問題 7 的修正（2026-11-25）**

- **實際根因**：不只提交階段。同一個 blob 在寫入路徑被雜湊多次：寫入時雜湊一次（`HashingSink`）、`seal` 後 `verify` 重讀雜湊一次、`publish` 後 `verify` 再雜湊一次，提交時 `stageAttachments` 的 `isIntact` 又雜湊一次（拆成 N 個 unit 的書是 N 次，每個 unit 都驗證整份封存檔 blob）。
- **修法**（`data-content/.../blob/AppPrivateContentBlobFiles.kt`、新增 `VerifiedBlobFingerprints.kt`，commonMain）：
  - 行程內記住「已驗證的 blob 檔案」：鍵為標準檔名（內含 blob id），值為預期 SHA-256、檔案大小、修改時間。查詢時重新取檔案 metadata，三者與現況都相同才跳過雜湊；檔案被改寫、截斷或 mtime 變動，一律完整重雜湊（失敗就忘記該項）。
  - 剛由本行程寫入的 blob（寫入時已算出 digest）：`seal` 只檢查大小與檔案身分、`publish` 在 `atomicMove` 後確認「大小與 mtime 與 seal 時相同」就記為已驗證，不再讀回雜湊。
  - 其他來源（既有檔案、`openRead`／`read`／`claimExistingVerified`／提交）第一次完整雜湊，雜湊前後 metadata 不變且 mtime 距今 ≥ 2 秒（避開粗時間戳的 racy 視窗，同 git index 的作法）才記住。
  - `openRandomRead`（租約）仍然永遠透過自己的 `FileHandle` 完整雜湊，不信任快取；成功後才把穩定的檔案記起來，讓之後的提交檢查略過。
  - 上限有界：LRU 16,384 筆（每筆約 150 bytes，約 2.5 MB），與書大小無關。`delete`、`deleteCrashFile` 會忘記對應項目。
  - 平台檔案身分：只用 okio `FileMetadata`（`size`＋`lastModifiedAtMillis`），三個平台共用：桌面與 Android 是 `java.nio` 的 `lastModifiedTime`，iOS 是 `NSFileModificationDate`；拿不到 mtime（`null`）的平台不快取，每次完整雜湊（保守）。沒有用 inode（okio 不提供）。
- **完整性保證**：被外部竄改的 blob 只要大小或 mtime 變動就會重新雜湊並失敗。殘餘風險：攻擊者在「同一毫秒」內寫入同樣大小的內容並把 mtime 設成原值（或在本行程寫入後的同一個 mtime 刻度內改寫），無法由 metadata 偵測；這需要有 App 私有目錄寫入權限且刻意回填時間戳，與原本「寫入後被換掉」的威脅模型同級。`seal` 不再讀回雜湊也代表「寫入到磁碟後立刻損毀」要等下次非快取的驗證（租約、重啟後第一次）才會發現。
- **修後量測**（桌面 JVM，`-Xmx128m`）：

| 情境 | 修前 | 修後 | heap |
|---|---|---|---|
| E1（4.5 GiB ZIP64 全 DEFLATE）EPUB 版面匯入 | 1,597 s（26.6 分） | **139 s（2.3 分）**，600 章，磁碟 9,243 MB | 118 MB（不變） |
| LargeRichEpubAcceptanceTest，460 章、1.1 GB：改回 EPUB | 239.6 s | **5.9 s** | 124 MB |

- 新增測試（非 gated）：`data-content/src/desktopTest/.../blob/VerifiedBlobFingerprintTest.kt`：自己寫入的 blob 重複驗證 0 次讀檔；舊檔第一次雜湊、之後不雜湊；mtime 在 2 秒內的檔案不被記住；驗證後改內容（同大小）、改大小、改 mtime、刪除再換檔都重新雜湊並失敗；租約永遠重雜湊；LRU 上限與淘汰；沒有 mtime 的平台不快取。

## 5. 通過的項目

- E1（4.5 GiB、ZIP64、全部 DEFLATE）：兩種匯入都成功，heap 118 MB（-Xmx128m），開章 p95 16／28 ms，磁碟 2.01／1.02 倍，測後無殘留；補上 S6 只測過 STORED 的缺口。
- E4、E6 邊界：extractor 在 100,000／100,001 entry、中央目錄 8 MiB／+1、壓縮比 199／201 的行為都正確。
- 所有拒絕案例（C1、C1n、C2、C5d/e/g/h、C6、C7、C7n、P2a、P2b）書庫不變、scratch 為 0、暫存目錄已刪，磁碟峰值 0。
- C3（80 層）、C5a（10 KB 標籤）、C5b 系列（emoji、RTL、bidi、零寬）、C5c（斷鏈、重複）、C5f 都成功。
- 開章：成功的情境 p95 ≤ 71 ms（門檻 300 ms）。

## 6. 後續

- T2：等你確認要修哪些（問題 1～7 的方向與優先序）。
- 還沒做：A、B 類、D2～D7、E2、E3、E5、F 類與 G 類流程；`StressEpubFileImportTest` 已可用，等 Python 產生的實體檔就能直接跑：`SHINSOU_STRESS_FILE=/tmp/shinsou-stress/out/<file>.epub SHINSOU_PERF_HEAP=128m ./gradlew :feature-reader:desktopTest --tests '*StressEpubFileImportTest*' --console=plain`。

## Python 生成檔的匯入結果（2026-11-25，桌面 JVM，`-Xmx128m`，`StressEpubFileImportTest`）

| 檔案 | 模式 | 結果 | 耗時 | heap 峰值 | 開章 p95 | 備註 |
|---|---|---|---|---|---|---|
| table-complex（0.5 MiB） | 富文字 | 成功，24 章 | 0.9 s | 58 MB | 97 ms | |
| table-complex | EPUB 版面 | 成功，24 章 | 0.4 s | 64 MB | 18 ms | |
| image-webtoon（494 MiB） | 富文字 | 成功，1 章 | 8.5 s | 65 MB | 37 ms | 長圖顯示要在 App 上看（解碼在 UI 端，本測試不涵蓋） |
| image-webtoon | EPUB 版面 | 成功，11 章 | 12.0 s | 72 MB | 29 ms | |
| image-resolution（195 MiB） | 富文字 | 成功，1 章 | 3.0 s | 119 MB | 35 ms | |
| image-resolution | EPUB 版面 | 成功，27 章 | 5.8 s | 104 MB | 78 ms | |
| table-heavy（92 MiB） | 富文字 | **降級**：59 章，其中 2 章打不開 | 11.0 s | 122 MB | 31 ms | 第 0、1 章沒有 layout blob，開啟時丟 `IllegalStateException: no layout` |
| table-heavy | EPUB 版面 | **OOM** | 3.3 s | 127 MB | — | 包成 `LocalContentImportException: Java heap space`；書庫不變 |
| image-heavy（1,026 MiB，13,057 entries） | 兩種 | **受控拒絕** | 11 s | 95 MB | — | `EPUB persisted metadata exceeds the persistence limit`（同問題 1：manifest 項目多也會撞） |
| mixed-1gb（1,035 MiB） | 富文字 | 成功，232 章 | 21.0 s | 86 MB | 21 ms | |
| mixed-1gb | EPUB 版面 | 成功，29 章 | 36.3 s | 122 MB | 20 ms | |

新增發現：

8. **富文字章節沒有 layout 時直接打不開**（table-heavy 第 0、1 章）。應降級成純文字顯示或 EPUB 版面，而不是丟例外。（**已處理，見 §7：產品本來就降級成純文字，丟例外的是測試工具自己的斷言；根因是章節 block 超過 layout 格式上限**）
9. **大型表格章節在 EPUB 版面匯入時 OOM**（table-heavy，92 MiB 書，表格密集的文件）。與問題 5 同根（每份文件建完整 DOM）。（**已修，見 §8**：EPUB 版面匯入改為串流掃描，table-heavy 在 128m 成功，5 章可開。）
10. **問題 1 不只和 spine 數有關**：image-heavy 的 spine 不多，但 13,057 個 manifest 項目同樣讓 metadata 超過 400 萬字元。（**已修，見 §7**；manifest 項目多到超過一本書 1,600 萬字元的書，後續見 §10：metadata 改存 blob）

## 長圖（條漫）：IMG-03、IMG-04（2026-11-25，ui-reader）

### 現況證據（修正前，桌面 JVM，合成圖，`decodeRichImage(bytes, 2048)`）

| 圖片 | 結果 |
|---|---|
| 1080×30000 JPEG／PNG | 解成 135×3750（取樣 8，長邊上限 2,048）；頁面再把整張圖縮到一頁高，寬約 72 px（欄寬 1000、頁高 2000 時：1080×(2000/30000)） |
| 1440×60000 JPEG／PNG（8,640 萬像素） | `TooLarge`，頁面顯示佔位圖；`loadRichPicture` 在讀檔前就以 `declaredPixels > 60,000,000` 擋下 |
| 30000×1080 JPEG／PNG | 解成 3750×135；頁面縮到欄寬，高約 36 px |

結論：疑似缺陷成立。原因有兩層：解碼只限長邊（`RICH_IMAGE_MAX_LONG_EDGE = 2,048`）、像素上限是整張圖；排版（`richPictureSize`）也把長圖縮到一頁內，所以只改解碼尺寸沒有用，必須讓排版把長圖切到多頁。

### 修法

- **排版（`RichImageStrip.kt`、`RichNovelPageSteps.kt`）**：長圖（欄寬下高度超過兩頁，或寬高比 ≥ 10 的全景圖）改為「條漫」。直條漫縮放到欄寬，依頁高切成多片（slice），一片接一片鋪在連續的頁上；全景圖縮放到高度為欄寬（不超過頁高），切成欄寬的列，一頁放得下幾列就放幾列。條漫從新的一頁開始，最後一片之後的文字接在同一頁。切片以累計四捨五入計算邊界，片與片之間無縫、無重疊。一般圖片（含橫幅、略高的插圖）完全走原本的路徑，`richPictureSize` 未改。
- **解碼**：新增 `decodeRichImageTile(bytes, tile)`，每片只解碼該片涵蓋的區域，輸出大小為頁面畫出的大小。每片的輸出受 `RICH_TILE_MAX_PIXELS = 4,000,000`（16 MB）與邊長 4,096 限制，取樣倍率讓解碼出的像素不超過輸出的 4 倍。
- **快取**：`RichImageKey` 多一個 `tile` 欄位；分塊與整圖共用同一個 `RichImageCache`，依位元組 LRU，Android 48 MB、其他 96 MB 的上限不變。分頁只組合目前頁與相鄰頁，所以同時只會有約 3 片在快取。`RichImageCaches.acquire／release` 與 `RichImageMemoryPressureEffect` 本來就管整個快取，分塊自動涵蓋（有測試）。
- **防像素炸彈**：`richImageWithinBudget(width, height)`：照舊 ≤ 6,000 萬像素，或「長邊 ≥ 4 倍短邊、短邊 ≤ 16,384、長邊 ≤ 262,144、總像素 ≤ 4 億」。宣告 30000×30000、16384×50000、10000×10000 的檔頭仍被擋（桌面用 40 位元組檔頭、iOS 用合法的 30000×30000 灰階 PNG 測過，回 `TooLarge`，從不解碼）。16K 圖（15360×8640，IMG-02）因為不是條漫，仍是佔位圖，與 §8.2 預期一致。位元組上限 32 MiB 不變。
- **直排書**：直排書的圖片在版面中本來就是「一個字格大小」的行內圖（`VerticalNovelPage` 以 `glyph.advance` 為邊長），沒有整頁插圖版面，所以條漫在直排下也是依字格大小（即顯示高度）整張取樣解碼：取樣後長邊約 256～2,048，不需要分塊。修法只讓 1440×60000 這類圖不再因像素上限變成佔位圖；直排書的長圖仍只是一個字格，這是直排版面既有的限制，不在這次範圍。
- **點擊全螢幕**：條漫的切片不開全螢幕檢視（檢視器會整張解碼），其他圖片不變。

### 各平台的區域解碼與限制

| 平台 | 做法 | 限制 |
|---|---|---|
| Android | `BitmapRegionDecoder`（JPEG、PNG、WebP、系統支援時 HEIF）解矩形，再縮到指定大小 | **還沒在實機或模擬器上跑**（只有編譯與 detekt）。PNG 的區域解碼要從檔頭掃到該區域，慢於 JPEG。GIF 無區域解碼：整張取樣解到 ≤ 4,000 萬像素再裁（退路） |
| iOS | `CGImageSourceCreateImageAtIndex`（不快取）＋ `CGImageCreateWithImageInRect` 取子圖，分帶（每帶 ≤ 400 萬來源像素）畫進 Skia 的 bitmap | 不套用 EXIF 方向（條漫不處理）。模擬器實測 1440×60000 灰階 PNG 一片 45 ms |
| Desktop | `ImageIO` 的 `sourceRegion`＋子取樣（JPEG 跳過其他列、PNG 逐列膨脹），自訂不複製的 `ImageInputStream` | ImageIO 讀不了的格式（WebP、CMYK JPEG）走 Skia 整張解碼，上限 4,000 萬像素，超過回 `TooLarge` |

### 記憶體預算

- 單片輸出 ≤ 400 萬像素（16 MB）；實際一片 1000×2000 約 8 MB。解碼暫存最多約輸出的 4 倍（≤ 1,600 萬像素），與舊路徑（長邊 2,048 的取樣，最壞約 4,096×3,072）同級；整圖解碼路徑與快取上限都沒有變大。
- 圖片長度與解碼大小無關：測試用同一個 1440×60000 與 1080×30000 都得到同樣的每片大小；連續載入 20 片，快取（20 MB 上限）始終只留 2 片。
- 修正前一張 1080×30000 在快取裡約 2 MB 但幾乎看不見；修正後同時留 3 片約 24 MB，Android 的 48 MB 上限內。

### 修正後結果

- `:ui-reader:desktopTest`（287 項）、`:ui-reader:testDebugUnitTest`、`detektProduct` 全過；`check_baselines_shrink.sh HEAD` 沒有新增 baseline；`:ui-reader:linkDebugTestIosSimulatorArm64`、`:composeApp:linkDebugFrameworkIosArm64` 成功；`:ui-reader:iosSimulatorArm64Test --tests '*Image*'` 33 項全過（含真實 ImageIO／CoreGraphics 解碼的 5 項新測試）。
- 新測試：`RichImageStripTest`（預算、取樣、切法、炸彈、一般圖不變，commonTest 三平台都跑）、`RichImageTileDecoderTest`（桌面真實解碼：1440×60000、1080×30000、30000×1080 的 PNG／JPEG 讀回各片顏色）、`RichStripPagesTest`（分頁與頁面渲染）、`RichStripLoadTest`（快取、acquire／release）、`RichImageTileDecoderIosTest`（iOS 模擬器）。
- 頁面渲染圖（合成條帶色塊，用來看分片接縫）：`/tmp/shinsou-stress/reference/strip-*.png`（`R5_SHOTS_DIR=/tmp/shinsou-stress/reference ./gradlew :ui-reader:desktopTest --tests '*RichStripPagesTest*'`）。

### 已知限制與待使用者實機確認

- 條漫的各頁共用同一個文字位置（版面中只有一個物件字元），所以閱讀進度還原只能回到條漫的第一頁，無法回到中間某一片。
- 全景圖一頁只放得下欄寬大小的列，直式手機上一頁常只有一列，下方留白。
- 要在 Android 實機與 iPhone 上用 `image-webtoon.epub` 看：捲動／翻頁時各片是否有接縫、載入有沒有閃爍、全景圖列的排法是否合適。

## 7. 第一批修正（問題 1、10、2、3、4、6、8）：修法、修後量測與相容性（2026-11-25）

測量方式與前面相同（桌面 JVM，`-Xmx128m`，同一套 gated 測試工具；heap 是取樣峰值、含未回收垃圾）。問題 5、7、9 不在這一批（5、9 見 §8）。

### 7.1 問題 1 與 10：持久化 metadata 的 400 萬字元上限

- **根因（補充）**：不是 spine 本身，而是 `prepare()` 一開始就對**整本書當成一個 unit** 做持久化預檢（`preflightPersistedGraph`），整本書的 manifest／publication JSON 超過 `MAX_CONTENT_METADATA_JSON_CHARS`（400 萬）就整本拒絕；但書以章節為單位儲存時，每章只有自己的 manifest（`EpubUnitGraphs` 已經裁剪），整本當一個 unit 的預檢其實不需要通過。
- **修法（資料格式完全沒有改）**：
  1. 整本預檢改成非致命：超限時 `prepare()` 照常完成，只記下原因（`PreparedEpubAcquisition.wholeBookRejection`）；只有「整本當一個 unit 發佈」（`publish`）才拋出，訊息附上原因，以及「切章也放不下」的原因（`splitFailure`：哪一章、幾個字元、一個 row 的上限）。以章節儲存（`prepareSplit`／`publishSplit`）的路徑不受影響。
  2. **解析前的早期估算**：`prepare()` 在解析完封裝（還沒有雜湊任何 entry、也沒有建任何圖）後，用 resource／manifest 項目／spine／nav 點的數量與字串長度估算持久化字元數（常數與實際 JSON 比對：P2a 估 12,767,887、實際 11,789,035，估算偏高約 8%），超過「一本書能存的上限」（所有章節 manifest 合計 `maximumTotalChars` 16,000,000，或整本一個 row 的上限，取大者）就以 `PersistenceLimitExceeded` 拒絕，訊息列出 spine 文件數、manifest 項目數、entry 數、估算值與上限（約幾份文件／幾個 resource）。OPF 走串流時，在數到第 23,188 個 `item` 就立即拒絕，不先把整份建成樹（C1 的 OPF 5.2 MiB：2.4 秒、heap 90 MB 就拒絕，原本是解析到 OOM）。
  3. 單一章節的 manifest 超過一個 row 時，不再直接退回「整本一個 unit」（等於整本被拒），而是把該章依 spine 文件切成多段（`EpubSplitPlan.splittingChapter`，標題加「(2)」「(3)」…，無標題的章改成編號的 PART），再重試（最多 64 次）。切到一章只剩一份文件仍放不下才拒絕，並說明是哪一章。
  4. 提交階段的記憶體：`prepare()` 的結果不再被探測與匯入各做一次（探測先做的 prepare 現在由「保留 EPUB 版面」的匯入直接沿用，原本小書也是各做一次；10,000 份文件的書少一份約 40 MB 的圖與一次完整雜湊）；選了 EPUB 版面後立即釋放「整本當文字」的分析（約 50 MB）；富文字暫存完成後釋放探測；`ContentManifest.deepImmutableSnapshot()` 變成冪等（已經是快照的不再複製，`referencedBlobs` 快取，store 的回滾快照不再整份深拷貝）；章數 > 256 的 EPUB 提交不再多做一次深拷貝；commit journal 的收據清單改成逐筆編碼（產生的 JSON 與原本逐字相同，`findCommit` 照舊可讀）。
- **取捨（需要你知道）**：
  - 我**沒有**把大量 metadata 改存 blob，也沒有調高 4,000,000／16,000,000 兩個上限。原因：備份的 `portable-state-v2.json` 與備份 manifest 各自內含**全部**書的 manifest（各限 64 MiB），同步 payload 也有上限；調高單書上限等於讓一本書就可能吃掉備份的額度，並且舊版 App 讀不了超過它們上限的 row。所以一本書能存的 metadata 維持 1,600 萬字元（約 12,000 份 spine 文件，或約 23,000 個 resource）。
  - 結果：**spine 10,000 份、manifest 約 2 萬個 resource 以內的書可以匯入**；更大的（C1、C7 的 5 萬份文件、C2 的 2 萬份文件、10 萬 entry）改為**早期受控拒絕**，訊息帶數量。要真的支援 10 萬 entry，必須改儲存格式（metadata 放 blob、備份與同步跟著改），這需要你決定，我沒有做。**（2026-11-25 後續：使用者決定支援，已改成 metadata 放 blob，C1、C7、C2 在 128m 成功，10 萬 entry 在 192m／256m 成功、128m 未達成，見 §10。）**
  - spine 超過 10,000 份（P2b，10,001 份）：既有規則照舊（nav 章數超過 10,000 時兩兩合併到 ≤ 10,000，再因 metadata 預算繼續兩兩合併），P2a／P2b 的 EPUB 版面都合併成約 625 章（每章約 16 份文件）；富文字沒有這個預算問題，P2a 保留 10,000 章。
- **修後量測**：

| 情境 | 模式 | 修前 | 修後 |
|---|---|---|---|
| P2a 10,000 份 XHTML | 富文字 | 受控拒絕（`persistence limit`） | **成功，10,000 章**，54.8 s，heap 127 MB，開章 p50 77／p95 99 ms（22/22） |
| P2a | EPUB 版面 | 同上 | **成功，625 章**，56.0 s，heap 124 MB，p50 19／p95 26 ms（22/22）；提交前 heap 約 54 MB |
| P2b 10,001 份 | EPUB 版面 | 受控拒絕 | **成功，626 章**，52.5 s，heap 126 MB |
| image-heavy（1,026 MiB，13,057 entry） | 富文字 | 受控拒絕 | **成功，7 章**（其中第 6 章有 10,000 張圖，超過一份 manifest 能列的圖數，該章依既有「超過 layout 上限」的設計降成純文字、不含圖，匯入結果 `layoutlessChapters = 1`），28.5 s，heap 124 MB，7/7 章可開，p95 48 ms |
| image-heavy | EPUB 版面 | 受控拒絕 | **成功，10 章**（有 10,000 張圖的章被依 spine 切成 4 段），65.0 s，heap 126 MB，10/10 章可開，p95 249 ms |
| C2 四層 2 萬葉、2 萬份文件 | 兩種 | 解析 27～29 秒、heap 125/128 MB 才拒 | 仍受控拒絕（需約 26.6 M 字元 > 16 M），但**早期**：訊息含 20,000 份 spine 文件、20,001 個 manifest 項目、20,004 個 entry |
| C1／C7 5 萬份文件 | 兩種 | OPF 超過 4 MiB 拒絕（3.7～3.8 s） | 仍受控拒絕，但原因是 resource 數超過一本書的 metadata 上限（OPF 串流讀到第 23,188 個 item 就停），2.4～2.7 s，heap 90～95 MB；**未達「C1、C7 不再被拒」**，見上方取捨 |
| C4b 8 MiB 單文件、8,001 個 fragment | 富文字 | 提交階段 OOM（82 秒，留下 16,002 個孤兒 blob） | **成功，8,001 章**，35.6 s，heap 121 MB |

### 7.2 問題 2：OPF／nav／NCX 超過 4 MiB

- **修法**：`EpubArchiveLimits.maximumLargeXmlBytes`（預設 64 MiB）。≤ 4 MiB 的部分（`maximumXmlBytes`）仍走原本的整份 DOM 解析，所以 64 MiB 以下既有書的行為、id、layout digest 完全不變（`EpubSplitPlan` 的標題、digest 都來自同樣的資料）。4～64 MiB 的 OPF／nav／NCX 改走新的串流解析器（`StreamingXml.kt`：`StreamingXmlParser`，每次一個 64 KiB 的切片，檢查的內容與樹狀解析器一致：名稱、命名空間、實體、字元、DOCTYPE、深度；只收 UTF-8，宣告其他編碼則拒絕）：
  - OPF：只留 package 屬性、`metadata` 裡的 identifier／title／language／meta、`manifest` 的 `item`（只留 id／href／media-type／properties／fallback／media-overlay）與 `spine` 的 `itemref`，建成縮小的樹後交給原本的 `parsePackage`（所以驗證邏輯與錯誤訊息相同）。
  - nav：只讀第一個 `epub:type` 含 `toc` 的 `nav`（page-list、landmarks 與其餘內容不讀，不影響匯入）；標籤截到 200 字元；最多保留前 20,000 個目錄項目（只有 > 4 MiB 的 nav 套用，原本匯入得了的書不受影響）。NCX：`navPoint` 的標籤、`content src`、層級，同樣的截斷與上限。
  - nav 或 NCX 超過 64 MiB：該目錄略過（不是拒絕整本），書改用另一個目錄（EPUB 3 書的 NCX），再沒有就依 spine 分章。OPF 或 container 等超過上限：`XmlPartTooLarge`（仍是 `InvalidPackage` 的子類），訊息含檔名、實際大小與上限。
  - 一個大的 nav 文件在每章的圖裡都是 baseline 資源：原本會因為「讀不了它的引用」讓每章都保留整本的 resource（C1n 因此在 EPUB 版面被拒），現在對超過 4 MiB 的 baseline 文件視為沒有引用。
- **修後量測**：

| 情境 | 模式 | 修前 | 修後 |
|---|---|---|---|
| C1n（nav 6.8 MiB、5 萬項、3,000 份文件） | 富文字 | 受控拒絕 | **成功，3,000 章**，16.4 s，heap 124 MB，開章 p95 35 ms |
| C1n | EPUB 版面 | 受控拒絕 | **成功，1,500 章**（metadata 預算合併），40.5 s，heap 122 MB，p95 32 ms |
| C7n（NCX 6.5 MiB、4 萬項） | 富文字／EPUB | 受控拒絕 | **成功**，3,000 章 15.3 s／1,500 章 38.4 s，heap 127／126 MB，p95 31／42 ms |
| C6（page-list 10 萬項，nav 5.2 MiB） | 富文字／EPUB | 受控拒絕 | **成功**，200 章 2.0 s／50 章 3.6 s，heap 104／97 MB |

### 7.3 問題 3：nav 標籤含換行、tab、U+0085

- **修法**：`navigationPoint` 在檢查前先把標籤交給 `foldNavigationLabel`：標籤含任何 ISO 控制字元時，把含控制字元的「空白＋控制字元」連續段折成一個空格並 trim；**不含控制字元的標籤原樣保留**（連續兩個空格也不動），因為章節標題進了 split plan，plan 的 digest 是匯入 id 的一部分，改了會讓已匯入的書重匯入時變成另一本。href、id 與過長（> 4,096 字元）仍然嚴格拒絕。
- **修後量測**：C5d（U+0085）、C5e（換行、tab、縮排）、C5g（中間換行）、C5h（中間 tab）兩種模式都成功（300 章，1.2～1.9 s，heap 72～83 MB，p95 ≤ 9 ms）。

### 7.4 問題 4：超過渲染器上限的 spine 文件

- **修法**：渲染器的文件上限抽成共用常數 `EPUB_RENDERER_MAX_DOCUMENT_BYTES`（8 MiB，在 data-content；`EpubRenderMemoryPolicy.DEFAULT_MAXIMUM_DOCUMENT_BYTES` 直接用它）。`EpubAcquisitionService.layoutBlocker(prepared)` 找出第一份 XHTML／HTML spine 文件大於它的。匯入時：
  - 詢問流程：該書的問題 `offersEpubLayout = false`（對話框不提供 EPUB 版面，只能選富文字）。
  - 沒有詢問的匯入（預設走 EPUB 版面）遇到這種書：改走富文字（可行時）。
  - 富文字也不可行（例如 > 32 MiB 的單份文件，或固定版面的書）：受控拒絕 `LocalContentImportException`（原因碼 `FILE_TOO_LARGE`），訊息含文件路徑、實際位元組數與上限。
  - 從 store 重新切章的流程（書已經在庫裡）不判定，避免擋住既有的書。
  - 文件上的「32 MiB」與「8 MiB」：富文字單份文件上限 32 MiB（`LARGE_RICH_DOCUMENT_BYTES`）與 EPUB 版面單份文件上限 8 MiB 是兩個不同的限制；0011 §3.5、§6、S6、S7 的敘述已更正（見 0011 §6.1「0012 第一批修正」）。
- **修後量測**：C4（100 MiB 單文件）兩種模式都在 1.0～1.3 秒受控拒絕（heap 72～77 MB），訊息：`its document OEBPS/Text/ch00000.xhtml is 104857342 bytes, over the 8388608 bytes the EPUB layout can show and it cannot be read as rich text either (TOO_LARGE)`；不再有「匯入成功但打不開」。

### 7.5 問題 6：OOM 處理與孤兒 blob

- **原因分類**：`LocalContentImportException` 新增 `reason: LocalImportFailureReason`（`OUT_OF_MEMORY`、`FILE_TOO_LARGE`、`INVALID_FORMAT`、`INSUFFICIENT_STORAGE`、`UNKNOWN`），由例外鏈判定（`OutOfMemoryError`、`TextSplitTooLargeException`、`EpubAcquisitionException.isLimitExceeded`、`InsufficientStorageException`…）。OOM 的訊息改成「裝置記憶體不足」（英文），不再顯示「Java heap space」；OOM 後只做清理與回報，不繼續工作。S8 可以依 `reason` 顯示在地化訊息。
- **孤兒 blob**：`ContentBlobStore.discardPendingReceipts`（放掉收據後立即以 `deleteUnreferencedNow` 的守門條件移除沒被引用的 blob：被任何 manifest 附掛、被讀者釘住、被別的收據持有的都保留）。匯入失敗（非取消）時：`PreparedTypedImport.abandon(failed = true)`、`releasingOnFailure`、`preparedCommit` 失敗都改用它；取消仍只放收據（續傳要用那些 blob，維持原行為）。age-gated 的 orphan recovery 仍是最後的保險。
- **提交階段的記憶體**（C4b 的 OOM 根因）：commit journal 的收據清單逐筆編碼；探測的 prepared 圖在富文字暫存完成後釋放；EPUB 的深拷貝去除（見 7.1）。C4b 8 MiB 現在成功（見 7.1 表）；測試以注入的 OOM 驗證孤兒歸零（見 7.7）。

### 7.6 問題 8：富文字章節沒有 layout

- **根因**：table-heavy 第 0、1 章各有 100,003、100,002 個 block（表格每格一個 block），超過 layout 格式上限 `RichTextLayoutCodec.MAX_BLOCKS`＝100,000，所以依設計「沒有 layout、當純文字讀」（`LargeRichBook.WindowCollector`）。這不是該保留的 layout，不改。
- **開啟時的行為**：產品本來就降級：`LocalTypedContentLoader.readRichLayout` 回傳 null 時閱讀器以純文字顯示，不丟例外；匯入結果回報 `layoutlessChapters`。丟 `IllegalStateException: no layout` 的是**測試工具**（`ExtremeStressHarness` 的 `checkNotNull(session.richLayout) { "no layout" }`），已改成：沒有 layout 但有文字算「降級可開」，記一行說明。
- **修後量測**：table-heavy 富文字 59 章，19/19 章可開（其中 2 章無 layout，以純文字開啟），heap 121 MB，p95 34 ms；EPUB 版面仍 OOM（問題 9，這一批不處理，heap 與修前相同 127 MB）。
- 既有測試 `aRichBookWhoseFirstChapterLostItsLayoutIsStillARichBook` 已斷言這種章載入時 `richLayout == null` 且文字完整。

### 7.7 新增的測試（都不是 gated）

- `data-content/.../EpubStreamedPartsTest.kt`（21 個）：串流與樹狀解析的 metadata 與 package graph 完全相同（含巢狀 nav、NCX、page-list、landmarks）；超過串流上限的 nav 被略過並退回 NCX、再退回 spine 分章；OPF 超限的訊息；container 超過 4 MiB 的訊息；串流解析器在任意切片（1～64 位元組）下事件相同、各種惡意輸入被拒絕、長文字與長註解不佔記憶體；`foldNavigationLabel` 與標籤相關的匯入；4,000 份文件的書以章節儲存、整本當一個 unit 被拒；早期估算（不雜湊任何 entry）與串流中的早期拒絕；單章超過一個 row 時被切成多段；切不了時保留原因；`EpubSplitPlan.splittingChapter`；`deepImmutableSnapshot` 冪等；`layoutBlocker`。
- `feature-reader/.../LocalEpubImportLimitsTest.kt`：有超大文件的書只提供富文字、不詢問時改走富文字、需要版面又超限時受控拒絕（文件、大小、上限）、OOM 注入的提交失敗後 blob 與收據歸零且原因碼為 `OUT_OF_MEMORY`、一般提交失敗同樣歸零、失敗原因分類、換行標籤匯入。
- 既有 `EpubSplitAcquisitionTest.aPlanThatDoesNotFit…` 的語意保留：總預算很小時不是整本拒絕，而是不切章、整本當一個 unit。

### 7.8 相容性

- **舊書**：儲存格式（manifest、publication、row 上限、journal 欄位）沒有任何改變；64 MiB 以下、nav／OPF ≤ 4 MiB 的書走原本的解析路徑，id 與 layout digest 不變（既有 golden 測試通過）。nav 標籤只有含控制字元時才折疊，所以已匯入的書的 split plan 與匯入 id 不變。
- **備份／還原**：沒有改格式，單書 metadata 上限不變（1,600 萬字元），所以備份的 64 MiB 狀態上限的壓力與以前同級。仍要注意：備份把「所有書的 manifest」放進單一 64 MiB 的狀態檔，一個庫裡有多本接近上限的大書時備份會失敗（既有限制，這批沒有改變）；備份封存檔 entry 上限 100,000，一本有 99,999 個以上 entry 的書無法連 blob 一起備份（這批的上限本來就讓這種書匯不進來）。
- **同步**：沒有改 payload 格式與大小上限。
- **舊版 App 讀新資料**：沒有新欄位、沒有新上限，不受影響。

## 8. 第二批修正（問題 5、9）：單一文件串流化（2026-11-25）

測量方式同前（桌面 JVM；內容全是合成的；heap 是取樣峰值、含未回收垃圾，所以是上界，成功與否才是界線的證據）。重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=<D1|C4b|D1b> ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpubStressTest*'`（D1 的大小 `SHINSOU_STRESS_D1_BYTES`；D1b 每份的筆數與份數 `SHINSOU_STRESS_D1B_RECORDS`、`SHINSOU_STRESS_D1B_DOCS`）；實體檔 `SHINSOU_STRESS_FILE=/tmp/shinsou-stress/out/table-heavy.epub ./gradlew :feature-reader:desktopTest --tests '*StressEpubFileImportTest*'`；閱讀器語意抽取的界線 `SHINSOU_STRESS_SEMANTIC=1 SHINSOU_PERF_HEAP=128m ./gradlew :feature-reader:desktopTest --tests '*SemanticExtractorBoundaryTest*'`。

### 8.1 根因驗證（比 §4 寫的更深）

問題 5 的兩個根因成立，另外量到四個 §4 沒寫到的：

1. **探測整份解碼成字串**成立（`RichBookEnvironmentImpl.decodeLenient`）；而且 `extractRichBook` 先把**所有** spine 文件的字串放進一個清單才處理。
2. **EPUB 版面為每份文件建完整 DOM**成立（`EpubUnitGraphs.scanMarkup` → `BoundedXmlParser.parse`）；問題 9（table-heavy 的 EPUB 版面 OOM）是同一個呼叫點，沒有別的路徑。
3. （新）**D1 的 OOM 在 emitter，不在解碼**：`HtmlTextEmitter.flushLine` 對每一行配置與行等長的陣列（兩個 `BooleanArray`、一個 `IntArray(行長+1)`、內容的 `StringBuilder`）；一個 16 MB 的段落（CJK，約 530 萬字元）一行就要 100 MB 以上。
4. （新）**舊路徑與大檔路徑的選擇只看封存檔與 entry 的大小**：C4b（30 MiB 單一文件，封存檔 ≤ 64 MiB）永遠走「整本在記憶體」的舊路徑（`RichBook` 持有整本文字的字串），128 MB 下放不下；只修解碼救不了它。
5. （新）**大檔路徑（S7）本身也把整份文件放進記憶體**：位元組、解碼後的字串、emitter 的輸出、每份文件的 `RichBlock`／`RichSpan` 副本；切章時每一章都把整份文件的 layout 記錄解碼並複製全部 block（C4b：8,000 章 × 18.9 萬個 block）。

### 8.2 修法

**富文字：單一文件的探測、抽取與切章（位元組 → 增量解碼 → tokenizer → emitter）**

- **解碼**（`StreamedDocuments.kt`）：`StreamedDocumentDecoder` 以既有的 `Utf8ChunkDecoder`／`Utf16ChunkDecoder`／`ReadingCharPipeline` 逐塊解碼，規則與 `StrictTextDecoder.decode(bytes)` 相同（BOM 選編碼、UTF-32 拒絕、嚴格 UTF-8／UTF-16、NUL 與半個 surrogate 拒絕、CR／CRLF 正規化；markup 內宣告的編碼不看，與整份讀取一樣）。封存 entry 以既有的 `expand`（64 KiB 一塊）餵入，字元寫進一個暫存檔（`PagedText`；整個匯入共用一個檔、一次一份文件）。≤ 1 MiB 的文件仍直接解成字串（行為與速度不變）。
- **tokenizer**：`HtmlTokenizer` 改讀 `CharSequence`（`String`，或 `PagedText` 的視窗），事件序列與舊實作相同；長文字以 64 K 字元為一塊交給 sink（`HtmlSink.textPart`，只切在字元參照之外；`rt` 的 ruby 讀音把各塊接起來、最後才加那一個空白）；標頭的樣式表掃描用 `end` 界線，不再複製一份。
- **emitter**：判斷一行改成掃描加區間（`LineMap`），不再有與行等長的陣列；一行的字元放在 64 K 字元一塊、不會倍增複製的 `LineBuffer`；寫出的文字每約 64 K 字元交給 `spill`（逐塊寫入暫存檔，不再有「整份文件的文字」字串）。輸出（文字、插入字元的位置、block、span、物件、anchors）與舊實作逐位元組相同。
- **layout**：`LayoutScratchWriter.appendDrafts` 直接從草稿編碼、邊編邊寫，不再先建一份 `RichBlock`／`RichSpan`；`LayoutScratch` 對 ≤ 8 MiB 的記錄快取最後讀的那份文件；切章的 `WindowCollector` 只取章節範圍內的 block。
- **路由（需要使用者決定，見 §8.7）**：任一份 spine 文件 > 8 MiB（`HELD_RICH_DOCUMENT_BYTES`，與渲染器上限同一個數字，`EpubAcquisitionPolicy.heldDocumentBytes`）的書，不論封存檔多大，都走大檔模式（`EpubAcquisitionService.isLarge`、`LocalStoredEpubs.isLarge` 同一條規則）。所有文件 ≤ 8 MiB 的書（64 MiB 以下既有書幾乎全部）的路徑、id、plan digest、layout digest 完全不變。
- 預檢磁碟空間的估算加上「正在讀的那份文件解碼後的暫存檔」（2 位元組 × 字元數，最多一份 32 MiB 的文件）。維護流程（S5b）對大檔書也以 64 KiB 一塊從 blob 讀文件（`withLargeStreamedReads`），不再整份讀成 `ByteArray`。

**EPUB 版面（問題 9）**

- `EpubUnitGraphs.scanMarkup` 改為 `StreamedMarkupReferences`：以既有的 `StreamingXmlParser` 一個元素一個元素地讀，只收 `href`／`src`／`data`／`poster`／`srcset`／`style` 屬性與 `<style>` 的 `url()`、`@import`，**不保留任何元素**。「讀不了」的條件與樹狀解析器相同（不是 well-formed、超過 4 MiB、超過 20 萬個元素、宣告 UTF-8 以外的編碼），讀不了時該章保留整本的 resource，與原本一致。UTF-16 的文件 ≤ 512 KiB 仍以樹讀取，更大者視為讀不了。
- **開章路徑（Kotlin 端）沒有建 DOM**：開章只把文件位元組整份讀給渲染器（≤ 8 MiB，`readExactForRenderer`）；table-heavy 與 8 MiB 密集文件的 EPUB 版面在 128m 都能開章（見 §8.3）。**例外**：閱讀器的語意抽取（搜尋、朗讀、註解用的 `EpubSemanticExtractor`，不在開章路徑上）仍以 `BoundedXmlParser` 建整份 DOM，界線見 §8.4。

### 8.3 修後量測（桌面 JVM，每筆一個獨立 JVM）

欄位同 §2：耗時、heap 取樣峰值（MB，含垃圾）、開章 p50／p95（ms，開 ≤ 22 章）。「EPUB 版面」列：D1、C4b、D1b 的文件都 > 8 MiB，EPUB 版面不提供（問題 4），測試工具照使用者唯一能做的選擇改以富文字匯入，所以兩列幾乎相同；D1b 單份 8 MiB 內與 table-heavy 的 EPUB 版面是真的保留 EPUB 版面。

| 情境 | 模式 | -Xmx128m | -Xmx96m |
|---|---|---|---|
| D1 一段 16 MB 無標籤段落（一行約 530 萬字元） | 富文字 | **成功**，3 章；1.9 s，92 MB，開章 29／42 ms | **成功**；2.9 s，86 MB，13／22 ms |
| 同上 | EPUB 版面（不提供） | 成功；1.3 s，84 MB，16／21 ms | 成功；1.9 s，84 MB |
| D1 30 MB（一行約 1,000 萬字元；32 MiB 上限內） | 富文字 | **成功**，5 章；3.0 s，99 MB，24／44 ms | 成功；4.0 s，84 MB，29／58 ms |
| 同上 | EPUB 版面（不提供） | 成功；2.4 s，98 MB | 成功；3.2 s，86 MB |
| C4b 30 MiB 單一文件＋8,000 個 fragment（約 18.9 萬個 block） | 富文字 | **成功，8,001 章**；85.5 s，126 MB，開章 74／150 ms，22／22 章可開 | 成功；77.8 s，93 MB，76／115 ms |
| 同上 | EPUB 版面（不提供） | 成功，8,001 章；61.8 s，125 MB，60／77 ms | 成功；63.3 s，95 MB |
| D1b 4 份 × 249,000 筆（每份 31.7 MiB、24.9 萬 block、約 39.8 萬 span） | 富文字 | **成功，12 章**；19.1 s，126 MB，142／369 ms，9／9 章可開，0 章無 layout | 成功；19.3 s，92 MB，296／503 ms |
| 同上 | EPUB 版面（不提供） | 成功，12 章；16.8 s，127 MB | 成功；17.4 s，94 MB |
| D1b 單份 7.99 MiB（63,000 筆）密集文件 | 富文字 | **成功**；1.2 s，115 MB，開章 216 ms | 成功；1.5 s，90 MB |
| 同上 | **EPUB 版面** | **成功，1 章**；0.6 s，121 MB，開章 103 ms | 成功；0.7 s，90 MB，194 ms |
| table-heavy.epub（92 MiB） | 富文字 | 降級（同修前：2 章 block 超過 layout 上限，以純文字開啟）；11.1 s，116 MB，12／51 ms，19／19 章可開 | 同；12.5 s，91 MB |
| 同上 | **EPUB 版面** | **成功，5 章**（修前 OOM）；11.4 s，113 MB，83／396 ms，5／5 章可開 | 成功；14.4 s，93 MB，71／391 ms |

**-Xmx64m 的界線**（同一組，用來看 96m 與界線的距離）：D1 16 MB、30 MB（兩種模式）與 table-heavy 的 EPUB 版面**成功**（heap 57～62 MB）；C4b（切章時解碼 18.9 萬個 block 的 layout 記錄）、D1b 4×249,000（同處）、table-heavy 的富文字（同處）、D1b 單份 8 MiB 的富文字（舊路徑，整份在記憶體）**OOM**。所以 96m 與 64m 之間的界線是「一份文件的 layout 記錄整份解碼」（約 25 萬 block、40 萬 span 約 50 MB）和舊路徑對 8 MiB 內文件的整份處理。

與修前比：C4b、D1（16 MB 起）、D1b（3 MB 起）、table-heavy 的 EPUB 版面在 128m 都是 OOM；現在全部成功。D1 與 table-heavy 富文字的「降級」是測試工具的分類：那一個 530 萬／1,000 萬字元的 block（或 10 萬個以上 block 的表格章）超過 layout 格式的上限，依設計沒有 layout、以純文字開啟（D1 的 1 章、table-heavy 的 2 章），章節都能開。

### 8.4 沒有串流化、改以受控上限的部分，與仍會 OOM 的部分

- **一行（一個 block）的字元仍整行在記憶體**（`LineBuffer`，每字元 2 位元組；CJK 的 32 MiB 單行約 22 MB）。這是設計：一行就是一個 block，block 的起訖、span 與插入字元位置都要相對於這一行；串流化需要重寫 span／物件的定位。量測：D1 30 MB（約 1,000 萬字元一行）在 96m 成功；單行再長到接近 32 MiB 的純 ASCII（約 3,200 萬字元）沒有量。
- **屬性值、`script`／`style` 的內容各截到 1 Mi 字元，屬性名截到 1,024 字元**（沒有正常文件有這麼長；只在大檔模式與舊路徑的 `HtmlTokenizer` 同時生效，因為兩邊用同一個 tokenizer，但對 ≤ 1 Mi 的值與舊實作逐位元組相同）。
- **一份文件的 block 上限 25 萬、span 40 萬、物件 10 萬（S7 定的）**：超過是 `TOO_LARGE`。這次量到它的後果：D1b 原本的 250,000 筆加一個標題 = 250,001 個 block，被受控拒絕（訊息含文件、大小、上限；原因碼 `FILE_TOO_LARGE`），所以驗收用 249,000 筆（約 31.7 MiB）。路由改變後，> 8 MiB 且 block 數 > 25 萬的單一文件（平均每個 block < 約 34 位元組）也受這個上限約束，以前在大 heap 的裝置上可以用舊路徑匯入（見 §8.7）。
- **一份文件的 layout 記錄在切章時整份解碼**（25 萬 block＋40 萬 span 約 50 MB），64m 的界線就在這裡；沒有改成分段記錄（需要改暫存檔格式與切片器）。
- **舊路徑（所有文件 ≤ 8 MiB 的書）仍是整本在記憶體**：總文字量大的書（例：4 份 × 7.99 MiB 的密集文件，合計 32 MiB markup）在 128m 仍 OOM；這是舊路徑對「整本」的限制，不是單一文件，也不在這次範圍。單份 8 MiB 內的密集文件兩種模式都成功（上表）。
- **閱讀器語意抽取**（`EpubSemanticExtractor`，搜尋／朗讀／註解，不在開章路徑上）：128m 下密集文件 25,312 筆（3.2 MiB、約 9.1 萬個文字節點）成功，37,968 筆（4.7 MiB、約 13.6 萬個文字節點）**OOM**（原設計上限：16 MiB、20 萬個元素、10 萬個文字節點，超過者受控拒絕；OOM 發生在到達受控拒絕之前）。沒有修：它要走整份樹來算 CFI，改串流等於重寫抽取器；需要使用者決定（§8.7）。

### 8.5 差分測試與新增測試（都不是 gated）

- **舊實作當 oracle**（舊的 emitter、tokenizer 逐字複製成測試用的 `ReferenceHtmlTextEmitter`、`ReferenceHtmlTokenizer`）：
  - `HtmlTextEmitterEquivalenceTest`：3,000 組隨機（文字、空白、NBSP、U+3000、object 字元、插入字元、斷行、空行、文件結尾）＋300 組逐 5 字元 spill；文字、插入範圍、每一行的 start／內容／index 對映、insertedOnly、純 object 行、有效字元數**逐項相同**；一行三倍於 spill 塊時逐塊寫出、整體一次寫完。
  - `HtmlTokenizerEquivalenceTest`：1,500 份隨機標記（標籤、引號與無引號與被截斷的屬性、完整／被切斷／假的字元參照、CDATA、註解、處理指令、`script`／`style`、被文件結尾切斷的各種構造）× 塊長 1、2、3、7、40、65,536；300 份以字元參照為主的長文字 × 塊長 1～64（切在參照內的機會最大）；12 份 > 13 萬字元、經 `PagedText` 視窗讀取（頁界切過標籤、參照、註解、CDATA）；`end` 在每一個位置；超長值與名稱的截斷。
  - `StreamedDocumentDecoderTest`：9 種樣本 × UTF-8／UTF-8 BOM／UTF-16LE／BE（有 BOM）／無 BOM 的 UTF-16，切成 1、2、3、4、5、7、64、1,024 位元組與 5 種隨機切法；13 份必須被拒絕的文件（UTF-32 BOM、被切斷的 UTF-8、overlong、surrogate、NUL、半個 surrogate、奇數位元組的 UTF-16）；3,000 組隨機位元組；結果（文字或拒絕）與 `StrictTextDecoder.decode(整份)` 一致。涵蓋 BOM、編碼宣告（不看）、多位元組字元被切斷、CRLF 被切成 CR｜LF。
  - `StreamedMarkupReferencesTest`：2,500 份隨機 XHTML（各種引用、被切斷與不合法的文件、DOCTYPE、宣告各種編碼、UTF-8 BOM）串流結果＝樹狀結果；UTF-16；20 萬個元素恰好成功／多一個受拒；大小上限恰好／多一位元組；宣告 gbk／UTF-16／ISO-8859-1。
- `LargeRichExtractionTest`（既有的舊整份路徑 vs 大檔路徑差分）擴充：所有既有書（含 9 種富文字特徵、9 種直排變體）各跑兩次——一般、與「每份文件都經暫存檔＋長文字切成 5 字元一塊」；再加一本含字元參照、CDATA、註解、ruby、連結、註腳、表格、清單、`pre`、圖片、轉換器偽標籤與一行 30 萬字元的長書（每份約 100 KiB，頁界切過各處）。比對的是舊路徑與新路徑的**文字、文件範圍、圖片、書寫方向、degradations、投影、anchors、headings、visibleChars、每個計畫（導覽、標題、偵測器）的每一章 layout**（`RichTextLayoutCodec.encode` 的位元組相同）。
- 路由規則（`aSpineDocumentOverWhatMayBeHeldMakesTheBookOneReadInParts…`）、`DocumentOpener` 對 > 閾值文件確實走暫存檔（`PagedText`）、`LocalEpubImportLimitsTest` 兩個測試補上內容目錄（有暫存目錄才能讀 > 8 MiB 的文件）與一個新的受控拒絕測試（> 8 MiB 且 100 萬 block：`FILE_TOO_LARGE`，訊息含文件、大小、上限，匯入後書庫與 blob 不變）。
- 0010 的 golden（`RichProjectionInvariantTest`、`EpubReadingAnalysisTest`、各種既有的 id／layout digest 測試）全過：data-content 547 個測試、feature-reader、composeApp 桌面、`testDebugUnitTest` 全過；`detektProduct` 全過、`check_baselines_shrink.sh HEAD` 通過（沒有新增 baseline）；iOS：`:composeApp:linkDebugFrameworkIosArm64`、`:ui-reader:linkDebugTestIosSimulatorArm64`、`:data-content:iosSimulatorArm64Test` 全過。

### 8.6 相容性

- **id、digest、抽取結果**：所有文件 ≤ 8 MiB 的書走原本的路徑；tokenizer、emitter 的改動兩條路徑共用，但輸出由上面的 oracle 差分測試證明逐位元組相同（舊路徑的 golden 全過）。例外只有超長的屬性值／`script`／`style`（> 1 Mi 字元，被截斷）。
- **儲存格式、備份、同步**：沒有改。大檔模式的 layout 暫存檔格式沒有改（只改寫入的方式，記錄相同）。
- **會變的**：> 8 MiB 的單一 spine 文件、封存檔 ≤ 64 MiB 的書的富文字匯入 id（見 §8.7 第 1 點）。

### 8.7 需要使用者決定

1. **路由閾值 8 MiB 與 id 的改變**（使用者已接受，維持；見 §8.6）：單一文件 > 8 MiB 就走大檔模式，這種書的富文字 id 因計畫帶大檔規則版本（計畫摘要不同）而改變（`largeImportId` 與 `splitImportId` 只在單章計畫不同）。先前在大 heap 的裝置上用舊路徑匯入過的同一個檔案，重新匯入會多一本。代價小（這種書的 EPUB 版面本來就打不開），但它是 id 的改變；若要完全不變，只能放棄「單一文件 > 8 MiB 在 128m 可匯入」。閾值若想降到 4 MiB（讓 4～8 MiB 的密集文件在 128m 也走暫存檔），會讓更多既有書的 id 改變；若想升到 16 MiB 則 128m 的舊路徑放不下（D1 16 MB 已 OOM）。
2. **舊路徑對「整本」的限制**（**已處理，見 §9.2**：markup 合計超過 16 MiB 也走大檔模式）：所有文件 ≤ 8 MiB 但 markup 合計很大（例：4×7.99 MiB 密集）的書，在 128m 仍 OOM（舊路徑整本在記憶體）。若要保證不 OOM，可以加一條「markup 合計 > N MiB 也走大檔模式」，同樣會改變這種書的 id；或在舊路徑加受控上限（早期拒絕，`FILE_TOO_LARGE`）。這次沒做。
3. **一份文件的 block／span 上限（25 萬／40 萬）**（使用者已接受現行取捨，不改）：> 8 MiB 且 block 數 > 25 萬的單一文件，現在被受控拒絕；若要接受，需要把 layout 記錄分段（改暫存檔格式與切片器）。
4. **語意抽取的 OOM（§8.4 最後一點）**（**已處理，見 §9.1**：改成串流）：要不要在抽取前以串流先數元素／文字節點、超過就受控拒絕（行為改變：目前在大 heap 的裝置上可行的文件會被拒絕），或重寫成串流。
5. （**已處理，見 §9.3**）一行 32 MiB 純 ASCII（約 3,200 萬字元）的單行極端文件在 96m 沒有量；若要上限，可以在 `LineBuffer` 加行長上限並以 `FILE_TOO_LARGE` 受控拒絕。

## 9. 第三批修正（使用者對 §8.7 的決定，2026-11-25）：語意抽取串流化、markup 合計路由、單行長度上限

使用者的決定：語意抽取直接改成串流（§8.7 第 4 點）、markup 合計很大的書也走大檔模式並接受 id 改變（第 2 點）、單行加長度上限（第 5 點）；單文件 25 萬 block 以上受控拒絕與 blob 驗證維持現行取捨（不改）。測量方式同 §8（桌面 JVM，每筆一個獨立 JVM；heap 是取樣峰值含垃圾，成功與否才是界線的證據）。

### 9.1 閱讀器語意抽取改成串流（搜尋、朗讀、註解）

**根因（§8.4 已述）**：`EpubSemanticExtractor` 把整份文件解成字串、改寫成 UTF-8 位元組、再建整棵 DOM（`BoundedXmlParser`）才收集文字節點，所以記憶體與文件大小成正比；128m 下 25,312 筆（3.2 MiB）成功、37,968 筆（4.7 MiB、約 13.6 萬個文字節點）OOM，而且 OOM 發生在原設計的受控拒絕（10 萬個文字節點）之前。

**修法**：

- 位元組逐塊 → `StreamedDocumentDecoder`（BOM 選編碼、嚴格 UTF-8／UTF-16、CR／CRLF 正規化，與整份 `StrictTextDecoder.decode` 同一組規則）→ `DoctypeStage`（拿掉文件中第一個 `<!DOCTYPE …>`，條件與舊版逐項相同：2,048 字元內結束、沒有 `[` `]` 與第二個 `<`、前面沒有 `<` 或以 XML 宣告開頭）→ `HeadStage`（開頭 1,024 字元內的 XML 宣告所寫的編碼改成 UTF-8、其他編碼拒絕，與舊版同一個正規表示式與視窗）→ `Utf8SizeStage`（以 UTF-8 計的總大小不得超過 16 MiB，等於舊版 `BoundedXmlParser.parse` 對改寫後位元組的檢查）→ 既有的 `StreamingXmlParser`（新增 `feedCharacters`／`finishCharacters` 讓它吃已解碼的字元）逐元素回報。新檔 `SemanticXmlStream.kt`（data-content，公開 API：`SemanticXmlStream`、`SemanticXmlHandler`）。
- `EpubSemanticStreamExtraction`（feature-reader，`EpubSemanticDocument.kt`）收到元素事件就維護一個開啟中元素的堆疊（每層：CFI 路徑、區塊群組、是否被略過、已見子元素數、目前的文字），文字節點在「下一個子元素開始」或「所屬元素結束」時才結算（與舊版「樹上相鄰字元資料合併、被註解／處理指令隔開的文字仍是同一節點」相同），逐個寫入 `canonicalText` 並產生 block。常駐量只有：輸出（≤ 500 萬字元、≤ 10 萬個文字節點）、元素堆疊、尚未結算的一個文字節點。**記憶體與文件大小脫鉤。**
- 空白很長的文字節點（舊版整個略過）在超過 500 萬字元後就不保留，只記「過長的空白」，之後若出現非空白字元才依舊版拒絕（`canonicalText` 超限）。非空白文字一超過剩餘額度就立即拒絕（舊版在建完 DOM 之後才拒絕，結果相同：拒絕）。
- 原本的上限不變：文件 16 MiB（含 UTF-8 總量）、500 萬 UTF-16 字元、10 萬個文字節點、20 萬個元素（`MAX_XML_NODES`）、深度 256。**所以 16～32 MiB 的文件、超過 10 萬個文字節點的文件，都是受控拒絕（IllegalArgumentException），不是 OOM**；這類文件超過 EPUB 版面渲染器的 8 MiB，本來就沒有呼叫端（搜尋索引、朗讀、註解都只對能用 EPUB 版面開啟的書讀語意文件；富文字書不用這個抽取器）。
- **呼叫端**：`EpubSemanticDocumentFactory.create`／`createCancellable` 改成從 `BlobReadLease` 逐塊讀（64 KiB）、邊讀邊串流抽取、同時累計 SHA-256 與位元組數，讀完才驗證摘要與大小（驗證失敗優先於解析失敗：文件不合法時仍把剩下的 body 讀完並驗摘要），所以整份 body（最大 16 MiB 的 `ByteArray`）不再常駐；回傳型別不變（`EpubSemanticDocument`，上限內的 5 M 字元／10 萬個 block），搜尋索引（`FoundationFullTextIndexReconciler`，一次一份文件、逐 block 處理）、朗讀、註解（`UnifiedContentReader`／`EpubUnifiedContentReader`，一次一份文件）都不需要改成分頁 API——沒有任何呼叫端同時持有多份文件的結果，也沒有回傳整個 `List` 的 API 與文件大小成正比。`EpubSemanticExtractor.extract(bytes)` 公開簽章不變（內部以 64 KiB 一塊餵入）。
- 順手修了 `StreamingXmlParser.readCdata` 的一個舊缺陷：CDATA 跨 feed 輸出時 `safe` 可能切在 surrogate pair 中間，造成「不合法字元」的誤拒絕（只會影響 > 4 MiB 的套件文件與這次的語意文件）。

**量測**（`SemanticExtractorBoundaryTest`，gated：`SHINSOU_STRESS_SEMANTIC=1 SHINSOU_PERF_HEAP=<heap> ./gradlew :feature-reader:desktopTest --tests '*SemanticExtractorBoundaryTest*' --rerun`；文件邊產生邊餵入，不持有任何一份文件的位元組，所以量到的是抽取本身；密集記錄 130 位元組、3.6 個文字節點／筆）：

| 文件 | -Xmx128m | -Xmx96m | -Xmx64m |
|---|---|---|---|
| 25,312 筆（3.1 MiB，9.1 萬節點；修前 128m 成功） | 成功 0.5 s | 成功 | 成功 |
| 27,700 筆（3.4 MiB，99,720 節點，上限內最大） | 成功 | 成功 | 成功 |
| 27,900 筆（10 萬零 1 個以上節點） | 受控拒絕「too many text nodes」0.2 s | 同 | 同 |
| 37,968 筆（修前 128m **OOM**） | **受控拒絕** | 同 | 同 |
| 63,000 筆（7.99 MiB，渲染器上限的密集文件；22.7 萬節點） | 受控拒絕 | 同 | 同 |
| 100,000 筆 | 受控拒絕 | 同 | 同 |
| 99,720 節點＋注解類 markup 補到 8 MiB（渲染器上限內） | **成功** 0.4 s | 成功 | 成功 |
| 99,720 節點＋補到 16 MiB（抽取器的文件上限） | **成功** 0.6 s | 成功 | 成功 |
| 32 MiB 文件（富文字單文件上限） | 受控拒絕（超過 16 MiB，連一位元組都不讀） | 同 | 同 |

所以：渲染器上限（8 MiB）內與抽取器上限（16 MiB）內、且在節點／字元上限內的文件，128m、96m、64m 都成功；超過上限的是受控拒絕，沒有 OOM。**96m 界線：沒有界線**（64m 仍成功；常駐量只由輸出大小決定，最壞約 10 MB 文字＋10 萬個 block 約 30 MB）。

**差分測試**（非 gated，`EpubSemanticStreamEquivalenceTest`，commonTest，所以 iOS 也跑）：舊的 DOM 版本逐字複製成 `ReferenceEpubSemanticExtractor`（測試 oracle）。比對 `EpubSemanticDocument` 全部欄位（`canonicalText`、每個 block 的 id／範圍／CFI）或兩邊都拒絕：

- 52 份手寫樣本（一般散文、表格、ruby、清單、偽標籤、插圖、被略過的元素、直排變體 html／body／前綴／lr／island／mixed、字元參照、CDATA／註解／處理指令、空白節點、CRLF、兩個 body、body 內有 body、錯誤根、大小寫、前綴、DOCTYPE 的各種位置與形態（含在 CDATA／註解／文字中、第二個、內部子集、未結束、根不符）、XML 宣告的各種編碼（含 `>` 在值內、在 CDATA 內）、各種不合法標記）× 9 種編碼（UTF-8、UTF-8 BOM、雙 BOM、UTF-16LE／BE（有 BOM）、無 BOM 的 UTF-16、UTF-32 BOM、被截斷、不合法位元組）× 9 種切片（整份、1、2、3、5、7、64、1,000、4,096 位元組）× 公開入口；再對文件索引 0～5（CFI 的 package 步驟）重複 12 份。
- feature-reader 的 `SyntheticEpub` 三本書（含 `language=ja`、`pageProgression=rtl` 的直排變體）的所有 xhtml。
- **3,000 份隨機文件**（隨機巢狀元素、文字片段含空白／字元參照／未知實體／CDATA／註解、隨機 DOCTYPE 與 XML 宣告、隨機突變與截斷、UTF-8／BOM／UTF-16／壞位元組），每份比對一種切片與一種「每次 1～40 位元組的隨機切法」。
- 邊界：恰好 10 萬個文字節點成功、10 萬零 1 個兩邊都拒絕；500 萬字元的文字上限恰好與多 1 字元；空白長節點超過上限被略過、其後接非空白則拒絕；單一節點超過上限；9 MiB 以上但文字節點很少的文件成功；16 MiB＋1 位元組拒絕；UTF-16 的 16 MiB 轉成 UTF-8 超過 16 MiB 時兩邊的結論相同。
- 既有的 `EpubSemanticServicesTest`（含取消檢查點恰好第 8 次中止）、`EpubSplitReaderTest`、`UnifiedContentReaderSearchTest`、搜尋索引測試全過。

**行為差異（只有錯誤訊息）**：不合法文件的 `IllegalArgumentException` 訊息可能與舊版不同（例如超過節點上限時在第 100,001 個節點就拒絕，而不是等整棵樹建完）；成功與失敗的結論、成功時的輸出逐項相同。

### 9.2 markup 合計很大的書也走大檔模式

**問題**：§8.2 的路由只看「任一份 spine 文件 > 8 MiB」，所有文件 ≤ 8 MiB 但合計很大的書（例如 4 份 7.99 MiB 密集文件）在 128m 走舊路徑（整本在記憶體）而 OOM。

**舊路徑安全界線的量測**（`ExtremeEpubStressTest` 的 D1b 情境，密集文件，富文字匯入，路由改動前量的；每筆一個獨立 JVM）：

| 文件 | -Xmx128m | -Xmx112m | -Xmx96m |
|---|---|---|---|
| 1 × 7.99 MiB（8 MiB 合計） | 成功 | — | 成功（93 MB） |
| 2 × 7.99 MiB（16 MiB） | 成功（126 MB） | 成功（107 MB） | **OOM** |
| 2 × 3.99 MiB（8 MiB）… 4 × 3.99 MiB（16 MiB） | 成功 | — | 2 × 4 MiB 成功 |
| 3 × 7.99 MiB（24 MiB） | 成功（125 MB，**剛好**） | **OOM** | OOM |
| 6 × 3.99 MiB（24 MiB） | 成功（126 MB） | — | — |
| 4 × 7.99 MiB（32 MiB） | **OOM** | — | — |

舊路徑在 128m 的界線是 24 MiB 成功、32 MiB OOM，但 24 MiB 在 112m 已 OOM（沒有餘裕）；16 MiB 在 112m 仍成功。

**修法與門檻**：新增 `EpubAcquisitionPolicy.heldMarkupTotalBytes`（預設 `HELD_RICH_MARKUP_TOTAL_BYTES` = 16 MiB = 2 × 渲染器上限）。判斷為「spine 文件（各 entry 的展開大小）合計 > 16 MiB」就走大檔模式；16 MiB 是 112m 還成功的量，128m 因此有 1/8 的餘裕。只改路由判斷：`EpubAcquisitionService.isLargerThanLegacy`（`isLarge`、`analyzeForReading`、`analyzeLargeForReading` 的分流都從它走）與 `LocalStoredEpubs.isLargerThanLegacy`（書庫內既有 EPUB 的維護、轉換流程用同一條規則）。大檔模式本身沒有改。

**修後量測**（`ExtremeEpubStressTest` 新情境 `H4` = 4 × 7.99 MiB 密集文件、`H16` = 16 × 3.99 MiB 密集文件；富文字與 EPUB 版面各匯入一次並開章）：

| 情境 | 模式 | -Xmx128m | -Xmx96m |
|---|---|---|---|
| H4（4 × 7.99 MiB，合計 32 MiB，修前 OOM） | 富文字 | **成功**，4 章；5.3 s，111 MB，開章 p50／p95 94／209 ms，4／4 可開 | 成功；5.6 s，88 MB，119／353 ms |
| 同上 | EPUB 版面 | **成功**，4 章；3.9 s，96 MB，72／164 ms，4／4 可開 | — |
| H16（16 × 3.99 MiB，合計 64 MiB，修前 OOM） | 富文字 | **成功**，16 章；9.1 s，121 MB，50／135 ms，13／13 可開 | 成功；9.2 s，92 MB，56／179 ms |
| 同上 | EPUB 版面 | **成功**，16 章；9.1 s，88 MB，27／84 ms，13／13 可開 | — |

（EPUB 版面的 H4／H16 不走大檔模式的 `isLarge` 分流以外的任何新路徑；只是證明書在 128m 匯入並開章可行。）

**id 會改變的書**：EPUB 的**富文字**匯入 id（計畫帶大檔規則版本，計畫摘要不同；`largeImportId` 與 `splitImportId` 只在單章計畫不同，兩章以上相同）與計畫摘要，只對下列書改變——所有 spine 文件各 ≤ 8 MiB、spine 文件合計 > 16 MiB、封存檔 ≤ 64 MiB 且各 entry ≤ 64 MiB 且展開總量 ≤ 512 MiB（超過這些的書本來就走大檔模式，id 不變）。實際會在使用者手上看到的是 spine markup 合計落在 16～24 MiB 的書（128m 以上的裝置曾以舊路徑匯入過；24 MiB 以上本來在 128m 就匯入失敗，只有大 heap 的裝置匯過）：重新匯入同一個檔案會多一本，已匯入的舊書不受影響（它們已存在書庫，不會被改 id）。書庫內已有的同類 EPUB 版面書，轉成富文字時（`LocalStoredEpubs.isLarge` 同一條規則）也走大檔模式，產生的富文字 id 與 16 MiB 以下才有的舊路徑不同。**不變的**：EPUB 版面匯入的 id、spine 文件合計 ≤ 16 MiB 的所有書（包含所有 64 MiB 以下、markup 不大的既有書）的 id、plan digest、layout digest、抽取結果。

### 9.3 單行長度上限

**修法**：`HtmlTextEmitter` 的 `LineBuffer` 加 `maxChars`（`HtmlTextEmitter.MAX_LINE_CHARS`），一行（一個 block）在建構中長到超過上限時丟 `RichLineTooLong`；`LargeRichExtractor.readDocument`、held 路徑的 `RichBookReader.read`、純文字讀取的 `scanDocument` 三處讀文件的地方以 `readingLines(href) { … }` 轉成 `EpubAcquisitionException.LineTooLong(href, chars, maximumChars)`（`isLimitExceeded = true`，所以匯入的原因碼是既有的 `FILE_TOO_LARGE`；訊息：「EPUB document <href> has a line of text of N characters or more, over the M characters a line may be」，N 是被拒絕時的長度＝上限＋1）。`RichExtractionLimits.maxLineChars` 與 `LargeReadTuning.maxLineChars` 讓測試縮小上限。被拒絕時書庫不變、沒有留下 blob（與其他受控拒絕相同路徑）。

**上限值（依量測）**：32 Mi 字元（33,554,432，`LARGE_RICH_DOCUMENT_BYTES`）。量測（`ExtremeEpubStressTest` 新情境 `D1a`：一份 33,000,000 位元組的文件，一個 `<p>` 內只有純 ASCII 字，約 3,300 萬字元的一行；`LineBuffer` 的 Latin-1 `StringBuilder` 是 1 位元組／字元）：

| | -Xmx128m | -Xmx96m | -Xmx80m | -Xmx64m |
|---|---|---|---|---|
| 33,000,000 字元的一行（5 章） | **成功**；9.7 s，116 MB | 成功；6.0 s，91 MB | 成功；5.5 s，78 MB | **OOM** |
| 16,000,000 字元的一行 | — | — | — | 成功；3.0 s，61 MB |

結論：接近 32 MiB 純 ASCII 的單行，在 128m 與 96m 都成功，界線在 64m～80m 之間，所以不需要把上限壓得比文件上限更低；一個字元至少佔文件一個位元組，所以 32 MiB 以內的文件，一行最多約 33,554,432 字元，**這個上限在預設的文件上限下不會被觸發**，它是當文件上限日後調高時的防線（記憶體：一行的最壞值約 34 MB——Latin-1 一位元組、或 2 位元組字元最多約 1,670 萬個）。若要讓它現在就生效，把 `MAX_LINE_CHARS` 調低即可（例如 16 Mi 字元會拒絕 16～32 MiB 文件內的 ASCII 長行，那些在 128m 其實成功）。

### 9.4 新增的測試（都不是 gated）

- 語意串流：`EpubSemanticStreamEquivalenceTest`（7 個，見 §9.1；commonTest，iOS 也跑）。
- 路由：`LargeRichExtractionTest.aBookWhoseMarkupTotalsMoreThanMayBeHeldIsReadInParts…`（合計恰好等於門檻不走大檔、多 1 位元組走大檔；預設值）；`LocalEpubImportLimitsTest.aBookOfDocumentsTheRendererOpensWithMoreMarkupInAllThanMayBeHeldIsReadInParts`（匯入層：3 份各約 6 MB 的文件被問到的計畫是大檔規則、2 份不是）。
- 單行上限：`HtmlTextEmitterEquivalenceTest`（行長恰好等於上限、多 1、插入字元也算、上限內的輸出與無上限逐字相同）；`LargeRichExtractionTest`（`LineTooLong` 帶文件、長度、上限；上限恰好等於最長一行可讀；經暫存檔與 7 字元切片時結果相同；預設值等於文件上限）；`LocalEpubImportLimitsTest` 的原因碼分類加上 `LineTooLong` → `FILE_TOO_LARGE`。
- 壓力情境：`ExtremeEpubStressTest` 的 `H4`、`H16`、`D1a`（gated，`SHINSOU_PERF_EXTREME=1`）；`SemanticExtractorBoundaryTest`（gated，`SHINSOU_STRESS_SEMANTIC=1`）。

### 9.5 修改的函式與檔案（與另一個代理的重疊處）

`EpubAcquisitionService.kt` 只改了 `PreparedEpubAcquisition.isLargerThanLegacy()`（私有函式）一處；`EpubArchive.kt`：`EpubAcquisitionPolicy`（加 `heldMarkupTotalBytes` 與常數 `HELD_RICH_MARKUP_TOTAL_BYTES`）、`EpubAcquisitionException.LineTooLong`；`LocalStoredEpubs.kt`：`isLargerThanLegacy()` 與建構子參數；其餘為 `HtmlTextEmitter.kt`、`RichBookBuilder.kt`、`LargeRichExtractor.kt`、`EpubRichText.kt`、`EpubPlainText.kt`、`StreamedDocuments.kt`（`LargeReadTuning`）、`StreamingXml.kt`、新檔 `SemanticXmlStream.kt`、`EpubSemanticDocument.kt`（feature-reader）。沒有動 ContentManifest、metadata 的估算／拒絕／持久化、foundation、備份與同步。

### 9.6 殘餘風險

- 語意抽取的串流化讓 `create`（同步）改用 `openRead` 租約讀取而非 `blobStore.read`；任何只實作 `read` 而 `openRead` 回傳 null 的 `ContentBlobStore` 裝飾會得到「read was denied or unavailable」。repo 內的實作（檔案、SQL、記憶體）都有 `openRead`，測試全過。
- 16～24 MiB markup 合計的書 id 改變（§9.2）是使用者已接受的取捨；書庫內舊書不動，重新匯入同一個檔案會多一本。
- 單行上限在預設設定下不會觸發（§9.3）；單行最壞仍約 34 MB（64m 的單行 3,300 萬字元會 OOM）。
- 讀文件的 layout 記錄在切章時整份解碼（§8.4）、一份文件 25 萬 block 上限、blob 驗證只做一次，是使用者已接受維持的取捨，沒有改。

## 10. 問題 1、10 的後續：章節檔或 entry 極多的 EPUB（metadata 改存 blob，2026-11-25）

使用者決定（2026-11-25）：要支援 5 萬份 spine、2 萬份 spine、10 萬個 ZIP entry 的 EPUB，接受改動備份與同步格式、舊版 App 讀不了新格式。設計與取捨在 docs/architecture/0011 §6.2，改了哪些函式在 0011 §6.1「大型 metadata 改存 blob 的實作」。這一節是結果。內容全是合成的（`ExtremeEpubSource`）。

### 10.1 做了什麼（摘要）

- **新格式只給原本會被拒絕的書**：`prepare()` 的早期估算超過 1,600 萬字元（原本在這裡拒絕），或內嵌的切法切不下去而整本也放不進一個 row，才改用新格式；其他書（含 P2a／P2b 這種靠合併章節放得下的）格式、id、layout digest、資料庫 row 都不變。
- **每章一個 metadata blob**：章節 manifest 的 representation 是 stub `ExternalEpubSpine`（封存檔與每個 resource 的 `BlobRef`、metadata blob 的 `BlobRef`、文件數、resource 數、格式版本），完整的 `EpubSpine`（href、OPF item、spine document、nav point、CSS）在 metadata blob 裡（內容定址、決定性、≤ 16 MiB，每章 ≤ 2,000 份文件）。開章時只讀這一章的 blob，閱讀器看到的型別不變。`BlobRef` 仍內嵌，所以 GC、刪書、備份、sync body job 用同一套引用圖，沒有新的 GC 規則。
- **資料庫**：第一次存入 stub 時同一個交易把格式標記 5 → 6；本版讀 5 與 6；舊版遇到 6 在啟動時以 `SchemaTooNewException` 拒絕（不讀、不改任何 row）；沒有大書的資料庫維持 5。大 commit 的 journal 收據改成分部件（新表 `content_transaction_commit_receipt_parts` 與刪除 trigger，每次開啟時建立）。
- **備份**：書庫有 stub，或超過格式 2 的任一上限時寫格式 3（manifest-v3、portable state 只放 outline、unit 分部件、entry 索引分部件、attachment 索引；entry 上限 1,000,000；容器版本 2），其他照舊寫格式 2（逐字相同）。舊版讀格式 3 在容器版本檢查就拒絕。
- **同步**：SyncV3 的紀錄從不帶 manifest，wire 格式不變（大書以一般分章 EPUB 的紀錄同步，content kind 是 `novel`）。
- **匯入的記憶體**：OPF 縮減樹精簡並及早釋放、href／media type 共用、`mediaTypes` 與 chapter seed 的 O(n²) 搜尋改索引、切章逐章建圖即丟、metadata blob 先發佈再放掉整本的圖、探測保留的 prepare 在暫存後放掉、富文字暫存只取用到的圖片、整本封裝圖的 OPF item＋nav point 上限 100,000 → 300,000、entry 超過 40,000 時 nav 以串流讀（> 4 MiB 的 nav 原本就是）。

### 10.2 修後量測（桌面 JVM，`SHINSOU_PERF_HEAP`，每列一個獨立 JVM）

heap 是取樣峰值、含未回收垃圾（上界）；磁碟是內容目錄的峰值；開章是第一、最後與隨機 20 章（seed 固定）的 p50／p95。

| 情境 | -Xmx | 模式 | 修前（§7.1） | 修後 | 耗時 | heap | 磁碟峰值 | 開章 p50／p95 | 目錄（EPUB 版面，開最後一章時） |
|---|---|---|---|---|---|---|---|---|---|
| C1 5 萬 nav＋5 萬文件（1.06 GB） | 128m | 富文字 | 早期受控拒絕 | **成功，7,143 章**（2 次） | 137 s | 127 MB | 1,169 MB | 53／70 ms（22/22） | — |
| C1 | 128m | EPUB 版面 | 早期受控拒絕 | **成功，5,015 章**（新格式；最終版本連跑 2 次都成功，248／258 s） | 248 s | 127 MB | 2,339 MB | 50／94 ms（22/22） | 5,015 章，最後一章 1,875 份文件、沒有自己的目錄項目（nav > 4 MiB 只讀前 20,000 項） |
| C7 只有 NCX、5 萬文件 | 128m | 富文字 | 早期受控拒絕 | **成功，7,143 章**（2 次） | 138 s | 126 MB | 1,169 MB | 53／80 ms | — |
| C7 | 128m | EPUB 版面 | 早期受控拒絕 | **成功，5,015 章**（新格式；最終版本連跑 2 次都成功），見 10.3 | 260 s | 126 MB | 2,337 MB | 49／106 ms | 5,015 章，最後一章 1,875 份文件、沒有自己的目錄項目（NCX > 4 MiB 只讀前 20,000 項） |
| C2 四層 2 萬葉、2 萬文件 | 128m | 富文字 | 解析 27～29 s 後受控拒絕 | **成功，2,000 章** | 23 s | 123 MB | 152 MB | 19／39 ms | — |
| C2 | 128m | EPUB 版面 | 同上 | **成功，10 章**（新格式，頂層 nav 10 項、每章 2,000 份文件） | 54 s | 125 MB | 290 MB | 117／149 ms（10/10） | 10 章，最後一章 2,000 份文件、2,211 個目錄項目，最後一項「第22110章 標題22110…」 |
| P2a 10,000 份 XHTML | 128m | 富文字 | 成功，10,000 章 | 成功，556 章（另一個代理的路由：markup 合計 > 16 MiB 走大檔規則，§9.2） | 7.4 s | 109 MB | 42 MB | 8／12 ms | — |
| P2a | 128m | EPUB 版面 | 成功，625 章 | **不變：625 章，內嵌格式** | 33 s | 119 MB | 102 MB | 9／16 ms | 625 章，最後一章 16 份文件、16 項，最後一項「第10000章 標題10000」 |
| P2b 10,001 份 | 128m | 富文字 | — | 成功，556 章 | 7.8 s | 116 MB | 43 MB | 9／17 ms | — |
| P2b | 128m | EPUB 版面 | 成功，626 章 | **不變：626 章，內嵌格式** | 26 s | 118 MB | 102 MB | 9／12 ms | — |
| P100k 100,000 entry（49,998 份文件各一張圖） | 128m | 兩種 | （新情境） | **OOM**（兩種模式共用的探測 prepare，32 s），書庫不變、受控回報為「記憶體不足」 | — | 127 MB | 0 | — | — |
| P100k | 192m | 富文字 | | **成功，1,923 章** | 184 s | 189 MB | 223 MB | 20／31 ms | — |
| P100k | 192m | EPUB 版面 | | OOM（探測的目錄偵測，74 s），書庫不變 | — | 190 MB | — | — | — |
| P100k | 256m | 富文字 | | **成功，1,923 章** | 199 s | 254 MB | 223 MB | 22／28 ms | — |
| P100k | 256m | EPUB 版面 | | **成功，5,015 章**（新格式，105,016 個 blob） | 305 s | 254 MB | 567 MB | 43／82 ms | 5,015 章，最後一章 1,875 份文件、沒有自己的目錄項目（nav 以串流只讀前 20,000 項） |

重現：`SHINSOU_PERF_EXTREME=1 SHINSOU_PERF_HEAP=128m SHINSOU_STRESS_SCENARIO=C1 ./gradlew :feature-reader:desktopTest --tests '*ExtremeEpub*' --console=plain -i`（C7、C2、P2a、P2b、P100k 同理；`SHINSOU_STRESS_MODES=RICH|EPUB_LAYOUT` 只跑一種）。

### 10.3 沒有達成與要你知道的

- **10 萬 entry 在 128m 沒有達成**：新格式讓它**存得下**（256m 兩種模式都成功、192m 富文字成功），但匯入時 `prepare()` 仍為整本書建一份 domain 物件的封裝圖（每個 entry 約 0.85～1 KB：`EpubArchiveEntry`＋ZIP 紀錄、`BlobRef`＋blob id＋摘要、`EpubResource`＋resource id、OPF item 兩份、spine document 與 id），10 萬 entry 就是約 85～100 MB，加上探測的富文字分析、測試產生器與 JVM 本身，128 MB 放不下。要在 128m 達成，下一步是把 prepare 改成不建整本 domain 物件的精簡索引（欄位陣列加按需推導的 id），只在逐章建圖與發佈時建該章的物件；這會改到探測與路由共用的 `PreparedEpubAcquisition`，這批沒有做。
- **5 萬份文件在 128m 的餘裕很小**：C1、C7 的取樣峰值 125～127 MB。中間版本的 EPUB 版面 5 次執行有 2 次 OOM（一次在探測的目錄偵測 `TextOutline`，一次在發佈時重新產生 metadata blob），都受控回報、書庫不變；之後加了「發佈後把 prepare 的整本圖換成精簡版」與「metadata 由每章的 closure 重新產生、不保留整本索引」，最終版本 C1、C7 的 EPUB 版面各 2 次、富文字各 1～2 次全部成功。重複次數不多，不能排除偶發 OOM。根因同上：prepare 的整本圖（5 萬份約 60 MB）在探測與切章時都在記憶體。
- **目錄截斷**：> 4 MiB 的 nav／NCX（以及 entry 超過 40,000 的書）只讀前 20,000 個目錄項目（第一批修正的規則）；之後的文件落在編號標題的章，章內沒有目錄項目。書的目錄（章節清單）仍完整，最後一項可開。
- **維護流程**（重新分章、轉富文字、改回 EPUB）對新格式的書會把所有章的 spine 讀回記憶體，記憶體與 prepare 同級；沒有在 128m 量測。
- **測試產生器的修正**：`ExtremeEpubSource` 原本每讀一次 nav（6.5 MiB）就重建一次並倍增複製（最多約 20 MB 暫時配置），C1 在發佈封存檔時 OOM 的是產生器；現在 > 1 MiB 的 OPF／nav 只建一次並寫成暫存檔。§2 的舊數字是在舊產生器下量的。
- **OOM 的誤報**：`ZipArchiveReader.readExact` 原本把來源讀取時的 `OutOfMemoryError` 包成「EPUB source read failed」（`INVALID_FORMAT`），現在原樣傳出，回報為記憶體不足。

### 10.4 新增與修改的測試（都不是 gated，除了壓力情境）

- `data-content/.../acquisition/EpubExternalMetadataTest.kt`（7 個）：超過 row 的書每章 stub 讀回的 spine 與內嵌格式完全相同（id、文件數、resource、blob 圖、宣告大小、收據）；row 小、`resolveExternalMetadata` 等於內嵌 manifest；同一檔案得到同一組 metadata blob；別章的 metadata、較新的 envelope 版本、較新的 stub 格式被拒；blob 不在時不可讀；放得下的書維持內嵌；超過 row 的單章依文件切開。
- `data-content/.../schema/ExternalMetadataSchemaTest.kt`：舊版（只讀到 5）開得了 5、在 6 以「format 6; this version reads up to 5」拒絕且不改任何東西；本版開 6 並保留標記；`readsUpTo` 不得小於版本。`composeApp/.../SchemaMigratorTest`：格式 9 的拒絕訊息改說本版讀到 6；格式 6 原樣開啟。
- `data-content/.../acquisition/EpubStreamedPartsTest.kt`：原本「metadata 太多就早期拒絕」的兩個測試改為新行為（準備成新格式且什麼都沒寫入；串流 OPF 的 item 多於 entry 上限時拒絕並說明檔名、大小、上限）。`ContentManifestContractTest`：整本封裝圖的上限改為 300,000（三份各 100,000 參照的樣式表超過）。
- `feature-reader/.../local/LocalEpubExternalMetadataTest.kt`（5 個，SQLite＋檔案 blob）：匯入、資料庫標記 6、第一章與最後一章可開、章內目錄、重啟後可開；放得下的書維持內嵌與格式 5；**刪書**（`purgeLocalPublicationBodies`＋`deleteUnreferencedNow`）後 metadata blob 與所有 body 都回收、`objects` 目錄為 0；**commit 中途注入失敗**（`AFTER_EACH_BLOB_ATTACHMENT_WRITE`、`AFTER_PUBLICATION_WRITE`）後沒有出版品、沒有孤兒 blob、沒有收據、標記回滾為 5，重啟後同一檔案匯入成功；同一檔案再匯入沿用同一組 metadata blob、不重寫。
- `feature-library/.../backup/PortableContentBackupV3Test.kt`（3 個）：新格式的書備份成格式 3（state 不含 manifest、容器版本 2）、解碼後 state 與註解相同、還原到 SQLite 後每個 unit、metadata blob 與每個 body 位元組相同，章節的已讀、書籤、頁數、歷史與註解一致，資料庫標記 6；沒有新格式的書庫仍寫格式 2（容器版本 1）；部件被竄改時以 `BackupFormatException` 拒絕。舊格式（2）的還原由既有的 `PortableContentBackupV2*Test` 涵蓋（全過）。
- `feature-sync/.../v3/SyncV3ExternalMetadataBookTest.kt`（2 個）：新格式的書同步成一個 work、content kind `novel`、閱讀位置以章的 uuid 記錄，紀錄以 wire 的序列化器往返不變且不含 manifest；第二台裝置依章的 uuid 取回位置。
- 壓力情境：`ExtremeEpubStressTest` 新增 `P100k`；`ExtremeStressHarness` 在 EPUB 版面開最後一章時記錄目錄。

### 10.5 相容性

- **既有書與今天匯入得了的書**：儲存格式、id、split plan、layout digest、資料庫 row 都不變（golden 與相容測試全過）；EPUB 版面的 P2a／P2b 章數與修前相同。
- **新版讀舊資料**：資料庫 5、備份格式 2、同步資料都走原本的路徑，沒有遷移步驟。
- **舊版讀新資料**：資料庫 6 → 啟動時明確拒絕；備份格式 3 → 容器版本不支援；同步 → 不受影響。沒有任何路徑會讓舊版寫壞新資料（它在讀之前就停）。

## 11. iPhone 實機驗收（2026-11-27）

- 檔案：`image-webtoon.epub`（494 MiB），以 `devicectl` 複製到 App 的 Documents 後從「檔案」匯入。
- IMG-03（1080×30000 JPEG，33.1 MiB，超過 32 MiB 位元組上限）：原本顯示「圖片無法顯示，點一下重試」（`Failed`），因為 `TextImagePageFactory.load` 對超過上限的圖丟例外，被當成讀取失敗。修正：`RichNovelContent.imageByteSizes` 帶入各圖的儲存大小，`loadRichPicture` 在讀檔前遇到超過 `RICH_IMAGE_MAX_BYTES` 的圖直接回 `TooLarge`（顯示「太大，無法在此顯示」，無重試鍵，不讀檔）。測試：`RichStripLoadTest.aPictureStoredOverTheByteLimitIsTooLargeWithoutBeingRead`。
- 使用者在 iPhone（安裝序號 2608）確認：佔位提示正確、條漫切片與其他章節無問題。
- Android 實機（BitmapRegionDecoder 路徑、前景服務）仍待手機連線後驗收。
