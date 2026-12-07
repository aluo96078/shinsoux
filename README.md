# Shinsou X

[官方網站](https://shinsoux.com) · [產品下載](https://github.com/aluo96078/shinsoux/releases)

**Shinsou X** 是一款本機優先、可擴充的跨平台漫畫書庫與閱讀器，也是原生 iOS 專案 [Shinsou](https://github.com/aluo96078/shinsou) 的正式後繼版本。它以 Kotlin Multiplatform 與 Compose Multiplatform 建構，讓 Android、iOS、macOS 與 Windows 共用核心資料、來源擴充套件、下載、備份與主要介面，同時保留各平台的安全儲存與系統整合。

> [!IMPORTANT]
> **Shinsou X 是目前唯一持續開發的版本。** 舊版 [Shinsou](https://github.com/aluo96078/shinsou)（Swift／SwiftUI）已停止開發，只保留作為歷史參考。新功能、問題修復與文件更新都會在本專案進行。

目前程式已涵蓋 [舊版 Shinsou](https://github.com/aluo96078/shinsou) 的主要使用流程，macOS 版另提供貼近桌面習慣的 sidebar、雙欄 detail、系統 Menu Bar 與快捷鍵。專案仍在持續驗證與收斂階段；「可編譯」或「已有 deterministic test」不代表所有真機、帳號及第三方來源網站都已完成驗證，詳細狀態請見 [功能對齊狀態](docs/PARITY.md)。

## 平台

| 平台 | 最低目標／產物 | 平台整合 |
|------|---------------|----------|
| Android | Android 10（API 29）以上；GitHub Release 提供測試用 Debug APK | Android Keystore、WorkManager、Biometric、WebView、文件選擇器 |
| iOS／iPadOS | iOS 16 以上；GitHub Release 提供未簽章 IPA（需自行重新簽章），或在 macOS／Xcode 自行建置 App＋Widget | Keychain、BGTask、WKWebView、Widget |
| macOS | Compose Desktop App／DMG；目前打包目標為 Apple Silicon | Menu Bar、快捷鍵、系統文件選擇器、macOS Keychain |
| Windows | Windows 10／11 x64；MSI／EXE | `%USERPROFILE%` 資料根目錄、使用者範圍 DPAPI、Ctrl 快捷鍵、原生文件選擇器 |

## 核心特色

- 書庫分類、搜尋、篩選、排序、批次操作與閱讀進度管理
- LTR、RTL、直向、Webtoon 等閱讀模式，支援縮放、濾鏡、預取與離線閱讀
- 可驗證、安裝與管理的來源擴充套件，以及來源登入、Cookie、偏好與網路設定；所有擴充套件一律在
  隔離的沙箱中執行（Android isolated process、macOS／Windows OS 隔離 helper、iOS WebAssembly）
- 下載佇列、本地 TXT／ZIP／CBZ／完整 EPUB／圖片匯入與備份還原
- 小說與漫畫翻譯（目前只在 v1.0.2 測試版提供，v1.0.1 正式版沒有）：小說章節邊讀邊翻，漫畫頁面在裝置上辨識文字並把譯文畫回原圖；可用內建離線引擎（模型下載後在裝置上翻譯）、iOS 系統翻譯、DeepL、Google、Azure，或自行設定的 AI 模型。譯文存在本機，不經帳號同步；備份時可選擇是否包含（來源未允許匯出的內容除外）
- 多語系介面，以及 Android／iOS／macOS／Windows 各自的安全儲存
- 可自行架設的帳號同步：書庫、分類、已讀與閱讀進度、來源儲存庫、已安裝套件清單與可攜設定跨裝置同步，並可在同一台伺服器的帳號之間分享作品、撰寫評論
- Local-first 設計：專案本身不提供廣告或分析服務，也不內建任何同步伺服器；未登入時所有資料只在使用者裝置

## [ShuYue](https://github.com/aluo96078/shuyue) 風格小說閱讀器

小說閱讀器以 [ShuYue](https://github.com/aluo96078/shuyue) 的閱讀操作為基礎，延展到 Android、iOS、macOS 與 Windows 的統一內容層。純文字章節與 EPUB 都保留可恢復的閱讀定位，重新排版或切換裝置後仍能回到接近原位置。

- 閱讀正文時工具列預設隱藏；點擊畫面中央 40% 區域即可顯示／隱藏底部功能欄
- 左右兩側各 30% 為上一頁／下一頁點擊區；共用操作包含水平拖曳，Desktop 另支援滑鼠滾輪與鍵盤，實體音量鍵翻頁只在 Android／iOS 提供
- 可使用連續向下滾動、LTR、RTL 與垂直翻頁模式；章節邊界可直接進入前一章／下一章
- 底部欄只保留必要圖示（設定、章節、上一頁、下一頁），正文不插入分割線、進度條或多餘按鈕
- 「Page turn animation」可在閱讀設定中關閉；關閉後翻頁與定位會直接落位，不等待動畫完成
- 頂部標題欄與底部工具列遵守 iOS safe area，避開 Face ID 感測區與 Home Indicator；Android／Desktop 也使用相同的內容留白規則
- 來源 HTML 會先清理常見標籤與 entity，再分頁並保留 UTF-16 offset；正文中的合法圖片標記仍會以 inline image 顯示

## 已實作範圍

- 圖書館、多分類、搜尋／篩選／排序與批次操作
- Updates（含 Upcoming）、History、Browse、Migration、More、Statistics 與 Settings
- 漫畫詳情、章節篩選／排序、scanlator 排除、重複／缺章處理、筆記與批次操作
- Reader 的 LTR、RTL、直向、Webtoon、縮放、濾鏡、章節清單、章末切換、錯誤重試與預取
- 下載佇列、暫停／重試／重排，以及原子 completion manifest 驗證的離線頁面；「清除完成項目」只隱藏完成列，不刪除離線狀態
- 可攜式 snapshot 備份／還原、選擇性還原、deterministic 衝突合併，以及 app-private 自動備份
- 帳號同步（更多 → 同步）：連到自行架設的 [Shinsou 同步服務](https://github.com/aluo96078/shinsou_sync_service)，逐欄位合併、即時通知其他裝置；作品分享、收件匣與作品頁評論
- Shinsou X JavaScript extension repository 的驗證、安裝、更新、卸載與授權管理；所有套件都是第三方套件，
  一律在沙箱中執行、只取得使用者逐項同意的權限；未簽章的開發中套件僅限開發者模式；repository 設定納入可攜 snapshot
- 從 [ShuYue](https://github.com/aluo96078/shuyue) 匯入書庫與閱讀進度；原 ShuYue 小說來源改寫成一般 Shinsou 套件後保留同一份書庫身分與登入
- 統一內容基礎：TXT、圖片序列與完整 EPUB package/resource graph 都寫入 app-private immutable blob store，metadata/ref/outbox 由 shared SQLite 原子提交
- 統一 Reader：文字定位、圖片頁面與 EPUB spine 共用 portable locator；EPUB XHTML、CSS、font、image 由 Android WebView、iOS WKWebView 與 Desktop WebKit private scheme 按需讀取
- 內建 Local source（source `0`）：直接圖片與 TXT／ZIP／CBZ／EPUB；匯入以原子發布的 v2 manifest 拒絕部分或損毀內容
- MyAnimeList provider 目前明示停用，待補入正式 client ID 後再開放
- iOS Widget payload，以及 Android／iOS Reader 實體音量鍵接線
- Browse 啟動時先顯示本地與已安裝來源，再以有界 timeout 背景刷新遠端 repository；不再用全畫面 loading 阻塞瀏覽頁

## 本機資料與同步

Shinsou X 預設完全在本機運作。自 v1.0.1-beta.19 起可以選擇登入一台**自行架設**的 [Shinsou 同步服務](https://github.com/aluo96078/shinsou_sync_service)，讓多台裝置共用同一份書庫；App 沒有內建或預設的伺服器，未登入時不會上傳任何資料。舊的 Cloudflare 端對端加密同步、裝置配對與 iCloud 單檔同步已在 beta.18 移除，沒有遷移路徑。

### 帳號同步

在「更多 → 同步」輸入伺服器網址（例如 `https://sync.example.com`）後登入或註冊。同一個畫面可以查看已登入的裝置、上次同步時間，並手動同步或登出。

| 會同步 | 內容 |
|---|---|
| 書庫 | 是否在書庫、加入時間、所屬分類、自訂標題等 |
| 分類 | 名稱與順序 |
| 章節狀態與進度 | 已讀、書籤、最後閱讀位置與閱讀紀錄 |
| 來源儲存庫 | 儲存庫網址與發佈者指紋，只當作「來自其他裝置」的建議，由你決定是否加入 |
| 已安裝套件 | 套件 ID、名稱、版本與發佈者金鑰指紋（不含套件本身）。其他裝置只會從自己已加入並信任的儲存庫預先安裝，且不會自動授予權限 |
| 可攜設定 | 語言、外觀、書庫排序與篩選、閱讀器偏好、瀏覽語言等與裝置無關的設定 |

每一項都可以在同一個畫面分別關閉，關閉的項目不會從這台裝置送出。

運作方式：

- **作品身分**：來自擴充套件的作品以「儲存庫＋來源＋作品」組成的作品鍵辨識，不同裝置安裝同一個來源就會對到同一部作品；本機匯入的書（TXT、EPUB、圖片）只同步書庫條目與進度，內文不上傳。
- **合併**：每個欄位各自帶混合邏輯時鐘（HLC），伺服器逐欄位取較新的值，兩台裝置同時修改不同欄位不會互相覆蓋。
- **時機**：App 在前景時，修改會在幾秒內推送，其他裝置經 WebSocket 收到通知後拉取；Android（WorkManager）與 iOS（BGTask）另有背景定期同步，實際執行時間由作業系統決定。
- **儲存庫是建議**：在一台裝置加入的儲存庫，其他裝置會在「管理儲存庫」看到並可選擇加入或忽略，不會自動加入；刪除預設只影響本機，勾選「也從帳號移除」才會讓其他裝置不再收到建議。
- **第一次登入**：這台裝置既有的書庫、進度、儲存庫與可攜設定會整批上傳，再與伺服器上的資料合併。
- **隱私模型**：伺服器看得到同步的資料（不是端對端加密），傳輸走 HTTPS；只有區域網路或本機位址才允許未加密的 HTTP。請只登入你信任的伺服器，或自己架一台；架設方式見同步服務的[架設指南](https://github.com/aluo96078/shinsou_sync_service/blob/main/docs/deploy/self-hosting.md)。

### 分享與評論

同一台伺服器的帳號之間可以分享書庫中的作品，收到的分享出現在收件匣；伺服器啟用評論時，作品頁可以閱讀與撰寫評論、評分。兩者都只在該伺服器內部，沒有跨伺服器的聯邦。

### 只留在本機的資料

不論是否登入，以下資料都不會離開裝置：章節內文與圖片、翻譯結果與翻譯設定（只能經由備份帶到其他裝置）、下載 cache／queue、Local content 與 Local source 原始容器、extension packages、cookies、OAuth token、密碼、API key、tracker credentials，以及與裝置相關的設定（下載、版面、螢幕方向、安全、進階網路與同步本身）。

設計與決策紀錄見 [ADR-0003](docs/architecture/0003-open-sync-service-plan.md)。

Local source 支援 `txt`、`jpg`、`jpeg`、`png`、`webp`、`gif`、`avif`、`heic`、`bmp`，以及 `zip`、`cbz`、`epub`。EPUB 會保留 OCF／OPF、manifest、spine、nav、XHTML、CSS、font、image 與 rendition metadata；renderer 不會在開書時一次 hydration 全部資源。

## 擴充套件與網路

所有擴充套件（每個套件都是第三方套件）一律在 [`sandbox-core`](sandbox-core/README.md) 的 QuickJS 沙箱中執行，每個套件各自隔離：Android 為每個套件一個 isolated process，macOS 為 `sandbox_init` deny-all 的 helper，Windows 為 Low Privilege AppContainer＋Job object 的 helper，iOS 為 WAMR WebAssembly 直譯器。沙箱沒有網路、檔案與子程序權限，只能經 SandboxProtocol v1 的 bridge 向 Host 請求；套件的身分在進入沙箱前須逐 byte 比對 SHA-256，權限則取「套件宣告 ∩ 沙箱上限 ∩ 使用者授權」。架構與取捨見 [ADR-0002](docs/architecture/0002-sandboxed-third-party-plugin-runtime.md)。Plugin 的 Browse/API request plane 與 Reader／Download 的 host content plane 已分離：後者只接受 manifest 宣告的 exact `contentOrigins`、`GET`／`HEAD` 與安全 headers，不帶 Cookie、Authorization、proxy API key 或其他認證／代理秘密；Host 取得 bytes 後交給 Coil 或相應內容 consumer。Cookie、Referer、User-Agent 與 proxy route 不會沿用到 content plane。每個來源仍可為 API request plane 將 Cloudflare Worker Proxy 設為「跟隨全域」、「強制啟用」或「強制關閉」。

完整的 repository 格式、package／SourceKey、安裝與撤銷生命週期、發佈者信任與撤回、四層權限、平台 Web challenge 與資料邊界，統一整理於[插件系統總覽](docs/PLUGIN_SYSTEM.md)。以下只列出容易影響使用與測試的 production 邊界：

- Desktop deterministic compatibility test 會載入相鄰套件庫 fixture（以 `-PshinsouPluginRepository` 指定）中的腳本並在 Rhino 與沙箱中各執行一次比對；這不會連正式來源網站。Rhino／JavaScriptCore 只保留於測試比對，正式 App 不再以 in-process 引擎執行擴充套件。
- 沙箱支援 Promise／async 與 `bridge.net.fetch`；fetch 佇列有界，超出 in-flight 與排隊上限的請求會被拒絕而不是無限緩衝。
- V2 schema 可描述 `IMAGE_SEQUENCE`、`PLAIN_TEXT`、`EPUB_SPINE`，一個套件可以同時包含漫畫（`getPageList`）與小說（`getChapterText`，最多 4 MiB）來源。`example.dual` 是 `referenceOnly: true`、`installable: false` 的契約範例，可安裝的漫畫與小說來源目前採分包發布。
- `AppSnapshot.extensionRepositories` 是可攜的 repository source of truth。升級時只會一次性遷移舊 KV 清單；之後 add／remove／default 與備份還原結果都會精確鏡像回 KV，不會再把 stale KV 無條件 union 回 snapshot。
- Extension 的 execution trust token 綁定 `{pluginId}:{versionCode}:{SHA-256}`，只代表 exact artifact 已獲本機執行核准；不能與 repository 的 pinned author trust 混為一談。System-event grant 另以完整的 `(packageId, version, versionCode, SHA-256, SourceKey)` artifact／來源身分核准。撤銷會立即卸載 runtime、保留 package 供重新授權或卸載；啟動時不會只因 bytes 仍符合 manifest digest 就重建已撤銷的授權。
- 功能 capability、runtime permission、Host permission 與 negotiated system event 是四個不同層級；repository 的宣告只是審核輸入，不會自行取得 Host 權限。
- Source settings 可手動管理 cookie，或匯入 Netscape `cookies.txt`／常見 JSON 匯出。匯入器限制 1 MiB／500 筆，並驗證來源 domain、path、expiry 與 cookie 字元；平台 picker 會在配置完整 ByteArray 前先檢查 declared size。
- Plugin HTTP redirect 由共用層逐 hop 處理：限制 hop 數、拒絕 HTTPS 降級、跨 origin 丟棄 credentials／自訂秘密 header，並依新目標重新選 cookie。`Set-Cookie` 支援 `Max-Age`／`Expires`、精確 path 刪除與保守 suffix 防護；這套 suffix 規則不是完整 Public Suffix List。
- Android 只有在裝置的 System WebView 同時支援 dedicated non-default profile 與 complete browsing-data deletion 時，才會在 App 內完成 Cloudflare／Web challenge；否則只開外部瀏覽器，絕不退回共用預設 profile。專用 profile 在每次 challenge 前後都完整清除 Cookie、cache 與 JavaScript storage，因此開啟與關閉可能稍有延遲。iOS 以 non-persistent WKWebView 完成 challenge 後擷取並驗證 cookie。macOS Desktop 會開啟獨立原生、non-persistent WKWebView 視窗，擷取該隔離 session 的 cookie 與真實 User-Agent；若 challenge request 明確屬於某來源且該來源已保存帳密，Host 只會在同源頁面、同源 form action 下填入並提交，帳密經 helper stdin 傳送而不放入 command line。Windows Desktop 只開外部瀏覽器，無法讀取或自動匯入 Safari／Chrome／Edge 的既有 cookie；可改用 `cookies.txt`／JSON 匯入或手動輸入。
- DNS over HTTPS 設定目前只會保存，不會改變 runtime DNS。專案刻意不採「直接連 IP 再覆寫 Host」的作法，因其無法安全保留 HTTPS SNI／憑證語義。
- Production repository 必須使用 pinned Ed25519 signed envelope；Host 會檢查 sequence replay／equivocation、payload SHA-256 與 size。信任由使用者以發佈者的完整指紋授予，App 不內建任何發佈者金鑰；未簽章的 repository 僅能在開發者模式使用。發佈者須自行保管金鑰、產生 envelope，並規劃 key rotation／撤銷與跨平台驗證。
- JVM（Android／Desktop）對 plugin DNS 解析結果做 socket-level pinning，並沿用 OkHttp shared connection pool；iOS production generic plugin network／repository transport 在無法安全 pinning 時 fail closed。`BROWSER_CHALLENGE` 只有在 exact artifact 的 runtime permission 獲准，且請求 origin 命中 `browserSessionOrigins` 時才可使用。
- Plugin runtime、repository 與 content body 都受有界 resource limits（index／script／sidecar、package/source 數、redirect、response bytes、logs、頁面／資源／文字大小）；超限或不符 exact artifact／SourceKey／permission approval 會拒絕或 fail closed。沙箱為每個套件提供獨立的記憶體、時間與 bridge 呼叫上限；未經審核或未受信任發行者的 repository JavaScript 維持 inert，審核套件的 provenance 仍綁定最終 evaluated bytes 與 exact source。
- Package store V2 以 script SHA-256 content-addressing 與 atomic metadata commit 保存套件；write/readback 會驗證 SHA-256、strict UTF-8 與 metadata。Host bounds 為 script 8 MiB、metadata 512 KiB、256 packages、每包 256 sources、128 KiB index、1,024 discovered files；corrupt V2 不會 fallback 到 V1 split keys。Response headers 另限 128 fields、256B name、16KiB value、64KiB aggregate、64 `Set-Cookie`、32 cookie attributes，且 `Location` 必須唯一並限 4KiB。
- Plugin batch POST 限 128 items、最多 32 個同時 in flight；每 item 的 decoded response 上限為 128 KiB，整批保留上限為 4 MiB，transport read-ahead 加上已接收結果的 decoded peak 約 8 MiB。批次超限會整批失敗，不回傳部分結果；需要較大單一文件時必須走普通單次請求。
- Response body 以 bounded streaming 讀取，並在讀取前後檢查 declared `Content-Length`、允許的 `Content-Encoding`（identity／gzip／deflate）與 decoded-byte cap；header、body 與 HTTP framing 超限、矛盾或非法時 fail closed，不以事後截斷代替限制。
- Runtime identity 是由 exact artifact 與 exact `SourceKey` 推導的 stable logical ID；每次載入仍有遞增 generation，舊 generation 的 handle／事件會失效。所有套件的 `Connection` header 一律丟棄；套件不能設定或繞過 transport-owned framing／hop-by-hop headers。
- 沙箱回傳單一結果時受 SandboxProtocol 的 4 MiB 欄位上限限制，宣告 `PLAIN_TEXT` 的來源字串上限同為 4 MiB，因此單一章節文字超過 4 MiB（約 130 萬個中文字）會以「結果過大」失敗，不會讓套件被判定為當機。
- System-event grant 是單一 durable exact-artifact／`SourceKey`／permissions record（`PENDING`／`GRANTED`／`REVOKED`）；legacy split migration、bounds、更新與 revoke 都 fail closed，撤銷 write 失敗也不會在本程序復活舊 authority。
- 這些邊界會增加 DNS、SHA-256、Ed25519 驗證與 admission 成本；host-fetch 會多一次 bytes 取得及快取路徑，但避免 plugin 直接接觸內容秘密。SourceKey 及 content identity 變更可能觸發 migration／cache SourceKey 更新；OkHttp shared pool 會降低重建 client 的連線與執行緒成本。每個套件的沙箱程序會增加約數 MiB 記憶體與跨程序序列化成本，Host 以 LRU 與閒置回收限制同時存活的沙箱數量。Mihon metadata-only 與 mixed-package 限制仍是相容性邊界。

### 撰寫與發佈你自己的套件

任何人都可以為 Shinsou X 撰寫並發佈套件，不需要任何人核准：用作者工具 [`@shinsou/plugin`](https://www.npmjs.com/package/@shinsou/plugin)
（`npm install --global @shinsou/plugin`）產生 Ed25519 發佈者金鑰、建立專案、本機測試、在 App 的**開發者模式**即時試用，再簽章並放到任何靜態主機
（GitHub Pages、raw GitHub 等）。使用者以你公布的完整指紋信任你的金鑰，並對每個套件的敏感權限逐項授權；你也能自行撤回版本、
輪替或撤銷金鑰。完整流程見[套件作者指南](docs/PLUGIN_AUTHOR_GUIDE.md)。

## Desktop

App 不自動加入任何來源儲存庫；首次啟動與刪除最後一個儲存庫後皆保持空白，來源需由使用者自行新增。刪除儲存庫只修改本機設定，不會因遠端索引、遷移或套件執行錯誤而失敗，也不會連帶解除安裝既有套件。

若要在本機試用開發中的套件，請在 App 開啟「開發者模式」，細節見[套件作者指南](docs/PLUGIN_AUTHOR_GUIDE.md)。開發者模式只接受本機與使用者自行輸入的私有網路位址，不開放任意 HTTP／LAN 套件來源。

Desktop 是共用的 Compose Desktop 實作，目前支援 macOS 與 Windows；它不是 AppKit 或 WinUI 原生介面。目前包含：

- sidebar 與寬視窗雙欄 master/detail
- 系統 Menu Bar
- macOS 使用 `⌘`、Windows 使用 `Ctrl` 的主區切換、設定及結束快捷鍵
- 可選的關閉確認、視窗最小尺寸，以及 DMG／MSI／EXE 平台安裝包
- 鍵盤 Reader 操作與 app 前景期間的自動備份排程
- 敏感 plugin KV 使用 AES-256-GCM；master key 在 macOS 存入 Keychain，在 Windows 經目前使用者範圍 DPAPI 保護；Desktop app lock／secure screen 則明示為不可用

## 專案結構

- Gradle 模組（docs/architecture/0006 §4.2，由下往上）：`core`、`core-network`、`domain`、`data-persistence-api`、`data-content`、`data-repository`、`feature-sync`、`feature-library`、`feature-reader`、`feature-translation`、`feature-plugin`、`ui-core`、`ui-reader`／`ui-translation`／`ui-sync`、`ui-browse`／`ui-library`／`ui-settings`、`ui`，以及 App 本身 `composeApp`
- `data-persistence-api`：C3 的持久化埠（`SnapshotStorage`、`HotStateStore`、`HotDelta` 與 JSON／SQL 配對），介於 `domain` 與實作它的 `data-content`、`data-repository`、App host 之間；`domain` 不依賴任何其他模組
- `feature-plugin`：外掛 repository、信任、外掛網路、沙箱 runtime 與各平台 host（iOS WASM 沙箱 cinterop、Android 隔離程序與 `libshinsou_sandbox.so`）；`jvmCommonTest` 的 Rhino runtime 只供相容性測試比對
- `ui-core`：設計系統（主題、共用元件、設定列、外掛圖片載入）、i18n（`StringKey`／`ShinsouStrings`）與評論 Markdown；不認識任何畫面
- `ui-reader`：閱讀器畫面（頁面閱讀器、統一內容閱讀器、外掛小說閱讀器、閱讀翻譯面板）與 `ContentFeatures`、音量鍵路由
- `ui-translation`：翻譯設定畫面；`ui-sync`：同步設定、分享與評論畫面（功能 UI 模組彼此不相依，只依賴 `ui-core` 與更下層）
- 區段 UI 模組（位於功能 UI 模組與外殼之間，可開啟功能 UI 模組，彼此不相依、不依賴外殼）：`ui-browse`：瀏覽（來源、目錄、全域搜尋、擴充與 repository、遷移、外掛發佈頁、權限與套件安全對話框、網頁驗證）；`ui-library`：書庫、詳情、追蹤、更新、歷史與續讀；`ui-settings`：更多分頁（設定、下載、統計、備份與內容搬移、更新檢查、關於）
- `ui`：外殼（`ShinsouApp`、App services、navigation、版面與 panes、App 狀態與平台接線）與 App 圖示（Compose resource）
- `sandbox-core`：擴充套件沙箱核心（QuickJS、SandboxProtocol v1、各平台 OS 隔離 helper 與 WASM 建置）
- `translation-core`：離線翻譯引擎的原生程式庫（CMake 建置）；它和 `sandbox-core` 一樣不是 Gradle 模組，由 build-logic 的 `shinsou.native-libraries` 取得或建置
- `composeApp`：App 組裝（`app`）與各平台入口——Android Activity、WorkManager 與持久化接線；iOS framework entry、Keychain、BGTask 與 Widget payload；macOS／Windows Desktop host、Menu Bar、平台資料目錄、Keychain／DPAPI 接線，以及打包設定
- `iosApp`：SwiftUI host、Reader 音量鍵 bridge、Widget extension、entitlements 與 XcodeGen 規格

## 開始使用與建置

需求：JDK 17、Android SDK Platform 36；macOS Desktop 的 `run`、`desktopTest`、資源準備與 DMG 會透過 `xcrun --sdk macosx swiftc` 編譯原生 WKWebView helper，因此也需要可用的 Xcode Command Line Tools、macOS SDK 與 Swift compiler。iOS 另需完整 Xcode、XcodeGen 與適用的 Apple 開發簽章設定；MSI／EXE 需在 Windows 與 WiX Toolset 3.x 環境執行。公開 fork 需將 `iosApp/project.yml` 中的 Development Team 換成自己的團隊。

```bash
# 取得原始碼
git clone https://github.com/aluo96078/shinsoux.git
cd shinsoux

# 共用／Desktop deterministic tests（不加專案路徑：每個 Gradle 模組各有自己的測試）
./gradlew desktopTest

# Desktop 執行與 DMG
./gradlew :composeApp:run
./gradlew :composeApp:packageDmg

# Android debug APK
./gradlew :composeApp:assembleDebug

# iOS Simulator framework 與 tests
./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64
./gradlew :composeApp:iosSimulatorArm64Test

# 產生並建置 iOS app（無簽章 Simulator）
cd iosApp
xcodegen generate
xcodebuild -project Shinsou.xcodeproj \
  -scheme Shinsou \
  -sdk iphonesimulator \
  -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=NO build
```

Android 產物位於 `composeApp/build/outputs/apk/debug/` 或
`composeApp/build/outputs/apk/release/`。專案的 GitHub Release 固定發布
`Shinsou-X-<version>-android-debug.apk`：它是以 R8 壓縮、混淆的 release 變體
（`android:debuggable=false`），以公開測試 signer 簽章（檔名中的「debug」指這把 signer），
只供測試，不是 production release build。自 `v1.0.0-beta.5` 起，
官方 CI 使用固定的公開測試 signer，因此後續官方 APK 可以覆蓋升級；beta.3 及更舊版本
使用不同的臨時 signer，升級前必須先在 App 內建立備份、解除安裝舊版一次，再安裝 beta.5。
正式分發仍必須自行安全保存 keystore 並建置 release APK。
自行簽署 release APK 的環境變數與命令見 [GitHub Actions 發布](docs/RELEASING.md)。

GitHub Release 另附一份未簽章的 iOS IPA（`Shinsou-X-<version>-ios-unsigned.ipa`）：它不能直接安裝，必須先用自己的 Apple ID 或憑證重新簽章（例如 AltStore、Sideloadly 或 Xcode）；主畫面小工具需要 App Group，多數重新簽章工具不會提供。要取得完整 entitlements 的版本，iOS 使用者／維護者必須在 macOS 安裝完整 Xcode
與 XcodeGen，執行上方 Simulator 命令，或以 `open iosApp/Shinsou.xcodeproj` 在 Xcode
選擇自己的 Development Team 後建置實機版本。真機、Archive、Ad Hoc、TestFlight 與 App
Store 分發所需的憑證、profiles、entitlements 與 Apple Developer 會籍均由自行建置者負責。

只有已公開的 GitHub Release 才代表有可下載的安裝包；repository 內存在
workflow 或產物設計，不等於目前已發布版本。每個 tag release 固定包含 Android APK、
未簽章的 iOS IPA、macOS DMG 與 Windows MSI／EXE。若 Releases 頁面沒有項目，請依本節自行建置。

v1.0.1 正式版之前發佈的所有測試版（`v1.0.0-beta.*` 與 `v1.0.1-beta.*`）都已不再支援，問題也不會再修正；請更新到 v1.0.1 或之後的版本。

Windows Desktop 安裝包必須在 Windows x64 主機執行（不能由 macOS 交叉產生）：

```powershell
.\gradlew.bat :composeApp:packageReleaseMsi
.\gradlew.bat :composeApp:packageReleaseExe
```

產物位於 `composeApp/build/compose/binaries/main-release/msi/` 與
`composeApp/build/compose/binaries/main-release/exe/`。macOS 請使用上面的 `packageDmg` 產生 DMG。

完整環境、打包與驗證層級請見 [建置與驗證](docs/BUILDING.md)。

## 文件與相關專案

- [Shinsou X 官網](https://shinsoux.com)：產品介紹與使用文件
- [產品下載](https://github.com/aluo96078/shinsoux/releases)：Android APK、未簽章的 iOS IPA、macOS DMG 與 Windows MSI／EXE
- [建置與驗證](docs/BUILDING.md)：環境需求、各平台建置、簽章與驗證清單
- [GitHub Actions 發布](docs/RELEASING.md)：`vX.Y.Z` 正式 tag、`vX.Y.Z-beta.N` prerelease、Android APK、未簽章的 iOS IPA、DMG／MSI／EXE，以及 iOS 自行建置邊界
- [Windows 建置與發布](docs/WINDOWS.md)：Windows x64 環境、DPAPI、MSI／EXE、CI 與 smoke checklist
- [功能對齊狀態](docs/PARITY.md)：Android、iOS、macOS、Windows 的實作與外部驗證狀態
- [套件作者指南](docs/PLUGIN_AUTHOR_GUIDE.md)：從金鑰、CLI、權限到簽章發佈、更新與撤回的完整作者流程
- [插件系統總覽](docs/PLUGIN_SYSTEM.md)：repository 相容矩陣、package／SourceKey、內容契約、安裝與信任生命週期、runtime、網路、登入與資料邊界
- [統一插件儲存庫契約](docs/UNIFIED_PLUGIN_REPOSITORY.md)：歷史索引、unified-v1 與 Extension v2 的偵測規則（`shuyue` 契約項目會被略過）
- [插件系統事件接口架構](docs/PLUGIN_SYSTEM_EVENT_ARCHITECTURE.md)：production V1 handler、exact-artifact grant、安全邊界與尚未接通的保留能力
- [開放式同步服務計畫（ADR-0003）](docs/architecture/0003-open-sync-service-plan.md)：同步模型、作品身分、API 與 App 接入方式
- [shinsou_sync_service](https://github.com/aluo96078/shinsou_sync_service)：可自行架設的同步伺服器（Go＋PostgreSQL，含網頁前台與管理後台）
- [shinsou_plugin_example](https://github.com/aluo96078/shinsou_plugin_example)：套件庫教學範例（MangaDex 與 `example.*` 參考套件、簽章流程與建立套件的 skill）
- [ShuYue](https://github.com/aluo96078/shuyue)：原小說閱讀器專案
- [Shinsou（停止開發）](https://github.com/aluo96078/shinsou)：舊 Swift／SwiftUI 版本的歷史封存

## 資料與安全邊界

- Android snapshot 與本地頁面位於 app-private files；credentials、cookies、OAuth token、proxy API key 等敏感 KV 使用 Android Keystore AES-GCM key 加密。
- iOS snapshot 位於 Application Support；credentials、cookies、OAuth token、proxy API key 與其他 secrets 由 Keychain 保存。
- Desktop snapshot 位於 `~/Library/Application Support/Shinsou`；敏感 KV 使用 AES-256-GCM，master key 存在 macOS Keychain。舊 `plugin-secrets.key` 只有在 Keychain 回讀及既有密文解密都成功後才會刪除；Keychain 失敗時不建立新的 file fallback。
- Windows snapshot 與內容位於 `%USERPROFILE%\ShinsouXData`，避開 MSI 安裝器管理的程式目錄；Windows MSI 使用 machine-scoped 安裝以避免 jpackage per-user 卸載器清理使用者資料。敏感 KV 同樣使用 AES-256-GCM，master key 只以目前使用者範圍 DPAPI protected blob 落盤。舊版 `%APPDATA%\ShinsouXData` 與 `%LOCALAPPDATA%\Shinsou X` 會在首次啟動時遷移至新目錄；若新目錄已存在，舊目錄會保留供手動合併。
- 舊版可攜 snapshot 與自動備份仍以 `AppSnapshot` 為資料模型；Content Backup v2 另保存 checksummed publication graph、body-free content metadata、legacy aliases 與 migration ledgers，並可選擇納入當下 rights 明確允許匯出的 immutable blobs。兩者都不包含已安裝的 JavaScript package、credentials、cookies、OAuth token、proxy API key 或其他 secrets。
- Local source 與已下載頁面的檔案 bytes 不在舊 snapshot envelope 內。Content Backup v2 未附 body 時，目的裝置只還原 metadata/ref，並要求合法重新匯入、重新取得或授權後下載；不會虛構本機 blob 已存在。
- Download completion manifest 與 Local v2 manifest 都留在 app-private storage，不會隨 portable snapshot 移動。備份還原也保留並清理本機 queue，不會啟動下載工作。
- 帳號同步的登入權杖與其他 secrets 一樣存在各平台的敏感 KV（見上方各平台說明），不寫入 snapshot 或備份；同步的資料以明文存在你選擇的伺服器上，不包含任何 credentials、cookies 或 secrets。
- 自動備份是 app-private 原子快照，提供立即建立、列表、損毀標示、還原、刪除與 retention。Android 使用 WorkManager、iOS 使用 BGProcessingTask；實際背景執行時間由作業系統決定，Desktop 則只在 app 存活時以前景 scheduler 檢查。

## 使用責任

Shinsou X 只提供書庫、閱讀器與來源擴充機制，不營運或託管第三方漫畫內容。使用者應只安裝可信任的擴充套件、遵守所在地法律與內容來源的使用條款，並自行確認其存取內容的權利。

## 授權

本專案採用 [MIT License](LICENSE)。Copyright (c) 2026 Aluo.

安裝包內含的第三方元件與其授權見 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
