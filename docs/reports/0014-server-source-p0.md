# 0014 P0 驗證報告：自架伺服器來源的實測結果

- 日期：2026-11-27
- 對應：[ADR-0014](../architecture/0014-self-hosted-server-sources.md) §10 P0
- 環境：macOS（arm64），Podman 5.6.2；測試伺服器以 [`tools/server-source-testbed/compose.yaml`](../../tools/server-source-testbed/compose.yaml) 啟動，只綁定 `127.0.0.1`
- 測試書庫：[`generate_library.py`](../../tools/server-source-testbed/generate_library.py) 以標準庫產生的合成內容（不含受版權保護的素材）：
  卷編號系列（3 個 CBZ）、話編號系列（5 個 CBZ）、5 頁 PDF、兩本帶 Calibre 系列 metadata 的 EPUB，以及 Suwayomi 本機來源用的 3 個 CBZ
- Fixture：[`fixtures/server-source/`](../../fixtures/server-source/)，由 [`record_fixtures.py`](../../tools/server-source-testbed/record_fixtures.py) 錄製。
  網址改寫成 `http://<server>.fixture.lan`，所有 key、JWT、refresh token 都已遮蔽，錄製結束時會再掃描一次確認沒有洩漏

## 1. 受測版本

| 伺服器 | 版本 | 映像 |
|---|---|---|
| Komga | 1.30.2 | `docker.io/gotson/komga:latest` |
| Kavita | 0.9.1.4 | `docker.io/jvmilazz0/kavita:latest` |
| Suwayomi-Server | v2.4.2373（Stable） | `ghcr.io/suwayomi/suwayomi-server:stable` |
| Codex | 2.8.1 | `docker.io/ajslater/codex:latest` |
| Stump | latest（2026-11） | `docker.io/aaronleopold/stump:latest` |
| Ubooquity | 3.1.0 | `lscr.io/linuxserver/ubooquity:latest` |

## 2. OPDS-PSE 實測

| 伺服器 | PSE 可用 | 頁碼起點 | namespace 前綴 | `{maxWidth}` | `pse:lastRead` | 抓頁面會改動伺服器進度 | 備註 |
|---|---|---|---|---|---|---|---|
| Komga | ✅ | 0 | `pse:` | 無 | ✅（值是 Komga REST 的 1-based 頁碼，不是 PSE 的 0-based） | **否** | PDF 的 PSE 直接回 JPEG |
| Kavita | ✅ | 0 | **`p5:`** | 無 | ✅ | **是**：抓到第 n 頁，伺服器進度就變成 n | 網址夾帶 OPDS key；超出範圍不會回錯誤 |
| Codex | ✅ | 0 | `pse:`（屬性分散在多行） | 無 | 無 | **是**：網址帶 `?bookmark=1` 時會寫入進度 | **宣告與 `Content-Type` 都是 `image/jpeg`，實際內容是 PNG** |
| Stump | ✅ | 0（`?zero_based=true`） | `pse:` | 無 | 無 | 否 | — |
| Ubooquity | ❌ | — | `pse:` | 有 | 無 | — | 有宣告 PSE，但串流端點回傳目錄 XML 而不是圖片（兩種反向代理前綴設定都一樣） |

**結論**：
- 四種伺服器（Komga、Kavita、Codex、Stump）可以逐頁讀取，超過 ADR 要求的三種。
- 四種實作頁碼都從 0 開始；超出範圍時，Komga 回 400、Codex 和 Stump 回 404，Kavita 不回錯誤。
- 必須依 namespace URI 辨識 PSE（Kavita 用 `p5:`）。
- 圖片格式必須依**檔頭魔數**判斷，不能相信 link 的 `type` 或回應的 `Content-Type`（Codex 的例子）；
  回應不是圖片時一律拒絕（Ubooquity 的例子）。
- `pse:lastRead` 的頁碼基準因伺服器而異（Komga 是 1-based），只能當作提示。
- PSE 請求可能寫入伺服器進度（Kavita、Codex）。

## 3. 各伺服器重點

### 3.1 Komga 1.30.2

- **認證**：Basic（email 加密碼）可用；API key 以 `X-API-Key` 標頭傳送，可用 `POST /api/v2/users/me/api-keys` 建立。
  回應會附帶 `KOMGA-SESSION` cookie，App 不保存它。
- **偵測**：`GET /api/v1/claim` 不需認證，回 `{"isClaimed":…}`；版本在 `/actuator/info` 的 `build.version`（需認證）。
- **REST 頁面從 1 開始**（`/pages/0` 回 400），PSE 頁面則從 0 開始。
- **PDF**：`mediaProfile = PDF`，pages 清單宣告 `image/jpeg`，3200×4800。
  `GET /pages/{n}` 帶 `Accept: */*` 時回單頁 PDF，帶 `Accept: image/jpeg` 或不帶 `Accept` 時回 JPEG，所以**請求必須明確送圖片的 `Accept`**。
- **OPDS 1**：書籍 entry 沒有指回系列的連結；系列只能靠「系列 feed」本身判斷。
  搜尋使用 OpenSearch 描述；navigation 有 Keep Reading、On Deck、All series、Latest 等。
- **OPDS 2**：
  - `belongsTo.series[]` 有 `name`、`position` 與 `links`（指向系列 feed），符合 ADR §6.2.2 的第一種訊號。
  - 漫畫提供 `application/divina+json` manifest，`readingOrder` 列出每一頁（`?contentNegotiation=false`）；EPUB 提供 `application/webpub+json` manifest。
  - 有 Readium progression 連結（`application/vnd.readium.progression+json`）。
  - OPDS Authentication Document 位於 `/opds/v2/auth`，只有 Basic 一種。
- **進度**：`PATCH /api/v1/books/{id}/read-progress {page, completed}` 回 204，`page` 是 1-based。

### 3.2 Kavita 0.9.1.4

- **認證模型和規劃時假設的不同**：
  - 帳號有多把 `authKeys`，預設兩把：名為 `opds` 與 `image-only`。
  - `POST /api/Plugin/authenticate?apiKey=&pluginName=` 會用 key 換到 JWT（`token`）與 `refreshToken`；回應中的 `apiKey` 就是 `opds` 那把 key。
  - 每次呼叫都會發新的 refresh token。
- **圖片端點只接受 query 參數 `apiKey`**：只帶 Bearer 會回 400，不帶認證回 401。
  `image-only` 那把 key 就能抓圖片，所以 App 只把**最小權限的 image-only key** 放進圖片網址。
- **偵測**：`GET /api/health` 不需認證，回純文字 `Ok`；其他 API 未認證時回 401 加 `WWW-Authenticate: Bearer`。
- **建立書庫**（只有 testbed 需要）：0.9 版要求帶 `fileGroupTypes`、`excludePatterns`，而且 `metadataProvider` 必須是 3。
- **章節結構**：
  - 只有章、沒有卷的項目，會放在編號 `-100000` 的「loose」卷裡。
  - 只有卷、沒有章的檔案，會變成章節編號 `-100000` 的 chapter，在 `chapter-info` 裡顯示為 `subtitle: "Volume 1"`。
- **REST 圖片**：`/api/Reader/image?chapterId=&page=`，0-based，**不會**改動進度。
- **PDF**：`Reader/image` 回 404，只能用 `/api/Reader/pdf` 取整份 PDF，所以 App 標示為不支援的格式。
- **EPUB**：`/api/Download/chapter?chapterId=` 帶 Bearer 可取整檔。
- **Want to Read**：`POST /api/want-to-read/v2` 可列出。
- **進度**：`POST /api/Reader/progress`，必須帶 `volumeId`、`chapterId`、`pageNum`、`seriesId`、`libraryId`。
- **OPDS 的不規則處**：
  - `Content-Type` 是 `application/xml`，不是 `application/atom+xml`。
  - href 是相對路徑。
  - 標題前會加上進度符號（`⭘`、`◕` 等，由使用者偏好 `embedProgressIndicator` 控制）。
  - CBZ 的 MIME 是 `application/x-cbz`，acquisition 的 rel 是 `…/acquisition/open-access`。
  - 每個網址都夾帶 key。

### 3.3 Suwayomi-Server v2.4.2373

- **認證**：Basic（以環境變數 `BASIC_AUTH_*` 啟用）。**未認證時回 404**（不是 401），但會帶 `WWW-Authenticate: Basic`。
- **API**：GraphQL `/api/graphql`。
  - `aboutServer` 提供名稱與版本。
  - `mangas(condition:{inLibrary:true})`、`chapters(condition:{mangaId})` 可取作品與章節。
  - `fetchChapterPages` 會回傳伺服器相對的 REST 網址（`/api/v1/manga/{m}/chapter/{c}/page/{n}`，0-based）。
  - 抓頁面不會改動進度。
- **進度**：`updateChapter(patch:{lastPageRead, isRead})`。
- `pageCount` 在取得頁面之前是 `-1`。

### 3.4 Codex 2.8.1

- 未登入也能瀏覽 OPDS（匿名可讀的設定）；帳號支援 Basic。OPDS Authentication Document 位於 `/opds/auth/v1`。
- acquisition feed 裡夾著「排序方式」「升冪／降冪」「回到目錄首頁」等 navigation entry，必須和書籍 entry 分開處理。
- 有 OPDS 2（`/opds/v2.0/`）。封面是 `image/webp`。

### 3.5 Stump

- 新版 API 是 `/api/v2/auth/*` 加上 GraphQL；OPDS 1.2 與 2.0 都可用 Basic 認證，`WWW-Authenticate` 的 realm 是 `stump OPDS v1.2`。
- `Content-Type` 是 `application/xml`。

### 3.6 Ubooquity 3.1.0

- 設定實際存在 `preferences-2.json`；OPDS 預設關閉。
- PSE 串流端點有問題（見 §2），所以**不列入 PSE 驗收**，只保留成「回應不是圖片時必須拒絕」的反例 fixture。

## 4. 偵測規則（依實測）

| 順序 | 探測 | 判定 |
|---|---|---|
| 1 | `GET {base}/api/v1/claim` | 回 JSON 且含 `isClaimed` 時判為 Komga |
| 2 | `GET {base}/api/health` | 回純文字 `Ok`，而且 `/api/Library/libraries` 回 401 加 `WWW-Authenticate: Bearer` 時判為 Kavita |
| 3 | `POST {base}/api/graphql`（`aboutServer`） | `name == "Suwayomi-Server"`，或 404 加上 `WWW-Authenticate: Basic` 且 `Server: Jetty` 時，判為疑似 Suwayomi，要求登入後再確認 |
| 4 | `GET {base}`（使用者輸入的網址） | 依內容形狀判斷：Atom `<feed>` 判為 OPDS 1，`metadata` 加 `navigation`／`publications`／`groups` 的 JSON 判為 OPDS 2 |

- 有沒有要求認證，要看 `WWW-Authenticate` 標頭，不能只看 401（Suwayomi 回 404）。
- 偵測時一律不送憑證；送出憑證之前，必須先完成 §5.2 的 origin 檢查。

## 5. 對 ADR-0014 的修訂

以下修訂已回寫到 ADR-0014：

1. **§5.2／§6.5**：Kavita 的認證改成 authKeys 模型：使用者提供 API key，App 換成 JWT 呼叫 API；圖片網址只放 `image-only` key。
2. **§6.2.1 PSE**：
   - 圖片格式以檔頭魔數判斷。
   - 回應不是圖片時拒絕，並改走下一種內容路徑。
   - `pse:lastRead` 只當作提示，比較前依伺服器修正頁碼基準。
   - 只有正在閱讀時才用 PSE；**下載與預先載入優先用 acquisition 整檔**（CBZ），避免 Kavita 與 Codex 因為逐頁請求而把整章記成已讀。沒有整檔可下載時，在設定裡說明這個副作用。
3. **§6.2**：
   - 偵測不看 `Content-Type`（Kavita 與 Stump 用 `application/xml`）。
   - href 一律以 feed 網址為基準解析成絕對網址。
   - acquisition feed 裡的 navigation entry（Codex 的排序項）不視為書。
   - CBZ 的 MIME 多接受 `application/x-cbz` 與 `application/vnd.comicbook+zip`；acquisition 的 rel 也接受 `…/acquisition/open-access`。
4. **§6.2 OPDS 2**：DiViNa manifest（`readingOrder`）提前到 P2，轉成 `ImageSequence`。
5. **§6.3 Komga**：PDF 頁面請求必須帶 `Accept: image/jpeg`；REST 頁碼是 1-based。
6. **§6.5 Kavita**：PDF 標示為不支援的格式；標題要去掉進度符號；章節編號 `-100000` 依 `subtitle` 或卷號命名。
7. **§6.6 Suwayomi**：偵測時處理「404 加 `WWW-Authenticate`」的情況。
8. **§6.2.2 OPDS 1 系列**：受測伺服器都沒有從書籍指回系列的連結，改成「subsection entry 先當候選作品，打開時讀目標 feed，全是書才成立為系列」。
9. **§10 P2 驗收**：PSE 伺服器改為 Komga、Kavita、Codex、Stump 四種；Ubooquity 只當反例。

## 6. 尚未驗證

- TLS 與自簽憑證（P1 再用自簽憑證的反向代理實測）。
- Tailscale（需要真實的 tailnet）。
- 大型書庫的效能與 §5.3 的上限：本次書庫太小，上限暫時沿用初值，到 P3／P4 用較大的合成書庫再測。
- Suwayomi 的 UI 登入模式（`authMode = UI_LOGIN`）。
