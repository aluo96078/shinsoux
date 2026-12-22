# ADR-0015（草案）：同步服務的可選端對端加密與 Passkey 登入

狀態：實作中（2026-11-27 起，位元組規格見伺服器 `docs/spec/e2ee.md`）；§9 待決事項已於 2026-11-27 定案；模式轉換已改為暫存後一次提交（§11，取代 §5.4 的 `transition` 與 §5.6 的回填）
日期：2026-11-27
關聯：ADR-0003（獨立開放式同步服務）。本文件推翻 0003 §2 的非目標「端對端加密」，並實作 0003 §6「後期：OIDC、TOTP」中較優先的一項（Passkey）。
涉及儲存庫：本儲存庫（App），以及 `~/project/shinsou_sync_service`（伺服器與網頁前台）。

## 1. 目標與非目標

### 目標

1. **可選 E2EE**：以帳號為單位開啟。開啟後，伺服器讀不到同步記錄的欄位值（書庫、進度、章節狀態、分類、設定、套件、儲存庫）。使用者另外可以選擇**盲化記錄鍵**，讓伺服器連「收藏了哪些作品」都無從得知。沒開的帳號照現在的方式運作。實例管理員可以停用、開放選用，或強制所有帳號開啟。
2. **Passkey 登入**：網頁與 App 三個平台（Android、iOS、桌面）都能用 Passkey 登入。一個帳號可以有多把 Passkey，也可以建立**只用 Passkey、不設密碼**的帳號。
3. **PRF Passkey 解鎖 E2EE**（本階段必做）：支援 WebAuthn PRF 擴充的 Passkey 可以直接解鎖 E2EE 主金鑰。新裝置用 Passkey 登入的同時就完成解鎖，不必另外輸入復原金鑰或密語。

### 非目標（本階段）

- **隱藏中繼資料**：記錄種類與數量、各欄位的 HLC 時鐘、刪除旗標、裝置 ID、同步時間點，伺服器仍然看得到（見 §3）。
- **加密分享與評論**：這兩者本來就是跨使用者、公開給伺服器的資料（見 §5.7）。
- **防止伺服器扣留或回滾資料**。
- **TOTP、OIDC**。

## 2. 現況摘要（2026-11-27，master `0da38b17`／伺服器 `10d9ea0`）

### 伺服器

- **帳號**：只有使用者名稱加密碼，密碼雜湊用 argon2id（m=64 MiB, t=3, p=1）。
  - 存取權杖：15 分鐘的 EdDSA JWT。
  - 更新權杖：不透明字串，只存雜湊，每次使用都輪替；被重用時撤銷該裝置。
  - 網頁：HttpOnly cookie 加 CSRF（`HMAC(csrfKey, refreshToken)`）。
  - `go.mod` 裡沒有任何 WebAuthn、OIDC 或 TOTP 相依套件。
- **push 路徑不解讀欄位值**：`fields` 以 `json.RawMessage` 存放。伺服器只檢查 kind、key 格式、欄位名稱（`^[a-z][A-Za-z0-9]{0,63}$`）、每筆最多 64 欄、合併後不超過 16 KiB，以及時鐘（`lww.go`）。`cleared` 規則和時鐘防護都只看時鐘。
- **會讀到欄位值或明文鍵的地方**：
  1. `internal/library/library.go`：網頁的 `/library`、`/library/{key}`、`/categories`，在伺服器端做搜尋、排序、篩選。
  2. `internal/social/social.go:574` 的 `addToLibrary`：接受分享時，由伺服器代寫一筆明文 `library` 記錄。
  3. 記錄鍵格式本身：
     - 作品類記錄的鍵是公開的 `workHash`，或 `local:<uuid>`。
     - `unit` 鍵必須等於 `UnitHash(work, unitRemoteId)`。
     - push 時要附 `works` 描述，寫進全站共用的 `works` 表。
  4. 匯出（`/me/export`）：照原樣輸出儲存的內容。
- **分享與評論**：都要求「書庫裡有一筆未刪除、鍵為 `works.hash` 的 `library` 記錄」。這項檢查只看鍵和 `is_deleted`。

### App

- **同步路徑**：
  - 出口是 `SyncPusher.buildPush` 和 `refreshDescriptors`。
  - 入口是 `SyncPuller.ingest`。
  - `WireRecord.toRecordState()` 要求每個欄位都有時鐘。
- **權杖儲存**：權杖存在 `KeyValueStore`。鍵名含 `token`、`password` 或 `credential` 時，會改走安全儲存：

  | 平台 | 安全儲存 |
  |---|---|
  | Android | Keystore |
  | iOS | Keychain；簽章不足時會退回明文檔 |
  | macOS | 鑰匙圈 |
  | Windows | DPAPI |
  | Linux | 沒有實作 |

- **加密函式**：`SodiumPrimitives` 目前只有 SHA-256、Ed25519、常數時間比較和 base64url。底層的 ionspin libsodium 0.9.5 應該有 AEAD、pwhash、kdf、generichash、box，但專案從沒用過，需要先驗證。
- **Passkey**：沒有任何平台接點。Android 沒有 `androidx.credentials` 也沒有 assetlinks；iOS 沒有 associated domains 也沒有 AuthenticationServices；桌面也沒有。

## 3. 威脅模型

| 對手 | E2EE 帳號保護的內容 | 不保護的內容 |
|---|---|---|
| 好奇的伺服器管理者，或資料庫外洩 | 欄位值、分類名稱、設定值、套件與儲存庫清單；開啟盲化時，還包括作品身分（收藏了哪些作品、讀到哪一章） | 記錄數量與種類、時鐘與時間、裝置清單、帳號資料、分享、評論、追蹤；未開盲化時的作品身分 |
| 惡意伺服器竄改資料 | 偽造或拼接欄位值、把值搬到別的記錄、跨帳號搬移（AEAD 綁定 AD，見 §5.3） | 扣留記錄、回滾成舊密文、拒絕服務 |
| 惡意伺服器竄改網頁程式碼 | 在 App 內輸入的復原金鑰或密語、裝置轉移 | **經瀏覽器交接的 PRF 解鎖**、網頁端解密（見下方說明） |
| 竊取更新權杖或 cookie | 沒有金鑰就讀不到內容 | 刪除資料，或用垃圾密文覆寫 |
| 惡意伺服器單方面把帳號說成較弱的加密等級 | 曾確認過加密的裝置暫停同步，不送內容、不刪金鑰（§3.1） | 從沒確認過這個帳號的裝置（首次信任） |
| 被入侵且已解鎖的裝置 | 不保護。處理方式是撤銷該裝置並輪替主金鑰（§5.6） | — |

**網頁程式碼的信任問題**：瀏覽器交接和網頁前台用的 JavaScript 都是伺服器提供的。惡意伺服器可以在使用者執行 PRF 解鎖的那一刻，把 PRF 輸出偷傳出去。這是所有網頁型 E2EE 共同的限制。

為了把這個限制講清楚：
- UI 和文件都要明寫「PRF 解鎖需要信任伺服器當下提供的網頁」。
- 復原金鑰、密語和裝置轉移只在 App 內輸入，不受這個問題影響。
- Android 原生 Credential Manager 路徑（K3）也不受影響。

**已知限制：被拒絕的明文請求仍可能抵達伺服器。** App 以 `Shinsou-E2EE-Epoch` 標頭告訴伺服器它認定的帳號狀態，狀態不符時伺服器回 `409 e2ee_state_mismatch` 且不寫入。伺服器在讀 body 之前就比對標頭（縮小時間窗），但請求本身（含明文 body）在被拒絕之前仍已經離開了裝置：這個標頭防止的是「寫入」，不是「傳輸」。要完全避免，只能在明確知道帳號沒有加密之後才送明文（App 做法：`Unknown` 時一律暫停），而另一台裝置在這之間切換的窗口無法消除。

### 3.1 降級保護（加密不能由伺服器單方面關閉）

每台裝置對每個帳號（伺服器網址＋userId）持久記住確認過的加密等級：`none` < `e2ee` < `e2ee_blinded`。

- **記錄**：`sync3_meta` 的 `e2ee.pin.<url>|<userId>`（網址裡的 `|` 寫成 `%7C`），`clearAll`（登出、換帳號）不清除。舊版升級、還沒有記錄的帳號，由 meta `e2ee_enc` 與使用中的金鑰即時推得，清資料表之前與啟動時寫下。
- **同一伺服器的其他帳號**：userId 是伺服器給的，惡意伺服器可以讓登入失效、重新登入時換一個。因此帳號自己沒有任何記錄（沒有 pin、`e2ee_enc`、使用中的金鑰）時，以同一個伺服器網址（完全相同：鍵以「網址＋`|`」開頭比對，userId 含 `|` 也不受影響，`https://a.com` 不含 `https://a.com:8443`）其他帳號記過的最高等級當作它的記錄，同樣進入 `DowngradeSuspected`（`fromOtherAccount = true`，畫面另用一段文案，因為新帳號從沒加密是正常情況）。這個沿用的等級不會自動寫給帳號；使用者確認後寫下帳號自己的記錄（`none` 也寫），之後以它自己的為準、不再詢問。
- **`none` 記錄綁登入名稱**：寫 `none` 時一併記下使用者這次**自己輸入**的登入名稱（去頭尾空白、小寫；meta `login_name`，每次登入都重寫，不取自伺服器回應），值為 `none\n<名稱>…`。之後以別的名稱登入而伺服器回同一個 userId 時，那筆 `none` 不算這次登入的記錄（照同伺服器最高等級判斷）。改用另一個名稱（改名、以 email 登入）會詢問一次，確認後兩個名稱都記住。
- **何時更新**：本機真正採用一個狀態之後（發布 `Locked`／`Unlocked`／`Off`，或採用自己的轉換）。升級方向不需要確認。
- **偵測**：伺服器回報的等級比記錄弱（盲化→標準、盲化或標準→`none`，含 `required` 實例的待設定與沒有 `/me/e2ee` 端點的舊伺服器），同 epoch 或更大的 epoch、不論 `lastResetEpoch`，都進入 `E2eeState.DowngradeSuspected(recorded, reported, epoch, signIn)`。此時不送任何內容（社群寫入也不送）、不套用、不刪金鑰（含 pending）、不改游標，不做退避重試；下一個週期只重讀狀態。週期開頭在偵測之前會先把本機 dirty 列提升成同步記錄（`promoteAll`），所以之後看到的是記錄上的 dirty 欄位而不是原始 dirty 列；這些修改在暫停期間不送出，也不會遺失。社群寫入在每一次實際送出前（含權杖更新後的重送）都再檢查一次。這裡的「社群寫入」指會提到作品、評論或分享的請求：分享、接受／略過／刪除分享、評論、回覆、有用票、檢舉，以及揭露作品（`/works/disclose`）。**例外**：追蹤、封鎖、「誰可以分享給我」的偏好與撤回揭露不受限制，因為它們不含書庫內容（撤回只送伺服器已經知道的雜湊），而且暫停期間使用者仍應能封鎖別人、收回已公開的資料。尚未得到回應的「接受分享」由同步週期重送，它在週期開頭的狀態檢查之後才執行，暫停時不會送出。收到串流的 `e2ee_transition` 之後，下一次社群寫入會先重讀狀態。
- **只有兩種情況接受**：
  1. 這台裝置自己送出的變更。轉換以日誌列為意圖（送出前持久化，含轉換編號與目標）：只認提交可能已送出的列（`committing`、`committed`），而且只認它的目標等級與目標 epoch；`lastResetEpoch` 表示那是重設時不認；目標仍加密時 keyring 的 `check` 要對得上。沒送過提交的降級轉換，伺服器宣稱已完成也不採用。重設以 meta `e2ee.reset_intent`（送出前寫下，只認 `fromEpoch + 1` 的重設結果）。
  2. 使用者在本機確認：`E2eeManager.confirmDowngrade(seen)`。鎖內重讀，等級、epoch 或登入世代與他看到的不同就拒絕，要重新確認。接受後才更新記錄、清金鑰並繼續。沒有 `/me/e2ee` 端點的舊伺服器上，明確接受過的 `none`（和「沒有記錄」不同）讓同步在不登出的情況下恢復；使用中金鑰照 §11.13.6 清理，pending 金鑰與較新 epoch 的金鑰不動。
- **直接啟用加密**（`DowngradeSuspected(fromOtherAccount = true, reported = null)`，例如同一伺服器上的新帳號）：可以不確認降級、直接為這個帳號走加密設定精靈。只在政策允許、安全儲存可用、伺服器有端點時提供；目標等級不得低於沿用的等級。草稿的來源模式、epoch、政策與登入綁定取自這次讀到的狀態，準備與開始轉換時在鎖內重新核對。整個過程維持暫停：不呼叫 `confirmDowngrade`、不寫 `none`、不發布 `Off`、沒有一般同步與社群寫入；取消、失敗、斷線、重啟都回到原畫面（未完成的轉換可繼續或放棄）。新金鑰採用（`TransitionSettler` 交易）後寫下帳號自己的記錄，同步才放行。
- **行為改變**：別台裝置關閉加密或重設帳號後，曾加密的裝置不再自動跟進，要使用者確認。仍加密、epoch 增加的重設維持原行為（`Locked`，等解鎖）。
- **限制**：
  - 全新裝置第一次登入沒有記錄（首次信任）；清除 App 資料、或升級前就已登出的裝置同樣沒有記錄。
  - 記錄以伺服器網址與伺服器給的 userId 為鍵：換一個網址寫法會被當成新伺服器（沒有記錄）。重新登入時伺服器給不同的 userId，由上面的同伺服器規則擋下；伺服器若給出先前確認為明文的某個 userId，只有登入名稱相同才照那筆記錄。
  - 沒有輸入名稱的登入（Passkey 登入與註冊）無從核對，沿用那個 userId 的 `none` 記錄：惡意伺服器在 Passkey 登入時回傳這樣的 userId 仍可略過保護。舊版寫下、沒有名稱的 `none` 記錄同樣照舊採用（不重新詢問，也不補名稱）。
  - 先前用過、但從沒寫下記錄的明文帳號（明文不寫任何東西），在同一伺服器出現加密帳號後，第一次回去會詢問一次。
  - 這台裝置的變更回應遺失、讀到結果前另一台裝置又換了 epoch，會要求確認。
  - 回報的 epoch 比本機已知的小時仍是 `Unknown`（不自洽的回應），同樣暫停。

整體的說法是「**資料值（以及選擇盲化時的作品身分）保密，中繼資料公開**」，不能宣稱「伺服器什麼都不知道」。

## 4. 已定案的決策

### 4.1 架構決策

| 項目 | 決定 | 理由 |
|---|---|---|
| 開關層級 | 以**帳號**為單位；實例設定 `e2ee = disabled \| optional \| required` | 同一個帳號內混用明文與密文，網頁、匯出、分享的行為會難以描述 |
| 加密等級 | 兩種，由使用者選擇（管理員可強制）：**標準**＝只加密欄位值，作品鍵維持公開；**盲化**＝欄位值加密，記錄鍵也盲化 | 標準模式下社群功能完全照舊。盲化的隱私較完整，但社群功能要靠主動揭露 |
| 演算法 | libsodium：XChaCha20-Poly1305-IETF（AEAD）、BLAKE2b keyed（盲化與子金鑰；不用 `crypto_kdf`，因為 Go `x/crypto/blake2b` 不支援 salt/personal）、Argon2id（密語）、X25519 `crypto_box_seal`（金鑰傳遞） | App 已內建 libsodium；網頁用 `libsodium-wrappers-sumo`，三端結果一致 |
| 金鑰來源 | 隨機產生的 256-bit 帳號主金鑰（AMK），**與登入密碼無關** | 登入密碼會送到伺服器 |
| 解鎖方式 | 復原金鑰（必設）、加密密語（選設）、已登入裝置轉移、**PRF Passkey（本階段必做）** | 必須至少有一種不依賴伺服器的復原方式 |
| 伺服器強制 | E2EE 帳號的 push 只接受信封格式；不支援 E2EE 的舊版 App 一律拒絕 | 防止明文被寫回加密帳號 |
| 不安全的金鑰儲存 | iOS 退回明文檔、Linux 沒有鑰匙圈時，**拒絕**在該裝置啟用或解鎖 E2EE | 不自行發明本機金鑰的保護方式 |
| Passkey 主流程 | **瀏覽器交接**（授權碼 + PKCE）：三個平台都打開伺服器網頁完成 WebAuthn | 伺服器自架、網域不固定，iOS 無法在建置時列出 associated domains |
| Passkey 原生流程 | Android 選配（K3）：伺服器提供 `assetlinks.json` 時使用 | 只有 Android 能在執行期驗證任意網域 |
| 只用 Passkey 的帳號 | **本階段納入**（K5） | 已定案 |
| WebAuthn 函式庫 | 伺服器用 `github.com/go-webauthn/webauthn`；網頁用瀏覽器原生 API，舊瀏覽器退回 `@simplewebauthn/browser` | 有持續維護，符合 Level 3 |

### 4.2 實例設定預設值

| 設定（環境變數 / 管理後台） | 可選值 | 預設 | 說明 |
|---|---|---|---|
| `SHINSOU_E2EE` / `e2ee` | `disabled`、`optional`、`required` | `optional` | `required`：未啟用 E2EE 的帳號仍可登入，但 push 和 changes 會回 `409 e2ee_setup_required`，App 隨即進入設定精靈 |
| `SHINSOU_E2EE_BLINDING` / `e2eeBlinding` | `user`、`required`、`disabled` | `user` | `user` 由使用者選擇，App 精靈預設勾選盲化並標示「建議」 |
| `SHINSOU_E2EE_SOCIAL` / `e2eeSocial` | `disclose`、`disabled` | `disclose` | 只影響**盲化**帳號：`disclose` 允許主動揭露後分享或評論，`disabled` 則停用社群功能。標準 E2EE 帳號的社群功能不受影響 |
| `SHINSOU_PASSKEYS` / `passkeys` | `enabled`、`disabled` | `enabled` | |
| `SHINSOU_PASSWORDLESS` / `passwordless` | `enabled`、`disabled` | `enabled` | 是否允許只用 Passkey 註冊，以及移除密碼 |
| `SHINSOU_ANDROID_APP_FINGERPRINTS` | 逗號分隔的 SHA-256 | 官方簽章 | 設成空值時不提供 `assetlinks.json` |

**切換成 `required` 時**：既有的明文帳號資料保留，但要等使用者完成啟用才能繼續同步。啟用走 §11 的暫存提交：明文快照從轉換的來源端點讀出，不需要 `sync/changes` 的唯讀例外。管理後台必須先警告，再寫入稽核紀錄。

**把 `e2ee` 改成 `disabled` 時**：已經加密的帳號不受影響，仍可同步，只是無法新啟用。不能強迫使用者解密。

## 5. E2EE 設計

### 5.1 金鑰階層

```
AMK（32 bytes，隨機，epoch = n）
 ├─ subkey(AMK,"field",1) → K_field   欄位值 AEAD
 ├─ subkey(AMK,"index",1) → K_index   記錄鍵盲化（BLAKE2b-256 keyed）
 └─ subkey(AMK,"check",1) → K_check   金鑰驗證碼
 （subkey = keyed BLAKE2b，位元組定義見伺服器 docs/spec/e2ee.md）

AMK 的包裝（存在伺服器的 keyring，伺服器看不懂）
 ├─ recovery：K_rec = 復原金鑰（32 bytes，以 Crockford Base32 分組顯示，約 52 字元加檢查碼）
 ├─ passphrase：K_pw = Argon2id(密語, salt, opslimit=MODERATE, memlimit=256 MiB)
 │                 行動裝置可降為 INTERACTIVE，參數記錄在 wrap 內
 └─ prf:<credentialId>：K_prf = subkey(PRF 輸出, "prf", 1)（見 §6.5）

每個 wrap = XChaCha20-Poly1305(K_x, AMK, AD = "shx-wrap/v1|" + userId + "|" + epoch + "|" + wrapType + "|" + wrapId)
```

- **keyring** 是一份 JSON：`{ version, epoch, mode: "standard"|"blinded", check, wraps: [{ type, id, kdfParams?, nonce, ct, createdAt, label? }] }`。
  - 伺服器以 `If-Match` 做樂觀鎖。
  - 伺服器只檢查結構，以及「至少有一個 recovery wrap」。
- `check` 取 `BLAKE2b(K_check, "shx-check/v1|" + userId + "|" + epoch)` 的前 16 bytes，解鎖後用來比對金鑰是否正確。
- **刪除 Passkey 時**，伺服器在同一個交易內移除對應的 `prf:<credentialId>` wrap。

### 5.2 記錄鍵

**標準模式**：鍵、`works` 描述、`unitRemoteId` 都和現在完全相同，只加密欄位值。

**盲化模式**：
- **明文鍵（`plainKey`）的組成**：
  - 作品類：作品正規字串，或 `local:<uuid>`。
  - `unit`：作品正規字串加 `unitRemoteId`。
  - 其他：分類 UUID、設定名稱、套件 ID、儲存庫網址。
- **盲化鍵**：`key = "b" + hex(BLAKE2b-256(K_index, "shx-key/v1|" + kind + "|" + 標準鍵))`，共 65 個字元。標準鍵是 `plainKey` 的確定性函式，所以兩者的保密效果相同。
- **保留欄位 `ident`**：放明文鍵和作品描述（`WireWork`），一樣加密，時鐘取建立時的時鐘。新裝置靠解開 `ident` 才知道這筆記錄對應哪部作品。
- **不傳送**：`works` 陣列、頂層 `work`、`unitRemoteId`。

### 5.3 欄位信封

```
值 = "e1.<epoch>.<base64url(nonce[24] || ciphertext || tag[16])>"
plaintext = canonicalJson(原欄位值)
AD = "shx-field/v1|" + userId + "|" + kind + "|" + key + "|" + fieldName + "|" + clock
```

- **AD 綁定的對象**：記錄、欄位與**時鐘**。伺服器沒辦法把值搬到別的欄位、記錄或帳號，也沒辦法替它換上別的時鐘。標準模式的 `key` 是明文鍵，盲化模式是盲化鍵。
- **解密失敗時**：該欄位標為損毀，不套用；寫入 log，並在同步狀態顯示警告。整批同步不中斷。
- **大小**：每欄的額外開銷約 40 bytes，再乘上 base64 的 4/3 倍。即使 `library` 加上 `ident` 也在 16 KiB 以內。`buildPush` 的大小預算要改用密文長度計算。
- **`deleted`、`cleared`**：維持明文，伺服器清理墓碑時需要。

### 5.4 伺服器變更（`shinsou_sync_service`）

#### 資料表（`00006_e2ee.sql`）

- `users.encryption text not null default 'none' check (encryption in ('none','e2ee','e2ee_blinded'))`
- `users.sync_epoch int not null default 0`：每次切換或輪替都加一，讓其他裝置收到 410。
- `user_keyrings(user_id pk, version int, epoch int, body jsonb, updated_at, updated_by_device)`
- `work_disclosures(user_id, work_id, disclosed_at, primary key(user_id, work_id))`
- `e2ee_handoffs`：裝置轉移 v2 用的信箱（新裝置的承諾、舊裝置的公鑰／亂數／epoch、揭露的公鑰／亂數、封好的 AMK、狀態），10 分鐘到期；欄位以伺服器倉庫的 migration 與 `docs/spec/e2ee.md` §10.6 為準。

#### API

| 端點 | 說明 |
|---|---|
| `GET /api/v1/me/e2ee` | 回傳 `encryption`、`epoch`、keyring（含 `ETag`）和實例政策 |
| `PUT /api/v1/me/e2ee/keyring` | 新增或移除 wrap，需帶 `If-Match`；最後一個 recovery wrap 不可移除 |
| `POST /api/v1/me/e2ee/transitions` 與其子路徑 | 暫存後一次提交的模式轉換（**§11**；取代原本的 `POST /me/e2ee/transition`） |
| `POST /api/v1/me/e2ee/reset` | 遺失所有金鑰時使用；細節見下方 |
| `POST/GET /api/v1/me/e2ee/handoffs`、`GET/DELETE .../{id}`、`POST .../{id}/respond`／`reveal`／`deliver` | 裝置轉移的信箱，伺服器只轉送（先承諾、後揭露） |
| `POST /api/v1/works/disclose` | 盲化帳號主動揭露單一作品，寫入 `works` 與 `work_disclosures` |
| `DELETE /api/v1/me/disclosures/{hash}`、`GET /api/v1/me/disclosures` | 列出或撤回揭露 |

**`transition`**（已由 §11 取代，以下保留為歷史紀錄）：
- 在同一個交易內清空該使用者的 `sync_records` 和 `sync_batches`，並更新 `encryption`、`sync_epoch`、`sync_floor_seq`，接著發出廣播。
- 需要近期驗證（§6.3 `reauth`）。
- 實例政策不允許時拒絕：例如 `required` 下不能轉成 `none`，`blinding=required` 下不能轉成 `e2ee`。

**`reset`**：清空記錄與 keyring。`required` 實例下會退回「待設定」狀態。需要近期驗證，並要求二次確認。

#### push 與 changes 的驗證分支

- **E2EE 帳號**（兩種模式都適用）：
  - 每個欄位值都必須符合 `^e1\.\d+\.[A-Za-z0-9_-]+$`，且 epoch 等於 `sync_epoch`，否則回 `rejected:e2ee_plaintext` 或 `rejected:e2ee_epoch`。
  - 請求必須帶 `Shinsou-E2EE: 1` 標頭，否則回 `409 e2ee_client_required`。
- **盲化帳號額外要求**：
  - key 必須符合 `^b[0-9a-f]{64}$`。
  - 不接受 `works`、`work`、`unitRemoteId`，並跳過 `unknown_work` 和 `UnitHash` 檢查。
- **`required` 實例下的 `none` 帳號**：回 `409 e2ee_setup_required`。
- **登入、`/me` 和授權碼交換的回應**：加上 `encryption`、`epoch` 與 `e2eePolicy`。

#### 其他受影響的功能

- **`library.go`（網頁書庫）**：E2EE 帳號一律回 `409 e2ee_account`，改由網頁端解密（§5.8）。
- **`addToLibrary`**：收件者是 E2EE 帳號時跳過，只把分享標為已接受，由 App 在本機加入書庫並推送密文。
- **匯出**：輸出密文和 keyring，並標示 `encryption`。App 另外提供「解密後匯出」。
- **`/.well-known/shinsou`**：新增 `features.e2ee: { mode, blinding, social }`。
- **管理後台**：新增三個設定列。使用者清單顯示加密狀態（這屬於中繼資料，原本就看得到）。

### 5.5 App 變更

#### `core/crypto`

擴充 `SodiumPrimitives`：`randomBytes`、`aeadXChaChaEncrypt` / `aeadXChaChaDecrypt`、`genericHashKeyed`、`kdfDerive`、`pwhashArgon2id`、`boxSeal` / `boxSealOpen`、`x25519KeyPair`。

**第一步**：先寫測試，確認這些函式在 Android、iOS arm64、iOS 模擬器和桌面 JNA 上都能用。

#### `feature-sync/v3/e2ee/`

- `SyncKeyring`：模型、wrap/unwrap、`check` 驗證。
- `SyncCipher`：`seal(kind, key, field, clock, value)`、`open(...)`、`blindKey(kind, plainKey)`。
- `E2eeState`：`Off`、`SetupRequired`、`Locked`、`Unlocked(epoch, mode)`、`Transitioning`、`Unsupported(reason)`。

#### 接點

- **`SyncPusher.buildPush`**：
  - 兩種模式都加密欄位。
  - 盲化模式另外：盲化鍵、補上 `ident`、不送 `works`。
- **`refreshDescriptors`**：只在盲化模式下略過。
- **`SyncPuller.ingest`**：在 `toRecordState()` 之前解密；盲化模式下用 `ident` 還原明文鍵。
- **本機 `sync3_record`**：存明文狀態，另加一欄 `remote_key`。

#### AMK 存放

- 存在 `sync.v3.e2ee.credential.amk`，會走安全儲存。
- 安全儲存不可用時進入 `Unsupported`（iOS 退回明文檔、Linux），並顯示原因。

#### 同步狀態處理

- **`Locked` / `SetupRequired`**：可以登入，但暫停 push 和 pull。
- **`DowngradeSuspected`**（§3.1）：伺服器回報的等級比本機確認過的弱；暫停 push 和 pull，等使用者確認。
- **收到 410 且 epoch 改變**：清掉遠端鍵與游標，用新的 epoch 從零拉取，再依 `sync-semantics.md` §7 對帳。
  - 本機書庫不刪除。
  - ~~拉取完成後，本機有、遠端沒有的實體一律標為髒並推送。~~ **已廢止（§11）**：這會讓伺服器已清理的墓碑復活。暫存提交保證新 epoch 的內容就是舊 epoch 的忠實轉寫，所以只推送本機真正修改過的記錄。

### 5.6 生命週期流程

> 以下 1、4、5、6 的「transition 之後全部標為髒、推送」步驟已由 §11 的暫存提交取代：資料在提交之前上傳到暫存區，提交時原子地換上新 epoch，之後不需要回填。

1. **啟用**（明文轉 E2EE，或 `required` 實例下的初次設定）：
   1. 先完整 pull 一次。
   2. 選擇模式，依實例政策決定是否顯示選項。
   3. 產生 AMK，`epoch = sync_epoch + 1`。
   4. 顯示復原金鑰，要使用者抄寫並抽驗兩組。
   5. 選擇性設定密語。
   6. 選擇性加入 PRF Passkey（§6.5）。
   7. 呼叫 `transition`。
   8. 全部標為髒，推送密文。
   9. 其他裝置收到 410 後進入 `Locked`。
2. **新裝置解鎖**（四選一）：
   - 用 PRF Passkey 登入時直接解鎖（§6.5）。
   - 輸入復原金鑰。
   - 輸入密語。
   - 裝置轉移：
     協定 v2（先承諾、後揭露；`docs/spec/e2ee.md` §8、§10.6），目標是惡意的中繼者每次嘗試最多 10⁻⁶ 的機率通過比對：
     1. 新裝置（N）產生 X25519 `(npk, nsk)` 與亂數 `rn`，只送承諾 `C`。
     2. 舊裝置（O）的使用者選了請求，O 送 `(opk, ro, epoch)` 並記住看到的 `C`。
     3. N 看到回應後才揭露 `(npk, rn)`。O 自己驗證承諾。
     4. 兩端各自由 `handoffId`、`userId`、`epoch`、`C`、兩端公鑰與亂數算出 transcript `T` 與 6 位數 SAS（沒有 QR 碼或配對碼，SAS 不由伺服器提供）。**兩台裝置都要由使用者按「數字一致」**；任一邊按「不一致」就取消。
     5. O 確認後才以 `crypto_box_easy`（`osk` → `npk`）送出 AMK，送出前重驗登入與 epoch。N 確認後才解開，檢查寄件者、帳號、epoch、`T` 與 keyring 的 `check`。
     O 的 `/respond` 回應遺失（結果不明）時保留 session，下一次查詢核對伺服器登記的公鑰、亂數與 epoch 正是自己送出的那一份：相符才繼續；不同就中止，查不到就取消。明確的 4xx 照舊失敗。
     期限由 App 端排程保證：到期即清掉私鑰，不靠下一次查詢；O 的期限另外不超過請求在伺服器上剩餘的時效（不合理的值改用 10 分鐘）。session 沒有交到畫面（協程取消）就立刻放棄。
     每一端把第一次看到的對方資料固定下來，之後不同或步驟倒退就中止。私鑰、亂數與 AMK 只在記憶體，成功、失敗、取消、到期、畫面關閉、登出或換帳號時清除。
3. **輪替 wrap**（換密語、重新產生復原金鑰、增刪 PRF Passkey）：只改 keyring。
4. **輪替 AMK**（裝置遺失）：流程同「啟用」，`epoch + 1`，並撤銷可疑裝置。PRF wrap 需要重新加入。
5. **切換模式**（標準與盲化互轉）：走同一個 `transition`，epoch 加一，重新推送。
6. **關閉**：
   1. 只在實例政策允許時可用。
   2. 先完整 pull。
   3. 執行 `transition(to=none)`。
   4. 推送明文。
   5. 關閉前要明確提示「伺服器將能讀取你的資料」。
7. **全部遺失**：用 `reset`。各裝置的本機書庫不受影響。

### 5.7 分享與評論

- **標準 E2EE 帳號**：記錄鍵仍是明文 `workHash`，所以現有的「書庫裡要有這部作品」檢查照常有效，分享和評論不受影響。唯一的變動是接受分享時由 App 端寫入書庫（§5.4）。
- **盲化帳號**：依 `e2eeSocial` 設定。
  - **`disclose`**：
    - 按「分享」或「評論」時，App 先呼叫 `/works/disclose`。這一步會先跳出確認，告知「伺服器將得知你持有此作品」，並提供「不再詢問」選項。
    - 權限檢查改成「有明文書庫記錄」**或**「有揭露紀錄」，兩者擇一即可。
    - 揭露紀錄可在帳號頁查看與撤回。撤回後評論保留，但無法再編輯。
    - `WireWorkPage.inLibrary` 改由 App 在本機判斷。
  - **`disabled`**：隱藏分享按鈕、評論區和收件匣；伺服器端的對應端點回 `403 e2ee_social_disabled`。

### 5.8 網頁前台

- **W1**（與 E2 一起完成）：E2EE 帳號的書庫與分類頁改為顯示「此帳號已加密」，並提供「在此瀏覽器解鎖」入口。帳號、裝置、Passkey、分享收件匣照常運作。
- **W2**（本階段做，與 K4 一起）：
  - 瀏覽器端用 `libsodium-wrappers-sumo` 解鎖。解鎖方式有三種：PRF Passkey、復原金鑰、密語。
  - 拉取 changes 後在記憶體中解密，搜尋、排序、篩選都在用戶端進行。
  - AMK 只存在頁面記憶體，不寫入任何 storage。
  - 頁面要明示 §3 提到的網頁信任限制。

## 6. Passkey 設計

### 6.1 Relying Party

- **RP 設定**：`RP ID` 為 `SHINSOU_PUBLIC_URL` 的主機名稱，`RP Origins` 為該 origin。開發時允許 `http://localhost:<port>`。
- **RP ID 變更偵測**：改 `SHINSOU_PUBLIC_URL` 會讓既有的 Passkey 全部失效。啟動時偵測到 RP ID 變了，就記錄警告並在管理後台顯示。
  - Passkey-only 帳號會因此無法登入，只能走 §6.4 的復原流程。管理後台必須先阻擋這次變更，或要求管理員確認。
- **認證選項**：`userVerification = required`、`residentKey = required`、`attestation = none`。
- **`user.id`**：使用隨機 64 bytes，存在 `users.webauthn_user_handle`。

### 6.2 伺服器資料表（`00007_passkeys.sql`）

```sql
alter table users add column webauthn_user_handle bytea unique;
alter table users alter column password_hash drop not null;      -- 只用 Passkey 的帳號
alter table users add constraint users_has_login_method
  check (password_hash is not null or passkey_count > 0);         -- 或以觸發器／服務層保證
create table webauthn_credentials (
  id              uuid primary key,
  user_id         uuid not null references users(id) on delete cascade,
  credential_id   bytea not null unique,
  public_key      bytea not null,
  sign_count      bigint not null default 0,
  aaguid          uuid,
  transports      text[] not null default '{}',
  backup_eligible boolean not null,
  backup_state    boolean not null,
  prf_capable     boolean not null default false,
  name            text not null,
  created_at      timestamptz not null default now(),
  last_used_at    timestamptz
);
create table webauthn_ceremonies (     -- 5 分鐘到期，由 jobs 清理
  id uuid primary key, user_id uuid, kind text not null, session jsonb not null,
  expires_at timestamptz not null
);
create table app_auth_codes (          -- 瀏覽器交接的一次性授權碼
  code_hash bytea primary key, user_id uuid not null, code_challenge text not null,
  redirect_uri text not null, device jsonb not null, intent text not null,
  sealed_prf bytea,                    -- 以 App 一次性公鑰封裝的 PRF 衍生金鑰（§6.5）
  expires_at timestamptz not null, used_at timestamptz
);
create table account_recovery_tokens ( -- 管理員發出的一次性復原連結（只用 Passkey 的帳號用）
  token_hash bytea primary key, user_id uuid not null, created_by uuid not null,
  expires_at timestamptz not null, used_at timestamptz
);
```

「至少保留一種登入方式」這條規則在服務層的交易內檢查，刪除最後一把 Passkey 或移除密碼時都要擋下。資料表的 check constraint 只是示意。

### 6.3 API

| 端點 | 說明 |
|---|---|
| `POST /api/v1/me/passkeys/register/options`、`.../verify` | 新增 Passkey，需要近期驗證。options 一律帶 `extensions.prf`，verify 時記錄 `prf_capable` |
| `GET /api/v1/me/passkeys`、`PATCH`／`DELETE /api/v1/me/passkeys/{id}` | 列出、改名、刪除。刪除時不能是最後一種登入方式，同時移除對應的 PRF wrap |
| `POST /api/v1/web/passkey/options`、`.../verify` | 網頁登入，支援可探索憑證與 conditional UI；成功後走 `webSessionResponse` + `checkOrigin` |
| `POST /api/v1/web/register/passkey/options`、`.../verify` | 網頁上用 Passkey 註冊（不設密碼），適用 `setupCode`、`inviteCode` 與 `registration` 政策 |
| `POST /api/v1/auth/reauth`（app）、`/api/v1/web/reauth` | 用密碼或 Passkey 取得 5 分鐘的近期驗證，敏感操作前要求 |
| `PUT /api/v1/me/password`（擴充） | 沒有密碼的帳號可以設定密碼，需要近期驗證 |
| `DELETE /api/v1/me/password` | 移除密碼改為只用 Passkey。需要近期驗證，且至少要有一把 Passkey |
| `GET /app-auth?client=shinsou-app&intent=login\|register\|enroll\|prf\|reauth&redirect_uri=…&code_challenge=…&state=…&device=…&epk=…` | SPA 頁面，見下方說明 |
| `POST /api/v1/auth/app/token` | `{ code, code_verifier, redirect_uri }`，見下方說明 |
| `POST /api/v1/admin/users/{id}/recovery-link`、CLI `shinsou-server admin recovery-link <user>` | 為只用 Passkey 的使用者發出一次性連結（24 小時），開啟後可新增 Passkey 或設定密碼 |

**`/app-auth` 頁面**：
- `epk` 是 App 的一次性 X25519 公鑰。
- 完成 WebAuthn 後以 302 導回 `redirect_uri?code=…&state=…`。

**`/api/v1/auth/app/token`**：
- 回傳 `intent=login|register` 時，回應包含權杖、裝置、`encryption`，以及有值時的 `sealedPrf`。
- 回傳 `intent=enroll|prf` 時，只回傳結果和 `sealedPrf`，不建立新工作階段，需搭配現有的存取權杖使用。
- 每個授權碼只能用一次，60 秒內有效。

**其他規則**：
- **`redirect_uri` 白名單**：只允許 `shinsou://auth/callback`（Android、iOS）和 `http://127.0.0.1:<port>/callback`（桌面，依 RFC 8252）。
- **`/.well-known/shinsou`**：新增 `features.passkeys`、`features.passwordless`、`authMethods`，以及 `appAuth: { authorizePath, tokenPath }`。
- **安全規則**：
  - 改密碼不會撤銷 Passkey。
  - 用 email 重設密碼會撤銷所有裝置，但不刪除 Passkey，並寄信通知。
  - 新增、刪除 Passkey 或移除密碼時，都寫入 `audit_log`，有 SMTP 時寄信通知。
  - 簽章計數器倒退時拒絕登入；同步型 Passkey 的計數器固定為 0，不在此限。

### 6.4 只用 Passkey 的帳號（K5）

- **建立方式**：在網頁或 App 的瀏覽器交接頁（`intent=register`）輸入使用者名稱，選擇「使用 Passkey 建立帳號」。
- **之後的切換**：可以隨時設定密碼，也可以把現有帳號的密碼移除。
- **近期驗證**：只用 Passkey 的帳號一律以 Passkey 完成。
- **復原順序**：
  1. 同步型 Passkey 通常會隨平台帳號（iCloud、Google）恢復。
  2. 有已驗證的 email 時，「忘記密碼」流程改為寄出「新增 Passkey 或設定密碼」連結。這會撤銷所有裝置。
  3. 以上都不行時，由管理員發出 recovery link。
  4. 以上都失敗時，帳號無法登入。E2EE 資料若還有復原金鑰，可在新帳號重新上傳本機資料。
- **UI 提示**：建立時建議至少註冊兩把 Passkey，或設定 email。

### 6.5 PRF 解鎖 E2EE（K4，本階段必做）

**計算方式**：
- 每把 Passkey 註冊時都要求 `prf` 擴充。認證器支援的話，標為 `prf_capable`。
- PRF 輸入用固定的 `salt = SHA-256("shinsou-e2ee-prf-v1|" + b64u(webauthnUserHandle))`。
- 輸出經 `subkey(…, "prf", 1)` 得到 `K_prf`，用來 wrap 或 unwrap AMK。wrap 的 id 是 credentialId。
- 同步型 Passkey 在不同裝置上產生的 PRF 輸出相同，所以同一個 wrap 在各裝置都能用。

**在 App 內加入 PRF wrap（`intent=enroll` 或 `prf`）**：
1. 已解鎖的 App 產生一次性 X25519 金鑰對，打開 `/app-auth?intent=prf&epk=…`。
2. 網頁執行 `navigator.credentials.get({ extensions: { prf: { eval: { first: salt } } } })`，可指定 credential，也可以讓使用者自選。
3. 網頁在瀏覽器內算出 `K_prf`，用 `crypto_box_seal(epk)` 封裝後送給伺服器，伺服器存進 `app_auth_codes.sealed_prf`。
4. App 換到授權碼後，用私鑰解開 `K_prf`，wrap AMK，再透過 `PUT keyring` 加入 `prf:<credentialId>`。

**新裝置用 PRF Passkey 登入（`intent=login`）**：
1. 交接頁在登入的那次 assertion 裡一併取得 PRF 輸出，封裝後隨授權碼交給 App。
2. App 取得權杖後讀 keyring。如果有對應的 `prf:<credentialId>` wrap，就直接解鎖進入 `Unlocked`；沒有就停在 `Locked`，讓使用者改用其他方式。

**網頁 W2**：直接在網頁上取得 PRF 輸出，在記憶體中 unwrap，不經過封裝。

**Android K3 原生路徑**：用 `androidx.credentials` 的 `GetPublicKeyCredentialOption`，在 request JSON 裡帶 `prf` 擴充。PRF 輸出不經過網頁，完全避開 §3 的網頁信任問題，因此有 assetlinks 時優先使用。

**支援度**：
- 支援程度依平台與密碼管理器而定，包括 iCloud 鑰匙圈（iOS 18 / macOS 15 以後）、Google 密碼管理工具、Chrome、Safari、Firefox 與硬體金鑰。
- 認證器不支援 PRF 時，UI 只顯示「此 Passkey 不支援加密解鎖」，登入照常進行。
- PRF 永遠不能取代復原金鑰。

**收到 `sealed_prf` 時的檢查**：
- 確認解封成功，並確認 `check` 吻合，才把結果視為有效。
- 任一步失敗都當作「這把 Passkey 沒有可用的 wrap」，不會報錯中斷登入。

### 6.6 App 端

- **共用介面 `PasskeyAuthenticator`**（`expect`）：`authorize(server, intent, deviceInfo, epk?): AuthCodeResult`。

  | 平台 | 實作 |
  |---|---|
  | Android | Custom Tabs（`androidx.browser`）開啟 `/app-auth`，由既有的 `shinsou://` intent filter 接收回呼。伺服器提供 assetlinks 時，K3 改用 `androidx.credentials` 原生流程（`/api/v1/auth/passkey/options\|verify`、`/api/v1/me/passkeys/register/native/*`） |
  | iOS | `ASWebAuthenticationSession`，callback scheme 為 `shinsou`，需要連結 `AuthenticationServices.framework` |
  | 桌面 | 在 `127.0.0.1` 開一個隨機埠的一次性 HTTP 監聽，用系統瀏覽器打開；收到 `code` 後立刻關閉 |

- **PKCE**：`code_verifier` 為 32 bytes 隨機值，使用 `S256`。`state` 用來防 CSRF。
- **實作對照（K2）**：`feature-sync` 的 `PasskeyAuthenticator.authorize(PasskeyAuthRequest)` 只負責開瀏覽器並取回 `AuthCodeResult(code, state, redirectUri)`；PKCE、`state` 檢查、授權頁網址、授權碼兌換與 sealedPrf 的開啟由共用的 `AppAuthClient` 處理（`redirect_uri` 由平台決定，所以請求帶的是 `code_challenge` 與 `state`，而不是 `redirect_uri`）。
- **`intent=reauth`**：只要一次 Passkey 斷言，用來在 App 取得近期驗證（只用 Passkey 的帳號沒有密碼可用）。兌換時要帶同一個帳號的 Bearer，伺服器把**該 App 裝置**的 `devices.reauth_at` 設為現在，回 `{ intent, ok: true }`，沒有 `sealedPrf`。
- **Android**：`shinsou://auth/callback` 由獨立的 `PasskeyCallbackActivity` 接收，再以 CLEAR_TOP｜SINGLE_TOP 叫回 `MainActivity` 並關掉 Custom Tab；`MainActivity` 的 intent filter 因此改列 `DeepLinkParser` 認得的主機，不再涵蓋整個 `shinsou` scheme。使用者關掉 Tab（回到前景卻沒有回呼）寬限 1.5 秒後視為取消。
- **`SyncV3Service` 新增**：`signInWithPasskey()`、`registerWithPasskey()`、`enrollPasskey()`、`enrollPrfUnlock()`、`removePassword()`。
- **UI**：
  - `SignedOutSection`：「使用 Passkey 登入」、「用 Passkey 建立帳號」。
  - `SignedInSection`：
    - 新增「Passkey」卡片：列出、新增、刪除，並標示是否支援解鎖。
    - 新增「端對端加密」卡片：顯示狀態，提供啟用、解鎖、密語、復原金鑰、PRF、裝置轉移與揭露紀錄。

## 7. 測試與驗證

### 跨語言向量

`shinsou_sync_service/api/vectors/e2ee.json`，複製一份到 `feature-sync/src/desktopTest/resources/sync-v3/e2ee.json`。內容涵蓋：

- kdf 子金鑰
- 盲化鍵
- 兩種模式的欄位信封（固定 nonce）
- keyring wrap（recovery、passphrase、prf）
- PRF salt 與 `K_prf`
- `crypto_box_seal` 的解封
- AD 的組法

Go、Kotlin、TypeScript 三端都要通過。

### App

- `FakeSyncServer` 加入兩種 E2EE 模式，斷言伺服器端看不到明文（盲化模式下連作品身分也看不到）。
- E2EE 模式下重跑收斂測試。
- 竄改測試：交換欄位、交換時鐘、跨記錄搬移都必須失敗。
- 狀態測試：epoch 切換、`Locked`、`SetupRequired`、`Unsupported`、裝置轉移、模式切換。

### 伺服器

- 整合測試：驗證分支、`transition` 的原子性與政策限制、舊用戶端被拒、`required` 政策。
- 揭露與 `e2eeSocial`。
- WebAuthn 用 `go-webauthn` 的虛擬認證器測試，包含 PRF。
- 只用 Passkey 的帳號：刪除最後一種登入方式時被拒絕、recovery link 流程。
- 授權碼被重用、過期、`redirect_uri` 不符、PKCE 錯誤時都被拒絕。

### 網頁

用 Playwright 的虛擬認證器（CDP WebAuthn，支援 PRF）測試註冊、登入、PRF 解鎖與 W2 解密。

### 實機

- Android（Custom Tabs 加 Google 密碼管理工具，並測 K3 原生流程）、iOS 模擬器（`ASWebAuthenticationSession` 加 iCloud 鑰匙圈）、macOS 桌面（系統瀏覽器）都要能：
  - 用 Passkey 登入與註冊。
  - 在 PRF 可用時直接解鎖 E2EE。
- 三台裝置在兩種 E2EE 模式下都要能收斂。

### Postman

新增的 API 都要更新 `shinsou_sync_service/docs/postman/`。

## 8. 分階段計畫與驗收條件

E 軌（E2EE）和 K 軌（Passkey）可以平行進行。K4 要等 E3 和 K2 都完成才能開始。**以下所有階段都屬於本次交付範圍**，只有 K3 是選配。

| 階段 | 內容 | 驗收條件 |
|---|---|---|
| **E0 規格** | 伺服器 `docs/spec/e2ee.md`、`docs/spec/passkey.md`；`e2ee.json` 向量；OpenAPI 草稿 | 向量由 Go 參考實作產生，Kotlin 和 TypeScript 的雛形都能重現 |
| **E1 加密原語** | 擴充 `SodiumPrimitives`，並在三個平台上驗證 | `core` 在 common、desktop、iOS、Android 的測試都通過向量 |
| **K1 伺服器 Passkey（網頁）** | 遷移、`go-webauthn`、註冊與登入、reauth、PRF 能力偵測、通知信、管理後台設定 | 網頁上可以新增、登入、刪除 Passkey，支援 conditional UI |
| **K5 只用 Passkey 的帳號** | 允許密碼為空、用 Passkey 註冊、移除或設定密碼、「至少一種登入方式」規則、recovery link、email 復原 | 網頁上可以不用密碼註冊並登入；刪除最後一種方式時被擋下 |
| **E2 伺服器 E2EE** | 遷移、keyring、transition 與 reset、驗證分支、`required` 與 `blinding` 政策、`e2ee_client_required`、揭露、`e2eeSocial`、handoff 信箱、網頁 W1 | 資料庫中盲化帳號沒有任何明文欄位值或作品描述；標準模式下社群功能正常；舊用戶端被拒 |
| **E3 App E2EE** | `e2ee` 套件、push 與 pull 接點、啟用、關閉與模式切換精靈、復原金鑰、密語、各種狀態處理、410 與 epoch、揭露 UI、`Unsupported` 偵測 | 三台實機在兩種模式下都收斂；來回切換不會遺失本機書庫；盲化模式下抓包看不到作品名稱 |
| **K2 App 瀏覽器交接** | `/app-auth`、授權碼與 PKCE、三個平台的 `PasskeyAuthenticator`、App 內管理 Passkey、App 內用 Passkey 註冊 | Android、iOS 模擬器、macOS 都能用 Passkey 登入與註冊 |
| **K4 PRF 解鎖** | PRF 註冊、`K_prf` wrap、`epk` 與 `sealed_prf`、`intent=prf`、登入即解鎖、網頁 W2 | 支援 PRF 的 Passkey 在新裝置登入時直接解鎖；不支援時能正確退回其他方式 |
| **W2 網頁解密** | 在瀏覽器解鎖並檢視書庫 | E2EE 帳號可以在網頁上瀏覽自己的書庫 |
| **E4 裝置轉移** | handoff v2（先承諾、後揭露）、兩端各自確認的 6 位數 SAS | 新裝置不輸入復原金鑰也能解鎖；惡意中繼者換掉任何值都使數字不同或中止 |
| **K3 Android 原生（選配）** | `assetlinks.json`、`androidx.credentials`、原生 PRF | 有 assetlinks 的伺服器在 Android 上不需跳出瀏覽器 |

**建議順序**：E0 → E1 → K1 → K5 → E2 → E3 → K2 → K4 + W2 → E4 → K3。

## 9. 決策紀錄（2026-11-27）

| # | 問題 | 決定 |
|---|---|---|
| 1 | 是否盲化記錄鍵 | **讓使用者選**：分成標準與盲化兩種模式；管理員可以強制開啟或停用盲化（`e2eeBlinding`） |
| 2 | 盲化帳號的分享與評論 | **由管理員決定**：`e2eeSocial = disclose \| disabled`，預設 `disclose` |
| 3 | 實例的 E2EE 政策 | 提供 `required`；預設值依 §4.2 表格（`e2ee=optional`、`e2eeBlinding=user`、`e2eeSocial=disclose`、`passkeys=enabled`、`passwordless=enabled`） |
| 4 | 加密密語 | 由使用者選擇是否設定 |
| 5 | 只用 Passkey 的帳號 | 納入本階段（K5） |
| 6 | Linux 等沒有安全儲存的平台 | 拒絕啟用 E2EE（`Unsupported`） |
| 7 | PRF Passkey 解鎖 | 本階段必做（K4 + W2） |

## 10. 分支

- **App**：`feat/sync-e2ee-passkey`，從 `master` 開出，在獨立 worktree `.claude/worktrees/sync-e2ee-passkey` 中作業，不影響 `feat/local-chapter-split`。
- **伺服器**：開始 E0 時，在 `shinsou_sync_service` 從 `main` 開出同名分支。

## 11. 暫存提交轉換（staged transition，2026-11-27 改版）

權威的線上格式、資料表與錯誤碼見伺服器 `docs/spec/e2ee.md` §10.3（10.3.1–10.3.12）。本節記錄決策、理由、取代了什麼，以及 App 端的狀態機、元件變更、分期與測試。

### 11.1 決策

所有改變 `encryption` 或 `sync_epoch` 的操作都改為**暫存後一次提交**，只有重設例外。涵蓋的操作：

- 啟用：`none → e2ee`、`none → e2ee_blinded`
- 標準與盲化互轉：`e2ee ↔ e2ee_blinded`
- 金鑰輪替（同模式，epoch 加一）
- 關閉：`e2ee* → none`

| 項目 | 決定 |
|---|---|
| 轉換的單位 | 一個由 App 產生 `id` 的**轉換物件**，狀態為 `staging → committed \| aborted \| expired`，終態保存 30 天，可隨時查詢 |
| 舊資料 | 提交之前原封不動；其他裝置照常以舊 epoch 同步 |
| 暫存內容 | 每筆來源記錄在新 epoch 的**完整狀態**：`fields`、`clocks`、`deleted`、`cleared`，以及新鍵（盲化鍵）、`ident`、必要時的 `work`／`unitRemoteId`。以**來源鍵**對應，不靠新鍵 |
| 資料來源 | **伺服器的舊 epoch 資料**，透過轉換專用的來源端點讀取；不是 App 的本機同步表 |
| 驗證權威 | 伺服器在上傳時逐筆驗證：信封、epoch、鍵、`ident`、大小與欄數（伺服器自己的算法），以及**中繼資料必須與來源一致**（時鐘、`deleted`、`cleared`、欄位集合） |
| 齊全的定義 | 每一筆來源記錄都有暫存記錄，而且暫存記錄記下的 `source.seq` 等於來源目前的 `seq`。伺服器在提交交易內直接比對，App 不必宣告筆數或摘要 |
| 其他裝置在暫存期間的 push | **增量補傳**：照常接受；被改到的記錄過時，提交時回 `transition_incomplete`；App 用 `pending=true` 只重讀、重傳那幾筆，再提交 |
| 同時兩個轉換 | 每位使用者最多一個 `staging`（唯一索引），第二個回 `409 transition_in_progress`；任何一台裝置都能中止它 |
| 提交 | 單一交易：`users FOR UPDATE` → 轉換列 → 齊全檢查 → 以暫存區取代 `sync_records`（保留 `updated_at`、依來源順序重編 `seq`）→ epoch 加一、換 keyring → `sync_floor_seq = S + 1` 讓其他裝置收到 410 → 刪除 handoffs、批次，離開盲化時刪除揭露 |
| 回應遺失 | 以 `id` 查詢終態；物件已刪除時用 keyring 的 `check` 判斷。開始、上傳、提交、中止全都冪等 |
| 重設 | **維持現狀**：直接清空，不經過暫存（沒有金鑰就沒有東西可以暫存）；另外刪除該使用者所有的轉換 |
| 網頁 | **維持不發起轉換**；只在 `GET /me/e2ee` 的 `transition` 摘要存在時顯示「另一台裝置正在切換加密」 |
| 舊 API | 此分支未發佈，`POST /me/e2ee/transition`、`expectedSeq`、`seq_conflict` 直接移除；`sync/changes` 對「待設定」帳號不再有唯讀例外 |

### 11.2 理由：對舊設計問題 1–9 的解法

舊設計在一個交易內「刪除所有 `sync_records` → epoch 加一 → 換 keyring」，之後由 App 從本機同步表重新加密、逐批 push 回去（回填）。

| # | 舊設計的問題 | 新設計怎麼消除 |
|---|---|---|
| 1 | 清空到回填完成之間有空窗；回填中斷留下半套狀態，需要複雜的持久化進度 | **沒有空窗**：舊資料在提交的那一刻才被原子地換掉，在那之前一直完整可用。中斷只會留下一個 `staging` 轉換：伺服器的暫存區本身就是進度（`pending=true` 只回傳還沒處理的記錄），App 只需要記住 `id` 與新 AMK。放棄就中止，或等它逾期 |
| 2 | 從零拉取無法得知伺服器已回收的墓碑，本機殘留的已刪記錄會被回填而復活 | 暫存的**來源是伺服器的舊資料**，伺服器已清理的墓碑根本不在來源裡，也就不會被上傳。提交後各裝置（包括發起者）改用「忘掉遠端鍵與游標、從零拉取、依 `sync-semantics.md` §7 對帳」，**不再把所有本機記錄標為髒**。暫存期間墓碑清理略過這位使用者，來源集合不會在中途縮小 |
| 3 | 遠端有紀錄解不開時，轉換仍清空遠端，資料遺失 | App 必須能解開每一筆來源記錄才能產生暫存記錄，伺服器以齊全檢查強制。解不開時預設中止，什麼都不改。只有使用者明確同意，才以 `omit`／`omitFields` 省略（這些內容本來就沒有任何裝置讀得到），而且提交時要再次確認數量（`omitted_mismatch`） |
| 4 | push 格式不能表達 `cleared`，只好兩批重播；會卡住盲化回填，其他裝置也可能看到暫時的刪除 | 暫存上傳的是**完整狀態**，含 `cleared`，提交時原樣寫入、不經過 LWW 合併。不需要重播，也不會出現中間狀態：其他裝置只會看到提交前或提交後，不會看到過渡狀態 |
| 5 | 大小與欄數預檢要在 App 複製伺服器算法，容易不一致；清空後才發現超限就遺失 | 驗證權威在伺服器：上傳時以 Go 的算法逐筆回報 `too_large`。**提交之前**就知道，舊資料不受影響。App 移除轉換用的預檢（`SyncTransitionPreflight`） |
| 6 | 本機種類開關讓回填漏掉某些種類 | 來源是伺服器上的**全部**記錄，與本機的種類開關無關。漏掉任何一筆，提交時都會回 `missing` |
| 7 | 回應遺失時不知道伺服器是否採用新 AMK，需要候選與使用中金鑰、重送確認等狀態機 | 轉換有 App 產生的 `id` 與可查詢的終態；開始與提交都冪等。物件被刪除時，用 keyring 的 `check` 做確定性的判斷。不再重送具破壞性的請求，也不再靠 epoch 猜測 |
| 8 | 其他裝置在轉換期間 push，需要 `expectedSeq` 與 `seq_conflict` 重試（整個重來） | 以逐筆 `source.seq` 偵測過時，只補傳變動的記錄。其他裝置完全不受影響。提交在使用者列鎖內，與 push 串行化 |
| 9 | `required` 實例上「待設定」的帳號要先唯讀拉取才能遷移 | 改用綁定轉換的來源端點：它不套用 `sync/*` 的政策閘門。`sync/changes` 對待設定帳號一律回 `409 e2ee_setup_required`，唯讀例外移除 |

### 11.3 流程

```
App（發起者）                                      伺服器
 1. 完整讀取伺服器狀態（GET /me/e2ee），必須是 Off/SetupRequired，或 Unlocked@fromEpoch
 2. 產生 id、AMK、keyring 草稿、復原金鑰；使用者抄寫並抽驗
 3. 本機安全儲存存下 {id, toEpoch, AMK}（PendingTransition）
 4. POST /me/e2ee/transitions {id,to,fromEpoch,keyring} ──▶ 建立 staging（需近期驗證）
 5. 迴圈：GET …/source?after&pending=true ──────────────▶ 回傳待處理的來源記錄
          用舊金鑰解開 → 用新金鑰封裝（同一組時鐘）
          POST …/records ──────────────────────────────▶ 逐筆驗證、冪等寫入暫存
          有 rejected/stale → 依 §11.5 處理
 6. POST …/commit {omitted, omittedFields} ────────────▶ 齊全檢查 → 原子替換 → epoch+1
    409 transition_incomplete → 回到 5（只會拿到變動的記錄），最多 5 次
 7. 採用新 AMK → 忘掉遠端鍵與游標 → 用新金鑰從零拉取並對帳 → 推送本機真正修改過的記錄
其他裝置：暫存期間照常同步；提交後收到 410（epoch 改變）→ Locked → 解鎖新 epoch → 同樣從零拉取並對帳
```

### 11.4 取代與移除

**伺服器：**

- 移除：
  - `POST /me/e2ee/transition`、`TransitionRequest.ExpectedSeq`、`seq_conflict`、`e2eesvc.Transition`。
  - `apply` 裡「清空後換 epoch」的轉換路徑。`apply` 只留給重設使用，並另外刪除轉換。
- 移除 `syncsvc.gate` 的 `readOnly` 例外：「待設定」帳號的 `changes` 也回 `e2ee_setup_required`。
- 保留：`GET /sync/changes` 回應的 `seq`（只供參考）、`Shinsou-E2EE-Epoch` 前置條件、410 帶 `epoch`。

**App：**

- 移除整個回填機制：`META_BACKFILL_EPOCH`、`replayRemovals`、`markAllRecordsDirty` 式的 `restartAtEpoch`。
- 移除轉換前的大小預檢、candidate 金鑰狀態機，以及 `expectedSeq` 與 `seq_conflict` 的重試。

### 11.5 App 狀態機

E2EE 的帳號狀態（`E2eeState`）和「這台裝置發起的轉換」（`E2eeTransitionPhase`）**分開**：

- 暫存期間，帳號仍是 `Off`、`SetupRequired` 或 `Unlocked(fromEpoch)`，這台裝置照常以舊 epoch 同步。
- `E2eeState.Transitioning` 移除。
- `E2eeState.DowngradeSuspected`（§3.1）從任何狀態都可能進入；離開它只有：伺服器又回報不低於記錄的等級，或使用者 `confirmDowngrade`。
- `E2eeState.Unknown` 只保留給「讀不到或讀不懂伺服器狀態」，不再因為轉換的回應遺失而進入。

持久化（同一個帳號同時最多一筆）：

- **store meta `e2ee.transition`**（JSON）：`{ id, serverUrl, userId, from, to, fromEpoch, toEpoch, phase, omitted, omittedFields, createdAtMillis }`。
- **`E2eeKeyStore` 的 pending 金鑰**：以 `id` 為鍵，`"<url>|<user>|pending|<id>"`，值是 `<toEpoch>.<AMK>`，走安全儲存。

> **第六輪修訂（2026-11-28）**：meta `e2ee.transition` 由轉換日誌資料表取代（§11.13.2）；持久化的階段增加 `needs_decision`、`aborting`、`committed`、`rebasing`、`done`，每個階段重啟時的動作見 §11.13.10。下圖保留作為使用者可見階段的概覽。

```
               使用者確認復原金鑰
 (Prepared，只在記憶體) ──────────────▶ Starting ── 201/200 ──▶ Staging ◀───────────────┐
        │ 取消                          │ 確定 4xx（epoch_conflict、         │  │  incomplete（≤5 次）│
        ▼                               │ policy、in_progress…）             │  ▼                   │
     （丟棄）                            ▼                                    │ NeedsDecision ── 使用者選省略 ──┘
                                     Aborted ◀── 中止／逾期／404 ─────────────┤   │ 使用者放棄
                                        ▲                                    │   ▼
                                        │                                    │ Aborting ──▶ Aborted
                                        │          全部處理完畢               ▼
                                        └──── closed(aborted/expired) ── Committing ── 200 ──▶ Committed ──▶ Finalized（清掉 meta）
```

各階段：

- **Prepared**：`E2eeEnrollment`，只存在記憶體。產生 `id`、AMK、keyring 草稿、復原金鑰，使用者抄寫並抽驗。程式在這裡結束就整個丟棄。
- **Starting**：先寫入 meta 與 pending 金鑰，再送 `POST /transitions`。
  - 網路中斷、逾時、5xx：保持 Starting，同一個 `id` 重送（冪等）。
  - 確定的 4xx：轉為 Aborted，並把原因回報給 UI。
  - `403 reauth_required` 是例外：保持 Starting，請使用者重新驗證後重送。
- **Staging**：由轉換工作器（`E2eeTransitionRunner`）執行 `pending=true` 迴圈，**不持有同步週期鎖**，所以這台裝置照常以舊 epoch 同步。自己推上去的記錄也只是讓暫存過時，下一輪會補上。
  - 每一頁的處理：用舊 cipher 開啟（舊模式是 `none` 時直接使用），用新 cipher 以**相同的時鐘**封裝，再上傳。
  - `stale`、`source_missing`：下一輪重讀。
  - `rejected:*`、無法解密、超過上限：累計後進入 NeedsDecision。
  - 429、5xx、網路錯誤：退避重試；程式被結束後從 meta 恢復，繼續 Staging。
- **NeedsDecision**：UI 顯示「N 筆解不開、M 筆超過上限」。
  - 使用者選「省略並繼續」：把這些記錄改送 `omit`／`omitFields`，回到 Staging。
  - 使用者選「放棄」：轉為 Aborting（`DELETE`），再到 Aborted。
  - 沒有 `ident` 而且找不回標準鍵的盲化墓碑，自動省略，不進入這一步，但在完成畫面告知數量。
- **Committing**：取得同步週期鎖，送 `POST /commit`。
  - `409 transition_incomplete`：釋放鎖，回到 Staging，最多 5 次；超過就暫停，請使用者稍後再試，轉換保留到逾期。
  - 回應遺失：依 e2ee.md §10.3.8 以 `GET` 判斷。
  - `transition_closed`：轉為 Aborted。
- **Committed → Finalized**：仍持有週期鎖，依序：
  1. pending 金鑰提升為 `toEpoch` 的使用中金鑰，刪除舊 epoch 的金鑰；目標是 `none` 時刪除這個帳號的所有金鑰。（**第六輪修訂**：收尾前先在鎖內重讀帳號狀態，只刪 epoch 小於 `toEpoch` 的使用中金鑰，絕不刪較新的；帳號已在更新的 epoch 時改走「被取代」路徑，見 §11.13.6。）
  2. 寫入 `META_ENC` 與 `META_ENC_EPOCH`，發布 `Unlocked(toEpoch)` 或 `Off`。
  3. 執行新的 `rebaseToEpoch`：清掉遠端鍵、描述與游標，從零拉取並對帳。這一步與 410 時的對帳相同，不標髒。
  4. 清掉 meta，釋放鎖，觸發一次一般同步，推送本機真正修改過的記錄。
- **Aborted**：刪除 pending 金鑰與 meta，帳號維持原狀，沒有任何資料需要還原。
- **恢復**：`restore()`／`refresh()` 讀到 meta 時，以 `GET /transitions/{id}` 決定下一步：
  - `staging`：回到 Staging；之前是 Committing 時，重送提交。
  - `committed`：Finalize。
  - `aborted`／`expired`：Aborted。
  - `404`：用 keyring 的 `check` 判斷（第六輪修訂：恢復、中止、上傳與提交的 404 一律走 §11.13.8 的同一個判定流程）。
  - 只有查詢本身失敗時，才保持原階段並暫停**轉換工作器**；一般同步照常進行，因為帳號仍是舊狀態。

其他裝置：`GET /me/e2ee` 的 `transition` 不是 `null`、而且 `own = false` 時，UI 顯示「另一台裝置（deviceName）正在切換加密」並提供「中止」，同步照常進行。提交後的 410 處理沿用現有的 epoch 改變流程，但改成不標髒的對帳。

### 11.6 App 元件變更

**移除：**

| 元件 | 說明 |
|---|---|
| `e2ee/E2eeTransitions.kt` | 整個移除：`send`、`catchUp`、`guarded`、`settle`、`leaveUnknown`、`TransitionSteps`，以及 `SeqConflictException` 與 `MAX_SEQ_CONFLICTS` |
| `SyncTransitionPreflight.kt` | 整個移除。`E2eeLimits` 只留給一般 push 的停放預檢，並改成保守估計：`<>&`、U+2028、U+2029 算 6 bytes（e2ee.md §4.2） |
| `E2eeKeyStore` | 移除 `CandidateKey`、`saveCandidate`、`loadCandidate`、`promote(epoch)`、`discardCandidate` |
| `E2eeStatusReader` | 移除 `resolveCandidate`、`decide`、`confirmByResending`、`CandidateOutcome`，以及 `read()` 裡的重讀迴圈 |
| `E2eeManager` | 移除 `commitTransition`、`checkSizes`、`checkPlaintextSizes`、`requireBackfillDone`、`pushAfterTransition`，以及 `disable()` 裡舊的轉換流程 |
| `E2eeHooks` | 移除 `pullForTransition`、`resyncForTransition`、`countOversized`、`pendingBackfill` |
| `SyncPusher` | 移除 `replayRemovals`、`removalClock`、`removalReplay`、`META_BACKFILL_EPOCH` 分支（`excluded` 一律用 `disabledKinds()`）。`identRequired` 沒有為回填存在的條件（「`cleared` 非空」是合併規則第 5 步的要求，「沒有記下遠端鍵」在新 epoch 也一樣成立），所以不動 |
| `SyncPuller` | 移除 `pullAll(readOnly)`、`resync(readOnly)`（`pullAll` 不再回傳 `seq`），以及 `E2eeRuntime.openGate(allowSetupRequired)`；`resync(keep, change)` 新增，見 §11.12 第 1、2 點 |
| `SyncWire`／`SyncApi` | 移除 `WireTransitionRequest`、`e2eeTransition`，以及 `WireChangesPage.seq` 在轉換上的用途（欄位可以保留） |
| 例外 | 移除 `E2eeTransitionIncompleteException`；`E2eeRecordTooLargeException` 改為 NeedsDecision 的回報資料 |

**改寫：**

- `E2eeManager.restartAtEpoch` 改名為 `rebaseToEpoch`：
  - 清掉遠端鍵、`META_DESCRIPTORS`、游標、損毀與略過計數，然後 `puller.resync()`（含修剪）。
  - **提交**不呼叫 `markAllRecordsDirty`；重設與無法確認是提交的 epoch 改變例外，見 §11.12 第 1 點。
  - 發起者的 Finalize 與其他裝置的 410（epoch 改變）共用這個流程。
- `E2eeManager` 的公開 API：
  - `prepareTransition(mode, passphrase)` 保留。
  - 新增 `startTransition(enrollment)`、`startDisable()`、`resumeTransition()`、`resolveRejections(omit: Boolean)`、`abortTransition(id)`、`dismissTransitionResult()`，以及三個 Flow：`transitionPhase`（這台裝置的轉換階段）、`activeTransition`（帳號上進行中的轉換，含別台裝置發起的）、`pendingTransition`（這台裝置未結束的轉換編號，記憶體鏡像，UI 不必讀資料庫）。前四個回傳停下來的階段（`Finalized`／`NeedsDecision`／`Aborted`／`Paused`）；`enable`、`rotate`、`switchMode`、`disable` 沿用，停在其他階段時丟 `E2eeTransition*Exception`。
  - `enable`、`rotate`、`switchMode`、`disable` 改為 `prepare → start → 等待 Finalized`。
- `E2eeKeyStore` 新增 `savePending(url, user, id, toEpoch, amk)`、`loadPending(url, user)`、`adoptPending(url, user, id)`（提升並清掉其他 epoch）、`discardPending(url, user, id)`。**第六輪修訂**：`loadPending` 改為依 `id` 讀；`adoptPending` 只清 epoch 小於新金鑰的使用中金鑰；`savePending` 不再順手刪掉其他 pending；`removeAccountExceptPending` 移除，改用 `removeActiveBelow`／`removeActiveUpTo`（§11.13.6）。
- `E2eeStatusReader.read()` 只負責讀取並算出帳號狀態，pending 轉換的判斷交給 Runner。

**新增：**

- `e2ee/E2eeTransitionRunner.kt`：Staging、Committing、Finalize 與恢復的實作，持久化在 store meta `e2ee.transition`。**第六輪修訂**：持久化改為轉換日誌資料表（`TransitionJournal`，§11.13.2），收尾與 404 判定抽到 `TransitionSettler`（§11.13.12）。
- `e2ee/StagedRecordBuilder.kt`：把一筆來源的 `WireRecord` 轉成 `WireStagedRecord`。
  - 用舊 cipher 開啟欄位與 `ident`，得到標準鍵與作品描述；盲化來源沒有 `ident` 時，先查本機的遠端鍵對應。
  - 用新 cipher 以原時鐘封裝；目標是盲化時建立 `ident`：沿用來源 `ident` 的時鐘，或在 `clocks.observeRemote(本筆所有時鐘與 cleared)` 之後取 `nextClock()`，確保大於 `cleared`。
  - 複製 `deleted` 與 `cleared`；離開盲化時補上 `work`、`unitRemoteId` 與作品描述。
- `SyncApi` 新增：`startTransition`、`transition(id)`、`transitionSource(id, after, limit, pending)`、`stageRecords(id, request)`、`commitTransition(id, omitted, omittedFields)`、`abortTransition(id)`。
- `SyncWire` 新增：`WireTransition`、`WireTransitionProgress`、`WireStagedRecord`、`WireStageRequest`、`WireStageResponse`、`WireCommitRequest`、`WireTransitionResult`（加上 `seq`），以及 `WireE2eeStatus.transition`。
- UI（設定精靈與 E2EE 卡片）：進度（已處理／總數）、NeedsDecision 對話框（列出省略數量，二次確認）、「另一台裝置正在切換」橫幅與中止按鈕、Committing 的不可取消提示。
- `FakeSyncServer`（測試）：實作上述端點，並使用與 Go 相同的驗證規則與向量。

### 11.7 伺服器工作

1. 新增 `migrations/00013_e2ee_staged_transition.sql`（e2ee.md §10.3.12）。
2. `internal/e2eesvc`：
   - 新增 `StartTransition`、`GetTransition`、`TransitionSource`、`StageRecords`、`CommitTransition`、`AbortTransition`；`Get` 加上 `transition` 摘要。
   - 移除 `Transition` 與 `TransitionRequest`；`Reset` 另外刪除轉換。
   - `PasskeyRemoved` 也要從 `staging` 草稿移除 prf wrap。
3. 暫存驗證：放在 `internal/syncsvc`，或抽成新套件 `internal/staging`，盡量重用現有函式：`toLWW` 的結構檢查、`envelopeCheck`（以目標 epoch）、`blindedKeyCheck`、`resolveWork`（以暫存的作品描述）、`lww` 的大小常數與 `encodedSize`。另外新增中繼資料比對與 `ident` 規則；`lww` 需要匯出不經過合併的「狀態驗證」入口。
4. `internal/syncsvc.gate`：移除 `readOnly` 例外；`changes` 的呼叫端不再傳 `readOnly`。
5. `internal/httpapi`：
   - 加上六條路由，移除舊路由。
   - 上傳與來源套用 sync 的限流；開始套用 reauth；body 上限 4 MiB。
6. `internal/jobs`：新增逾期與清除兩個工作；`GCTombstones` 略過有 `staging` 轉換的使用者。
7. `internal/config`：新增 `SHINSOU_E2EE_STAGING_MAX_BYTES`，預設 1 GiB。
8. 文件與相關檔案：
   - 更新 `api/openapi.yaml`，重新產生 `web/src/api/schema.d.ts`，更新 `docs/postman/`。
   - 修正 `docs/spec/sync-semantics.md` §7 第 3 點的描述（目前寫「切換加密模式會清空記錄」）。
   - 網頁只需要在 `transition` 摘要存在時顯示提示。
9. 稽核動作：`e2ee.transition_start`、`e2ee.transition`、`e2ee.transition_abort`、`e2ee.transition_expire`、`e2ee.reset`。
10. 匯出（`/me/export`）不含暫存資料。

### 11.8 測試計畫

**跨實作向量**：新增 `api/vectors/e2ee-staging.json`，Go 的驗證器與 App 的 `FakeSyncServer` 都要通過，也複製到 App 的 `desktopTest/resources`。

- 每一種「來源 → 目標」組合（`none`、`e2ee`、`e2ee_blinded` 兩兩互轉，加上兩種輪替）都要有：
  - 接受的案例；
  - 每一個逐筆代碼的拒絕案例：`metadata_mismatch`（時鐘、`deleted`、`cleared`、欄位集合、`omitFields` 交集）、`ident` 時鐘不大於 `cleared`、`too_large`（含 `<>&` 跳脫讓大小越過上限的邊界）、`key_conflict`、`e2ee_epoch`（舊 epoch 的信封）。

**伺服器整合測試**：

- 每一種轉換的完整流程：
  - 提交後的內容等於來源的忠實轉寫：時鐘、`deleted`、`cleared`、`updated_at` 都保留，`seq` 依來源順序重編。
  - 其他裝置的 `since=S` 收到 410（帶新 epoch），`since=0` 拿到全部。
- 冪等：重送開始（同內容回 200、不同內容回 `transition_id_conflict`、超過 reauth 期限的重送仍是 200）；重傳上傳；提交兩次回相同的 `result`；中止兩次。
- 齊全：缺一筆時回 `missing`；暫存之後有其他裝置 push 時回 `stale`，用 `pending=true` 只拿到那幾筆，補傳後提交成功；省略數不符時回 `omitted_mismatch`。
- 政策在暫存期間改變時，提交回 `403`；Passkey 在暫存期間被刪除時，草稿的 prf wrap 一併移除，提交成功。
- `required` 實例上的待設定帳號：`sync/changes` 回 409，來源端點可以讀取，完成啟用。
- 生命週期：
  - 重設、帳號刪除、建立者裝置刪除時，轉換與暫存資料都被刪除，之後的上傳與提交回 404。
  - 逾期工作把轉換改為 `expired`；30 天後清除。
  - 墓碑清理略過有 `staging` 轉換的使用者。
- 配額：超過暫存位元組上限時回 `413 staging_quota`。
- 權限：非建立者裝置的來源、上傳、提交都回 404；別的使用者的 `id` 也回 404。

**競態測試**（`-race`，平行 goroutine 反覆執行數百次）：

- 提交 ∥ 其他裝置 push：結果只能是「push 先，提交回 incomplete」或「提交先，push 回 409／410」，絕不能有寫在舊 epoch、卻在提交之後的記錄。
- 提交 ∥ 上傳、提交 ∥ 中止、提交 ∥ 逾期工作、提交 ∥ 重設、提交 ∥ 刪除 Passkey、開始 ∥ 開始（兩台裝置）：沒有死鎖（設定 `lock_timeout` 偵測），終態一致。
- 上傳 ∥ 上傳（同一轉換）：計數器正確。

**故障注入**：

- 在提交交易已 commit、回應尚未送出時斷線（handler 掛鉤），`GET` 應回 `committed`。
- 在提交交易途中讓資料庫錯誤，舊資料應完全不變。
- 開始的回應遺失時，以同一個 `id` 重送。

**App 測試**：

- 狀態機：
  - 在每一個階段模擬程式被結束（Starting、Staging 的中途、Committing 的請求已送出、Finalize 的中途），重新啟動後依 meta 與 `GET` 正確恢復；pending 金鑰既不遺失，也不被誤用。
  - `404` 時以 `check` 判斷是否已提交。
  - Starting 的確定 4xx 轉為 Aborted；`reauth_required` 保持 Starting。
- 資料：
  - 舊 epoch 有解不開的記錄時，預設中止；使用者同意後省略，提交時的省略數一致。
  - 沒有 `ident` 的盲化墓碑自動省略。
  - 超過上限的記錄進入 NeedsDecision。
- 回歸測試：
  - **問題 2**：伺服器已清理的墓碑，本機仍有、而且未修改；轉換後不會復活，對帳時在本機刪除。
  - **問題 6**：本機關閉某些種類時，暫存與提交仍涵蓋所有種類。
  - **問題 4**：有 `cleared` 歷史的盲化記錄在轉換後，其他裝置從零拉取得到相同的 `cleared`，而且從未看到暫時的刪除。
- 併發：Staging 期間這台與另一台裝置都在推送，增量補傳收斂；超過 5 次 `incomplete` 時暫停並回報。
- 提交後：暫存期間做的本機修改，在新 epoch 推送；另一台裝置收到 410 後 Locked，解鎖後推送它離線期間的修改。
- 隱私：`FakeSyncServer` 斷言盲化目標的暫存內容沒有任何明文與作品身分；轉回 `none` 時，UI 在開始之前就已提示。

**實機**：三台裝置在 `none → 盲化 → 標準 → 輪替 → none` 的完整循環中，每一步都有一台裝置持續編輯，最後全部收斂，本機書庫不遺失。另外在 Staging 中途強制結束 App，確認可以恢復。

### 11.9 實作分期

| 階段 | 內容 | 驗收條件 |
|---|---|---|
| **T0 規格** | e2ee.md §10.3 改版（本次）、`e2ee-staging.json` 向量、OpenAPI | 向量由 Go 產生，App 的 FakeSyncServer 能重現所有接受與拒絕結果 |
| **T1 伺服器** | §11.7 的 1–7 項，以及 §11.8 的伺服器、競態與故障注入測試 | 整合測試全綠；舊 `POST /me/e2ee/transition` 回 404 |
| **T2 App 新路徑**（2026-11-27 完成） | `SyncApi`／`SyncWire` 新端點、`StagedRecordBuilder`、`E2eeTransitionRunner`（含 `TransitionStager`）、`E2eeKeyStore` pending、`rebaseToEpoch`、UI | §11.8 的 App 狀態機與資料測試全綠（`SyncV3E2eeTransitionTest`、`FakeSyncServer` 的暫存端點） |
| **T3 App 移除舊路徑**（2026-11-27 完成） | §11.6 的移除清單；detekt baseline 同步（沒有新增任何 baseline 條目，新程式碼全部符合規則） | 程式碼裡不再出現 `expectedSeq`、`candidate`、`backfill`、`replayRemovals` |
| **T4 端對端** | App 對真實伺服器（docker）的整合測試與實機 | §11.8 的實機情境通過 |

T1 與 T2 可以平行進行，以向量與 OpenAPI 為介面。分支尚未發佈，T1 到 T3 一起合併，不需要新舊並存期。

### 11.10 仍存在的限制與取捨

- **提交交易的長度與記錄數成正比**：例如十萬筆約需數秒。期間這位使用者的 push 會等待使用者列鎖。這是原子性的代價，只發生在使用者主動轉換時。
- **暫存期間占用雙倍空間**：配額上限預設 1 GiB，逾期後由 jobs 清除。
- **轉回 `none` 時，明文在提交之前就已上傳到暫存區**：中止會刪除，但資料庫備份可能留有副本。使用者在開始時已經看過「伺服器將能讀取你的資料」並通過近期驗證。
- **伺服器只能驗證中繼資料，無法驗證密文內容是不是忠實轉寫**：App 的錯誤會寫入錯誤的內容。這與 push 的信任模型相同，靠向量與測試降低風險。
- **持續大量推送的其他裝置可能讓提交一直回 incomplete**：設有重試上限，必要時請使用者讓其他裝置暫停一下。沒有採用「凍結其他裝置」（見 §11.11 D2）。
- **其他裝置提交後要重新解鎖新 epoch**：與舊設計相同；PRF、復原金鑰、密語、裝置轉移照舊。
- **找不回標準鍵的盲化墓碑會被省略**：效果等同提早清理，沿用 `sync-semantics.md` §7「離線超過 90 天」的已知限制。
- **只有建立轉換的裝置能上傳與提交**：該裝置遺失時，只能由其他裝置中止，再重新開始。
- **`check` 退路的前提**：轉換物件已被清除（30 天後）時，`check` 退路假設伺服器沒有惡意偽造 keyring。這在既有的威脅模型之內（§3：不防止伺服器扣留或回滾資料）。

### 11.11 待使用者決定（附建議）

以下各項本設計都先採用「建議」寫入規格，改變決定只需要調整對應條文。

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D1 | 解不開或超過上限的記錄 | (a) 一律中止；(b) 使用者明確同意後省略，提交時再確認數量 | **(b)**：被省略的內容本來就沒有裝置讀得到，否則使用者只剩重設（全部遺失）一途 |
| D2 | 其他裝置在暫存期間的 push | (a) 增量補傳；(b) 開始後凍結其他裝置的 push（`409`）；(c) 先 (a)，連續失敗後才短暫凍結 | **(a)**：最簡單，而且不影響其他裝置。(c) 留到實測真的有需要時再做 |
| D3 | 提交是否需要近期驗證 | (a) 不需要（開始時已驗證，而且提交綁定建立者裝置）；(b) 需要 | **(a)**：大型帳號的暫存可能超過 5 分鐘，而且提交不會遺失資料 |
| D4 | 期限 | 閒置 24 小時、最長 72 小時、終態保存 30 天 | 如左 |
| D5 | 「待設定」帳號的 `sync/changes` | (a) 改回 409，由來源端點取代；(b) 保留唯讀例外 | **(a)** |
| D6 | 暫存位元組上限 | 預設 1 GiB，管理員可調 | 如左 |
| D7 | 找不回標準鍵的盲化墓碑 | (a) 自動省略並在完成時告知；(b) 也要使用者確認 | **(a)**：等同提早清理墓碑 |
| D8 | 誰能中止 | (a) 同帳號任何裝置，不需近期驗證；(b) 只有建立者，或需要近期驗證 | **(a)**：中止不會遺失資料，也讓遺失的建立者裝置不會卡住帳號 |

### 11.12 App 實作紀錄與偏離（2026-11-27）

實作依 §11.1–§11.6 與伺服器 `docs/spec/e2ee.md` §10.3；以下是規格沒有涵蓋、或實作時取了最保守做法的地方（伺服器實作為準，沒有發現伺服器與規格互相矛盾）。

1. **重設與提交的對帳以 `lastResetEpoch` 判定（第五輪複審後取代原本的啟發式）。** 伺服器現在回報 `lastResetEpoch`（`GET /me/e2ee`、提交與重設的回應、`410` 的錯誤內容），App 比對本機上次套用的 epoch（`e2ee_applied_epoch`）：`lastResetEpoch > appliedEpoch` ⇒ 中間發生過重設（含離線跳級、重啟後、`required` 實例重設後停在 SetupRequired 再啟用、自己的提交跨過重設），伺服器資料已被丟棄：保留本機資料、全部標髒重推、不修剪（`EpochChange.Reset`）；否則 ⇒ 提交（含轉成 `none`、多級跳級、別台或自己的）：依提交語意對帳，不標髒（`Commit`）；伺服器沒給 `lastResetEpoch`（舊伺服器）⇒ `Unverified`：保留本機資料，不修剪也不重推，UI 在 E2EE 卡片告知。`rebaseToEpoch` 在不能讀取（Locked、SetupRequired）時什麼都不做，applied epoch 不前移；重設的「待重推」狀態就是被標髒的紀錄（持久），標髒之後才寫 applied epoch。轉換的 `404` 不再只靠「目標模式與 epoch 相符」：讀 `GET /me/e2ee`，`lastResetEpoch >= toEpoch` 視為被重設（丟 pending 金鑰、`Aborted(AccountChanged)`）；轉成 `none` 且伺服器沒給 `lastResetEpoch` 時無法分辨，保守地不採用（丟棄）。App 自己發起重設帶 `fromEpoch`，`409 epoch_conflict` 時重讀狀態並把例外交給 UI，由使用者重新確認。所有 push 一律帶 `Shinsou-E2EE-Epoch`（含 none、epoch > 0），`FakeSyncServer` 會拒絕缺少的。
   **第六輪修訂**：`Unverified` 不再寫入新的 `e2ee_applied_epoch`，改為持久的未判定區間（§11.13.9），取得證據後補判定；UI 警告由持久狀態衍生。轉成 `none` 的 404 判定併入 §11.13.8。重設改用確認物件固定 `fromEpoch`（§11.13.7）：reauth 之後與結果不明時沿用，只有使用者重新確認才換 epoch。
2. **使用者同意省略的紀錄留在發起者的本機。** 提交後的對帳（`keepFor`）不把它們當成「伺服器已刪除」而移除；它們也不會被重新推送（保持乾淨）。其他裝置收到新 epoch 後會依 §7 移除它們的副本（超過大小上限的紀錄在其他裝置上有明文的本機副本，會因此消失）。NeedsDecision 的說明文字已這樣告知。
   **第六輪修訂**：`keepFor` 由持久的「只留本機」表 `sync3_local_only` 取代，跨對帳、410、之後的轉換都有效，並定義解除時機（§11.13.4）。
3. **盲化來源找回標準鍵多一層。** ADR 只寫「先查本機的遠端鍵對應」；實作再用舊金鑰對本機每一筆紀錄算盲化鍵，找得回就用它重建 `ident`（所以這台裝置持有的紀錄，即使 `ident` 在伺服器上損毀也不需要省略）。找不回、又不是沒有 `ident` 的墓碑時才需要使用者同意；沒有 `ident` 的墓碑照規格自動省略，數量在完成畫面告知（D7）。
4. **同意綁定、省略帳本與提交前核算（第五輪複審後改寫）。** 同意綁定 (這次工作的轉換、kind、key、來源 `seq`、整筆或精確的欄位集合)：來源版本變了或要省略的欄位不同，就不適用，重新進 NeedsDecision。每筆成功暫存的省略（含自動省略的墓碑）記入持久的帳本（meta 的 `ledger`）；提交前以帳本核算預期的 `omitted`／`omittedFields`，與伺服器 progress 不符就不提交，全部重新暫存（`pending=false`，未同意的會回到 NeedsDecision），並消耗一輪補傳額度；提交帶的是帳本的數字，不是複製伺服器的。完成畫面的省略數與自動省略的墓碑數、對帳時保留的本機紀錄都由帳本算出。同意本身只在記憶體：App 在 NeedsDecision 時被關掉，重啟後會再問一次。
   **第六輪修訂**：同意、上傳前的省略意圖、逐批結果都持久化在轉換日誌（§11.13.3）；同意的範圍是型別化的「整筆」或「精確欄位集合」，絕不擴大；重啟後已同意的項目不再詢問。「同意只在記憶體」一句作廢。
5. **開始需要近期驗證時的處理。**（開始的 2xx 讀不懂也視為結果未明：保留 pending 金鑰與 meta，以原 id 恢復，不丟棄。） ADR §11.5 說保持 Starting 並請使用者重新驗證後重送。實作：全新的開始遇到 `reauth_required` 就丟掉剛存的 pending 金鑰與 meta（伺服器確定沒有建立），丟出 `ReauthRequiredException`，UI 的 `ReauthPrompter` 驗證後用同一份 `E2eeEnrollment` 再呼叫 `startTransition`；恢復路徑上重送（meta 在 Starting）遇到它則保持不動並回報 `Paused(ReauthRequired)`。
6. **提交回應不相符。** 提交回 200 但 `encryption`／`epoch` 與預期不符，或內容讀不懂時不採用，階段為 `Paused(Network)`，之後 `resumeTransition()` 以 `GET` 的終態收尾。收尾中寫入失敗（例如安全儲存寫不進去）時狀態為 `Unknown`，下一次讀取以 pending 金鑰（`check` 相符）接手（`E2eeStatusReader.adoptable`）。
   **第六輪修訂**：收尾失敗後的接手不再由 `E2eeStatusReader` 直接提升 pending 金鑰，而是交給 `TransitionSettler` 以日誌與鎖內狀態判定（§11.13.6、§11.13.8）。
7. **其他裝置的轉換提示靠 `GET /me/e2ee` 的 `transition`。** 串流事件 `e2ee_transition_pending`／`e2ee_transition_closed` 只設 `transitionHint`，下一個同步週期多讀一次狀態（不擋同步）。
8. **登出不通知伺服器中止。** 登出清掉本機的 pending 金鑰與 meta；伺服器上的暫存轉換在 24 小時（最長 72 小時）後逾期，期間其他裝置可以中止它（D8）。
9. **`E2eeLimits` 保留。** 只留給一般 push 的停放預檢（保守估計：`<`、`>`、`&`、U+2028、U+2029 一律多算到 6 bytes）；轉換不預檢，由伺服器逐筆回 `rejected:too_large`。唯一仍在用戶端檢查的是盲化 `ident` 明文的 49152 bytes 上限（用戶端的義務，e2ee.md §4.2）。
10. **`markAllRecordsDirty` 還在。** 只給第 1 點的重設路徑用；提交路徑不呼叫。
11. **`E2eeManager` 以 `@Suppress("LargeClass")` 標示。** 它的每個公開方法都是 UI 的一個動作；狀態機已獨立到 `E2eeTransitionRunner`／`TransitionStager`／`StagedRecordBuilder`。
12. **重試次數。** 暫存請求的暫時性失敗（網路、5xx、限流）退避重試 4 次後暫停（`Paused(Network)`）；提交的 `transition_incomplete` 最多重試 5 次，之後暫停（`Paused(OtherDevicesBusy)`，D2）。伺服器的 `staging_quota` 直接中止（`Aborted(StagingFull)`，並盡力通知伺服器刪除）。
13. **自動恢復。** `SyncV3Service.start()` 在已登入且本機有未結束的轉換時，自己呼叫 `resumeTransition()`（`restore()` 先把 meta 對應的編號放進 `pendingTransition`）。
14. **UI。** 設定精靈的「立即加密」改為 `startTransition`，新增 Transition 步驟（進度、決定、暫停、結果）；關閉加密的對話框同樣；卡片上方的提示處理別台裝置的轉換（中止）、重新啟動後未完成的轉換（繼續／放棄）；完成時告知同意省略的筆數與自動省略的墓碑數（D7）。字串已有 zh-TW 與 zh-CN。

**測試。** `SyncV3E2eeTransitionTest`（四個方向與輪替、commit 回應遺失後重啟恢復、開始回應遺失、他裝置寫入的增量補傳與五次上限、NeedsDecision 的同意與放棄、`omitted_mismatch`、`staging_quota`、過期與他裝置中止、他裝置發起的轉換、提交期間的本機寫入、墓碑清理後不復活、登出中止、待設定帳號）；`FakeSyncServer` 實作 §10.3 的六個端點與逐筆驗證（`ValidateStaged` 的 Kotlin 版）。尚未做：`api/vectors/e2ee-staging.json` 向量（伺服器 T0 的產物）與對真實伺服器的 T4 整合與實機。
15. **身分綁定（第五輪複審）。** 整個轉換工作綁 (serverUrl, userId, generation, transitionId)：每個回應回來後、取得週期鎖之後都核對，換帳號就丟棄，不寫 meta、不 rebase、不發布狀態（恢復查詢的延遲回應也一樣）。`E2eeManager.refreshLocked` 的狀態讀取同樣綁 generation，回應跨換帳號就丟棄。金鑰草稿（`E2eeEnrollment`）記錄 (serverUrl, userId, generation, 來源模式, fromEpoch)，`startTransition` 在持有週期鎖時核對，不符（換了帳號、別台改過）就丟 `EpochConflictException`，不存 pending 金鑰也不呼叫伺服器。
   **第六輪修訂**：以單一 `SyncBinding(serverUrl, userId, deviceId, generation, transitionId?)` 取代各處自行重取的身分；恢復、重送、中止、清理都沿用最初取得的 Binding，清理一律以 transitionId 限定（§11.13.1）。
16. **對帳修剪的保護（第五輪複審）。** 修剪前先 promote 尚未成為紀錄的本機修改（`SyncPullHooks.promote`），修剪的每筆再檢查一次；分類的移除投影遇到尚未 promote 的修改（改名）時暫緩（`Pending("local_edit")`）；修剪後只有投影成功的紀錄才清同步列，其餘還原成修剪前的紀錄。限制：其他種類的紀錄在 promote 與投影之間才發生的修改，仍只靠投影既有的 `dirtyFields` 檢查（只擋刪除）。
   **第六輪修訂**：修剪改為持久的兩階段（`sync3_prune` 保存原始紀錄），任何 pull/push/投影之前先完成或回滾（§11.13.5）。
17. **作品描述（第五輪複審）。** `WorkDescriptorRules` 照伺服器的 `validateWork`／`validURL`（標題 1 到 512 字、`contentKind`、作者／語言／來源名稱長度、`coverUrl` 為 2048 bytes 內的 https、`repositoryUrl` 為 http(s)、雜湊重算）先檢查；離開盲化時違規描述的紀錄交給 NeedsDecision（原因 `Rejected`），其餘照常暫存。仍收到 `422`／`413` 時二分上傳直到單獨一筆，以 `invalid_work`／`too_large` 交給 NeedsDecision，不重送原樣。`FakeSyncServer` 以獨立寫的 Go 規則版本檢查（另可模擬 App 不知道的規則 `refuseWorkTitle`），並實作 100000 筆作品的 `staging_quota`。
18. **補傳額度（第五輪複審）。** 逐筆 `stale`／`source_missing` 的重掃與提交的 `transition_incomplete`（以及省略數不符的重新暫存）共用同一個「最多 5 輪」額度（`TransitionRun.spendRound`）；用完就停下（`Paused(OtherDevicesBusy)`），之後 `resumeTransition()` 重新計。
19. **仍與伺服器契約不一致或未涵蓋。** App 不使用串流事件的 `reset` 旗標（以 `lastResetEpoch` 為準）；伺服器的「同內容 start 重送在草稿少了 prf wrap 時仍回 200」與「JSON body 尾端多餘資料回 400」是伺服器行為，App 沒有對應邏輯，`FakeSyncServer` 也沒有模擬；`FakeSyncServer` 的 `forceEncryption`（替身：另一台裝置的變更）會記成重設，因為它清空了資料。

**第七輪實作偏離紀錄（2026-11-29，依 §11.13 實作）。** 設計沒有被推翻；以下是實作時規格沒有涵蓋、或取了最保守做法的地方。

1. **持久化。** `SyncV3Schema` 升到 format 3（`TransitionJournalMigration`）：建立五張表（建表 DDL 沿用 `SyncV3.sq`，升級步驟直接執行它），並把舊 meta `e2ee.transition` 轉成日誌列（`full_pass = 1`，舊帳本不轉）。新增的存取者：`TransitionJournal`（日誌、同意、帳本）、`PruneLog`（兩階段修剪）、`SyncV3Store` 的只留本機與未判定區間函式。`SyncBinding`、`EpochEvidence`、`TransitionSettler`（以 `SettlerEffects` 傳入發布、對帳、重讀三個動作）、`E2eeResetConfirmation` 依 §11.13.12 新增；`E2eeTransitionMeta.kt` 刪除，`TransitionPlan` 的起訖改以 `TransitionStep` 表示。
2. **中止的結果不持久化。** 日誌的 `done` 列只留 `finalized` 與 `superseded`；中止、丟棄、被重設刪除一律刪列，畫面上的 `Aborted(原因)` 只存在記憶體（與舊版一致）。`outcome` 欄因此沒有 `aborted:*` 值。
3. **中止的請求失敗不丟例外。** §11.13.8 說其他失敗「日誌留在 `aborting`，`Paused(Network)`」；實作也不再把 `SyncApiException` 丟給 UI（舊版丟）。`resume()` 遇到 `aborting` 會再送 `DELETE`。`requestAbort` 對已 `committed`／`rebasing` 的列不改階段（那時只能收尾，不能中止）。
4. **證據衝突取保守。** `EpochEvidence.judge`：伺服器有 `lastResetEpoch` 就以它為準（大於 applied ⇒ 重設）；兩種證據衝突時（`lastResetEpoch > applied`，卻又是自己的提交）取重設（全部重推，不遺失資料）。自己的提交只在沒有 `lastResetEpoch` 時才當證據。
5. **持有鎖的請求不會被登入「超車」。** 開始（`begin`）、提交、收尾的 `GET /me/e2ee`、`settleMissing` 的 `GET /me/e2ee`、重設，都在同步週期鎖內；換帳號（`completeSignIn`）也要拿同一把鎖，所以這些請求進行中，換帳號只會排在它後面，不會交錯。測試以「請求進行中另起一個等鎖的登入」驗證不留任何寫入；不持鎖的請求（來源、上傳、恢復查詢、`DELETE`）才是真的被換帳號超車，由 `SyncBinding.isCurrent` 擋下。
6. **工作自己的階段只在身分還是目前登入時發布。** `E2eeTransitionRunner.publishFor` 在每次發布前核對 `binding.isCurrent`；`drive` 開始時先 `verify`。（修正：只靠 `current` 記憶體欄位時，換帳號與工作開始之間的空檔會把舊帳號的 `Staging` 寫到新帳號的畫面。）
7. **M12 的預算。** `MAX_SPLIT_REQUESTS = 48`：一次頂層上傳被整個拒絕（413／422）時，二分最多再送 48 個請求；用完的部分不判定，結果記為 `deferred`（只存在客戶端，不是伺服器代碼），下一輪（已定位的拒絕項目被排除後）再讀、再試，共用「最多 5 輪」補傳額度，用完就 `Paused(OtherDevicesBusy)`。所以幾百筆都被拒絕的作品描述不會變成幾百個請求，而且沒定位到的紀錄不會被當成「被伺服器拒絕」交給使用者。
8. **H2 一併涵蓋閱讀歷史。** `applyLibrary` 與 `applyHistory` 的移除遇到尚未提升的本機修改（書改分類、剛讀過）時回 `Pending("local_edit")`，保留書與歷史；本機自己的刪除（`~deleted`）照舊不還原。
9. **H6 的回滾順序。** `SyncSessionTokens.replaceSession` 改為：新權杖寫進安全儲存 → 身分寫入（`completeSignIn` 包成一個 SQLite 交易）→ 到期時間；任何一步失敗或被取消，舊的權杖、記憶體狀態與 generation 全部還原，身分交易已自行回滾。Passkey 的「已登入交接」固定開始時的 `SyncBinding`（伺服器與 generation）：兌換用 `authed(binding.generation)`，回來後再核對，身分換了就以 401 失敗，不把結果用在新帳號。
   **第七輪修訂**：這個回滾順序已作廢，改為權杖槽加 SQLite 指標的單一提交點：提交之前什麼都不生效，提交之後不回滾。Passkey 交接改在週期鎖內取得 Binding，請求一律用 `withSession` 從同一個已提交的工作階段取得 URL 與權杖（§11.14.1）。
10. **FakeSyncServer 新增的行為**（與伺服器最新契約對照）：重設的判斷順序為保存結果的重送（200）→ epoch 衝突（409）→ 新的重設才要求近期驗證（403）；push 在等鎖期間 session 失效回 401（`sessionLostInPush`）；數字展開過長（指數大於 1000，例如 `1e20000`）時 push 與暫存都回 `rejected:invalid_record`（門檻是模擬的，真實的 Go 規則以伺服器為準）；`onRequest`／`onResponse`／`loseResponse` 掛鉤、30 天後清除轉換（`purgeClosedTransitions`）、同一裝置重新登入保留裝置列（`reuseDeviceOnRelogin`）、`refuseWorkTitlePrefix`。App 不使用串流事件的 `epoch`／`reset`：事件只把狀態標為過期，下一個週期回讀 `/me/e2ee` 取得 `lastResetEpoch`；收到 410 先回讀狀態（`handleGone`），Locked 時不做完整同步。
   **第七輪修訂**：`reuseDeviceOnRelogin` 刪除，`FakeSyncServer` 預設照真實語意：只依 `installationId` 沿用未撤銷的裝置列（§11.14.6）。`handleGone` 改為合併 410 的證據並回報已完成的對帳（§11.14.3）。
11. **測試掛鉤。** `SyncPuller.pruneFault`（`PrunePoint`）、`SyncV3Service.pullerForTest`、`requestedSyncsPausedForTest`（舊 App「已結束」，它要求的同步不再執行）、`InMemoryKeyValues.afterPut`、`E2eeKeyStore.activeEpochs`。
12. **仍與設計有出入的限制。** (a) §11.13.14 的限制全部照舊。(b) 同帳號重新登入時，真實伺服器若給了**不同**的裝置列（`device_id` 變了），`resume()` 會把日誌改掛到新裝置，但伺服器只允許建立者裝置上傳與提交，下一個請求回 404，轉換走 `settleMissing` 被丟棄（或在已提交時採用）；D9 (a) 只在伺服器保留同一個裝置列時成立。（**第七輪修訂**：「改掛到新裝置」作廢。日誌保留原擁有者；擁有者不同時只能收尾或中止（`Paused(DeviceChanged)`）。同帳號、同 `installationId`、沒有登出的重新登入會沿用同一個裝置列，§11.14.6。）(c) 帳本在 `stale`／`rejected` 時刪除該筆舊的 `confirmed` 列（照規格），所以之後的核算可能不符而多做一次 `full_pass`，不會多省略任何東西。(d) 界面上的「整筆」與「只省略欄位」目前只靠項目清單是否列出欄位區分，沒有另外的標示。

**第八輪實作偏離紀錄（2026-11-29，依 §11.14 實作）。** 設計的提交點、持久義務與鎖範圍都照做；以下是實作時規格沒有涵蓋、互相矛盾，或取了最保守做法的地方。

1. **`ReconcileJudge.judge` 的參數。** 簽名是 `judge(span: EpochSpan, observations, ownCommit, previous, hasUnverified)`：`appliedFrom` 與 `target` 合成 `EpochSpan`（detekt 的 `LongParameterList`），§11.14.3 第 2 條要用的「有沒有 `e2ee.unverified`」明確地傳入（原文沒有列在簽名裡）。判定規則與順序沒有改。
2. **丟棄的「允許階段」。** §11.14.7 的兩個階段集合（一般、加上 `committing`）有一個缺口：伺服器明說「沒提交」（中止的 204、`aborted`／`expired`、`epoch_conflict`）時，`committing` 的列若不在允許集合就永遠丟不掉。實作改成 `TransitionSettler.discardLocked(binding, reason, definitelyNotCommitted, readAgain)`：允許階段固定為 `{starting, staging, needs_decision, aborting, committing}`（`committed`、`rebasing` 永遠不丟棄）；`committing` 的列在 `definitelyNotCommitted = false`（§11.13.8 的 `else` 分支、`noneUnknown`、`abortRemote` 的 `DELETE` 沒有成功）時，同一個交易內先 `keepOnThisDevice` 再刪。`TransitionJournal.discard(binding, allowed, keepLocal)` 在交易內重驗 generation、階段、擁有者。
3. **`holdsCycleLock()`。** 只檢查鎖有沒有被持有（`Mutex.isLocked`），不辨認持有者：`beginLocked`、`discardLocked`、`resendLocked` 用它守住「只在鎖內呼叫」的契約，擋得住忘了取鎖，擋不住別的協程持有鎖時被誤呼叫。
4. **`settleCommittingLocked` 也結算 `committed` 的列。** §11.14.2(b) 只列 `committing`。但「提交已確認、採用新金鑰時安全儲存失敗」留下的 `committed` 列同樣要在讀到狀態時接續（既有行為：`refresh()` 採用保留下來的 pending 金鑰，`SyncV3E2eeReviewFourTest.aFailureWritingDown…` 驗證），所以結算對象是 `{committing, committed}`；`committed` 的列有伺服器的提交證據（`byServer = true`），`committing` 沒有。原 `adoptCandidateId` 因此完全移除，孤兒金鑰的提升走 §11.14.5(b) 的 `forgetOrphans(S)`。
5. **修剪的恢復遇到回滾。** §11.14.3 說 `recoverPrune` 完成第二階段時一併完成義務。實作多一個條件：恢復時若有候選因為「沒有投影到書庫」被回滾（`unapplied`），**義務不完成**，下一個週期重新拉取並修剪（回滾只是把原始紀錄放回去，兩種結果都不遺失資料）；沒有回滾時，與原設計相同，在同一個交易內完成。理由：完成義務會讓那次修剪永遠不再做，使既有測試「修剪第一階段後中斷 ⇒ 回滾 ⇒ 再做一次」的語意失效。正常路徑（`prune` 自己跑到第二階段）不受影響。
6. **重送開始時金鑰已不在。** `resendLocked` 發現 pending 金鑰遺失，直接在鎖內 `discardLocked(KeyLost)`，不再「放開鎖後 `abortRemote`」：這時 `starting` 的開始請求伺服器從沒收到，沒有東西要通知它。
7. **補傳額度（第 9 項）。** `rounds_spent` 每花一輪就寫入日誌；使用者按「繼續」（`resume()`）或決定（`resolve(omit = true)`）時重設為 0，因為已定位的拒絕與未定位的進度都留著，所以每次都往前。（**第九輪修訂**：二分的結果改為每找到一個就持久化——左半的結果在右半遇到限流時不會遺失，見 `persistFound`。）額度用完而還有**已確認的拒絕**時，先回 `NeedsDecision`（使用者先處理它們）；沒有才 `Paused(OtherDevicesBusy)`。未定位的紀錄（`sync3_e2ee_deferred`）下一輪單獨成批，各自有完整的二分預算。
8. **分類修剪（第 8 項）。** 結果取「不成為候選」，並把那筆分類標髒（`markRecordDirty`）讓它隨新的關聯一起重新送出：只靠「不成為候選」時，伺服器已忘掉的分類永遠不會回到伺服器。**第九輪修訂**：候選選出之後才新增的關聯，在每次快照 CAS 之前由投影重新檢查（`SyncApplyContext.categoryHasNewLinks`，每次嘗試重算），有新關聯就 `Pending("local_edit")`，分類與關聯保留（已知限制：這種後到的情況不會把分類重新送出，只保證不刪）。判定看兩處：已升成紀錄且尚未推送的 `categoryIds` 欄位，以及還沒升成紀錄的 `library`／`categoryIds` 髒條目（用該書目前的分類關聯反查鍵）。
9. **一般 push（第 10 項）。**（**第九輪修訂**：閱讀歷史的修剪在進度紀錄仍有效時保留 `lastLocator`，只清掉閱讀時間。） 「無效描述」就是 `WorkDescriptorRules` 判為不合法的作品描述：該筆停放為 `invalid_work`（不送，不拖累整批；盲化帳號不送描述，所以不檢查）。整批 422／413 的二分預算與提交的暫存共用 `MAX_SPLIT_REQUESTS`；沒定位到的候選寫進 `sync3_push_deferred`，之後每個週期在其他紀錄都送完後單獨成批嘗試一次（成功的移出，仍失敗的繼續二分）。push 回應一律依請求陣列順序讀（筆數不符丟 `bad_response`）。
10. **提交的 B 段。** 訊號（轉換已關閉、不存在、帳號改變…）在 B 段**放開鎖之後**才丟出，由 `handle` 在鎖外收尾（它們自己取鎖；`Mutex` 不可重入，原文「在鎖內 discardLocked 或 settleMissing」會死鎖）。「沒有明確回應」最多在鎖外退避重試 4 次（A 段的 `GET` 說明有沒有提交），仍不明就 `Paused(Network)`，日誌留在 `committing`。另一條路徑（同步週期的狀態讀取）可能已經收尾同一個轉換：工作這一邊發現日誌已結束時，回傳「已完成」而不是 `Aborted(SignedOut)`。
11. **登入失敗的型別。** `completeSignIn` 在提交點之前或提交本身失敗時丟 `SyncSignInIncompleteException`（UI：「登入沒有完成，請再試一次」）；取消照常丟 `CancellationException`。同 `installationId` 的重新登入若在這裡失敗，伺服器已讓舊權杖失效，下一個請求進入 `sessionExpired`（§11.14.1 的取捨）。
12. **舊鍵常數。** `KEY_ACCESS_TOKEN`、`KEY_REFRESH_TOKEN`、`META_ACCESS_EXPIRES` 保留，只給舊權杖轉換讀取（§11.14.1）；`SyncSessionTokens` 把目前槽的內容快取在記憶體（`held`），所以測試要改權杖得用 `forgeRefreshTokenForTest`，直接寫安全儲存不會生效。
13. **建構子的封裝。** 為了 detekt 的 `LongParameterList`／`ThrowsCount`：`E2eeOptions`（kdf、日誌、時限）、`RunnerLinks`、`SettlerDeps`、`TransitionRun(binding, row, …)`；`TransitionTimings`（鎖內單次請求 20 秒、B 段 45 秒、`settleIntents` 10 分鐘）可以在測試縮短。`EpochEvidence.kt` 改名為 `UnverifiedRange.kt`（只剩這個型別）。
14. **`installationId` 的儲存。** iOS 沿用同步機密的 Keychain 邊界（`SecurityFrameworkIosSyncKeychainApi`，service `dev.shinsou.sync.installation`、account `installation-id`、ThisDeviceOnly）；Keychain 讀不到時不送 id（不會用新的蓋掉可能還在的舊值）。Android 在 `noBackupFilesDir`，桌面在資料目錄；三者都先寫暫存檔再 rename（Keychain 為單次 update／add）。
15. **FakeSyncServer。** `reuseDeviceOnRelogin` 刪除；裝置列新增 `installationId` 對應與「已撤銷」；登出與 `DELETE /devices/{id}` 都是撤銷，被撤銷的 id 再登入會建新列並刪除舊列名下的轉換；`ignoresInstallationId`、`deviceDeleteConflicts`（409）、`refusePushOfKeys`（整批 422）、`mangleResultKeys`（回應鍵被替換）、`authorizations`／`issuedAccessTokens`（多伺服器斷言）。**沒有**做 `unconfirmedConfig` 與 503 專屬測試（伺服器已移除這個機制，App 照一般暫時性錯誤處理）。
16. **測試。** `TestDevice` 可以掛真實持久化的書庫（`TestLibraryPersistence`：快照 JSON 與熱資料列都在磁碟上，`crashAndReopen()` 不呼叫 `closePersistence`、舊 repository 的背景寫入被切斷後從磁碟重開）；`SyncV3SnapshotDurabilityTest` 在 C3 與整份 JSON 兩種模式下對投影與修剪各在五個點結束。§11.14.12 G.3、G.4 與 H.2 沒有逐字對應的測試（G.4 由 G.1 的「新登入接續」涵蓋，H.2 由 `discard` 的核對測試與 §11.14.7 的整段丟棄都在鎖內涵蓋）。

**第九輪實作偏離紀錄（2026-11-29，依第八輪複審與安裝密鑰契約）。**

1. **權杖槽是秘密（複審 1）。** 槽的鍵改為 `sync.v3.session.token.a／b`（含 `token`，三個平台的儲存都依 `isSensitivePluginKey` 的字樣規則保護：Android 加密、iOS Keychain、桌面受保護儲存）。啟動時（`SyncSessionTokens.loadLocked`）若發現舊的明文鍵 `sync.v3.session.a／b`：先寫入安全鍵並讀回相符才刪明文，寫不進去就不刪（`movePlainSlotsToSecureStorage`）。測試：`SyncSecretsRoutingTest`（區分明文與安全的假儲存）、`aPlainCopyOfASlotIsMovedToTheSecureKeyAndThenRemoved`。
2. **串流用同一份工作階段（複審 2）。** `SyncSessionTokens.session()` 一次取出 url、sessionKey、generation 與權杖；`SyncTriggers` 以它連線，事件與序號回呼先比對 generation，不符就丟棄並結束這條串流；登入（`completeSignIn`）提交後 `restartStreamIfActive()`，登出本來就停止背景工作。測試：`theSessionViewIsOneSignInsUrlAndTokenAndARequestPreparedForAnEarlierOneIsNotSent`（WebSocket 本身沒有逐位元的測試，MockEngine 不模擬它）。
3. **延遲的回應不再清掉別人的狀態（複審 3）。** `logout` 開始時記下 generation，鎖內清除前再核對，不符就放棄；社群、評論、分享、揭露改用 `withGeneration`（在呼叫開始時讀 generation，之後的請求與本機寫入都核對）。測試：`aLateAnswerOfASignOutDoesNotClearTheNextAccountsState`。
4. **跨 epoch 的自有提交（複審 4）。** `ReconcileDue.ownCommits` 持久化所有尚未收尾的自有提交；合併時帳本遺失的提交（`legacyLedger`）在整段範圍內都使判定成為 `commit_keep_unseen`；`TransitionJournal.finishOwn` 收尾義務涵蓋的每一筆（以及這個帳號任何 `toEpoch ≤ target` 的 `rebasing` 列）。測試：`aCommitCoveredByAnObligationThatReachedAFurtherEpochIsStillFinishedWithIt`。
5. **分類修剪的後到關聯（複審 5）。** 投影在每次嘗試（每次快照 CAS 之前）重新計算有新關聯的分類，有就 `Pending("local_edit")`。測試：`aTitleMovedIntoACategoryAfterThePruneChoseItsCandidatesKeepsTheCategory`。
6. **歷史修剪保留位置（複審 6）。** 進度紀錄仍有效時，歷史的移除只清 `lastRead`，保留 `lastLocator`（`SyncApplyContext.progressIsLive`）。**沒有**對應的測試（建構帶 `ReadingLocator` 的歷史需要較大的測試資料，列為未涵蓋）。
7. **投影意圖的清除（複審 7）。** `recoverBeforeClear` 不再在 `finally` 清表；換帳號的登入失敗時舊帳號的意圖仍在，由下一個週期入口接續。清表只發生在 `clearAll`（身分提交的同一個交易，或登出緊接著的清除）。
8. **暫存二分每個結果立刻持久化（複審 8）。** `persistFound`：左半的結果與已定位的拒絕在右半開始之前就落帳。沒有針對「右半限流」的專屬測試（既有的 400 筆拒絕測試涵蓋持久化本身）。
9. **`loadLocked`（複審 9）。** 讀取失敗時 `loaded` 保持 false，丟 `SyncApiException(0, "secure_storage")`（暫時性），不再過期 session。測試：`aSecureStoreThatCannotBeReadForAMomentDoesNotExpireTheSession`。「啟動時兩條孤兒清理缺口」複審沒有指明，我處理了兩處：非使用中的槽與舊鍵在讀取成功後清理，以及舊明文槽的搬移；若指的是別處，請指出。
10. **refresh 不跨網路持有 `authMutex`。** 狀態只在權杖鎖下讀寫，refresh 請求在另一把 `refreshMutex` 下送出（同時只有一個）；登入不會等網路。refresh 之後的權杖照單全收（不再用裝置時鐘判斷它是否過期，否則時鐘比伺服器快的裝置會一直重試）。
11. **安裝密鑰（新契約）。** `SyncInstallation(id, secret)`：密鑰是 32 bytes 亂數的 base64url（43 字元，不補等號），所有帶 `device.installationId` 的請求同時帶 `device.installationSecret`（登入、註冊、passkey；瀏覽器交接放在 `/app-auth` 的 `device` 查詢參數，兌換不帶 device）。`SyncInstallationIdStore` 一起管理兩個值，任何一個遺失、格式不符或讀不出來就兩個一起重新產生（先寫密鑰、再寫 id）。桌面：id 檔＋`sync.v3.installation.secret` 在受保護儲存；Android：id 在 `noBackupFilesDir`、密鑰在加密儲存（備份還原到別台解不開，等於遺失）；iOS：兩個 Keychain 項目（ThisDeviceOnly）。`syncDeviceId` 由伺服器產生（`<platform>-<12 hex>`），App 不再推導也不驗證。`FakeSyncServer`：密鑰相符才認領、沒有密鑰或不符建新裝置、被刪除的裝置不恢復、密鑰格式錯 422、id 不合法 400。
12. **既有偏離的修正。** 第八輪第 7、8、9、12 點依複審修正（見各點的「第九輪修訂」）；第 3 點（`holdsCycleLock()` 只檢查鎖有沒有被持有）記為**已知限制**。
13. **FakeSyncServer 的 `requests` 等清單**改為 `CopyOnWriteArrayList`（競速時不再丟 `ConcurrentModificationException`）。**沒有**補的模型：舊 session 的 401（handoff 輪詢）、回應值正規化與限流（這輪沒有時間）；handoff 的擁有權與 `409 handoff_limit`、不存在的信箱回 `200 expired` 已在第十輪補上。
14. **已知限制（第八輪點 9 的二分暫存）。** 二分左半中被延後（deferred）的列不會提早存檔：左半的結果與已定位的拒絕在右半開始前落帳，但左半裡被延後的列要等整輪結束才寫入；這一段若中斷，重啟後那些列從頭再暫存一次（不會遺失，只是多送）。

**第十輪實作偏離紀錄（2026-11-29，依第九輪複審的第三批修正與 §11.15）。**

第三批（第 1、2、8、9、11 項）：
1. **揭露（第 1 項）。** `DisclosureGate.run` 在入口取 `signInStamp()`，確認框回來後先比對再寫「不再詢問」偏好（`E2eeManager.setDisclosureAutoConfirm(enabled, stamp)` 在週期鎖內比對 generation）與重試；`prepareSocialWrite`、`socialRequirement`、`ensureDisclosed`、`disclose`、`storedWork` 都接收入口的 generation，`E2eeDisclosures` 的快取以 generation 為鍵（別的登入不讀、遲到的回應不寫）。測試：`aDisclosureStartedUnderOneAccountIsNeverSentForTheNextOne`（FakeSyncServer 新增 `beforeDisclosures`）。
2. **遷移提交帳本遺失被取代（第 2 項）。** `TransitionSettler.superseded(row, status)` 在結束列的同一個交易內，把帶 `legacyLedger` 的自有提交透過 `SyncReconciler.request` 併入 `ReconcileDue.ownCommits`（`RunnerLinks.protect`）；`request` 在整段範圍內都把 `Commit` 改成 `commit_keep_unseen`，所以重判（含 `KeepAll` 之後補到證據）也保留。測試：`aMigratedCommitWithALostLedgerStillProtectsTheLibraryWhenAnotherDeviceMovedTheAccountOn`（以舊格式 meta 經 `TransitionJournalMigration.apply` 遷移，伺服器由另一台裝置推進到 epoch 2，完整拉取後驗證書庫；拿掉保護會失敗）。
3. **分類補送（第 8 項）。** `PruneLog.finish` 在回滾 `pendingReason == "local_edit"` 的分類時，同一個交易內 `markRecordDirty`。測試：`aCategoryKeptBecauseOfANewLinkIsSentAgainAndASecondDeviceRestoresTheAssociation`。
4. **接受分享與改名（第 9 項）。** `acceptShare` 入口取 generation，鎖內重驗；待處理的接受以帳號（伺服器與 userId）為鍵，相同帳號重新登入不丟（舊格式的三段式身分讀取時截成兩段）；`renameDevice` 在鎖內以 Binding 與裝置 id 核對後才寫 `device_name`。測試：`anAcceptThatWaitsForTheServerSurvivesTheSameAccountSigningInAgain`、`aRenameAnsweredAfterAnotherAccountSignedInDoesNotRenameTheNewDevice`（FakeSyncServer 新增 `beforeRename`）。登出仍然清掉全部資料（含待處理的接受），「存活」指的是不經登出的重新登入。
5. **歷史 `lastRead`（第 11 項）。** `applyHistoryRemoval` 以內容比對（`kept != histories`）決定是否寫入。測試：`aHistoryWhoseReadingTimeIsAlreadyZeroIsNotRewrittenByTheNextPruneAndKeepsItsLocator`。
6. **FakeSyncServer 的交接。** 擁有者是建立信箱的裝置；不存在或不屬於呼叫裝置的信箱輪詢回 `200 expired`（**假設**：複審沒有說非擁有者的回應，這裡與不存在同樣處理）；超過上限回 `409 handoff_limit`。

§11.15 的實作：
7. **`SyncSecretStore`。** 依 §11.15.1。`KeyValueSyncSecretStore` 是給測試與沒有分類能力的實作用的轉接：讀取丟例外一律是 `Unavailable`，寫入與刪除**原樣丟出**儲存的例外（既有測試用自訂例外模擬「程式在這裡被結束」）；平台實作一律轉成 `SecureStorageUnavailableException`。`SyncSessionTokens` 建構子改為 `(context, secrets, scope, keys: SessionKeyCleanup, onExpired)`（`E2eeKeyStore` 實作 `SessionKeyCleanup`：`purgeAll`、`retainOnly`）。
8. **冷啟動（§11.15.5）。** `SyncV3Service.start()` 不論有沒有 `user_id` 都先呼叫 `tokens.load()`。登入（`replaceSession`）寫目標槽之前先 `cleanLeftovers(strict = true)`：**沒有帳號**時刪不掉就丟 `secure_storage`（登入失敗、沒寫任何槽）；**有帳號**時（換帳號登入）清理只是盡力而為、不阻擋登入（孤兒槽下次啟動再清）。這比設計文字寬鬆，是因為既有的「舊槽刪不掉」測試要求換帳號登入照常成功。
9. **refresh（§11.15.4）。** `refreshOnce` 以 `scope.async` 執行並把結果當值帶回（失敗不會取消服務的 scope，只影響發問的呼叫端）；`refreshMutex` 在 `async` 之內持有。`SyncV3Context.monotonicMillis` 與 `credentialsUnprotected` 是可設定的屬性而不是建構參數（detekt 的參數上限）。45 秒重試窗與伺服器 60 秒寬限期之間留 15 秒給重試本身。
10. **串流。** `streamLoop` 依設計重寫（一次 `SessionView`、`refreshedView`、暫時性錯誤退避、`Retry-After`），刪除 `onRefreshed`。**沒有**為串流寫測試（`theStreamUsesTheViewItRefreshedEvenWithTheDeviceClockTwoHoursAhead`、`aTransientSessionFailureDoesNotEndTheStream`、`anotherCallersRefreshDoesNotRestartTheStream` 三項）：需要可控制的 WebSocket 假伺服器，列為未涵蓋。
11. **桌面。** `DesktopPluginKeyValueStore` 改為 `private constructor`（`forDirectory`、`createForTest`），三條路徑（外掛、同步憑證、舒悅遷移）共用同一個實例；讀改寫另外持有跨程序檔案鎖，暫存檔名帶 16 hex 亂數並以 0600 建立。`readSecret` 讀取路徑不會產生新的主金鑰。Linux 與其他平台使用 `PlainFileSyncSecretStore`；`SyncUiState.credentialsUnprotected` 與 `SYNC_CREDENTIALS_UNPROTECTED` 警告字串（zh-TW、zh-CN、英文預設；其他語系沿用英文預設）。「登入已過期」卡片的文字依 §11.15.4 改寫（同一個字串鍵）。
12. **Android 與 iOS。** `AndroidSyncSecretStore` 包 `AndroidPluginKeyValueStore.readSecret`（Keystore 金鑰不見是 `Corrupt`、讀取路徑不產生金鑰）。`IosSyncSecretStore` 與 `IosPluginKeyValueStore` 共用同一個 Keychain service 與帳號（鍵名），Keychain 沒有授權（未簽章的模擬器或 debug）時退回外掛的明文檔，`protection` 隨之變成 `PlainFile`；這**不是**設計文字的「App 容器內的 `PlainFileSyncSecretStore`」，因為那個類別用了 `java.nio`，iOS 用不了，而外掛儲存本來就是這個行為。iOS 的安裝紀錄放在 service `dev.shinsou.sync.installation`，帳號是鍵名 `sync.v3.installation.credential`（設計文字寫 `record`）。**沒有**寫 Android 與 iOS 的錯誤分類單元測試（`AndroidSecretErrorsTest`、`IosSecretStatusTest`）：這兩個目標沒有可在本機執行的 JVM 測試來源集，分類邏輯是純函式（`AndroidPluginKeyValueStore.classifyReadFailure`），桌面的對應測試 `aReadFailureIsClassifiedAsCorruptOrUnavailable` 已寫。
13. **測試。** `ScriptedSyncSecretStore`；`SyncV3CredentialsTest`（三態、安裝紀錄、refresh 協定、冷啟動與登出、純檔案儲存的 AMK 拒絕）、`DesktopSyncSecretsTest`、`DesktopSyncInstallationIdStoreTest` 重寫。未涵蓋的 §11.15.8 項目：上列三個串流測試、`desktopAssemblyUsesOneStoreForPluginsSyncAndShuYue`（只靠 `Main.kt` 的組裝程式碼，沒有可呼叫的組裝函式）、`aLinuxDeviceSignsInWithoutEncryptionAndShowsTheWarning` 的 UI 部分（服務層的 `credentialsUnprotected` 已測）、`SyncV3CredentialsInterruptionTest` 的完整參數化案例（中斷點表的前四列以個別測試涵蓋）。
14. **FakeSyncServer。** 依最終契約：refresh 寬限期（`refreshGraceMillis`、一次重試、作廢子 token、第二次回 `refresh_token_reused` 不撤銷、更早世代或逾期撤銷裝置）、`dropRefreshResponses`（伺服器已處理、回應遺失）、`rateLimitRefreshes`（429）、撤銷時中止 staging、兌換 body 的 `installationSecret` 的 422。既有三個「舊 refresh token 回來」的測試改為先把寬限期關掉（`refreshGraceMillis = 0`），因為在寬限期內的重試成功才是新的正確行為。

**第十一輪實作偏離紀錄（2026-11-29，依第十輪複審）。**

1. **復原金鑰草稿（高 1）。** `E2eeRecoveryDraft` 建立時記下 `SyncBinding`；每次提交（首次與近期驗證之後的重試）都在週期鎖內核對，對不上丟 401、草稿標為 `discarded`，之後不能再提交。測試：`aRecoveryKeyDraftOfOneAccountIsNeverCommittedUnderAnotherAtTheSameEpoch`。
2. **盲化紀錄的對帳（高 2）。** 完整拉取把伺服器上每一筆盲化紀錄的線上鍵（含解不開的）放進 `seen`；修剪與 `keepUnseen` 用當前 epoch 的 cipher 由本機標準鍵重算線上鍵，算得出而且伺服器還有的就保護。解不開 `ident` 的**存活**紀錄只要出現，破壞性修剪（`Commit`、`None`、`CommitKeepUnseen`）整個延後：義務保留、不前移 applied epoch、meta `sync.reconcile.deferred` 記下原因並寫 log，下一個週期重做。代價：伺服器上有一筆永遠解不開的存活紀錄時，這個帳號的修剪會一直延後（只影響清理，不影響同步）。測試：`aLiveBlindedRecordThatCannotBeIdentifiedDefersThePruneAndKeepsTheObligation`。
3. **Linux 檔案儲存（高 3）。** 只有位元組不是 UTF-8 或不是 JSON 才是 `Corrupt`（才允許整檔重建）；I/O 錯誤、擁有者查詢失敗、chmod 失敗一律是 `Unavailable` 且不寫入（只有不支援 POSIX 權限的檔案系統略過 chmod）。建立目錄或鎖檔遇到 `FileAlreadyExistsException` 改為重新驗證（目錄要是自己的真目錄並收窄到 0700，鎖檔要是一般檔案）。測試：`DesktopSyncSecretsTest` 的四個故障注入案例。**未涵蓋**：真的讓 `chmod` 失敗與 `getOwner` 失敗（需要可注入的檔案系統層）。
4. **明文槽與舊單鍵（中 4）。** 兩條路徑逐一處理 `SecureRead`：明文副本讀不到時兩邊的原值都留著；不是現行槽的明文副本讀不到不擋採用現行槽；現行槽的明文副本讀不到而安全槽缺值時丟 `secure_storage`（不判定過期）；舊的 access token 讀不到時不搬移。測試：`aPlainCopyThatCannotBeReadDoesNotBlockTheHealthySlotInUse`。
5. **揭露確認框（中 5）。** `DisclosureGate.run` 的 `operation(confirmed, stamp)`；`shareWork` 與 `writeReview` 多一個 `signInStamp`，服務用它當入口的 generation（讀作品、揭露、最終送出都核對）；「不再詢問」的偏好寫入也核對。測試：`aSignInStampThatCrossedTheDialogIsRefusedForAnotherAccountAndNothingIsDisclosed`。
6. **KeepAll 之後的保護（中 6）。** `UnverifiedRange.ownCommits` 與範圍一起持久化；`SyncReconciler.request` 把它併回 `covered`。測試：`theProtectionOfAMigratedCommitSurvivesAKeepAllAndARestartUntilTheEvidenceComes`（缺證據 → KeepAll 完成 → 重啟 → 補到證據 → 沒有被修剪）。
7. **refresh 時間與 D24（中 7）。**
   - 每次輪替一個截止時間：從這個 refresh token **第一次送出**起算（`rotationStart`，跨呼叫保留），重試窗是 `refreshGraceSeconds` 減 15 秒安全邊際，而且再多一個請求還放得下才重試；每個請求自己 10 秒逾時，所以首次請求一定留得出重試預算。
   - 冪等寬限期（方案 A，**欄位名 `refreshGraceSeconds` 暫定**）：重試可以重複，直到成功或窗口用完；只要伺服器提供寬限期，每個 refresh 請求的 body 都帶 `installationSecret`（重啟之後這個程序的第一次送出可能已經是重複；**第十七輪修訂**：重啟之後結果不明的嘗試不再重送，直接要求重新登入，見第十七輪第 3 點）。`refreshGraceSeconds`（伺服器最終契約：寬限期開啟且這台裝置有密鑰雜湊時等於設定值、預設 60，其他情況 0）隨權杖一起持久化（`StoredSession`，缺值或升級上來視為 0，不重試）。「只能重試一次」的特例已刪除，`FakeSyncServer` 照最終契約重寫：寬限期內重送剛被輪替的舊 token（子 token 沒被用過）回同一個子 refresh token 加新的 access，可重複；密鑰缺漏、為 null、對不上或這台裝置沒有密鑰雜湊時不走寬限、當作一般的重複使用（撤銷裝置、`401 refresh_token_reused`）；密鑰格式錯誤或空字串回 `422 validation_failed`；子 token 被用過或超過寬限期同樣撤銷。沒有安裝密鑰的裝置（沒有 installationId 的平台）寬限期是 0，所以不重試。測試：`aRepeatWithoutTheRightSecretRevokesTheDeviceAndAMalformedSecretIs422`。三個舊測試改寫為使用固定的安裝身分三個舊測試改寫（`theRefreshIsRepeatedAsOftenAsTheWindowAllowsAndASuccessEndsIt`、`withoutAGraceValueFromTheServerNothingIsRepeated`、`aRepeatCarriesTheInstallationSecretAndTheFirstSendDoesNot`）。
   - 串流握手 401 後 refresh 回 429：串流等待取兩者較大的 `Retry-After`。
   - 進入背景（`onBackground`）直接呼叫 `flush()`。
   - 持久化失敗公開成 `SyncUiState.credentialsUnsaved`：只有寫入成功才清除，成功的同步不會清掉。測試：`tokensThatCouldNotBeWrittenAreReportedUntilAWriteSucceedsAndASyncDoesNotClearIt`。
   - **未涵蓋**：「首次請求逾時比可重試時間短」只有常數與程式結構保證，沒有以假時鐘驅動的測試。
8. **冷啟動清理（中 8）。** 有帳號但現行槽缺失、損毀或不符時仍清掉非現行槽與其他帳號的 AMK；換帳號登入在提交之後依新的 SQLite 身分 `retainOnly`；`onSignedOut` 的記憶體重設放進 `finally`。
9. **iOS 與 Android（中 9）。** 舊安裝來源與安裝紀錄的遷移和 UI 共用同一個明文備援判斷（`iosKeychainFallsBack`）：無授權的模擬器上舊值視為缺值、新紀錄寫進明文檔，全新安裝可以登入。Keychain 資料改嚴格 UTF-8（無效是 `Corrupt`）。Keychain probe 暫時失敗回新的 `SecureStorageStatus.Unavailable`（狀態 `Unknown`、不是 `Unsupported`）。`credentialsUnprotected` 改為每次發布狀態時重新詢問（`SyncV3Context.credentialsUnprotected` 是函式）。Android 空的 `enc:v1:` payload 先驗證長度、視為 `Corrupt`（`IndexOutOfBoundsException` 也歸 `Corrupt`）。**未涵蓋**：這三個平台特定的行為沒有可在本機跑的測試（只有三平台編譯）。
10. **桌面單一實例。** 原本只有 Windows 與 Linux 取得程序鎖；改為所有平台（含 macOS，`open -n` 或直接執行檔會啟動第二個程序）都取得，`needsSingleInstance` 只讓啟動探針例外。第二個實例通知第一個把視窗帶到前面後結束，做不到時顯示訊息後結束（沿用既有的 `DesktopSingleInstance`，其測試涵蓋鎖、交接與無回應）。
11. **FakeSyncServer。** 逾期的交接信箱不占額度；暫停鉤子（`onAccept`）之後重新驗證工作階段，同安裝重新登入後舊請求回 401，接受分享的重新登入測試改用固定的安裝身分並驗證義務重送。交接「建立者能列出並交付自己的信箱」：實際上本來就是同帳號任何裝置都能列出與交付，沒有改；若伺服器的意思是**只有建立者**，請告知。登出中止 staging 本來就由 `revoke` 涵蓋。
12. **其他。** `SyncApplyJournal.kt` 檔尾空白已清（`git diff --check` 乾淨）。

**第十二輪實作偏離紀錄（2026-12-03，依第十一輪複審）。**

1. **沒有 `ident` 的盲化墓碑（第 1 項）。** `openRecords` 由本機標準鍵反推線上鍵，對得上就套用刪除，但記入 `derivedKeys`、不算「seen」，修剪保留該列。測試：`aBlindedTombstoneWithoutAnIdentIsNamedByTheLocalRecordItBlindsAndIsNotSeen`。
2. **完整拉取（第 2 項）。** 完整拉取的位置（伺服器給的延續字串與已到的 `since`）存在 meta `pull.full`，整輪拉完才在同一個交易採用 watermark（`cursor`）並清掉位置；非破壞性的對帳從該位置續拉（續拉的頁帶 `pull=`），修剪類對帳因為 `seen` 不持久而從頭開始。依伺服器目前的契約：`GET /sync/changes?since&limit&pull`，回應 `pullCursor`；續拉的頁若沒有帶回 `pullCursor`、或回 `400`，視為失效，丟棄位置與已收集的 `seen`，從 since=0 重來（連續兩次失效才報錯）。**這個契約預期會變**（伺服器複審發現完整性問題），所以實作刻意保持通用：延續字串不透明、位置持久化、「不見即刪除」只在整輪完成之後才套用；**尚未做**「採用伺服器給的最終檢查點（不一定是最後一頁的 `nextSince`）」，目前採用最後一頁的 `nextSince`，契約定案後只要改 `finishPull`。FakeSyncServer 依目前契約模擬（簽發、1 小時有效、與 epoch／lastResetEpoch 綁定、格式錯誤 400、過期忽略）。測試：`SyncV3FullPullCursorTest` 三個案例。測試：`anInterruptedFullPullKeepsItsPositionAndTheCursorMovesOnlyWhenItIsDone`。
3. **refresh（第 3 項）。** 見 §11.15.4 第 4 點；截止時間、generation、密鑰都在送出前核對，嘗試狀態持久化，密鑰不可用回可重試錯誤。測試：`noRefreshIsSentWhenTheInstallationSecretIsUnavailableAndTheErrorIsRetryable`。**未涵蓋**：以假時鐘驅動「窗口用完」的拒送分支。
4. **對帳延後（第 4 項）。** 延後時已提交的轉換照常完成：本機沒被送來的存活未髒紀錄寫成「只留本機」（`reason = deferred`，持久的保護）、自有提交的列結束，所以**一筆永遠解不開的存活紀錄不會擋住下一次轉換**；破壞性修剪本身仍延後。**後果**：這筆紀錄在伺服器上時，該帳號的修剪永遠不會執行（本機多留一些紀錄，不會少）；`SyncUiState.reconcileDeferred` 在設定頁顯示原因。測試：`aCommittedTransitionFinishesAndItsUnseenRecordsAreKeptWhileTheReconciliationIsDeferred`。
5. **Linux 檔案（第 5 項）。** 讀與重寫共用同一條 no-follow 開檔並驗證的路徑（屬性、一般檔案、擁有者、0600）；只有 `NoSuchFileException` 是 Missing；驗證失敗連寫入也拒絕。測試：`aSymlinkedCredentialFileIsRefusedForReadsAndWritesAndAMissingOneIsMissing`。
6. **冷啟動（第 6 項）。** 安全槽損毀而明文副本讀不到：保留登入、不判定過期（也不刪損毀的槽）；每個孤兒清理獨立重試。測試：`aCorruptSecureSlotWithAnUndeterminedPlainCopyKeepsTheLogin`、`oneFailingOrphanCleanupDoesNotSkipTheOthers`。
7. **背景 flush（第 7 項）。** `onBackground` 的憑證 flush 與串流關閉不再依賴書庫快照寫入成功（快照失敗先記下、之後才重丟）；`credentialsUnsaved` 與 `reconcileDeferred` 接進 `SyncSettingsPane`（字串 `SYNC_CREDENTIALS_UNSAVED`、`SYNC_RECONCILE_DEFERRED`，zh-TW、zh-CN 與英文預設）。
8. **桌面啟動探針（第 8 項）。** 探針先驗證自己的資料目錄（真目錄、可寫）再開任何儲存，並取得該目錄的單一實例鎖（不再例外；`needsSingleInstance` 刪除）。
9. **FakeSyncServer（第 9 項）。** 建立者自己的信箱不列出、不能交付；逾期的信箱拒絕交付（404，**狀態碼是我的假設**）；重複交付 409 `handoff_delivered`；非擁有者輪詢 `expired`；撤銷把 staging 轉換改為 `aborted`（保留、清掉暫存資料）而不是刪除。

**第十三輪實作偏離紀錄（2026-12-03，依第十二輪複審與 §11.16）。**

甲、第十二輪複審的修正：
1. **過期的提交點（第 1 項）。** `expireSession` 在一個 SQLite 交易內寫入 `signed_in = 0`、清掉現行槽指標與 `refresh.attempt`；之後才刪槽、明文副本與舊鍵（每個三次，剩下的下次啟動再刪）。冷啟動與每次讀權杖，遇到 `signed_in != 1` 一律拒絕留下的槽並刪除。測試：`anExpiryCommitsFirstAndAStartAfterACrashRefusesAndRemovesTheLeftoverSlot`（交易之後、刪除之前「當機」，還把槽手動放回去）。**未涵蓋**：交易之前的當機（沒有任何改變，沒有可驗證的東西）。
2. **時間判斷（第 2 項）。** 同一個行程內只用單調時間；重啟之後才用牆鐘，而且只有 `0 <= 經過時間` 且在窗口內才重送；牆鐘倒退則要求重新登入。行程內牆鐘跳動不會要求重新登入。測試：`afterARestartAWallClockThatWentBackwardsRequiresANewSignInAndAForwardStepInsideTheWindowStillRepeats`。**未涵蓋**：行程內牆鐘跳動（行程內本來就不問牆鐘）。**（第十七輪取代：重啟之後一律不重送，見第十七輪第 3 點。）**
3. **傳輸（第 3 項）。** 新增 `createRefreshHttpClient()`（`core-network`，expect/actual）：不自動重試、不跟隨轉址；`SyncApi` 的 `refresh` 走它。桌面測試 `RefreshHttpClientTest` 以本機 `ServerSocket` 證明連線被切斷時只有一個 POST、307 不被跟隨。**Android 沒有裝置測試**：`configureRefreshOkHttp` 是公開的純設定函式（`retryOnConnectionFailure(false)`、`followRedirects(false)`），沒有另寫單元測試；iOS 的 Darwin 引擎只關了 `followRedirects`（NSURLSession 不重送 POST，沒有可關的重試設定）。
4. **安裝紀錄（第 4 項）。** 每次 refresh 都讀實際的紀錄（沒有記憶體副本）；每次登入重新讀取，並把那次請求實際使用的 id 存進 `signin.installation`。`existing()` 在沒有新紀錄時把舊兩鍵格式的 id 與密鑰**原樣**搬進去（不產生新值），沒有任何有效的就要求重新登入。測試：`aSessionOfTheTwoKeyFormatKeepsItsInstallationAcrossTheUpgradeAndNothingValidRequiresASignIn`。
5. **綁定切換與 429（第 5 項）。** 送出前最後一刻（傳輸之前）再核對一次 generation；限流狀態以 generation 加伺服器為鍵，遲到的舊綁定 429 被忽略；等待結束後若有待上傳的工作，就由 `SyncTriggers.signalDirty` 排一次同步。**未涵蓋**：這幾個競速只靠核對邏輯，沒有專屬測試。
6. **背景（第 6 項）。** 關閉串流移到 flush 的逾時區塊之外（`finally`）；`ShinsouComposition` 的每個前景或背景事件取一個編號，快照之後的工作只在自己仍是最新事件時才做。**未涵蓋**：沒有針對編號的測試。
7. **Linux 重寫（第 7 項）。** 暫存檔以單一 `Files.newByteChannel(CREATE_NEW, WRITE, NOFOLLOW_LINKS)` 加 0600 屬性建立，迴圈寫完、`force`、原子搬移；開檔之後才出現的 `NoSuchFileException` 一律是 `Unavailable`（IOException），不當成空檔。
8. **探針根目錄（第 8 項）。** 正規化並 `toRealPath`（尚不存在的部分接在最近的既有上層之後），必須是**新的空目錄**（任何已有內容，正式資料目錄尤其，都拒絕）。偏離：沒有另外比對「正式資料目錄」的路徑，因為 CI 的探針用 `-Duser.home` 隔離，其預設資料根就等於探針根；「必須為空」已涵蓋。兩個 CI 腳本的路徑（macOS `$probe_home/Library/Application Support/Shinsou`、Windows `$userProfile\ShinsouXData`）在探針啟動前都不存在，滿足這個條件，**尚未在 CI 實跑**。
9. **FakeSyncServer 交接（第 9 項）。** 未啟用 E2EE 回 `409 e2ee_not_enabled`；ID 是 UUID；格式錯誤的 ID 在驗證本文之前就是 404；有效但不存在的 UUID 搭配無效的 `sealed` 先回 422。第十二輪的測試改用已啟用 E2EE 的帳號。

乙、§11.16 的實作：
10. **完整拉取。** `pull.full` 改為 JSON v2 `{v, phase, since, cursor, epoch}`（舊格式在讀取時丟棄）；快照階段與追趕階段、檢查點（`pullCheckpoint`，舊伺服器退回最後一頁的 `nextSince`）、完成時在**一個交易**內採用 `cursor` 並清掉 `pull.full`；`400` 與同 epoch 的 `410` 在同一次呼叫內重來（最多三次，之後丟暫時性的 `full_pull_unstable`），不同 epoch 的 `410` 與 `409` 清掉位置後往外丟；`SyncReconciler.request` 在 410 來源（`fromGone`）時同交易清掉 `pull.full`。`SyncApiException.reason` 解析 410 的原因（只供 log）。測試：`SyncV3FullPullSnapshotTest`（§11.16.8 的 13 項，另加舊格式丟棄）。
11. **延後對帳。** `sync3_unconfirmed`（schema 第 5 版，`UnconfirmedMigration` 搬移舊的 `deferred` 只留本機列，`clearAll` 清空）；`holdUnseen` 在一個交易內重算整張表、結束自有提交的列並寫入延後狀態；meta `sync.reconcile.deferred` 改為 JSON `{reason, target, attempts, retryAt}`，重試 15 分鐘起每次加倍至 24 小時，新 epoch、自有提交（`request` 判定為新工作）或「重新核對」（`E2eeManager.retryReconcile`）立即重跑；待確認的列不投影（停在 `unapplied`，`pendingReason = unconfirmed`）、不推送（本來就沒有髒欄位）；`ingest` 收到伺服器的這一筆就解除；`saveRecord` 遇到髒欄位解除（D25 (a)，只推編輯）；沒有延後的對帳在修剪**之前**就清空整張表（否則投影會略過被標記要修剪的列），`completeReconcile` 也清空。偏離：解除放在 `SyncV3Store.saveRecord`，不是 `SyncPromoter` 本身（所有產生髒欄位的路徑都涵蓋）；`retryReconcile` 放在 `E2eeManager`（UI 經由 `SyncEncryption.e2ee` 呼叫），不是 `SyncEncryption` 介面上的新方法。測試：`SyncV3DeferredHoldTest`。
12. **UI。** `SyncUiState.unconfirmedCount`；設定頁在 `reconcileDeferred != null` 時顯示改寫的 `SYNC_RECONCILE_DEFERRED`（含數量）與「重新核對」按鈕（`SYNC_RECONCILE_RETRY`；zh-TW、zh-CN、英文）。**未涵蓋**：沒有 Compose UI 測試，`theSettingsShowTheHeldCountAndRetryRunsTheReconcileNow` 驗證的是狀態與 `retryReconcile` 的行為。
13. **FakeSyncServer。** 依 §11.16.6 重寫 `/sync/changes`：快照上界、每頁換發的游標（JSON 加測試用 HMAC，綁使用者、裝置、session、epoch、重設、`startSeq`、下一個 since、起訖時間）、`pullCheckpoint`、400／410 與三種 `reason`、1 小時閒置與 24 小時總長；鉤子 `beforePage`、`gcTombstones`、`legacyFullPull`、`pageLimit`。偏離：session 以裝置 ID 代替（沒有獨立的 session 識別）。

**第十四輪實作偏離紀錄（2026-12-04，依第十三輪複審）。**

1. **「重新核對」（第 1 項）。** `retryReconcile` 改走一般週期的同一步（`beforeSync(force, retry)`）：在同一把鎖內重讀帳號狀態（併入 `lastResetEpoch`），義務跟著新狀態更新，才立即執行；任何修剪之前，`SyncReconciler.run` 核對這次拉到的 epoch 等於義務的 target，不符就不修剪、以現況重新併入義務（交給既有的重設與轉換流程）。結果與失敗：結束時發布狀態（待確認數），錯誤丟給 UI 顯示。測試：`aRetryAfterAnotherDeviceResetNeverDeletesTheCleanRowsAndTheyArePushedAgain`。
2. **Android 的 refresh（第 2 項）。** `configureRefreshOkHttp` 加一個應用層攔截器，把每個請求本文包成 `isOneShot() = true` 的 `OneShotRequestBody`，所以 OkHttp 的重試與跟隨邏輯（含 `503` 加 `Retry-After: 0`）都不能再送一次，原始的 503 回到狀態機。OkHttp 設定放在可被 JVM 桌面測試編譯的獨立檔案（`core-network/src/androidMain/.../okhttp/RefreshOkHttp.kt`，桌面測試的 `srcDir` 另外引入），測試 `RefreshOkHttpTest`：503 加 `Retry-After: 0`、切斷的連線各自只有一個 POST。**iOS**：Darwin 引擎走 `NSURLSession`，它不會自動重送 POST（除非設定 `waitsForConnectivity`，這裡沒有），轉址已關；沒有可再關的重試設定。
3. **沒有游標的舊伺服器（第 3 項）。** 第 1 頁 `hasMore` 卻沒有 `pullCursor` 視為舊協定，照一般方式分頁；沒有 `pullCheckpoint` 也視為舊伺服器。`pull.full` 多一個 `legacy` 欄位（預設 false；與 ADR 的 v2 五欄相比多一欄）。舊協定下追趕遇到同 epoch 的 410，不重來而是「不安全」：不修剪、保留本機列與義務（`pullAll` 回傳 false；破壞性的理由才看這個值），並以 `incomplete_range:<理由>` 寫進延後狀態（同一個退避，不是每個週期都重拉）。因此舊伺服器上**破壞性的對帳永遠不會修剪**，只有 `Reset`、`KeepAll` 能完成。UI 的延後提示仍只由 `reconcileDeferred` 控制，待確認數為 0 時文字會寫「0 筆」（可接受，未另外處理）。測試：`aLegacyServerWithoutACursorIsPagedAndTheLocalRowsAreKept`、`aLastLiveRecordBelowTheFloorMakesTheCatchUp410AndNothingIsJudgedAbsent`。
4. **待確認與修剪（第 4 項）。** 不再於修剪之前清空 `sync3_unconfirmed`；修剪自己的交易（`PruneLog.finish` 的 `completeReconcile`）提交時才一併清空，中斷就保留；投影期間只有這次修剪的暫用墓碑（`sync3_prune` 裡的列，`isPruneTarget`）能通過待確認的略過。暫用墓碑的目標不在本機（`work_not_in_library`、單元未知）就收尾刪除；其他做不完的移除讓義務留下：`PruneLog.finish` 現在只有 `rollbacks == 0` 才完成義務（刪掉 `completeAfterRollback` 參數；先前正常收尾即使有回滾也會完成義務）。測試：`aPruneInterruptedBeforeAndDuringKeepsTheHoldsAndTheObligation`、`aRemovalWithNoLocalTargetIsClosedOutAndTheReconciliationCompletes`。
5. **重試時間（第 5 項）。** 延後（含不完整範圍）時 `scheduleAt(retryAt)`：服務在 `retryAt` 排一次同步，綁定排程當下的登入（generation 不同就不做），較晚的請求取代較早的；同 epoch 的 410（`request(fromGone)`）一律視為新工作，結束等待並重置退避。手動路徑結束時發布狀態；錯誤顯示在設定頁按鈕下方。測試：`aDeferralSchedulesACycleAtItsRetryTimeAndASameEpoch410WakesItAtOnce`。
6. **單調時鐘（第 6 項）。** `SyncV3Service`／`ShinsouComposition` 接受 `monotonicMillis`：Android 傳 `SystemClock.elapsedRealtime()`，iOS 傳 `clock_gettime_nsec_np(CLOCK_MONOTONIC)`（在 Darwin 上是 `mach_continuous_time`，睡眠也計）。桌面不傳：用 JVM 的 `System.nanoTime`，它在 Linux 與 macOS 上**不含**睡眠時間（Windows 含），已知限制：桌面睡眠超過寬限期後，行程內的重送判斷會低估經過時間。測試：`aMonotonicClockThatJumpsAcrossASleepStopsARepeatAndRequiresANewSignIn`（假時鐘跳過一分鐘）。
7. **登入（第 7 項）。** `deviceInfo()` 的結果（含實際送出的安裝 id）隨登入結果傳進 `completeSignIn`（Passkey 路徑用交接用的 `PasskeyDevice.installationId`），刪除共用的 `installation` 欄位。Android 舊來源：只有 `File.exists()` 為 false 的 `FileNotFoundException` 才是 Missing，其餘（含 permission denied 的 `FileNotFoundException`）與其他 IO 錯誤是 Unavailable。**沒有專屬測試**（既有的登入、Passkey、安裝紀錄測試涵蓋行為）。
8. **生命週期序號（第 8 項）。** `ShinsouComposition` 在呼叫 `sync.onBackground`／`onForeground` **之前**核對序號，服務（`acceptLifecycle`）只接受不比已見過的更舊的序號（同一個背景事件的 `prepareBackground` 與 `onBackground` 共用序號）。**沒有專屬測試。**
9. **過期清理（第 9 項）。** 提交之後的清理在 `NonCancellable` 內執行；每個鍵成功就結束它的重試迴圈（`any`），不再用 `return@repeat`。
10. **Linux（第 10 項）。** `ATOMIC_MOVE` 不支援時保留舊檔、丟 `IOException`（不可用），沒有非原子的退路；這次嘗試的暫存檔在 `finally` 刪除。探針：先把上層解析成真實路徑，再以 `createDirectory` 獨占建立最後一層（已存在就失敗，即使是空的）；macOS 的 `$probe_home/Library/Application Support/Shinsou` 與 Windows 的 `$userProfile\ShinsouXData` 在腳本裡都不會預先建立，上層目錄由程式建立。**CI 尚未實跑。**
11. **FakeSyncServer（第 11 項）。** 交接各端點的錯誤順序：建立先驗公開金鑰再 `e2ee_not_enabled`；交付與輪詢先解析路徑的 UUID（404）；交付接著驗 `sealed`（422），再判 `e2ee_not_enabled`。每次登入有自己的 session（同一個裝置列重新登入也換），游標綁 session。測試：`aCursorOfAnEarlierSessionOfTheSameDeviceIs400`、`theFakeServerJudgesTheHandoffEndpointsInTheOrderOfTheRealOne`。**假設**：真伺服器上「交付」判 `e2ee_not_enabled` 的位置我放在 `sealed` 驗證之後。

**第十七輪伺服器變更紀錄（2026-12-06，伺服器第十七輪高 1）。** 網頁改用不輪替的伺服器端工作階段（§11.17）。這偏離了本 ADR §2 與第九、十輪紀錄的前提，也就是「網頁沿用會輪替的 refresh token，靠冪等寬限與跨分頁鎖避免撤銷」：網頁不再有 refresh token，`passkey.md` §16 的寬限期只剩原生使用。App 沒有程式碼變更；原生 refresh 協定（§11.15）不變。

**第十五輪實作偏離紀錄（2026-12-06，依第十四輪複審）。**

1. **重送的時間（高 1）。** 取代第十三輪第 2 點的「行程內只用單調時鐘」：行程內的經過時間是 `max(單調經過, 牆鐘經過)`（牆鐘倒退不算，單調時鐘仍在計）；超過寬限（60 秒減安全邊際，再留一個請求的時間）就不重送，改為要求重新登入；重啟之後仍只看牆鐘（倒退則要求重新登入；**第十七輪取代**：重啟之後一律不重送、要求重新登入）。代價：行程內牆鐘大幅往前跳（使用者改時間）也會要求重新登入，這是明確的取捨。測試：`aFrozenMonotonicClockCannotHideAWallClockThatMovedPastTheGrace`（單調時鐘凍結、牆鐘前進一分鐘，只有一個 POST）。
2. **舊協定的 410（高 2）。** 已辨識為舊協定（沒有游標或沒有檢查點）時，沒有 epoch 的 410 是「範圍不完整」：保留本機列與義務，以退避重試，週期的 push 與投影照常進行。兩處配合：(a) 沒有 epoch 的 410 不算「新工作」（`request(..., wakes = gone.epoch != null)`），不會每個週期都結束退避、重拉整個帳號；(b) push 之後的增量拉取（`pushed > 0`）遇到 410 與第一次一樣交給 `handleGone`，不再讓已經推送成功的週期失敗。**未涵蓋**：這個週期裡「從別台來的新紀錄寫入書庫」（舊協定的完整拉取在第一頁之後就停了，增量拉取又被 410 擋住）；測試涵蓋「週期成功、本機不被修剪、上傳、退避」。測試：`aLegacyServers410WithoutAnEpochKeepsTheRowsAndTheCycleGoesOnToPushAndProject`。
3. **iOS 生命週期序號（中 3）。** `ShinsouComposition.noteLifecycle(foreground)` 在平台回呼當下取號，同一個鎖內更新前景旗標（`lifecycleInForeground`）；iOS 把號碼傳給 `onForeground(sequence)`／`onBackground(sequence)`，兩次 launch 的先後不再決定順序。Android、桌面沿用呼叫時才取號（行為不變）。**沒有專屬測試。**
4. **恢復登入的重新排程（中 4）。** `start()` 把持久化的 `retryAt` 重新排程；排程醒來時在 cycle lock 內重新驗證綁定（generation、`signed_in`、同一個 userId）。測試：`aRestartSchedulesThePersistedRetryTimeAgain`。
5. **修剪的實際結果（中 5）。** `ReconcileOps.prune` 與 `PruneLog.finish` 回傳是否真的完成；有移除被回滾就不回報完成（不記入 `completed`），保留義務與待確認的列，並寫 `incomplete_prune:<理由>` 的延後狀態（提示留著、同一個退避）。測試：`aPruneWithARolledBackRemovalIsNotReportedCompleteAndTheNoticeStays`。
6. **過期清理的等待上限（中 6）。** 桌面兩個檔案鎖（外掛與同步憑證）改為 `tryLock` 輪詢，最多等 10 秒，逾時是 `IOException`（不可用），不再無限等待；清理每個鍵的每次嘗試另有 15 秒的期限（`withTimeoutOrNull`）。**沒有專屬測試**（需要另一個行程持鎖）。
7. **FakeSyncServer（低 7）。** `e2ee_not_enabled` 只在建立交接時檢查（公開金鑰之後）；列出、交付、輪詢不檢查。
8. **推送被拒絕的紀錄。** 推送與暫存的結果本來就依請求的位置配對（`results[index]`），不看回顯的 kind／key；補了測試：`aRefusedRecordIsFoundByItsPositionEvenWhenTheAnswerEchoesGarbledKeys`（`rejected:invalid_record` 加上被改壞的回顯鍵）。

**第十六輪實作偏離紀錄（2026-12-06，依第十五輪複審）。**

1. **冷啟動順序（高 1）。** `start()` 在**同一把 cycle lock** 內依序做 `activateSession`、`e2ee.restore()`、排程持久化的 `retryAt`；週期與計時器的週期在 restore 完成之前進不來。測試：`anOverdueRetryTimeDoesNotLetACycleRunBeforeTheEncryptionStateIsRestored`（逾期的 `retryAt`、卡住 restore 讀金鑰，期間沒有任何請求）。
2. **不完整掃描的游標（高 2）。** 從游標 0 開始的增量拉取是整個帳號的掃描，不是延續：中途不寫游標，只在最後一頁之後才寫（`incrementalPages` 的 `scan`）。仍欠對帳的舊協定（延後狀態為 `incomplete_*`）的推送，`since` 改送 `0`（`SyncV3Context.pushSince`），不用可能低於 floor 的舊游標。**取捨**：在這種伺服器上，低於 floor 之後的頁面本來就拉不到（伺服器只能用 `since=0` 給第一頁），所以位於後頁的遠端紀錄仍然拉不到，這是舊伺服器的限制，不是游標的問題；測試涵蓋的是「兩輪推送都不被拒絕、不寫入低於 floor 的游標」。測試：`anIncompleteLegacyScanNeverWritesAStaleCursorAndThePushStillGoesThroughInTwoRounds`。
3. **時鐘校正（高 3）。** `rebaseClockIfAhead` 的拉取回呼回傳是否取得完整範圍：不完整就不建立下限、不重打時間戳，時鐘維持原樣（下個週期再試）。測試：`anIncompleteScanDoesNotEstablishTheClockFloorOrRestampEdits`。
4. **重試計時器（中 4）。** 計時器醒來啟動的週期脫離計時器的 Job（`scope.launch` 兄弟，不是子工作），所以重試又延後義務而取消舊計時器時，不會取消正在跑的週期；登入綁定的驗證與 `lockedCycle` 在**同一次持鎖**內（`runBoundCycle`）。測試：`aRetryCycleThatDefersAgainIsNotCancelledByItsOwnNewTimer`。**沒有專屬的「換帳號空窗」測試**（驗證與週期同鎖，沒有空窗可測）。
5. **iOS 生命週期副作用（中 5）。** 序號抽成 `LifecycleSequence`；前景與背景的每個副作用前都看序號（`ifCurrent`），跨掛起點再看一次，較舊的事件晚執行什麼都不做（包含 `prepareBackground` 與快照寫入）。測試：`LifecycleSequenceTest`（反轉執行順序的模型；`ShinsouComposition` 本身太重，沒有直接建構）。
6. **桌面憑證清理（中 6）。** 兩個桌面儲存的行程內鎖改為 `ReentrantLock.tryLock(逾時)`，檔案鎖本來就是輪詢；所有儲存呼叫改用 `runInterruptible`，協程取消會中斷等待（睡眠、檔案通道）；清理整批有 20 秒的總預算，每次嘗試 5 秒，剩下的交下次啟動。測試：`aCancelledWaitForALockedCredentialFileEndsAtOnceAndNotAfterTheLockWait`。**未涵蓋**：真的卡在作業系統層級的阻塞 I/O（無法中斷的讀寫）仍然只能靠總預算放手，但持有 authMutex 的時間因此有上限（約 20 秒）。
7. **傳輸邊界的期限（中 7）。** 重送的許可帶**兩個時鐘上的絕對期限**（`SendPermit`）；`requestOnce` 在交給傳輸之前再驗一次，過了就讓登入過期、不送出。測試：`aDeviceThatSleepsBetweenThePermitAndTheTransportDoesNotPresentTheOldTokenAfterItsGrace`（假時鐘，測試用的 `beforeTransportForTest` 在許可與傳輸之間讓裝置睡一分鐘）。
9. **解鎖後舊 epoch 金鑰的清除（偶發失敗的根因）。** `SyncV3E2eeSettleTest.aLateCommittedAnswerForAnOldChangeToNoneNeverTouchesTheKeyOfTheNewerEpoch` 偶發看到 `[1, 3]`：解鎖（`completeUnlock`）只存新 epoch 的金鑰，舊 epoch 的金鑰要等**下一次讀取帳號狀態**（`refreshLocked` 的 `tidyKeys`）才清；測試的斷言剛好和解鎖之後排隊的背景週期（它的第一步會讀狀態）賽跑。這是正式碼的缺口（不是只有測試的問題）：解鎖之後到下一次讀狀態之前，已結束 epoch 的金鑰會留著。修正：`completeUnlock` 存金鑰之後立刻 `removeActiveBelow`（§11.13.6：Unlocked@E 刪 epoch 小於 E 的，絕不刪大於 E 的）。與本輪的 `start()` 順序、計時器脫離 Job 無關（該測試不經過 `start()`）。證據：把背景週期擋掉（解鎖後立刻檢查，不經過任何讀狀態）時，修正前 40 次裡 40 次留有 epoch 1 的金鑰，修正後 60 次裡 0 次；確定性回歸測試 `unlockingAtANewerEpochRemovesTheOlderKeysAtOnceWithNoCycleInvolved`（暫停背景同步，解鎖後直接檢查）。
8. **附帶。** `SyncV3E2eeReviewThreeTest` 的一個斷言用 `"Big" in 推送內容` 判斷，加密內容的 base64 偶爾會碰巧含 `Big`（偶發失敗），改為比對作品雜湊。

**第十七輪實作偏離紀錄（2026-12-06，依第十六輪複審；App 側，與上方的「伺服器第十七輪」無關）。**

1. **從 0 開始的拉取（高 1）。** 取代第十六輪第 2 點的「掃描最後一頁後寫游標」：`pullAll` 在游標為 0 時一律走完整拉取（`fullWithRestarts`，沿用持久化的 `pull.full`），**游標只在追趕請求確認該位置可續拉（不回 410）之後才寫**（`finishPull`）。舊協定最後一頁的 `nextSince` 是最新存活列的 `seq`，不是伺服器承諾可續拉的位置（例：500 筆存活、floor 為 501，`since=500` 會回 410）；追趕請求回 410 ⇒ `PullUnsafe`：不寫游標、保留列與義務，下個週期再試（沿用既有的週期失敗退避與延後重試，沒有另加計時器）。`incrementalPages` 現在只處理游標大於 0 的情形。測試：`aLegacyLastPageNeverWritesACursorBelowTheFloorAndTheNextRoundStillPullsTheNewRecord`（floor 比最新列大 1，寫游標之後的那一輪仍拉得到新紀錄）、`aPullFromZeroOnAServerThatServesTheCatchUpWritesTheCursorOnlyAfterIt`。
2. **HLC 下限（高 2）。** 下限改從**原始回應**收集：每筆紀錄的欄位時鐘、`deleted`、`cleared` 都不需解密，打不開 ident、沒有對照表的盲化紀錄也算進去（`collectStatedClocks`）。若任何時鐘無法讀出（解析失敗、欄位沒有時鐘），記下 `ack_floor_untrusted`：下限視為不完整，`rebaseClockIfAhead` 不重打、不建立下限，時鐘與待送編輯維持原樣；完整拉取開始時清除再判斷。**代價**：帶著無法讀出的時鐘的伺服器紀錄，會讓這台裝置的時鐘校正一直停著，直到伺服器資料修好。測試：`aBlindedRecordThatCannotBeOpenedStillRaisesTheClockFloor`、`aRecordWhoseClockCannotBeReadLeavesTheFloorIncompleteAndTheClockAndEditsAlone`。
3. **重啟與傳輸邊界（高 3）。** 取代第十三輪第 2 點與第十七輪伺服器紀錄第 1 點中「重啟之後只看牆鐘」的部分：結果不明的 refresh 嘗試，**重啟之後一律不重送**，直接要求重新登入（`refresh_outcome_unknown`）；只有同一行程內、單調與牆鐘取較大者仍在寬限內才可重送（`repeatPermit`）。絕對期限另外帶到傳輸端：`SyncApi` 在 HTTP 用戶端送出管線的最後一個階段（`HttpSendPipeline.Monitoring`，引擎之前）再問一次 `sendGate`，過了就不交給引擎、讓登入過期。**限制**：引擎內部的排隊與連線時間（CIO、OkHttp、Darwin 自己的佇列）看不到，由 `REQUEST_TIMEOUT` 與寬限窗內保留的一個請求時間吸收。測試：`aDeadlinePassingAfterTheLastLookButBeforeTheEngineStopsTheRepeat`（在引擎之前的管線階段睡一分鐘）；三個舊測試改為新規則（`aRestartWithAnUnknownRefreshOutcomeNeverRepeatsTheOldTokenAndExpiresTheSessionAndKeepsTheLibrary`、`aCrashBetweenTheServerAnswerAndTheWriteKeepsTheAttemptAndTheRestartRequiresANewSignIn`、`afterARestartNoWallClockStepMakesARepeatWhateverTheClockSays`）。
4. **生命週期（中 4）。** 序號比較與前景旗標在**同一個臨界區**（`applyLifecycle`），較舊的背景事件不可能在較新的前景之後寫回背景；跨 dispatcher 或掛起點後（`startForegroundWork`、`flushBeforeBackground`）再驗一次序號（`lifecycleSuperseded`），已被取代的事件不再啟動週期。測試：`anOlderBackgroundEdgeArrivingLateNeverWritesBackgroundOverANewerForeground`、`edgesRacingOnManyThreadsEndInTheStateOfTheNewestSequence`（`SyncV3Service` 的真實入口，多執行緒打亂順序）。
5. **清理不佔登入鎖（中 5）。** `expireSession` 提交交易後立即釋放登入鎖，實體清理交給背景工作（`scheduleCleanup`，依序一批一批）；清理中的槽記在 `deadSlots`，新登入不寫入那個槽（`freeTarget`），也不在登入內刪舊槽，所以晚到的刪除不會刪到新登入的憑證；兩個槽都還欠清理時，登入以暫時性的 `secure_storage` 失敗，稍後再試。沒有完成的由下次啟動接手（`signed_in=0` 的狀態本來就持久）。測試：`aStuckCleanupOfAnExpiredSignInNeitherBlocksANewSignInNorDeletesItsCredentials`。**未涵蓋**：卡在作業系統層級、不可中斷的 `Files.move`：現在它只佔背景工作，不再佔登入鎖。
6. **到期計時器（中 6）。** 計時器的週期若暫時失敗（`Transient`）而同一個登入仍欠對帳，依失敗退避（`max(nextAutomaticAttemptAt, 現在 + 5 秒, 持久化的 retryAt)`）重新排程，在 cycle lock 內決定、鎖外排程（`runBoundCycle`）；既有的取消回歸測試改為等重新排程與週期結束後才斷言。測試：`aTimerCycleThatFailsTransientlyWhileTheReconciliationIsStillOwedSchedulesTheNextTry`。

**第十八輪設計變更紀錄（2026-12-06，App 第十八輪高 3）。** 原生 refresh 加上嘗試識別碼（§11.15.10、伺服器 `passkey.md` §16）。伺服器支援時（`refreshAttemptIds`），**取代第十七輪 App 第 3 點**：重啟之後，結果不明的嘗試以同一個識別碼重送，不再一律要求重新登入；晚到的重送回 `401 refresh_retry_expired`，不撤銷裝置。不支援時維持第十七輪的規則。錯誤碼沒有照協調者建議用 `reauth_required`，理由見 §11.15.10 的「偏離與理由」。

**第十八輪實作偏離紀錄（2026-12-06，依第十七輪複審）。**

1. **格式錯誤的時鐘（高 1）。** 合併前以 `WireRecord.withReadableClocks()` 丟掉時鐘讀不出的欄位、`deleted`、`cleared`：丟掉的不套用，本機狀態保留（與解不開的欄位同一條路，`keepUnreadable`），並把下限標為不可信。`LwwMerge.compare` 不再丟例外：讀不出的時鐘小於任何讀得出的，所以已寫入的壞值（舊版資料）不會讓 `promoteAll` 永遠失敗，下次編輯會用可讀的時鐘蓋過它。測試：`aMalformedClockFromTheServerIsNotAppliedAndTheLocalStateAndEditingStayUsable`（格式錯誤字串，不只缺欄位）、`aMalformedClockThatIsAlreadyStoredNeverMakesPromotionFailForGood`。
2. **下限的信任（高 2）。** 完整拉取開始時**不再**清除不可信旗標；本輪掃描是否讀到壞時鐘記在 meta `pull.scan.unreadable`，只有快照與追趕都成功、且沒有壞時鐘，才在 `finishPull` 的同一個交易恢復信任。中途失敗保持不可信。測試：`aFullPullThatStopsHalfWayLeavesTheFloorUntrustedAndTheEditsAloneUntilAFullScanReadsEveryClock`（從已建立下限的狀態開始，完整拉取第二頁注入中斷）、`aCompleteScanThatMeetsAnUnreadableClockDoesNotRestoreTheTrust`。
3. **拉取結果型別（中 4）。** `pullAll` 回 `PullOutcome`（`Complete`、`NoCheckpoint`、`Refused`）。舊伺服器追趕 410 為 `Refused`：義務保留並依退避延後（`incomplete_range`），週期照常推送，但最後以暫時失敗結束（不清退避、不算成功）。修正的回歸測試：`aLegacyServers410WithoutAnEpochKeepsTheRows...`、`anIncompleteLegacyScanNever...`、新增 `aCatchUpThatTheOldServerRefusesKeepsTheObligationAndTheCycleIsNotASuccess`（首批一頁讀完，斷言最後一頁之後的追趕請求收到 410）。
4. **第二次登入的清理（中 5）。** `replaceSession` 先檢查有沒有可寫入的槽（`freeTarget`，在任何安全儲存 I/O 之前），所有持鎖清理路徑在背景清理仍欠帳時略過（`InvalidatedCredentialsCleanup.owesAny`）。測試：`aSecondSignInWhileTheFirstExpiredSlotIsStillBeingRemovedNeitherHangsNorLosesCredentials`。
5. **計時器（中 6）。** `runBoundCycle` 在**同一次持鎖**內算時間並安裝計時器，不再釋鎖後才排程。測試：`theTimerThatIsScheduledAfterATransientFailureActuallyRunsAndCompletesTheObligation`（兩次排程之後，第二個計時器實際跑完義務）。**重構**：為了 detekt 的類別大小，舊版憑證的搬移抽到 `LegacySessionMigration.kt`，`cycleBody` 的拉取抽成 `pullJudgingGone`。**未做**：沒有單獨證明「舊排程覆蓋較新 retryAt」會失敗的反向測試（移除修正前後的差異只在極窄的時序）。
6. **排隊中的生命週期週期（低 7）。** 前景與背景的週期帶著序號進入佇列，取得週期鎖後再驗一次（`runCycleOutcome(wanted)`）。測試：`aForegroundCycleQueuedBehindAnotherIsNotRunWhenAnEdgeReplacedItMeanwhile`（檢查週期有沒有執行，不只最終旗標）。
7. **refresh 嘗試識別碼（§11.15.10）。** `refresh.attempt` 改為 v2 `{tokenHash, attemptId, sessionKey, firstSentWall, firstSentMono}`，首次送出前以單獨交易寫入，寫入失敗不送出；一個父 token 一個 32 bytes 識別碼，永不換新；`StoredSession.refreshAttemptIds` 隨權杖保存。伺服器宣告支援時，結果不明的嘗試在行程內與重啟後都以同一識別碼重送（有安裝密鑰的裝置帶密鑰，讀不到就不送，可重試）；`refresh_retry_expired` 以 `expireSession(unconfirmed = true)` 結束登入，裝置未撤銷，UI 用新字串 `SYNC_SESSION_UNCONFIRMED`（zh-TW、zh-CN、英文）。不支援時維持第十七輪規則（重啟後要求重新登入），識別碼照樣送出。**偏離**：沒有安裝密鑰雜湊的裝置（`refreshGraceSeconds` 為 0）不需要、也沒有密鑰可帶，所以只在寬限期大於 0 時才讀安裝密鑰。測試：`SyncV3RefreshAttemptTest`（§11.15.10 列的 9 個），三個第十七輪的舊測試與其他依寬限期的測試改為 `attemptIdsSupported = false`（舊伺服器）。
8. **FakeSyncServer。** `attemptIdsSupported`、`refreshAttemptIdsSeen`、`refreshCodes`、`deliverLate(afterMillis, index)`（把先前的 refresh 請求晚到重送）、`garbleClocksOf`／`omitClockOf`（只作用在拉取回應）、`raiseFloorBeyondNewest`。
9. **移除修正的驗證。** 暫時還原第 1（只丟壞時鐘的合併）、2（信任的恢復）、3（拒絕的追趕）、6（排隊週期的複驗）項，再單獨還原第 4 項（清理的槽所有權）各跑一次：對應測試都失敗，還原後恢復。第 5 項（計時器）未做，見上。

**第十九輪實作偏離紀錄（2026-12-06，依第十八輪複審）。**

1. **安裝密鑰（高 1，撤銷第十八輪第 7 點的偏離）。** 寬限期與安裝綁定無關：登入時帶了安裝（`signin.installation`），或這個 App 有安裝紀錄（`hasInstallation`），refresh 的首送與每次重送一律帶密鑰；讀不到就不送（可重試），不再以 `refreshGraceSeconds > 0` 判斷。沒有安裝紀錄的平台沒有密鑰可帶。`FakeSyncServer`：有密鑰雜湊的裝置，首次輪替要帶正確密鑰才記錄識別碼。測試：`aBoundDeviceOnAServerWithNoGraceSendsItsSecretAndALostAnswerDoesNotRevokeIt`。
2. **無法驗證的刪除狀態（高 2）。** `deleted` 或 `cleared` 的時鐘讀不出的紀錄**整筆不套用、不投影**（本機狀態不動），但它的鍵仍在 `seen`，對帳不會刪；本機沒有這筆而欄位時鐘有壞的紀錄也不套用（不顯示半筆）。取代第十八輪第 1 點「`deleted` 保留既有本機狀態」的做法。測試：`aTombstoneWithAGarbledClockNeverAddsALocalTitleToTheLibraryAndNeverDeletesIt`。
3. **續點的掃描證據（高 3）。** `pull.full` 升為 v3，內含 `unreadable`，與續點同一次寫入；v2 續點沒有證據，不解析，從 0 重掃。移除 meta `pull.scan.unreadable`。新掃描在收到第一頁之前不清旗標，只有完整完成且全程可讀才在 `finishPull` 的交易內恢復信任。測試：`aResumedPositionOfTheOldFormatIsRescannedFromZero...`。
4. **登入的槽（高 4）。** `SyncSessionTokens.withReservedSlot`：密碼登入、註冊與 Passkey 登入（含授權碼兌換）在聯絡伺服器**之前**取得並保留可寫槽，直到本機提交；沒有就直接回暫時失敗。同時只允許一個進行中的登入。測試：`aSecondSignInWithNoWritableSlotNeverReachesTheServerAndTheFirstSignInStillSyncs`。
5. **對帳的拒絕旗標（中 5）。** 週期開始先丟掉前輪的旗標，`beforeSync` 返回後才取走並併入本輪（之後照常推送），週期以暫時失敗結束。測試：`aCatchUpRefusedInsideTheReconciliationMakesTheCycleAFailedOne`（只有 `beforeSync` 內的對帳遇到 410）。
6. **429 與識別碼（中 6）。** 429 與 400／422 不再刪除 `refresh.attempt`：紀錄標為 `unprocessed` 並記 `notBefore`（牆鐘，重啟後有效），下一次送出是首送，沿用同一識別碼；退避期限內不送。測試：`aRateLimitedFirstRefreshKeepsItsIdentifierAndWaitsForTheBackOffAfterARestart`。
7. **移除修正的驗證。** 六項修正同時還原（密鑰規則、保留槽、unprocessed 記錄、removal 略過、v2 續點、旗標順序），`SyncV3NineteenthRoundTest` 的六個測試全部失敗；還原後恢復。

**第二十輪實作偏離紀錄（2026-12-07，依第十九輪複審）。**

1. **退避與「可能已輪替」分開（高 1、低 7）。** `refresh.attempt` 的 `notBefore`（牆鐘，重啟後有效）與 `unprocessed` 是兩個問題：429 與 400／422 都寫入明確的 `notBefore`（429 用 `Retry-After`，其餘 30 秒）；只有「這個嘗試從未有過結果不明的送出」，也就是這次呼叫的首送就收到拒絕，才標 `unprocessed`，下次可以當首送重來（沿用同一識別碼）。重送收到 429 只加 `notBefore`，原首送的時間與期限保留，重啟並跨過寬限後仍依原規則處理（舊伺服器要求重新登入、新伺服器帶同識別碼）。取代第十九輪第 6 點「429 一律標未處理」。測試：`anOldServersRotatedTokenIsNeverPresentedAgainAfterARestartPastTheGraceEvenAfterA429`、`aNewServersRotatedTokenIsRepeatedWithTheSameIdentifier...`、`aRefusedRefreshWaitsForItsBackOffAlsoAfterARestart...`。
2. **升級後的登入沒有綁定紀錄（高 2）。** `signin.installation` 現在明確記錄綁定（安裝 id）或「未綁定」（`-`）；沒有安裝的登入直接寫未綁定。升級前的登入（沒有這個 meta）在第一次 refresh 時一次決定：App 的安裝紀錄存在就綁定（含舊兩把鑰匙格式的遷移），不存在就寫未綁定。已知未綁定不帶密鑰正常 refresh；已知綁定才要求密鑰，讀不到不送。取代第十九輪第 1 點「只要配置了安裝儲存就要求密鑰」。測試：`anUpgradedSignInWithNoInstallationRecordRefreshesWithoutASecretAndKeepsItsCredentials`（正式平台的 `SyncInstallationStore`，空的）；舊的兩把鑰匙格式測試（遷移後仍帶同一把密鑰）照常通過。
3. **Passkey 的保留槽（中 3）。** `reserveSlot` 在 `api.instance()` 之前取得；實際執行提交的工作（`deps.scope.async`）擁有保留並在 `finally` 釋放，呼叫端被取消不會釋放。測試：`aCancelledPasskeyCallerDoesNotReleaseTheSlotWhileTheCommitIsStillRunning`（提交被週期鎖擋住時取消呼叫端，另一個登入立即被拒、不聯絡伺服器）。
4. **損毀時鐘：一個統一政策（中 4–6）。** 取代第十八、十九輪分散的略過邏輯（`withReadableClocks`、`mergeReadable`、`removalUnreadable`、`pull.scan.unreadable` 的逐欄丟棄）：任何紀錄只要有一個時鐘讀不出（欄位、`deleted`、`cleared`；拉取與推送回執都走 `ingest`；加密列在解密前以原始欄位時鐘判斷），整筆是「未驗證」：
   - 鍵進入持久化的集合（meta `sync.unverified`，上限 5000，記下是哪一次掃描遇到）；
   - 不套用、不投影（`withoutHeld` 也擋既有未投影的舊列，`releaseUnconfirmed` 不會被觸發），`unapplied` 旗標保留；
   - 仍記入 `seen`，並加進 `prune`／`holdUnseen`／`keepUnseen` 的保護集合，對帳不會刪；
   - 該鍵的待送編輯保留，但本輪不推送（`SyncPusher` 每輪過濾），所以回執讀不出不會讓週期原地打轉，其他紀錄照常；
   - 該鍵再出現可讀版本就移出；完整且信任的掃描結束時，本輪沒再遇到的鍵也移出（`pull.scan.id`）；
   - UI：`SyncUiState.unverifiedCount` 與字串 `SYNC_UNVERIFIED_ITEMS`（zh-TW、zh-CN、英文）。
   無法命名的盲化紀錄（沒有對照表）沿用既有的「略過未辨識」路徑，存活者記 `UNIDENTIFIED_LIVE`。測試：`anUnappliedLiveRowIsNotProjectedWhileItsTombstoneCannotBeVerified...`、`aPushReceiptWithAnUnreadableClockDoesNotHoldTheCycleInALoopAndOthersGoOn`、`anEncryptedNewRecordWithAnUnreadableFieldClockIsNotProjectedHalfWay`；第十八、十九輪的對應測試仍通過。
5. **逐項移除修正的對照。** 一次還原一項（第 1：definite 一律為真；第 2：舊的「配置了就要密鑰」；第 3：Passkey 不交接保留；第 4：`withoutHeld` 不過濾、推送不過濾、`clocksReadable` 恆為真各一次；第 7：`notBefore` 寫 0），每次只有對應的測試失敗，還原後恢復。
6. **FakeSyncServer。** `invalidRefreshes`（422）、`damageReceipts`（推送回執的時鐘也損毀）、`garbleClocksOf` 支援 `*`（該種類所有紀錄）。

**第二十一輪實作偏離紀錄（2026-12-07，依第二十輪複審；本輪只修三項，其餘中度項目列入追蹤清單，未動）。**

1. **綁定狀態「未知」（高 1）。** 取代第二十輪第 2 點的「首次 refresh 時依目前有沒有安裝紀錄一次決定並寫入」：升級前就存在、沒有 `signin.installation` 的工作階段，綁定狀態是**未知**，不猜也不寫入。未知時：App 有安裝密鑰就帶上送出，沒有就不帶；不因缺少安裝紀錄而清除憑證；結果不明的嘗試**一律不重送**（行程內外都一樣，因為伺服器可能沒記下識別碼），改要求重新登入（`refresh_outcome_unknown`，裝置未撤銷）。重新登入以登入當下的真實綁定寫入 `signin.installation`（安裝 id 或 `-`）。已知綁定仍要求密鑰、讀不到不送；已知未綁定不帶密鑰。移除 `legacyInstallationId` 回呼。測試：`anUnknownBindingWithALostSecretAndALostAnswerIsNotRepeatedNorRevokedAndAsksForANewSignIn`、`anUnboundOldSignInKeepsItsCredentialsWhenAnInstallationRecordAppearsAndIsLostAgain`；第二十輪的未綁定升級測試與第十三輪的兩把鑰匙測試改為「未知狀態、沒有安裝紀錄也不清憑證、不產生新密鑰」。
2. **時鐘欄位容錯解碼（中 6）。** `WireDeleted.clock`、`WireRecord.cleared` 與 `clocks` 的值用寬鬆序列化器：缺漏或不是字串都讀成 `""`（讀不出的時鐘），該筆交給第二十輪的「未驗證」流程，整頁不再 `bad_response`，同頁其他紀錄照常套用。**未涵蓋**：`deleted.value` 缺漏或型別錯誤、`clocks` 本身不是物件，仍會讓該頁解碼失敗。測試：`aTombstoneWithAMissingOrMistypedClockLeavesTheRestOfThePageApplied`。
3. **兌換授權碼由 service 的工作負責（中 7）。** 取代第二十輪第 3 點的移交時機：從送出兌換請求起，保留的槽、一次性私鑰與提交所需資料都由 service scope 的工作持有（`exchangeAndCommit`）；呼叫端只等兌換回應，被取消不會中斷它，工作自己在 `finally` 釋放槽並清掉私鑰與 K_prf。兌換前就失敗（瀏覽器取消、instance 不允許）由呼叫端釋放。測試：`aCallerCancelledWhileTheExchangeAnswerIsOnItsWayStillGetsTheSignInCommitted`（伺服器已完成兌換、回應被擋時取消呼叫端，憑證仍被提交）。
4. **逐項移除修正的對照（一次一項，每次只有對應的測試失敗，還原後恢復）。** 第 1 項：不拒絕未知綁定的重送（`bindingUnknown` 條件關掉）、以及改回「有密鑰就當已綁定」各一次；第 2 項：clock 欄位改回必填；第 3 項：兌換改在呼叫端執行、回應後才移交。

**第二十二輪實作偏離紀錄（2026-12-07）。** Passkey 登入 `signIn()` 保留槽之後，初始化密碼學程式庫與建立一次性金鑰也放進 `try/finally`：移交 service 工作之前的任何失敗或取消，都釋放保留的槽並清掉已建立的私鑰（以前這兩步在 `try` 之外，期間失敗會讓槽永不釋放，之後所有登入都回報進行中直到重啟）。測試：`aFailureOrCancellationBeforeTheKeysExistReleasesTheSlotAndALaterPasskeySignInWorks`（測試掛鉤 `beforeKeysForTest` 讓該步驟丟錯、再讓它等待並取消呼叫端，之後登入成功）。移除修正（把這兩步移回 `try` 之前）後該測試失敗。

### 11.13 轉換的持久化與身分綁定（第六輪複審後的結構性修正，2026-11-28）

第六輪 App 複審的高嚴重度問題有同一個根因：修剪、同意、帳本、重設確認等狀態**只在記憶體**，或**沒有綁定完整身分**，所以一中斷（App 被結束、回應延遲、離線）或換帳號就出錯。本節把這些狀態全部改成持久化、綁定身分的日誌，並規定每一步在哪裡取得身分、何時重驗、不符時怎麼處置。本節取代 §11.5 的持久化格式、§11.6 的 `E2eeKeyStore` 介面，以及 §11.12 第 1、2、4、6、15、16 點中被標為「第六輪修訂」的部分。

不在本節範圍、由實作者直接修正（本設計不得與之衝突，也確實不衝突）：

- **H2**：投影移動書分類時要檢查相關的待提升欄位。本節的修剪（§11.13.5）仍在修剪前呼叫 `promote()`，並把投影當成黑盒（只看它寫回的 `unapplied`／`pendingReason`），H2 的修正只會讓更多紀錄被判定為「投影未完成」而回滾，方向一致。
- **H6**：Passkey 交接固定 URL 與 generation，`replaceSession` 持久化失敗時回滾。可以直接使用本節的 `SyncBinding`，但不要求。
  **第七輪修訂**：H6 的回滾做法被 §11.14.1 取代（單一提交點、不回滾）。
- **M12**：二分上傳的請求預算。本節的省略意圖（§11.13.3）在每個**頂層**批次上傳之前寫入，二分出的子請求沿用同一批意圖，逐筆結果照常落帳，與預算的計算互不影響。

#### 11.13.1 身分綁定：`SyncBinding`

```kotlin
// feature-sync/.../sync/v3/SyncBinding.kt（新檔）
internal data class SyncBinding(
    val serverUrl: String,   // META_SERVER_URL
    val userId: String,      // META_USER_ID
    val deviceId: String,    // META_DEVICE_ID（伺服器的裝置列；轉換綁定建立者裝置）
    val generation: Long,    // SyncSessionTokens.currentGeneration（行程內計數，不持久化）
    val transitionId: String? = null,
) {
    fun forTransition(id: String): SyncBinding = copy(transitionId = id)
    /** 帳號部分（持久化進日誌的欄位）。 */
    val account: Triple<String, String, String> get() = Triple(serverUrl, userId, deviceId)
}
internal class BindingLostException : Exception()   // 只在內部流動，不給 UI
```

為什麼多一個 `deviceId`：伺服器的轉換只允許建立者裝置上傳與提交（§10.3.6）。同一帳號在同一台裝置重新登入時，伺服器的 `claimDevice` 保留同一個裝置列（`deviceId` 不變），轉換可以繼續；登出後再登入會刪掉舊裝置列，轉換跟著被刪（`on delete cascade`），日誌就成了孤兒，要走 §11.13.8 判定。`generation` 是行程內計數（重啟歸零），所以**持久化的列只存帳號部分**（`serverUrl, userId, deviceId`），執行中的工作另外帶 `generation`。

**第七輪修訂**：這段對伺服器的描述不正確。真實伺服器在密碼登入與 Passkey 兌換時，沒有 `installationId` 就一律新建裝置列，所以「同帳號同裝置重新登入保留裝置列」只在 App 帶上 `installationId`、而且沒有登出（裝置也沒被刪除）時成立（§11.14.6）。日誌的 `device_id` 改稱**原擁有者**，永遠不改寫（唯一的例外是鎖內重送開始成功時）。`SyncBinding` 新增 `ownerDeviceId` 與 `sessionKey`：session 部分與日誌部分分開比對，`ownsTransition` 決定能否上傳與提交（§11.14.6、§11.14.7）。

**規則：**

1. **取得**：只有三個地方產生 Binding，而且都在**同步週期鎖內**讀 store meta 與 `tokens.currentGeneration`：
   - `prepareTransition`（草稿，`TransitionPlan.binding`）；
   - `resume()`／`abort()`／`resolve()` 開頭從日誌載入轉換時（帳號部分取自日誌列，`generation` 取當下值，並驗證日誌列的帳號部分等於目前登入）；
   - `prepareReset()`（§11.13.7）。
   之後整個工作（含重送、二分上傳、404 判定、收尾）都沿用這一個 Binding，**任何地方都不得再讀 `context.baseUrl`、`META_USER_ID` 或 `currentGeneration` 來組新的身分**。請求一律用 `binding.serverUrl` 與 `tokens.authed(binding.generation)`。
2. **重驗**：`SyncBinding.verify(context, tokens, journal)`：`tokens.currentGeneration == generation`、store meta 的 `(url, user, device)` 等於 Binding，且（有 `transitionId` 時）日誌裡有這個 id 而且不是 `done`。不符丟 `BindingLostException`。
3. **何時重驗**（見下表）：每個回應回來之後；每次改本機狀態之前，且改狀態的步驟必須在**週期鎖內**，或是在一個以 `EXISTS(open journal row)` 為條件的 SQLite 交易內（暫存期間的帳本寫入不持鎖，見表）。換帳號（`completeSignIn` 的 `clearAll`）也持有週期鎖並在交易內清表，所以「核對後才寫」不會和清除交錯。
4. **不符的處置**：什麼都不寫、不發布狀態、不清理任何東西；記憶體裡的階段只在「這個 Binding 仍是 Runner 目前的工作」時改成 `Aborted(SignedOut)`。同帳號重新登入（generation 變了、帳號部分相同）時，日誌原封不動，下一次 `resume()` 以新 generation 接續。
5. **清理一律以 generation＋transitionId 限定**：`TransitionJournal.discard(binding)` 只刪 `id = binding.transitionId` 的日誌列與它的同意、意圖；`E2eeKeyStore.discardPending(url, user, id)` 只刪那一把 pending。不存在「清掉這個帳號的轉換 meta」這種操作（取代 `clearMeta()`）。

| 步驟（會改本機狀態） | Binding 從哪裡來 | 重驗時機與位置 | 不符時 |
|---|---|---|---|
| `startTransition`：存 pending 金鑰、寫日誌 `starting` | 草稿的 `plan.binding` | 週期鎖內 `verify`，另外比對 `runtime` 的 `encryption/epoch == plan.from/fromEpoch` | `EpochConflictException`，不存金鑰、不送請求 |
| `POST /transitions` 的結果寫 `stage` | 同上＋id | 回應後 `verify`；寫入用 `journal.update(binding)`（交易內 EXISTS） | 丟棄回應 |
| 暫存：寫省略意圖、逐批結果、`full_pass` | `run.binding` | 每個請求前後比對 generation；寫入在交易內 EXISTS open row | 停止工作，不寫 |
| `resolve(omit=true)`：寫同意 | NeedsDecision 當時的 `run.binding`（`Decision` 物件攜帶） | `journal.writeConsents(binding)`（交易內 EXISTS） | `E2eeStateException("The encryption change is gone")` |
| 提交（`POST …/commit`） | `run.binding` | 週期鎖內 `verify`＋日誌 `stage == committing` | `SignedOut` |
| 收尾：`committed` 標記、只留本機列、金鑰提升與清理、`META_ENC*`、發布狀態 | 提交回應、`GET /transitions/{id}`、404 判定帶來的 Binding | 週期鎖內 `verify`，鎖內**重新讀 `GET /me/e2ee`**（綁 `binding.generation`），回應後再 `verify` | 忽略（`Ignored`），不寫任何東西 |
| 中止：送 `DELETE`、本機 `discard` | 日誌列＋當下 generation | `DELETE` 的回應後，鎖內 `verify` 才 `discard` | 不刪 |
| `refreshLocked` 的對帳（`settleFromStatusLocked`） | 讀取時的 generation＋日誌列 | 已在鎖內；回應後 `verify` | 丟棄讀到的狀態 |
| 重設 | `E2eeResetConfirmation.binding` | 週期鎖內 `verify` | `E2eeResetConfirmationStaleException` |
| `rebaseToEpoch`、修剪、同步列、applied epoch、未判定區間 | 週期本身（`gate`＋generation） | 已在鎖內；換帳號需要同一把鎖，所以鎖內不會變 | — |

**第七輪修訂**（本表）：

- **提交**：拆成鎖外的 A 段與鎖內的 B 段（≤ 45 秒）；`committing` 只在 B 段寫入，200 先 `markCommitted`（§11.14.8、§11.14.2）。
- **中止與丟棄**：在鎖內以 `discardLocked` 核對並寫入，限定 generation 與允許的階段（§11.14.7）。
- **404 判定後的重送**：在同一把鎖內 `resendLocked`。
- **Passkey 與 PRF 的寫入**：在鎖內核對 Binding（§11.14.1）。
- **`rebaseToEpoch`**：改為持久的對帳義務（§11.14.3）。

#### 11.13.2 轉換日誌的資料表（`SyncV3Schema` format 3）

取代 meta `e2ee.transition`。全部表放進 `SyncV3.sq`（建立步驟，`IF NOT EXISTS`），並由 format 3 的升級步驟建立；`SyncV3Store.clearAll()` 一併清空。

```sql
-- 這台裝置發起的轉換（一個帳號最多一筆未結束的；done 的列保留到 UI 看過結果）
CREATE TABLE IF NOT EXISTS sync3_e2ee_transition(
  id TEXT NOT NULL PRIMARY KEY,
  server_url TEXT NOT NULL, user_id TEXT NOT NULL, device_id TEXT NOT NULL,
  from_mode TEXT NOT NULL, to_mode TEXT NOT NULL,
  from_epoch INTEGER NOT NULL, to_epoch INTEGER NOT NULL,
  keyring_json TEXT,                    -- 開始時送出的 keyring 草稿（同 id 重送用）；to=none 時為 NULL
  pending_key INTEGER NOT NULL,         -- 1：E2eeKeyStore 有 "<url>|<user>|pending|<id>"（pending AMK 的參照）；to=none 時為 0
  stage TEXT NOT NULL,                  -- starting|staging|needs_decision|committing|aborting|committed|rebasing|done
  abort_requested INTEGER NOT NULL DEFAULT 0,
  full_pass INTEGER NOT NULL DEFAULT 0, -- 1：下一輪暫存用 pending=false（省略數不符）
  result_json TEXT,                     -- committed 之後：keyringVersion、lastResetEpoch、seq（WireTransitionResult）
  outcome TEXT,                         -- done 時：finalized|superseded|aborted:<E2eeAbortReason>
  summary_json TEXT,                    -- done 時：E2eeTransitionSummary
  created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
) WITHOUT ROWID;
CREATE UNIQUE INDEX IF NOT EXISTS sync3_e2ee_transition_open
  ON sync3_e2ee_transition(server_url, user_id) WHERE stage <> 'done';

-- 使用者的同意（§11.13.3）：綁 (轉換, kind, 來源鍵, 來源 seq, 範圍)
CREATE TABLE IF NOT EXISTS sync3_e2ee_consent(
  transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, source_seq INTEGER NOT NULL,
  scope TEXT NOT NULL,                  -- whole|fields
  fields_json TEXT NOT NULL,            -- 排序後的 JSON 字串陣列；whole 為 "[]"
  reason TEXT NOT NULL,                 -- E2eeRejectionReason（＋伺服器代碼，例如 "TooLarge:too_large"）
  local_key TEXT, decided_at INTEGER NOT NULL,
  PRIMARY KEY(transition_id, kind, key, source_seq)
) WITHOUT ROWID;

-- 省略的意圖與帳本（每筆來源紀錄最多一列：它「最近一次送出」的樣子）
CREATE TABLE IF NOT EXISTS sync3_e2ee_omission(
  transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, source_seq INTEGER NOT NULL,
  scope TEXT NOT NULL,                  -- whole|fields|none（none 只會是 intent：以「不省略」重送原本有省略的紀錄）
  fields_json TEXT NOT NULL,
  auto INTEGER NOT NULL DEFAULT 0,      -- D7 自動省略的盲化墓碑
  local_key TEXT,
  status TEXT NOT NULL,                 -- intent（上傳前寫入）|confirmed（伺服器回 staged/omitted 後）
  updated_at INTEGER NOT NULL,
  PRIMARY KEY(transition_id, kind, key)
) WITHOUT ROWID;

-- 只留本機的紀錄（§11.13.4）：跨對帳持久，修剪一律略過
CREATE TABLE IF NOT EXISTS sync3_local_only(
  kind TEXT NOT NULL, key TEXT NOT NULL,       -- 本機標準鍵
  transition_id TEXT NOT NULL, epoch INTEGER NOT NULL,
  reason TEXT NOT NULL, since INTEGER NOT NULL,
  PRIMARY KEY(kind, key)
) WITHOUT ROWID;

-- 進行中的修剪（§11.13.5）：修剪候選與它的原始紀錄
CREATE TABLE IF NOT EXISTS sync3_prune(
  run_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL,
  original_json TEXT NOT NULL,          -- 完整 StoredRecord（含欄位、時鐘、dirty、unapplied、pendingReason）
  tomb_clock TEXT NOT NULL,             -- 暫用墓碑的時鐘
  PRIMARY KEY(kind, key)
) WITHOUT ROWID;
```

新的 meta 鍵：

| 鍵 | 內容 | 寫入／清除 |
|---|---|---|
| `prune.run` | `{runId, serverUrl, userId, epoch, change, startedAt}` | 修剪第一階段的同一個交易寫入；完成或回滾的同一個交易清除 |
| `e2ee.unverified` | `{serverUrl, userId, appliedFrom, epoch, since}` | §11.13.9 |
| （移除）`e2ee.transition` | — | 升級步驟轉入日誌後刪除 |

**跨儲存的寫入順序**（安全儲存與 SQLite 無法同一個交易）：

1. 開始：`savePending(id)` → 插入日誌列 `starting`（`pending_key=1`）→ 送 `POST`。兩者之間被中斷只會留下**沒有日誌的 pending 金鑰**，它一定沒被送出過；`E2eeManager.restore()` 與 `refreshLocked` 的孤兒清理刪掉它（日誌裡沒有 id、或 id 的列是 `done`）。例外：孤兒 pending 的 `check` 剛好等於帳號目前 keyring 的 `check`（只可能是舊版留下的），照 §11.13.8 的規則採用，不刪。
2. 收尾：日誌 `committed`（SQLite）→ `adoptPending(id)`（安全儲存）→ 一個交易寫 `META_ENC*` 與 `stage=rebasing` → 發布狀態 → `rebaseToEpoch` → `stage=done`。任何一步之後中斷，重啟時依 `stage` 從下一步接續（§11.13.10）；`adoptPending` 重做時回傳「已經沒有 pending，但 `toEpoch` 的使用中金鑰在而且 `check` 相符」視為已完成。

**第七輪修訂**：

- **第 1 點**：「孤兒清理在 `restore()` 執行」作廢。啟動時不刪任何 pending，孤兒只在讀到同帳號的權威狀態之後處理（§11.14.5）。
- **第 2 點**：改為「提交回 200 ⇒ 鎖內先 `committed`（建立只留本機列）⇒ 鎖內讀 `GET /me/e2ee` ⇒ `adoptPending` ⇒ …」；`rebasing → done` 與 `sync.reconcile` 義務的清除在同一個交易內（§11.14.2、§11.14.3）。
- **新的跨儲存組合**：登入權杖（§11.14.1）與書庫快照（§11.14.4）也各有自己的提交點。新的表與 meta 見 §11.14.9（format 4）。

#### 11.13.3 同意、省略意圖與帳本（H1、M7）

**型別化的範圍**：

```kotlin
internal sealed interface OmissionScope {
    data object Whole : OmissionScope
    data class Fields(val names: Set<String>) : OmissionScope   // 非空；序列化時排序（commonMain 沒有 SortedSet）
}
```

**`StagedRecordBuilder` 一次回報全部問題**，不再在 `consent=false` 與 `consent=true` 之間產生不同的判斷：

```kotlin
fun build(source: WireRecord, consent: OmissionScope?): StagedBuild
sealed interface StagedBuild {
    class Ready(record, works, localKey)                         // 不需要省略
    class ReadyOmittingFields(record, works, fields, localKey)  // consent == Fields(恰好這些)
    class Omitted(record, auto: Boolean, localKey)              // consent == Whole，或 D7 自動省略
    class NeedsConsent(item: E2eeRejectedItem, required: OmissionScope)
}
```

演算法：先算出這筆的「必要範圍」`R`：

- 有任何**整筆層級**的問題（盲化來源認不出標準鍵、`ident` 明文超過上限、離開盲化時作品描述不合法）⇒ `R = Whole`，原因列出全部（`E2eeRejectedItem.reason` 取最嚴重的，`detail` 帶所有代碼）；
- 否則只有解不開／沒有時鐘／保留名稱的欄位 ⇒ `R = Fields(那些欄位)`；
- 都沒有 ⇒ `R = null`。

然後：`R == null` ⇒ `Ready`；`consent == Whole` ⇒ `Omitted`（使用者對這個來源版本同意整筆省略，即使現在只需要省略欄位也照他看過的做，不會更少也不會更多）；`consent == R`（`Fields` 集合完全相同）⇒ `ReadyOmittingFields`；其他 ⇒ `NeedsConsent(R)`。**同意不會被擴大**：`Fields` 同意永遠不會產生 `Omitted`，帳本也不會把它記成整筆（H1）。伺服器的逐筆 `rejected:*` 一律 `R = Whole`，存成 `reason` 帶伺服器代碼的整筆同意項目。

**同意的持久化**：`resolve(omit = true)` 在呼叫 `drive` **之前**，以一個交易把 `Decision` 裡每一項寫進 `sync3_e2ee_consent`（`transition_id, kind, key, source_seq, scope, fields_json, reason, local_key`），日誌 `stage` 從 `needs_decision` 改回 `staging`。之後每一次工作（含重啟後）開頭載入該轉換的全部同意，`prepare()` 以 `(kind, key, source.seq)` 查表。來源 `seq` 變了的舊同意不適用（不刪，收尾時一併清除），重新詢問。

**省略意圖（上傳前寫入）與逐批結果**：

1. 每個頂層批次上傳**之前**，一個交易寫入這批中每一筆的意圖列（`status=intent`）：
   - 這筆要省略（`Omitted`／`ReadyOmittingFields`／自動省略）⇒ 對應的 `scope`；
   - 這筆不省略，但表裡已有它的列（之前省略過）⇒ `scope=none`；
   - 其他不寫。
2. 回應回來後，一個交易依逐筆結果更新：
   - `staged`／`omitted` ⇒ `scope != none` 的改成 `confirmed`；`scope=none` 的刪除；
   - `stale`／`source_missing` ⇒ 刪除這筆的意圖（下一輪以新的 `seq` 重做）；
   - `rejected:*` ⇒ 刪除意圖，項目進 `run.rejected`（等待整筆同意）。
3. 請求本身失敗（網路、5xx）而結果不明 ⇒ 意圖留著。**帳本**就是 `status=confirmed` 的列：`omitted = count(scope='whole')`、`omittedFields = sum(json_array_length(fields_json)) where scope='fields'`。

**未決的意圖**：工作開頭（含重啟）若日誌有 `status=intent` 的列，先跑 `TransitionStager.settleIntents(run)`：以 `pending=false` 從頭翻一遍來源，**只處理鍵在意圖裡的那幾筆**（用已存的同意重建、重傳，冪等），結果照第 2 點落帳；翻完仍未決的（來源已不存在）刪除。完成後才跑一般的 `pending=true` 迴圈。這樣不必為了少數未決項目重傳整個暫存區。

**提交前核算**：週期鎖內，日誌不能有任何 `intent` 列（有就先 `settleIntents`）；以帳本的數字比對伺服器 `progress.omitted/omittedFields`，不符時設 `full_pass=1`（持久）並消耗一輪額度，下一輪 `pending=false` 全部重做（同意已持久，**不會重問**已經同意過的項目）。

**M7 的情境**（同意 A、B；A 暫存成功、B 上傳前中斷）：A 是 `confirmed`、A 與 B 的同意都在表裡。重啟後 `pending=true` 只回 B，B 的同意相符直接送出；即使之後因省略數不符而全掃，A 的同意也還在，不會再問。沒有任何一個停在 NeedsDecision 的時間點在帳本寫入之前，因為帳本是逐批寫的，不是在 Committing 時才一次寫入。

#### 11.13.4 只留本機的紀錄（M10）

**建立**：收尾（§11.13.6 的 `committed` 交易）時，從帳本取 `status=confirmed、scope=whole、auto=0、local_key IS NOT NULL` 的列，插入 `sync3_local_only(kind, local_key, transition_id, to_epoch, reason)`（已有同鍵的列就更新為這次的轉換）。只有「無法確定轉換有沒有提交」的情況（§11.13.8 的「被取代」）也照樣建立：保守的列不會造成資料遺失，因為下面的「伺服器又有它」會自動解除。

**誰要尊重它**：

- **修剪**（`SyncPuller.prune`）：`sync3_local_only` 的鍵一律視為「伺服器有」，不成為候選；種類關閉而直接刪除的分支也略過它們。適用於所有原因的修剪：提交後對帳、epoch 相同的 410、之後的任何轉換。
- **一般推送**：不需要特別處理。不變式是「有只留本機列的紀錄沒有 dirty」，所以它不會被推送；一旦變髒就會先被解除（見下）。
- **投影**：不受影響（它在本機是正常的紀錄）。

**解除時機**（每一項都在寫入 sync3_record 的同一個交易內刪除列）：

1. **本機修改**：`SyncPromoter.promoteInto` 把修改提升到這筆紀錄時，若它在 `sync3_local_only`，先把整筆標髒（所有欄位與刪除暫存器，等同 `markAllRecordsDirty` 只作用於這一筆，新增 `SyncV3Store.markRecordDirty(kind, key)`）再刪列，讓一般推送送出完整的紀錄。超過上限或作品描述不合法時，伺服器回拒絕，沿用現有的停放機制（UI 顯示被拒絕的筆數）。本機刪除（墓碑）也走這條路，推一個伺服器沒有的墓碑無害。
2. **伺服器又有它**：`SyncPuller.ingest` 寫入同 `(kind, 標準鍵)` 的伺服器紀錄時刪列，之後照一般合併。
3. **重設**：`EpochChange.Reset` 的 `markAllRecordsDirty` 同一個交易清空整張表（全部會被重推）。
4. **登出、換帳號**：`clearAll`。

`E2eeTransitionRunner.keepFor` 移除；`SyncPuller.resync(keep, …)` 的 `keep` 參數移除，改為在 `prune` 內讀表。

#### 11.13.5 可恢復的兩階段修剪（H3）

取代 `SyncPuller.prune` 的記憶體 `pruned` map。

```
prune(seen):
  promote()                                   // 既有（H2 的修正也在這之前生效）
  runId = uuid
  store.transaction {                         // 第一階段（原子）
    meta prune.run = {runId, url, user, gate.epoch, change, now}
    for 候選（未見、非 dirty、非 local_only）:
      種類開啟：insert sync3_prune(runId, kind, key, original_json = 完整 StoredRecord, tomb_clock = tick)
                saveRecord(暫用墓碑：deleted(true, tick, dirty=false), unapplied=true, pendingReason=null)
      種類關閉：deleteRecord（不需要投影，不進 sync3_prune）
  }
  projectUnapplied()                          // 投影（applyUnapplied 的內部版本，不再呼叫 recoverPrune）
  finishPrune(runId)                          // 第二階段

finishPrune(runId) = store.transaction {
  for row in sync3_prune where run_id = runId:
    now = loadRecord(kind, key)
    if (now != null && !now.unapplied && !now.state.hasDirty() && now.state.deleted?.clock == row.tombClock && now.state.deleted.value)
        deleteRecord(kind, key)                                 // 已投影：往前完成
    else
        saveRecord(original.copy(unapplied = true, pendingReason = null) 疊上 now 的 dirty 欄位與刪除暫存器)  // 回滾
  delete from sync3_prune where run_id = runId
  meta prune.run = null
}

recoverPrune() = meta prune.run 存在 → finishPrune(那個 runId)
```

**恢復的時機**：`recoverPrune()` 必須在任何讀寫 `sync3_record` 的週期入口**之前**執行，入口包括：`cycleBody` 的第一行（早於 `promoteAll`、`beforeSync`、pull 與 push）、`SyncPuller.resync()` 的第一行（所以 `rebaseToEpoch` 從收尾或重設路徑進來也先恢復）、`SyncPuller.applyUnapplied()`（公開入口，`retryPendingRemote`、`SyncPendingAccepts` 會呼叫）、`SyncPuller.pullAll()`、`SyncPusher.pushAll()`。每次只是一次 meta 讀取，代價可忽略。恢復與修剪都持有週期鎖。

**一致性邊界**：

- `sync3_record` 與 `sync3_prune`、`prune.run` 在同一個 SQLite 交易內改變，所以「暫用墓碑存在」⇔「原始紀錄在 `sync3_prune`」恆成立。
- 書庫快照（`repository`）與同步表不在同一個交易：投影一個 chunk 是「換快照」→「`setApplied` 交易」。在兩者之間被結束時，書庫已經移除、紀錄卻仍是 `unapplied=1`，恢復時走**回滾**，而還原的紀錄一律 `unapplied=true`，下一次投影會把它重新投影回書庫（收藏、分類、閱讀進度回來）。所以最壞情況是「暫時消失、下一個週期回來」，不會遺失，也不會被觀察者當成本機刪除推送。
  **第七輪修訂**：這一點不成立，有兩種情況會出錯。換快照只是排入背景寫入：SQLite 先落盤、快照沒寫，收藏會遺失；快照先落盤、`setApplied` 沒提交，回滾無法補回 `applyHistoryRemoval` 移掉的其他歷史。改為「意圖 → 帶標記的快照 → `flushPersistence` → 提交」，以磁碟上的標記決定往前完成。第二階段的規則也改寫：投影已落盤就不回滾；之後的本機修改保留為墓碑加上髒欄位（§11.14.4）。
- 已投影且已記錄（`unapplied=0`）的移除往前完成（刪同步列）：它在當時是合法的對帳結果，書庫也已一致。
- 恢復在 `rebaseToEpoch` 之前，所以「離線期間帳號遭重設」時，`markAllRecordsDirty` 看到的是還原後的原始紀錄，不會把遺留的暫用墓碑當成本機刪除重推（H3 的第二種後果）。
- 未判定區間（§11.13.9）存在時一律不修剪，所以修剪的前提（伺服器的資料是忠實轉寫）永遠成立。

測試用掛鉤：`SyncPuller` 新增 `internal var pruneFault: ((PrunePoint) -> Unit)?`，`PrunePoint = AfterMark | AfterChunk(n) | AfterProjection`，丟例外模擬程式被結束。

#### 11.13.6 金鑰清理的 epoch 範圍（H4）

**唯一允許的清理事件與範圍**（其他程式碼一律不得刪金鑰）：

| 事件 | 前提（都在週期鎖內） | 刪除範圍 |
|---|---|---|
| 轉換 T 收尾（`TransitionSettler.adopt`） | 日誌有 T 而且未 `done`；**鎖內新讀**的狀態 S 滿足 `S.epoch == T.toEpoch` 並與 T 相符 | 提升 pending(T.id) 為 active@T.toEpoch；刪 active `epoch < T.toEpoch`；刪 pending(T.id) |
| 讀到帳號狀態並確認（`refreshLocked`） | Unlocked@E（`check` 相符），或 `none`@E | 刪 active `epoch < E`（`none` 時 `≤ E`）；孤兒 pending（不在任何未結束的日誌列）且 `epoch ≤ E` 的刪除 |
| 重設（結果 epoch R） | 確認物件的 Binding 通過 | 刪 active `≤ R`；未結束的日誌列（伺服器已刪除所有轉換）以它的 id `discard` |
| 中止／丟棄 T | §11.13.8 判定為未提交 | 只刪 pending(T.id) |
| 登出 | — | `removeAccount`（全部） |

**不得刪除 epoch 大於觸發事件 epoch 的任何金鑰。**

**收尾流程**（`TransitionSettler.finalize(binding, evidence)`，`evidence` 是提交的回應、`GET /transitions/{id}` 的 `committed`，或 404 判定的結果）：

```
withCycleLock {
  binding.verify() 不符 → Ignored
  row = journal.load(binding.transitionId) ?: → Ignored          // 已收尾或已丟棄
  S = GET /me/e2ee（authed(binding.generation)）；回應後再 verify；讀不到 → Paused(Network)，日誌不動
  when {
    S.epoch == row.toEpoch && matches(row, S, evidence) → adopt(row, S)
    S.epoch > row.toEpoch → superseded(row, S)
    else → Paused(Network)                                         // 不自洽：保留一切，之後再判
  }
}
matches: to != none → S.encryption == row.to 且 S.keyring.check == check(pending(row.id) 或 active@toEpoch)
         to == none → S.encryption == none 且（evidence 是伺服器的 committed／提交回應，或 S.lastResetEpoch != null 且 < toEpoch）
adopt: 交易{ stage=committed, result_json, 建立 sync3_local_only }
       → adoptPending(row.id)（範圍如上表；to == none 時改為 removeActiveBelow(toEpoch)）
       → 交易{ META_ENC/META_ENC_EPOCH = S, stage=rebasing } → 以 S 發布狀態（keyring 取 S，不取草稿）
       → rebaseToEpoch(toEpoch, EpochEvidence(lastReset = S.lastResetEpoch, ownCommit = row.fromEpoch→row.toEpoch))
       → 成功後 stage=done(outcome=finalized, summary)，刪該轉換的 consent/omission 列
superseded: 交易{ 建立 sync3_local_only（保守）, stage=done(outcome=superseded) }，discardPending(row.id)
            → 不發布 T 的狀態、不以 T.toEpoch 對帳；接著 refreshLocked()（以 S 走一般路徑：Unlocked/Locked、rebase、上表第二列的清理）
```

H4 的情境（查詢 none@2 的舊轉換期間，別台啟用 e2ee@3 且這台已解鎖 @3）：舊回應到達後，鎖內新讀的 S 是 e2ee@3，`S.epoch > toEpoch`，走 `superseded`：只丟 pending、不碰 AMK@3、不發布 Off@2。

`E2eeStatusReader.adoptable` 不再讓 `E2eeManager` 直接 `adoptPending`：它只回報候選 id，`refreshLocked` 交給 `runner.settleFromStatusLocked(status, candidateId, generation)`，由同一套 `matches`／`adopt` 處理（已在鎖內，用不取鎖的 `finalizeLocked` 變體）。

**第七輪修訂**：

- 提交回 200 時，在讀 `S` 之前就先 `markCommitted`；`S` 讀不到時日誌是 `committed`，不是 `Paused` 留在 `committing`。
- `refreshLocked` 在任何對帳之前先 `settleCommittingLocked(status)`：以剛讀到的狀態結算 `committing` 的列。這個呼叫取代以 pending 候選觸發的 `settleFromStatusLocked`，pending 候選只留給沒有日誌列的孤兒。
- 表中「讀到帳號狀態並確認」那一列的孤兒處理改依 §11.14.5。
- 收尾後的 `rebaseToEpoch` 改為對帳義務（§11.14.2、§11.14.3）。

#### 11.13.7 重設確認物件（H5）

```kotlin
public class E2eeResetConfirmation internal constructor(
    internal val binding: SyncBinding,   // transitionId = null
    public val fromEpoch: Long,          // 顯示給使用者：「將清除 epoch N 的同步資料」
    public val encryption: String,
) { @Volatile internal var stale: Boolean = false }

public suspend fun prepareReset(): E2eeResetConfirmation      // 鎖內 refreshLocked()，取 runtime.serverEpoch 與 Binding
public suspend fun reset(confirmation: E2eeResetConfirmation)  // 取代無參數的 reset()
```

- `reset(c)`：鎖內 `c.binding.verify()`（不符或 `c.stale` ⇒ `E2eeResetConfirmationStaleException`，什麼都不送）；送 `e2eeReset(c.binding.serverUrl, fromEpoch = c.fromEpoch)`，`authed(c.binding.generation)`。**絕不**在這裡讀 `runtime.serverEpoch`。
- `409 epoch_conflict` ⇒ `c.stale = true`、`refreshLocked()`、丟 `E2eeResetConfirmationStaleException(currentEpoch)`；UI 清掉輸入的 `RESET`，顯示新狀態，必須重新輸入（產生新的確認物件）。**只有重新確認才會換 epoch。**
- `reauth_required`：`ReauthPrompter.guarded` 的重試閉包捕捉的是同一個 `c`，所以重試送的是同一個 `fromEpoch`。
- 結果不明（網路、5xx、讀不懂）⇒ `leaveUnknown()`，`c` 保持有效；使用者再按一次，送同一個 `fromEpoch`，伺服器依 §10.4 回保存的 `200`（那次重設剛完成）或 `409`（之後 epoch 動過，什麼都不刪）。程式被結束後確認物件消失：重啟後的狀態讀取以 `lastResetEpoch` 走重設語意（§11.12 第 1 點），不需要確認物件。
- 成功後：`forgetAfterReset(c.binding, result)` 依 §11.13.6 的範圍清金鑰（active `≤ result.epoch`，未結束日誌以 id 丟棄），`rebaseToEpoch(result.epoch, EpochEvidence(lastReset = result.lastResetEpoch))`。
- UI（`ResetDialog`）：開啟時 `LaunchedEffect` 呼叫 `prepareReset()`，在拿到確認物件之前按鈕停用；文字顯示 `fromEpoch`；按下時 `prompter.guarded { manager.reset(confirmation) }`。`E2eeUiModel.retryAfterReauth` 不變（它重跑的閉包已經捕捉同一個物件）。

#### 11.13.8 404 的統一判定（M9、恢復）

所有遇到「轉換不存在」的路徑都呼叫同一個 `TransitionSettler.settleMissing(binding, row, cause)`，`cause ∈ {Resume, Abort, Request}`：恢復查詢 `GET /transitions/{id}` 回 404、中止 `DELETE` 回 404、暫存或提交請求回 404（`TransitionSignal.Gone`）、日誌的 `device_id` 不等於目前的裝置（舊裝置列已被刪除）。

```
withCycleLock {
  verify；S = GET /me/e2ee（綁 generation）；verify；讀不到 → Paused(Network)，日誌與 pending 都不動
  when {
    S.epoch == row.toEpoch && to != none && S.keyring.check == check(pending(row.id) 或 active@toEpoch) → adopt(row, S)
    S.epoch == row.toEpoch && to == none && S.encryption == none && S.lastResetEpoch != null && S.lastResetEpoch < row.toEpoch → adopt(row, S)
    S.epoch == row.toEpoch && to == none && S.lastResetEpoch == null
        → 丟棄日誌（沒有 pending 金鑰要保護），epoch 的性質交給 §11.13.9 的未判定區間
    row.stage == starting && S.epoch == row.fromEpoch && S.encryption == row.from && cause != Abort
        → 伺服器從沒建立：以同一個 Binding、同一個 id、日誌裡的 keyring 草稿重送開始（`begin(row, binding)`）；
          403 reauth_required → Paused(ReauthRequired)，日誌留在 starting
    S.epoch > row.toEpoch → superseded(row, S)（§11.13.6）
    else → discard(binding)，Aborted(S.lastResetEpoch >= row.toEpoch ? AccountChanged : ClosedElsewhere)
  }
}
```

**中止**（`abort(id)`）的完整流程：鎖內載入日誌列、取 Binding，交易內設 `stage=aborting, abort_requested=1`（執行中的工作在每個批次之前、提交之前讀這個旗標並停下）；放開鎖送 `DELETE`：

- `204` ⇒ 鎖內 verify 後 `discard(binding)`，`Aborted(UserAborted)`；
- `409 transition_closed(committed)` ⇒ `finalize`（回報 `Finalized`，UI 告知「已完成，無法中止」）；
- `404` ⇒ `settleMissing(cause = Abort)`：**先讀帳號狀態與 check，再決定刪不刪**。30 天後物件已被清除、但其實已提交的轉換會被採用，而不是丟掉 pending AMK（M9）；
- 其他失敗 ⇒ 日誌留在 `aborting`，`Paused(Network)`；`resume()` 遇到 `aborting` 會再送 `DELETE`。

不是這台發起的轉換（`own=false`，沒有日誌列）照舊只送 `DELETE`，不碰本機任何東西。

**第七輪修訂**：

- **重送**：「伺服器從沒建立 → 重送開始」改在 `settleMissing` 的同一把鎖內以 `resendLocked` 完成，重新載入日誌並核對 Binding 與 `starting`（§11.14.7）。
- **裝置不同**：「日誌的 `device_id` 不等於目前的裝置」不再是 settleMissing 的觸發原因，改為 `Paused(DeviceChanged)`，只能收尾或中止（§11.14.6）。
- **`noneUnknown` 分支**：先保守建立只留本機列，再丟棄（§11.14.2）。
- **丟棄**：全部經由鎖內的 `discardLocked`，`committed`／`rebasing` 永遠不丟棄。
- **中止 `committing`**：只設 `abort_requested`，不改階段。
- **其他失敗**：`DELETE` 的回應之後才取鎖處理。

#### 11.13.9 未判定區間（M11）

**狀態**：meta `e2ee.unverified = {serverUrl, userId, appliedFrom, epoch, since}`。`appliedFrom` 是最後一個已判定的 applied epoch（`e2ee_applied_epoch` **不前移**），`epoch` 是已經拉取過的最新伺服器 epoch。

**證據**（`EpochEvidence`）：

- `lastResetEpoch`：`GET /me/e2ee`、提交與重設的回應、`410` 的錯誤內容；
- **自己的提交**：日誌列在 `committed`／`rebasing`，`row.fromEpoch == appliedEpoch` 而且 `row.toEpoch == 目標 epoch`（提交要求帳號在 `fromEpoch`，而重設會刪除轉換，所以兩者之間不可能有重設），即使沒有 `lastResetEpoch` 也可以判定為 `Commit`。

**`rebaseToEpoch(epoch, evidence)` 的判定**：

| 證據 | 判定 | 動作 | applied epoch |
|---|---|---|---|
| `lastReset > applied` | Reset | 從零拉取、不修剪、`markAllRecordsDirty`、清空 `sync3_local_only` | 寫 `epoch`，清 `e2ee.unverified` |
| `lastReset ≤ applied`，或自己的提交 | Commit | 從零拉取、修剪（§11.13.5） | 寫 `epoch`，清 `e2ee.unverified` |
| 都沒有 | Unverified | 從零拉取、不修剪、不標髒 | **不寫**；寫 `e2ee.unverified{appliedFrom = applied, epoch}` |

**未判定期間**：

- `beforeSync`：`e2ee.unverified.epoch == serverEpoch` 時不再 rebase，照常增量拉取與推送本機真正修改過的紀錄（兩種可能的結局下都正確）。伺服器 epoch 再前進 ⇒ 再以 Unverified 從零拉取，只更新 `epoch`，`appliedFrom` 不變。
- epoch 相同的 `410`（`EpochChange.None`）：**不修剪**，只從零拉取，因為無法排除「中間的重設丟了伺服器資料」。
- **補判定**：任何一次讀到 `lastResetEpoch`（`refreshLocked`、`handleGone`、提交或重設的回應）而 `e2ee.unverified` 存在時，在鎖內：`lastReset > appliedFrom` ⇒ `markAllRecordsDirty`＋清空只留本機表；否則 ⇒ 一次 `Commit` 的從零拉取＋修剪。完成後寫 applied epoch 為目前 epoch，清掉 `e2ee.unverified`。
- **UI**：`E2eeRuntime.epochChangeUnverified` 由 meta 衍生：`E2eeManager.restore()` 從 store 載入，每次寫入或清除 meta 時同步更新。重啟後警告仍在。

**第七輪修訂**：

- **判定**：上表的判定由 `ReconcileJudge` 取代。證據改為「觀察」（epoch、`lastResetEpoch`、來源）：只採用 `epoch ≥ 目標` 的觀察；reset 一旦成立就不可撤銷。
- **執行**：判定結果寫成持久的 `sync.reconcile` 義務，由 `runDue()` 執行；applied epoch 與義務在同一個交易內清除。
- **410**：epoch 相同的 410 也經由義務處理，`handleGone` 合併 410 的證據並回報已完成的對帳，呼叫端不再自己 resync（§11.14.3）。
- **`META_RESYNC`**：刪除。

#### 11.13.10 狀態機與重啟時的恢復

**第七輪修訂**：本小節的圖與表已依 §11.14 改寫。重點如下：

- `committing` 只在鎖內、送出提交之前寫入。
- 提交的 200 先落帳為 `committed`。
- 中止不會讓 `committing` 變成 `aborting`。
- 擁有者裝置不同時，改為只能中止。
- `rebasing` 由持久的對帳義務完成。
- 丟棄與重送都在鎖內進行。
- 中止與丟棄會刪除日誌列，`Aborted` 只存在記憶體（§11.12 第七輪第 2 點）。

持久化的 `stage`（日誌列）與使用者可見階段（`E2eeTransitionPhase`）的對應，以及每個 `stage` 在重啟後的恢復動作，見下面的圖與表。`restore()` 只依日誌設定可見階段，不連線，也不刪金鑰。`SyncV3Service.start()` 在已登入而且有未結束的日誌列時呼叫 `resumeTransition()`；它在鎖內以「持久化的帳號、原擁有者裝置、轉換 id＋目前的 generation 與 sessionKey」建立 Binding（不寫入），然後依下表動作。

```
 (Prepared，記憶體) ─確認復原金鑰→ starting ─201/200（鎖內）→ staging ⇄ needs_decision（同意已持久）
                                     │                         │  ↑ incomplete／省略數不符（full_pass；鎖內改回 staging）
                                     │                         ▼  │
                                     │          A 段（鎖外）：settleIntents、GET、比對
                                     │                         │
                                     │          B 段（鎖內，≤45 秒）：verify → committing → POST commit
                                     │                         │ 200
                                     │                         ▼
                                     │                     committed（markCommitted＋只留本機列，同一把鎖）
                                     │                         │ adopt
                                     │                         ▼
                                     │                     rebasing（sync.reconcile 義務存在）─義務完成（同一個交易）→ done(finalized)
                                     │
   starting／staging／needs_decision ─使用者中止→ aborting ─204（鎖內）→ 刪除列；─409 committed→ committed
   committing ─使用者中止→（只設 abort_requested；已送出的提交只能收尾）
   任何未結束的 stage 遇到 404 ─→ settleMissing（鎖內）─→ committed｜鎖內重送（starting）｜done(superseded)｜刪除列
   擁有者 ≠ 目前裝置 ─→ Paused(DeviceChanged)：committed ⇒ 收尾；staging ⇒ 只能中止
```

| stage／狀況 | 可見階段（重啟後） | 重啟時的恢復動作 |
|---|---|---|
| （沒有列，只有 pending 金鑰） | Idle | 啟動時不刪。讀到同帳號的權威狀態後依 §11.14.5 處理：採用、保留（伺服器還在暫存它）或刪除 |
| 擁有者 ≠ 目前裝置（任何未結束的 stage） | Paused(DeviceChanged) | `GET /transitions/{id}`：`committed` ⇒ 收尾；`staging` ⇒ 不動，只提供中止；`aborted`／`expired` ⇒ 在鎖內 `discardLocked`；404 ⇒ settleMissing（`starting` 而且帳號仍在 `fromEpoch` ⇒ 鎖內以目前裝置重送，201 之後改寫擁有者） |
| `starting` | Paused(Interrupted) | `GET`：`staging` ⇒ 鎖內改為 `staging`；`committed` ⇒ 收尾；`aborted`／`expired` ⇒ `discardLocked`；404 ⇒ settleMissing（可能在鎖內以同一個 id 重送） |
| `staging` | Paused(Interrupted) | `GET`：`staging` ⇒ 先 `settleIntents`，再 `pending=true`（`full_pass=1` 時 `pending=false`）；已定位的拒絕與未定位的進度依第 9 項的表接續；其餘同上 |
| `needs_decision` | Paused(Interrupted) | 同 `staging`；已同意的項目不再詢問 |
| `committing` | Committing（不可取消的提示） | 修剪受 §11.14.2(c) 保護。任何 `refreshLocked` 都先 `settleCommittingLocked`。`GET`：`staging` ⇒ 鎖內改回 `staging`（提交沒有生效）再驅動；`committed` ⇒ 收尾；404 ⇒ settleMissing（未確定沒有提交的結局一律先建立只留本機列） |
| `aborting` | Aborting | 再送一次 `DELETE`（§11.13.8），回應後在鎖內處理 |
| `committed` | Committing | `finalize` 從 `adoptPending` 接續（已提升視為完成）；只留本機列已經存在 |
| `rebasing` | Committing | 不需連線：`sync.reconcile` 義務存在，下一個週期的 `runDue()` 完成它，並在同一個交易內把列改為 `done` |
| `done` | Finalized／Aborted(Superseded)（含摘要） | 不動；`dismissTransitionResult()` 刪除這一列 |

不屬於日誌、但同樣在重啟後恢復的持久化狀態（順序見 §11.14.10）：`session.slot`（權杖槽）→ `sync3_apply_intent`（`recoverApply`）→ `prune.run`（`recoverPrune`，必要時完成義務）→ `sync.reconcile`（`runDue`）。

其他裝置造成的 410，由 `handleGone(gone)` 合併 410、狀態與提交回應的證據後，交給 `sync.reconcile` 處理（§11.14.3）。

#### 11.13.11 遷移

- `SyncV3Schema.version` 由 2 改為 **3**。分支未發佈，但開發裝置可能已有 format 2，所以不併入第 2 步，而是新增第 3 步 `addTransitionJournal`：建立 §11.13.2 的五張表與索引（`IF NOT EXISTS`，與 `SyncV3.sq` 相同的 DDL）。`unrecordedVersion`：有 `sync3_e2ee_transition` ⇒ 3，有 `sync3_remote_key` ⇒ 2，否則 1。
- 第 3 步轉換舊 meta `e2ee.transition`（若存在且解析得了）：插入一列日誌，`device_id` 取 `META_DEVICE_ID`，`stage` 對應（`starting`→`starting`、`staging`→`staging`、`committing`→`committing`），`keyring_json` 照抄，`pending_key = (to != none)`，`full_pass = 1`。舊的 `ledger` 只有欄位**數量**、沒有欄位名稱，無法轉成型別化的帳本，所以**不轉**；`full_pass=1` 讓下一輪全部重新暫存，帳本由結果重建（舊版的同意本來就只在記憶體，必要的項目會再問一次）。然後刪除 meta `e2ee.transition`。解析失敗就只刪 meta；遺留的 pending 金鑰由孤兒清理處理（check 相符時採用）。
- `e2ee_applied_epoch` 保持原樣。舊版若曾因 `Unverified` 前移過它，無法回溯，視為已判定（開發階段的已知差異）。
- `clearAll()` 加上五張新表與 `prune.run`、`e2ee.unverified`（meta 本來就整表清空）。
- `SchemaMigratorTest`（`composeApp/desktopTest`）新增 format 2 → 3 的案例：帶舊 meta 的資料庫升級後有日誌列、meta 已刪除。

**第七輪修訂**：

- **舊帳本**：「舊的 `ledger` 不轉」作廢。整筆省略的項目要轉成已確認的 omission 列；找不到本機鍵或帳本缺少時，標記 `legacy_ledger`，提交後走 `commit_keep_unseen` 的保守對帳。
- **孤兒 pending**：解析失敗時遺留的 pending 金鑰，不在冷啟動時判定或刪除（§11.14.5）。
- **format 4**：Schema 再升到 format 4（§11.14.9，D17）。

#### 11.13.12 實作清單（給 Sonnet）

**第七輪修訂**：本清單中與 §11.14.11 衝突的項目，以 §11.14.11 為準：`SyncPuller.resync(change)`、`E2eeTransitionRunner.resend`、`E2eeManager` 的孤兒清理、`SyncSessionTokens` 的回滾，以及 `FakeSyncServer` 的裝置沿用。

**新增**

| 檔案／類別 | 內容 |
|---|---|
| `sync/v3/SyncBinding.kt` | `SyncBinding`、`BindingLostException`、`SyncBinding.capture(context, tokens)`（只在鎖內呼叫）、`verify(context, tokens, journal)` |
| `e2ee/TransitionJournal.kt` | 日誌的唯一存取者：`openFor(account)`、`load(id)`、`insertStarting(plan, binding)`、`update(binding) { … }`（交易內 EXISTS open row）、`requestAbort(binding)`、`writeConsents(binding, items)`、`consents(id)`、`writeIntents(binding, list)`、`settleResults(binding, results)`、`unresolvedIntents(id)`、`ledger(id): Ledger(omitted, omittedFields, autoTombstones)`、`markCommitted(binding, result, localOnly)`、`markRebasing(id)`、`markDone(id, outcome, summary)`、`discard(binding)`、`acknowledge(id)`、`openIds(account)` |
| `e2ee/TransitionStage.kt` | `enum class TransitionStage(wire)`，以及 `OmissionScope`、`StoredConsent`、`OmissionIntent`、`Ledger` |
| `e2ee/TransitionSettler.kt` | `finalize(binding, evidence)`、`finalizeLocked(...)`、`settleMissing(binding, row, cause)`、`settleFromStatusLocked(status, candidateId, generation)`、`adopt`、`superseded`（從 Runner 抽出，Runner 只剩驅動與暫存） |
| `e2ee/E2eeResetConfirmation.kt` | §11.13.7 的型別與 `E2eeResetConfirmationStaleException` |
| `sync/v3/EpochEvidence.kt` | `data class EpochEvidence(val lastResetEpoch: Long?, val ownCommit: Pair<Long, Long>? = null)`、`UnverifiedRange` |

**修改**

| 類別 | 修改 |
|---|---|
| `SyncV3.sq`／`SyncV3Store` | 五張表的 DDL 與查詢；`markRecordDirty(kind, key)`；`localOnlyKeys()`、`addLocalOnly`、`releaseLocalOnly(kind, key)`、`clearLocalOnly()`；`beginPrune(runId, meta, rows, tombstones)`、`pruneRows(runId)`、`finishPrune` 用的交易函式；`unverified()`／`setUnverified()`；`clearAll()` 涵蓋新表；`SyncV3Schema` format 3（§11.13.11） |
| `E2eeKeyStore` | `loadPending(url, user, id)`、`pendingIds(url, user)`、`savePending` 不刪其他 pending、`adoptPending` 回傳 `Adopted(epoch)`／`Missing` 並只刪 `epoch <` 的 active、`removeActiveBelow`、`removeActiveUpTo`；刪除 `removeAccountExceptPending` |
| `E2eeTransitionRunner` | 移除 `loadMeta/saveMeta/clearMeta/keepFor/isOwnCommit/reconcile/onReset/abortRequestedFor/decision 只在記憶體`；`begin(plan)` 寫日誌；`run/drive/resume/resolve/abort` 改用 Binding（鎖內取得一次，傳到底）；`resend` 用日誌列與原 Binding（M8）；`Decision` 攜帶 Binding；`rebased(epoch)` 改為 `journal.markDone`；每批之前讀 `abort_requested` |
| `TransitionStaging.kt` | `TransitionRun` 帶 `binding`、載入持久的同意與帳本；`prepare` 依 `(kind, key, seq)` 查同意；上傳前 `writeIntents`、回應後 `settleResults`；新增 `settleIntents(run)`；`Consent`（記憶體）移除，改用 `StoredConsent`；`TransitionRequests.send` 以 `run.binding` 驗證；`full_pass` 持久化 |
| `StagedRecordBuilder` | `build(source, consent: OmissionScope?)`；先算必要範圍 `R`（整筆層級問題優先、列出全部原因），依 §11.13.3 的規則回傳；`omitOrAsk` 與 `consent: Boolean` 移除（H1） |
| `E2eeTransition.kt` | `E2eeRejectedItem` 的「整筆或只省略欄位」由既有的 `fields` 表達（空＝整筆），另加衍生屬性 `whole`，不另存 `scope`；`E2eeTransitionSummary` 由帳本算出；`E2eeAbortReason` 加 `Superseded`（D13 採 (a)） |
| `E2eeStatusReader` | `none` 分支改 `removeActiveUpTo(status.epoch)`；`adoptable` 只回報候選 id，不決定採用 |
| `E2eeManager` | `refreshLocked`：移除直接 `adoptPending`，改呼叫 `runner.settleFromStatusLocked`；確認狀態後依 §11.13.6 清理；有 `lastResetEpoch` 而且 `e2ee.unverified` 存在時補判定。`beforeSync`／`handleGone` 依 §11.13.9。`rebaseToEpoch(epoch, evidence)`：判定表、`Unverified` 不寫 applied epoch。`prepareReset()`、`reset(confirmation)`（取代無參數版本）、`forgetAfterReset(binding, result)` 依範圍清理。`restore()` 載入未判定區間與日誌對應的可見階段；`onSignedIn` 不清日誌（同帳號同裝置繼續，不同裝置於恢復時 `settleMissing`） |
| `E2eeRuntime` | `epochChangeUnverified` 改由 `publishUnverified(range: UnverifiedRange?)` 驅動，來源是 meta |
| `SyncPuller` | `recoverPrune()`、兩階段 `prune`、`projectUnapplied()`（內部）、`ingest` 釋放只留本機列、`resync(change)` 移除 `keep`；未判定區間時不修剪；`pruneFault` 測試掛鉤 |
| `SyncPromoter` | `promoteInto` 遇到只留本機的紀錄：`markRecordDirty` 後 `releaseLocalOnly`（同一個交易） |
| `SyncPusher` | `pushAll()` 開頭 `recoverPrune()`（經 hook） |
| `SyncV3Service` | `cycleBody` 第一行 `puller.recoverPrune()`；`E2eeHooks.resync(change)` 簽名更新；`start()` 依日誌決定自動恢復 |
| `ui-sync/.../E2eeManage.kt` | `ResetDialog` 依 §11.13.7：開啟時 `prepareReset()`、顯示 `fromEpoch`、`reset(confirmation)`、`StaleException` 時清空輸入並顯示新 epoch（新字串 zh-TW／zh-CN） |
| `ui-sync/.../E2eeTransitionUi.kt`、`E2eeCard.kt` | NeedsDecision 區分「整筆」與「只省略欄位」；`aborting` 的可見階段；「已完成，無法中止」的結果文字；未判定警告來自持久狀態（介面不變） |
| `FakeSyncServer`（測試） | 可注入：任一端點的回應遺失（伺服器已處理）、回應延遲到指定時點、30 天清除（刪除轉換物件）、伺服器不回 `lastResetEpoch`、換帳號掛鉤 |

**刪除**：meta `e2ee.transition` 與 `TransitionMeta`、`LedgerEntry`（由日誌取代；`TransitionPlan` 保留，`TransitionBinding` 由 `SyncBinding` 取代）、`E2eeTransitionRunner.keepFor/isOwnCommit/reconcile/onReset`、`E2eeKeyStore.removeAccountExceptPending`、無參數的 `E2eeManager.reset()`、`SyncPuller.resync` 的 `keep` 參數。

**每項問題的修法對照**

| # | 修法（位置） |
|---|---|
| H1 | `StagedRecordBuilder.build(source, OmissionScope?)` 先算完整的必要範圍；`Fields` 同意不會產生整筆省略；帳本型別化（§11.13.3） |
| H3 | 兩階段修剪＋`sync3_prune`＋所有入口先 `recoverPrune()`；還原的紀錄一律重新投影（§11.13.5） |
| H4 | 收尾在鎖內重讀帳號狀態，依 epoch 分 `adopt`／`superseded`；金鑰只刪 `< toEpoch`（§11.13.6） |
| H5 | `E2eeResetConfirmation` 固定 Binding＋`fromEpoch`，reauth 與結果不明時沿用（§11.13.7） |
| M7 | 同意、意圖、逐批結果全部持久化；`settleIntents` 處理中斷的批次（§11.13.3） |
| M8 | Binding 只取一次並傳到底；`resend` 用日誌列與原 Binding；`discard` 以 transitionId 限定（§11.13.1） |
| M9 | 中止的 404 走 `settleMissing`，先讀狀態與 check 再決定（§11.13.8） |
| M10 | `sync3_local_only` 跨對帳持久，修剪一律略過，明訂解除時機（§11.13.4） |
| M11 | 未判定區間持久化，不前移 applied epoch，取得證據補判定，UI 由持久狀態衍生（§11.13.9） |

#### 11.13.13 必須新增的測試

**第七輪修訂**：另需 §11.14.12 的全部測試；本節用到 `reuseDeviceOnRelogin` 的換帳號案例，依 §11.14.12 F.8 改寫。

放在 `feature-sync/src/desktopTest/.../SyncV3E2eeSixRoundTest.kt`（新檔，沿用 `SyncTestSupport`、`FakeSyncServer`）；修剪的放在 `SyncV3PruneRecoveryTest.kt`。每個案例都要斷言：本機書庫（收藏、分類、進度）、`sync3_record`、金鑰（active 與 pending 的 epoch 集合）、日誌列、伺服器上的資料。

**App 重啟於每個階段**（以丟例外或取消工作模擬程式被結束，再建立新的 Service 實例並 `start()`）：

1. 存了 pending 金鑰、還沒寫日誌 ⇒ 孤兒金鑰被刪，伺服器沒有轉換。
2. `starting`：請求未送出；請求已送出、伺服器已建立、回應遺失 ⇒ 恢復後繼續，同一個 id。
3. `staging`：意圖已寫、請求未送出；請求已被伺服器套用、結果未落帳 ⇒ `settleIntents` 只重傳那幾筆，帳本正確，不重問。
4. `needs_decision`：同意已寫入、`drive` 尚未開始 ⇒ 重啟後不再詢問已同意的項目（M7 的 A、B 情境）。
5. `committing`：提交未送出；提交已套用、回應遺失 ⇒ 恢復後採用新金鑰，只提交一次。
6. `committed`：`adoptPending` 之前；之後、`META_ENC` 之前 ⇒ 接續完成，金鑰集合正確。
7. `rebasing`：修剪第一階段之後、投影中（第 n 個 chunk 之後）、投影之後完成之前 ⇒ §11.13.5 的預期（未投影的還原並重新投影、已投影的往前完成），沒有任何刪除被推送。
8. `aborting`：`DELETE` 已送出、回應遺失 ⇒ 恢復後再送一次，`204` 冪等。
9. `done` ⇒ 重啟後仍顯示結果，`dismiss` 後刪除。

**換帳號於每個網路請求進行中**（`FakeSyncServer` 掛鉤在請求處理中觸發 `logout()`＋登入 B，以及「同帳號重新登入」兩種）：`POST /transitions`、`GET …/source`、`POST …/records`、`POST …/commit`、`GET /transitions/{id}`、`DELETE`、收尾裡的 `GET /me/e2ee`、`settleMissing` 的 `GET /me/e2ee`、`POST /reset`。斷言：B 的 store、金鑰、日誌都沒有被寫入；A 的轉換在同帳號重新登入時由新 generation 接續；延遲到達的中止（舊 Binding）不會清掉重新登入後建立的另一個轉換 T2（M8）。

**H/M 回歸**：

- H1：同一筆有解不開的欄位、又有不合法的作品描述（離開盲化）⇒ 只問一次，範圍是整筆；只有解不開的欄位 ⇒ 範圍是欄位，提交的 `omittedFields` 正確、`omitted` 為 0；欄位同意之後來源版本改成需要整筆 ⇒ 重新詢問，不擴大。
- H4：查詢 none@2 的舊轉換期間，另一台啟用 e2ee@3、這台已解鎖 @3，舊的 `committed` 回應才到 ⇒ AMK@3 還在、狀態是 Unlocked@3、沒有發布 Off@2、pending 被丟棄。
- H5：確認於 epoch 3；reauth 期間另一台改到 epoch 4 ⇒ 重試送 `fromEpoch=3`、收到 409、什麼都沒刪、UI 要求重新輸入；重設回應遺失後再按 ⇒ 同一個 `fromEpoch`，伺服器回保存的 200。
- M9：提交成功、回應遺失、伺服器清除轉換（模擬 30 天）後按「放棄」⇒ `DELETE` 404 ⇒ 採用新金鑰、`Finalized`、對帳完成；目標為 `none` 而且有 `lastResetEpoch` ⇒ 採用；沒有 `lastResetEpoch` ⇒ 丟棄日誌、進入未判定區間。
- 恢復 404（30 天後）：`resume()` 的 `GET` 404，check 相符 ⇒ 採用；check 不符 ⇒ 丟棄。
- M10：同意整筆省略的紀錄在提交後的對帳、之後一次 epoch 相同的 410、之後另一次轉換（自己或別台）、別台轉換造成的 410 之後都還在本機；本機修改後整筆推送（超限時被停放並顯示）；伺服器又出現同鍵紀錄時解除；重設時全部重推。
- M11：伺服器不回 `lastResetEpoch` ⇒ applied epoch 不變、`e2ee.unverified` 存在、重啟後警告仍在；期間 epoch 相同的 410 不修剪；之後伺服器開始回報 `lastResetEpoch` ⇒ 兩種結局（重設：全部標髒；提交：修剪）都正確，警告消失。

**離線跳級夾重設**：裝置停在 applied=2 離線；其他裝置依序提交到 3、重設到 4（`none`）、啟用到 5。裝置回來：

- 沒有自己的轉換 ⇒ `lastResetEpoch=4 > 2` ⇒ Reset 語意：不修剪、全部重推、書庫完整。
- 自己在 2→3 的轉換提交了但回應遺失 ⇒ 轉換被重設刪除（404）⇒ `settleMissing`：`S.epoch=5 > 3` ⇒ `superseded`：丟 pending、建立保守的只留本機列、以 Reset 語意對帳；AMK@5 不存在時 Locked@5，不刪任何 epoch > 3 的金鑰。
- 自己在 2→3 的轉換還在 `staging` ⇒ 404 ⇒ `superseded`（或 `lastReset ≥ toEpoch` 的 `AccountChanged`），不採用。
- 中途被結束（修剪中）再離線遭重設 ⇒ 重啟先恢復修剪，之後的 Reset 不推送任何遺留墓碑（H3）。

**30 天後 404**：上面 M9 與「恢復 404」兩組，再加上「啟用（none→e2ee）提交後 30 天、裝置已在別處被解鎖到同一 epoch」⇒ check 與使用中金鑰相符也接受。

#### 11.13.14 仍存在的限制

- **安全儲存與 SQLite 不在同一個交易**：以寫入順序（§11.13.2）與孤兒清理保證可恢復；極端情況（日誌遺失但 pending 金鑰在）只靠 `check` 判定能不能採用。
- **書庫快照與同步表不在同一個交易**：投影到一半被結束時，被回滾的移除會讓書「暫時消失、下一個週期回來」。（**第七輪修訂**：由 §11.14.4 的落盤邊界取代。）
- **只省略欄位的紀錄**：提交後伺服器沒有那些欄位，本機乾淨的欄位值依合併規則被丟掉（只留本機只做到整筆）。這些欄位本來就是這台解不開或沒有時鐘的內容，影響有限。
- **`superseded` 無法得知自己的轉換有沒有提交**：保守地建立只留本機列；若其實沒提交，這些列要等伺服器再送來同鍵紀錄才會解除，期間這幾筆不被修剪。
- **補傳額度（D2 的 5 輪）只在記憶體**：重啟後重新計算，與現行相同。（**第七輪修訂**：format 4 新增 `rounds_spent` 欄位，由第 9 項的實作決定是否使用。）
- **未判定區間只靠伺服器日後提供證據**：本分支的伺服器一律回 `lastResetEpoch`，實務上只有舊伺服器會進入；在那之前不修剪，伺服器已刪除的紀錄會留在本機。
- **重設確認物件不跨重啟**：重啟後要重新確認；結果不明的那次由 `lastResetEpoch` 補上本機的處理。

#### 11.13.15 與伺服器契約的對照

本設計只使用伺服器已定義的契約（e2ee.md §10.3–§10.5）：開始、提交、中止、查詢的冪等；30 天清除後 `GET`／`DELETE` 回 404；`lastResetEpoch` 出現在 `GET /me/e2ee`、提交與重設的回應、410 的內容；重設的 `fromEpoch` 與「`none`@fromEpoch+1 且 `lastResetEpoch == epoch` 時重送回保存的 200」。不需要伺服器新增任何欄位或端點。伺服器第六輪修正若改變上述任何一點，需要回頭檢查 §11.13.7 與 §11.13.8。

**第七輪修訂**：「不需要伺服器新增任何欄位或端點」已不成立。D9 需要伺服器的 `installationId`（`device` 物件內的選填 UUID），見 §11.14.6 與 §11.14.15。

#### 11.13.16 取捨決定（2026-11-29 已決定）

D9–D16 已於 2026-11-29 由使用者決定，全部採用下表的建議選項，正文各節即依此撰寫。

另外已核對伺服器第六輪修正後的最終行為：重設的判斷順序為保存結果重送（200）→ epoch 衝突（409）→ 新重設才要求近期驗證（403），404 與 `lastResetEpoch` 的語意沒有改變；串流事件只帶 `epoch` 與 `reset`，不帶 `lastResetEpoch`。§11.13.7 與 §11.13.8 不需修改。

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D9 | 同帳號、同裝置重新登入後，未結束的轉換 | (a) 繼續（伺服器保留同一個裝置列）；(b) 一律放棄 | **(a)**：與現況一致，伺服器也允許 |

**第七輪修訂（D9）**：(a) 在真實伺服器上只有在 App 帶 `installationId`、而且沒有登出（也沒被裝置管理刪除）就重新登入時才成立。其他情況會得到新的 `deviceId`，日誌保留原擁有者：已提交的自動收尾，仍在暫存的只能中止（§11.14.6）。使用者已決定採用「App 穩定裝置身分」。新的取捨見 §11.14.14 的 D17–D21。

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D10 | 無法確定是否提交（`superseded`）時的只留本機列 | (a) 保守建立；(b) 不建立 | **(a)**：多建立的列會在伺服器送來同鍵紀錄時自動解除，不會遺失資料 |
| D11 | 未判定區間內的同步 | (a) 照常增量拉取與推送，只是不修剪、不重推全部；(b) 暫停同步直到有證據 | **(a)**：兩種結局下都正確，舊伺服器的使用者不會永遠停住 |
| D12 | 只留本機的紀錄被本機修改時 | (a) 解除並整筆推送（超限就停放顯示）；(b) 永遠只留本機 | **(a)**：使用者修改代表想同步它 |
| D13 | 收尾時發現已被更新的狀態取代 | (a) 新增 `E2eeAbortReason.Superseded`，UI 說明「帳號已被其他裝置改過，這次變更不再適用」；(b) 併入 `AccountChanged` | **(a)**：使用者能分辨「被重設」與「被別台接著改」 |
| D14 | 未決意圖的處理 | (a) 讀整個來源、只重傳意圖裡的幾筆；(b) 全部重傳 | **(a)**：讀取比上傳便宜，大帳號重啟後不必重傳整個暫存區 |
| D15 | 修剪恢復時已投影的移除 | (a) 往前完成；(b) 一律回滾（把書加回書庫） | **(a)**：它在當時是合法的對帳結果，書庫也已一致 |
| D16 | Schema 版本 | (a) 升到 format 3（新增步驟）；(b) 改寫 format 2 | **(a)**：開發裝置已有 format 2，(b) 會讓它們缺表 |

### 11.14 第七輪複審後的結構性修正（2026-11-29）

第七輪 App 複審（GPT 6.2-Sol）的問題有三個共同根因：

1. **跨儲存的切換點不明確。** 登入身分（SQLite）與權杖（安全儲存）、同步表（SQLite）與書庫快照（JSON 檔＋熱資料列）都是先後寫入，中間失敗或被結束就會配錯。本節為每一組規定唯一的**提交點**：提交點之前的寫入都不生效、可以直接丟掉；提交點之後只剩記憶體與盡力而為的清理，不再回滾。
2. **欠下的對帳沒有持久化成意圖。** 修剪、重設對帳與提交後的收尾，都是從當下讀到的狀態重新推論。順序一變（同步週期搶先、410 夾著重設、中斷後只剩通用旗標）就會推論錯。本節把「要對帳到哪個 epoch、原因、證據」寫成一筆 meta。週期只負責執行與合併它，不再重新推論。
3. **身分核對與寫入之間有空檔。** 核對在一處，寫入在另一處（中間放開了鎖，或在等安全儲存），這段時間 generation 可能已經換了。本節規定：所有清理、重送、改變擁有者或階段的寫入，與它前面的核對在**同一把週期鎖內**完成。鎖外只能寫以 transitionId＋generation＋擁有者裝置限定、並在 SQLite 交易內重驗的列。

本節取代 §11.13 中標為「第七輪修訂」的條文，以及 §11.12「第七輪實作偏離紀錄」第 9、10 點與第 12(b) 點。Schema 升到 format 4（§11.14.9）。

以下三項不在本節範圍，由實作者直接修。本設計提供它們需要的欄位，兩邊不衝突：

- **第 8 項**（分類修剪要檢查待提升的關聯）：在 `SyncPuller.prune` 篩選候選時判斷。結果只會是「不成為候選」或「投影回 `Pending`」，在 §11.14.4 的邊界下兩者都走回滾，不需要新欄位。
- **第 9 項**（已定位的拒絕與未定位的進度依來源版本持久化）：使用 `sync3_e2ee_rejection`、`sync3_e2ee_deferred` 與 `sync3_e2ee_transition.rounds_spent`（§11.14.9）。
- **第 10 項**（一般 push 停放無效描述、整批 422 有界定位）：已定位的照舊停放在 `sync3_record.reject_reason`／`rejected_at`。跨週期仍未定位的候選放在 `sync3_push_deferred`（§11.14.9）。

#### 11.14.1 登入工作階段的原子切換（第 1 項）

**提交點**：一個 SQLite 交易同時寫入身分（`writeSignInIdentity`，換帳號時加上 `clearAll`）與「目前用哪一組權杖」的指標。權杖本身事先寫進安全儲存的**另一個槽**；提交之前，絕不覆蓋目前在用的那一組。

安全儲存（`KeyValueStore` 不能列舉鍵，所以用固定的兩個槽）：

| 鍵 | 內容 |
|---|---|
| `sync.v3.session.a`、`sync.v3.session.b` | JSON `StoredSession{sessionKey, accessToken, accessExpiresAt, refreshToken}`。一個槽只用一次 `putString` 寫入，權杖更新也是單鍵寫入 |
| （舊）`sync.v3.access_token`、`sync.v3.refresh_token` | 第一次載入時轉進槽 a，然後刪除 |

SQLite meta：

| 鍵 | 內容 |
|---|---|
| `session.slot`（新，`META_SESSION_SLOT`） | `a` 或 `b`：目前在用的槽 |
| `login_generation`（既有 `META_LOGIN_GENERATION`） | 這次登入的 `sessionKey`；槽內的 `sessionKey` 必須等於它才會被採用 |
| （移除）`access_expires_at` | 到期時間改存在槽內；只在轉換舊權杖時讀一次 |

`SyncSessionTokens.replaceSession(session: WireSession, commitIdentity: (sessionKey: String) -> Unit, afterCommit: () -> Unit)` 取代現行簽名。`commitIdentity` 是**非 suspend** 的 SQLite 寫入，在交易內執行：

```
authMutex.withLock {
  currentCoroutineContext().ensureActive()
  active = store.meta(META_SESSION_SLOT)              // null：沒有登入，或還沒轉換的舊權杖（視為 a 在用）
  target = if (active == "b") "a" else "b"
  key = "${now}-${random}"                            // 同時是新的 login_generation
  keyValues.putString(slotKey(target), StoredSession(key, access, expiresAt, refresh).json)
  //  ↑ 失敗或被取消：什麼都沒生效（指標沒動），直接丟出；槽裡的半成品之後會被覆蓋或清掉
  withContext(NonCancellable) {
    store.transaction {                               // ← 提交點
      commitIdentity(key)                             // isSameAccount? 否則 clearAll()；writeSignInIdentity(..., loginGeneration = key)
      store.setMeta(META_SESSION_SLOT, target)
    }
    //  ↑ 失敗：交易已回滾，指標與身分都是舊的，記憶體也沒動；丟出
    generation++；held = 新的 StoredSession              // 記憶體切換，不會失敗
    runCatching { afterCommit() }.onFailure { log }     // e2ee.onSignedIn()：只做記憶體重設與讀取
    runCatching { keyValues.remove(slotKey(active ?: "a")) }   // 舊權杖；失敗只會留下垃圾，啟動時再清
  }
}
```

這樣第 1 項的四種情況都不會發生：

- **expiry 寫入失敗**：交易提交後不再另外寫 `META_ACCESS_EXPIRES`。`Held`、`restore(before)` 與 `restoreValue` 刪除：提交點之前沒有需要補償的寫入，提交點之後不回滾。
- **寫完新權杖、SQLite 提交前被結束**：重啟時指標仍指向舊槽，舊身分配舊權杖。
- **桌面安全儲存寫入後 coroutine 已取消**：寫入可能有也可能沒有完成，兩種都不影響結果（指標沒動），也沒有會被取消的補償寫入。提交點與記憶體切換放在 `NonCancellable` 內，取消不會讓記憶體與磁碟不一致。
- **`e2ee.onSignedIn()` 移出交易**：現在它在交易內先重設了記憶體，交易回滾時記憶體已經被清掉。

伺服器端：同一個 `installationId` 重新登入時，伺服器會讓舊的 access token 與 refresh token 立即失效（§11.14.6）。所以交易失敗後保留下來的舊權杖，下一次請求會得到 401，進入 `sessionExpired`。這是正確的結果：UI 顯示「登入沒有完成，請再試一次」，App 不嘗試挽回。

**載入**（`start()`，以及第一次 `currentLocked()`）：讀 `session.slot`、`login_generation` 與該槽。槽不存在，或 `StoredSession.sessionKey != login_generation`，就當作沒有權杖：呼叫 `expireSession()`，本機資料保留。**絕不**拿另一個槽或舊鍵頂替。之後盡力刪掉另一個槽。

**舊權杖轉換**：`session.slot` 不存在而舊鍵存在時，依序做：(1) 寫入槽 a，`sessionKey = login_generation ?: 新產生`，`accessExpiresAt` 取 `access_expires_at`；(2) 一個交易寫 `session.slot = a`（`login_generation` 原本沒有時一起寫），並刪除 `access_expires_at`；(3) 刪除舊鍵。每一步都可以重做。

**權杖更新**（`refreshLocked` → `saveTokens`）：只寫在用的槽（單鍵），`sessionKey` 不變。`expireSession()` 刪在用的槽；`forgetTokens()`（登出）兩個槽都刪；指標由 `clearAll` 清掉。

**URL 與權杖必須取自同一個已提交的工作階段**（第四點）：新增

```kotlin
internal class SessionView(val serverUrl: String, val sessionKey: String, val generation: Long, val accessToken: String)
suspend fun <T> SyncSessionTokens.withSession(expected: SyncBinding? = null, block: suspend (url: String, token: String) -> T): T
```

`withSession` 在 `authMutex` 內一次讀出 `META_SERVER_URL`、`login_generation`、generation 與權杖（必要時先更新權杖）。有 `expected` 時，url、sessionKey 或 generation 任何一個不符就丟 401，請求不送出。401 之後的重試（`forceRefresh`）沿用同一個 `SessionView` 的 url 與 generation。

- **不在同步週期鎖內的呼叫一律改用 `withSession`**：`SyncPasskeyClient.authed`、`listDevices`、`renameDevice`、`signOutDevice`、`refreshFeatures`、`acceptShare`、`logout`、`SyncSocialClient`、`E2eeManager.reauthWithPassword`。
- **週期鎖內的呼叫**（pull、push、轉換）：登入也需要這把鎖，所以可以保留 `tokens.authed(generation)`。但 url 也要改從 Binding 或 `withSession` 取得，不得再讀 `context.baseUrl`（`SyncV3Context.baseUrl` 標為 deprecated，只能在鎖內讀）。
- **鎖的順序**一律是 `cycleMutex` → `authMutex`（登入與提交都是這個順序）。持有 `authMutex` 時不得再取 `cycleMutex`。

**PRF 與 Passkey 交接**（第五點）：

- `completeSignIn(address, session): SyncBinding`：在週期鎖內、`replaceSession` 提交之後呼叫 `SyncBinding.capture` 並回傳。`commitSignIn` 用它呼叫 `e2ee.unlockWithPrf(binding, credentialId, kPrf)`。
- 已登入時的交接（`signedIn`）：改用 `val binding = e2ee.captureBinding()` 在**週期鎖內**取得身分，取代現行在鎖外呼叫的 `SyncBinding.capture`。兌換用 `tokens.withSession(binding)`。
- `addPrfWrap(binding, …)`、`unlockWithPrf(binding, …)`、`changeKeyring(binding, …)` 在鎖內第一行執行 `binding.verify(...)`；不符就丟 `SyncApiException(401)`。K_prf 一律由呼叫端在 `finally` 清掉。
- `SyncBinding` 新增 `sessionKey`（即 `login_generation`），`verify` 一併比對。generation 仍是行程內計數。

#### 11.14.2 提交成功但回應遺失時的修剪保護（第 2 項）

分三層，(c) 不依賴 (a)、(b) 有沒有先執行。

**(a) `committing` 只在鎖內寫入，提交的回應先落帳。**

- 日誌的 `stage = committing` 只在 §11.14.8 的 B 段寫入：持鎖、送出 `POST …/commit` 之前。因此 `committing` 等同於「提交可能已經送出」。
- 提交回 200 時，在同一把鎖內、**任何其他網路請求之前**，先呼叫 `journal.markCommitted(id, result, keepLocal = true)`（同時建立 `sync3_local_only`），然後才讀 `GET /me/e2ee` 決定採用或被取代。
- 現行順序是「先讀狀態，讀不到就 `Paused(Network)`，日誌留在 `committing`」，這個順序取消。讀不到時日誌已經是 `committed`，下一次 `finalize` 從 `adoptPending` 接續即可。
- `requestAbort` 遇到 `committing` 只設 `abort_requested = 1`，不改階段。B 段送出提交前會讀這個旗標；已經送出的提交只能收尾。

**(b) 任何會修剪的對帳之前，先在同一把鎖內結算 `committing` 的列。**

新增 `TransitionSettler.settleCommittingLocked(status: WireE2eeStatus, generation: Long)`。`E2eeManager.refreshLocked` 在讀到狀態並通過 `requireSameSignIn` 之後呼叫它，時機早於 `tidyKeys`、`settleUnverifiedLocked` 與任何對帳請求。它取代現行只看 pending 候選的 `adoptCandidateId` 分支；pending 候選從此只用於沒有日誌列的孤兒（§11.14.5）。

處理對象是這個帳號未結束、`stage == committing` 的列 R。Binding 用持久化的帳號、原擁有者裝置、R 的 id，加上目前的 generation 建立，並在鎖內 verify。S 是剛才在鎖內讀到的狀態：

| 條件 | 動作 |
|---|---|
| `S.epoch < R.toEpoch` | 不動。提交還沒發生或沒有成功，這次對帳也不會越過 R 的目標 |
| `S.epoch == R.toEpoch` 且 `matches(R, S)` | `adopt(R, S)`（§11.13.6），對帳帶 R 的提交證據 |
| `S.epoch == R.toEpoch`、`R.to == none`、`S.lastResetEpoch == null` | 不動。無法分辨提交與重設；由 (c) 保護，判定為 `keep_all`（§11.14.3），所以不修剪 |
| `S.epoch > R.toEpoch` | `superseded(R, S)`，保守地建立只留本機列 |
| 其他（epoch 相符但 `check` 不符） | 不動，設 `runtime.stale = true`，之後再判 |

`matches` 直接用 S（剛在鎖內讀到，不必再讀一次）：`TransitionSettler.adopt` 新增參數 `fresh: WireE2eeStatus`；有它時，`finalizeLocked` 不再自己發出 `GET /me/e2ee`。

**(c) 修剪的保護集合。** `SyncPuller.prune` 略過的鍵 = `sync3_local_only` ∪ `journal.protectedLocalKeys(url, user)`。後者是這個帳號**所有未結束日誌列**的帳本裡，`status = confirmed`、`scope = whole`、`auto = 0`、`local_key IS NOT NULL` 的本機鍵。`staging` 列的這些鍵在伺服器的舊 epoch 仍然存在，本來就不會成為候選，一併納入沒有壞處。有了這一層，`META_RESYNC` 或 410 的 `none` 對帳即使用的是較早的狀態，也一樣受保護。

**任何結局下的保守轉換。** `committing` 的列（含 `abort_requested`），除非已確定沒有提交，結束之前一律先把帳本轉成只留本機列（`journal.keepOnThisDevice`）。「確定沒有提交」只有三種：伺服器說 `staging`、`transition_closed` 的狀態是 `aborted` 或 `expired`、`DELETE` 回 204。§11.13.8 的 `noneUnknown` 分支（轉成 `none`、沒有 `lastResetEpoch`、404）因此改為：先保守建立只留本機列，再丟棄日誌，進入未判定區間。理由與 D10 相同。

**情境驗證**：轉成 `none`，伺服器已提交，回應遺失，日誌停在 `committing`。同步週期先拿到鎖，`refreshLocked` 讀到 `none@toEpoch`：

- 有 `lastResetEpoch` 且 `< toEpoch` ⇒ `matches` 成立 ⇒ `adopt` 先建立只留本機列，再對帳。
- 沒有 `lastResetEpoch` ⇒ 列不動，判定為 `keep_all` 不修剪，(c) 也會擋住。
- 帳號已經在更新的 epoch ⇒ `superseded`，建立只留本機列。

#### 11.14.3 持久的對帳義務（第 3 項）

取代 `META_RESYNC` 這個通用旗標，也取代 `rebaseToEpoch` 內「判定 → `hooks.resync(change)` → 寫 applied epoch」的記憶體流程。

**meta `sync.reconcile`**（只由 `SyncReconciler` 讀寫）：

```kotlin
@Serializable internal data class ReconcileDue(
    val serverUrl: String, val userId: String,
    val appliedFrom: Long,            // 開始欠下時的 applied epoch（合併時取較小的）
    val target: Long,                 // 要對帳到的伺服器 epoch（合併時取較大的）
    val reason: ReconcileReason,      // none | commit | commit_keep_unseen | reset | keep_all
    val observations: List<EpochObservation>,   // 證據，依 epoch 去重，最多 8 筆
    val ownCommit: OwnCommit? = null, // 這台裝置自己的提交 (transitionId, fromEpoch, toEpoch, legacyLedger)
    val since: Long,
)
@Serializable internal data class EpochObservation(val epoch: Long, val lastResetEpoch: Long?, val source: String) // status|gone|commit|reset
```

**判定**：`ReconcileJudge.judge(span: EpochSpan(appliedFrom, target), observations, ownCommit, previous: ReconcileReason?, hasUnverified: Boolean)`，純函式（第八輪偏離紀錄第 1 點）。依序套用，第一條成立的就是結果：

1. `previous == reset` ⇒ `reset`。重設的證據不會被撤銷，因為 `lastResetEpoch` 只增不減。
2. `target == appliedFrom`（epoch 沒變的 410）：有 `e2ee.unverified` ⇒ `keep_all`；否則 ⇒ `previous ?: none`。
3. **可用的觀察**是 `epoch ≥ target` 且 `lastResetEpoch != null` 的那些。`epoch < target` 的觀察無法排除 `(epoch, target]` 之間有重設，不採用。任何一筆可用觀察的 `lastResetEpoch > appliedFrom` ⇒ `reset`。
4. 有可用的觀察（全部 `≤ appliedFrom`）⇒ `commit`。其中 `ownCommit?.legacyLedger != null` 且 `ownCommit.to == target` 時改為 `commit_keep_unseen`。
5. 沒有可用的觀察：`ownCommit` 滿足 `from == appliedFrom && to == target` ⇒ `commit`（`legacyLedger` 時同第 4 條改為 `commit_keep_unseen`）；否則 ⇒ `keep_all`。

`EpochEvidence.judge` 由它取代。

**請求與合併**：`SyncReconciler.request(target, observation?, ownCommit?)`，在週期鎖內呼叫。

1. 讀現有的 `ReconcileDue`。沒有時，`appliedFrom` 取目前的 applied epoch，`previous = null`。
2. 合併：`target` 取較大，`appliedFrom` 取較小，`observations` 加上新的觀察，`ownCommit` 取 `to == target` 的那一個，然後重算 `reason`。
3. 一個交易寫回 meta。若 `target` 比舊的 `target` 大（或這是第一次），同一個交易也清掉遠端鍵、作品描述、`META_CORRUPT_FIELDS`、`META_SKIPPED_RECORDS`，並把 `cursor` 設為 0（也就是現行 `rebaseToEpoch` 第一個交易的內容）。

**執行**：`SyncReconciler.runDue()`，在週期鎖內呼叫，要求 `isReadable()`。不能讀時直接返回，義務保留。

```
due = load() ?: return Nothing
pullAll(fromZero = true, seen)            // 中斷：義務還在，下次從頭拉（冪等）
when (due.reason) {
  reset              -> markAllRecordsDirty()（分塊，冪等）
                        → 交易{ clearLocalOnly(); applied = target; e2ee.unverified = null; journal.finishOwn(due); meta = null }
  commit, none       -> prune(seen, protect = §11.14.2(c), finish = due)
                        → 修剪第二階段的交易同時寫入 { commit：applied = target、e2ee.unverified = null；
                                                     journal.finishOwn(due)；meta = null }
  commit_keep_unseen -> 交易{ 沒被送來、非 dirty、非只留本機的「存活」紀錄 → addLocalOnly(reason = "legacy")；
                              沒被送來的墓碑 → deleteRecord；
                              applied = target；e2ee.unverified = null；journal.finishOwn(due)；meta = null }
  keep_all           -> 交易{ setUnverified(appliedFrom = 既有區間的 ?: due.appliedFrom, epoch = target)；journal.finishOwn(due)；meta = null }
}
return Done(due.reason, due.target)
```

- `journal.finishOwn(due)`：`stage = rebasing` 且 `id == due.ownCommit.transitionId` 的列改成 `done(finalized, summary)`。它取代 `runner.rebased(epoch)`，並且與義務的清除在同一個交易內，所以 `rebasing` 只會在義務還存在時出現。
- `prune.run` 新增 `reconcile: ReconcileDue?` 欄位。`PruneLog.finish` 在同一個交易內完成上面的 meta 寫入。修剪中斷後，`recoverPrune` 完成第二階段時也一併完成這些寫入（`prune.run` 存在，代表義務的拉取已經完成）。

**呼叫端**：

- `E2eeManager.rebaseToEpoch(epoch, evidence)` 改為 `reconciler.request(...)` 接著 `reconciler.runDue()`。
- `beforeSync`：`refreshLocked`（含 §11.14.2 的結算）→ 閘門 → `settleUnverifiedLocked` → 若 `serverEpoch != applied`，而且不是 `e2ee.unverified.epoch == serverEpoch`，就 `request(serverEpoch, observation(status))` → **一律**呼叫 `runDue()`，先前留下的義務也在這裡完成。
- `cycleBody` 刪除 `META_RESYNC` 分支。pull 或 push 回 `isResyncRequired`（410）時，改為呼叫 `e2ee.handleGone(GoneEvidence(error.epoch, error.lastResetEpoch))`，它回傳 `ReconcileOutcome`：

  ```
  handleGone(gone):
    mark = reconciler.completionMark()
    refreshLocked()                       // 結算或補判定可能已在這裡完成某次對帳（reconciler 會記下）
    閘門（Locked／SetupRequired 丟 E2eeSyncPausedException）
    target = max(runtime.serverEpoch, gone.epoch ?: 0)
    request(target, EpochObservation(gone.epoch ?: target, gone.lastResetEpoch, "gone"))；request(target, observation(status))
    // epoch 沒變，而且這次 handleGone 期間沒有完成任何對帳：同 epoch 的 410（游標過期、墓碑清除）
    if (target == applied && reconciler.completedSince(mark).isEmpty()) request(target)   // 判定為 none 或 keep_all
    runDue()
    return Reconciled(reconciler.completedSince(mark))   // 一定是 Reconciled：呼叫端不再自己 resync
  ```

  `SyncV3Service.resyncUnlessNewEpoch` 改為呼叫 `e2ee.handleGone(gone)`，之後 push 照常再試一次。410 已經解析出的 `epoch` 與 `lastResetEpoch` 就是 `gone` 的觀察（第三點）。
- 重設與提交的回應：`request(result.epoch, EpochObservation(result.epoch, result.lastResetEpoch, "reset" 或 "commit"))`。
- `settleUnverifiedLocked`：拿到 `lastResetEpoch` 時改為 `request(range.epoch, observation)`（`appliedFrom = range.appliedFrom`），再呼叫 `runDue()`。

**第 3 項如何消除**：

- 重設的對帳若在 `refreshLocked` 裡完成，`completedSince` 會記住它，`handleGone` 不會再排一次 `none`。
- 重設的完整拉取中斷時，meta 裡記的是 `reason = reset`。只要義務還在，下次就照 reset 做完，不需要再讀到 `lastResetEpoch`。之後的狀態即使缺 `lastResetEpoch`，判定第 1 條也讓它維持 reset。
- 410 的 `epoch` 與 `lastResetEpoch` 已經以觀察的形式納入判定。

`SyncPuller.resync(change)` 刪除，拆成 `pullAll(fromZero, seen)`（既有）、`prune(seen, protect, finish)` 與 `keepUnseen(seen)`。`EpochChange` 由 `ReconcileReason` 取代。

#### 11.14.4 書庫快照的落盤邊界（第 4 項）

**持久化機制的現況**：

- `ShinsouRepository` 的變更立即發布到記憶體，`SnapshotPersistenceWorker` 透過合併通道在背景寫入。
- `flushPersistence()` 是可以等待的落盤邊界：寫入 JSON 檔與 C3 熱資料列，失敗時丟例外。
- `AppSnapshot.contentAuthorityProjectionMarkers` 原本就是「與投影在同一份原子快照內」的落盤收據（ShuYue 投影已在使用）。上限 10000 個，每個最長 256 字元。
- 內容資料庫與同步表共用 `contentDriver()`，但 JSON 檔不在 SQLite 交易內。C3-5 的 host 交易只在 `keepsHotApart` 時可用，而且每次冷資料變更都要把整份 JSON 記進 SQL，用在逐塊投影上成本太高。

**決定**：不讓快照與同步表在同一個交易內提交，改用「意圖 → 帶標記的快照 → 等待落盤 → 提交」，並以**已落盤快照裡的標記**決定是否往前完成。`data-repository` 的 API 不需要修改，只用既有的 `replaceSnapshotFromSyncIfRevision` 與 `flushPersistence`。

新表 `sync3_apply_intent`（§11.14.9）。一個投影回合（pass）有一個 `pass_id`，每一個改動了書庫的塊寫一列：`pass_id`、`chunk`（從 1 起算）、`outcomes_json`（`[(kind, key, pendingReason|null)]`）、`bindings_json`（新增與移除的分類綁定）、`works_json`（要 `rememberWork` 的 `(localId, key)`）。

快照裡的標記是 `sync-apply:v1:<passId>:<chunk>`。快照中只保留一個，寫入時取代前一個。

`applyUnappliedInternal` 的每一塊依序做：

1. `result = SyncApplier(snapshot, ctx).apply(chunk)`。`ctx.categoryBindings` = 已提交的綁定，加上本回合還沒提交的綁定（記憶體疊加），所以後面的塊認得前面剛建立的分類。
2. `result.changed == false`（沒有改書庫）：不寫意圖、不換快照，直接排進第 5 步的提交清單。
3. 一個交易寫入（覆寫）`sync3_apply_intent(passId, n, …)`。必須在快照可能被寫出之前完成。
4. `repository.replaceSnapshotFromSyncIfRevision(snapshot.revision, result.snapshot.withSyncApplyMarker(passId, n))`。回 null 就回到第 1 步重算，意圖列在下一次寫入時覆寫；次數用完時刪掉第 n 列。
5. 每 `APPLY_FLUSH_EVERY_CHUNKS = 16` 塊，以及回合結束時：`repository.flushPersistence()` 等待落盤（失敗就丟出，週期失敗，意圖保留），然後一個交易對 `chunk ≤ n` 的意圖執行 `setApplied`、`rememberWork`、`bind/unbindCategory`，加上第 2 步的清單，並刪除這些意圖列。

`recoverApply()` 是新增的恢復步驟，在所有週期入口執行，且早於 `recoverPrune()`：

```
rows = sync3_apply_intent 的全部列 ?: return
repository.flushPersistence()                 // 讓記憶體等於磁碟；失敗就丟出，什麼都不判定
j = repository.currentSnapshot 中 passId 相同的 sync-apply 標記的 chunk，沒有則為 0
交易{ chunk ≤ j 的意圖照第 5 步提交；所有意圖列刪除 }
```

為什麼正確：

- 啟動時 `currentSnapshot` 就是從磁碟讀回的快照，所以「標記 j 在磁碟上」等同於「第 1 到 j 塊的書庫變更都在磁碟上」：每一塊的快照都建立在前一塊之上，本機編輯會原樣帶著標記。背景寫入者在 flush 之前自行寫出某一塊也沒關係，恢復以它實際寫出的那一塊為準。
- **SQLite 先落盤、快照還沒寫**（第一種後果）：不會再發生，因為 `setApplied` 只在 flush 之後提交。
- **快照先落盤、`setApplied` 還沒提交**（第二種後果）：恢復時看到標記，就往前完成 `setApplied`。修剪的第二階段因此看到 `unapplied = 0`，往前完成而**不回滾**，所以不需要補回 `applyHistoryRemoval` 移掉的其他章節歷史。
- **回滾需要的資料**：會被回滾的只剩「投影沒有落盤」與「投影回 `Pending`」兩種。這兩種情況下磁碟上的書庫仍是原狀，回滾只需要原始的同步紀錄（已存在 `sync3_prune`）。也就是說，本設計讓回滾只發生在書庫沒被改動的情況，不必另外保存書庫資料。
- **備份還原**（`DIRECT` 取代）會讓標記消失：恢復時視為沒有落盤，紀錄維持 `unapplied`，之後重新投影。結果正確。

**`PruneLog.finish` 的規則**（取代 §11.13.5 的 finishPrune）。`now` 是修剪列在第二階段時的同步紀錄：

| `now` | 動作 |
|---|---|
| `null` | 不動 |
| 刪除暫存器不是這次的暫用墓碑（`clock != tomb_clock`：之後 `ingest` 寫入了伺服器的版本） | 不動，伺服器的紀錄優先 |
| 暫用墓碑、`unapplied == false`、沒有 dirty | 刪除同步列（往前完成） |
| 暫用墓碑、`unapplied == false`、有 dirty（投影之後才有的本機修改） | 保留 `now`（墓碑加上髒欄位），不回滾。書庫已反映這個修改，髒欄位由一般推送送出 |
| 暫用墓碑、`unapplied == true`（沒投影、`Pending`、搶不到快照） | 回滾：原始紀錄設 `unapplied = true`，疊上 `now` 的髒欄位與本機刪除（現行的 `rolledBack`） |

**恢復順序**：`recoverApply()` → `recoverPrune()` → 其他。`SyncPuller.recoverPrune()` 內部先呼叫 `recoverApply()`，所以既有的入口（`cycleBody`、`pullAll`、`applyUnapplied`、`pushAll`）自動依序執行。

**測試用掛鉤**：`SyncPuller.applyFault: ((ApplyPoint) -> Unit)?`，其中 `ApplyPoint = AfterIntent(n) | AfterPublish(n) | AfterFlush(n) | AfterCommit(n)`。

#### 11.14.5 format 2→3 遷移的修正（第 5 項）

**(a) 舊帳本**

- **修正第 3 步**（給仍在 format 2 的裝置）：舊 meta 的 `ledger`（`[{kind, key, seq, whole, …}]`，寬鬆解碼，不認得的欄位忽略）中，`whole == true` 的項目轉成 `sync3_e2ee_omission` 列：`scope = whole`、`fields_json = "[]"`、`auto = 項目的 auto ?: 0`、`status = confirmed`、`source_seq = seq`。`local_key` 優先用項目的 `localKey`；沒有時，`from` 不是盲化就用 `key` 本身，`from` 是盲化就以 `sync3_remote_key` 由 (kind, 遠端鍵) 反查本機鍵。只省略欄位的項目不轉（沒有欄位名稱）。
- **新欄位** `sync3_e2ee_transition.legacy_ledger`：
  - NULL：帳本完整，或這列不是遷移來的；
  - `partial`：有整筆項目找不到本機鍵，或有只省略欄位的項目；
  - `missing`：`ledger` 不存在或解碼失敗。

  `full_pass = 1` 照舊。
- **保守對帳**：`legacy_ledger != null` 的列收尾（`adopt`）時，對帳原因是 `commit_keep_unseen`（§11.14.3）。從零拉取之後，所有沒被伺服器送來、非 dirty 的存活紀錄都成為只留本機列（reason `legacy`），而不是被修剪。提交是忠實轉寫，所以沒被送來的存活紀錄正好就是被省略的那些；D7 自動省略的墓碑則直接刪除。
- **已經升到 format 3 的開發裝置**（帳本已被丟掉）：第 4 步把「未結束、`stage ∈ {committing, committed, rebasing}`、沒有任何 omission 列、`full_pass = 1`」的列標為 `legacy_ledger = 'missing'`。最壞的結果是多保留幾筆只留本機列，不會遺失資料。

**(b) 舊版孤兒 pending 的清理**

- `E2eeManager.restore()` 移除 `forgetOrphanedKeys()`。冷啟動時 `runtime.keyring` 是空的，任何以它為準的判定都不可靠。**啟動時不刪任何 pending 金鑰。**
- 孤兒（沒有未結束日誌列的 pending）只在 `refreshLocked` 讀到**同帳號（通過 Binding 核對）的權威狀態 S** 之後，在同一把鎖內處理。`TransitionSettler.forgetOrphans(S)` 取代 `forgetOrphans(url, user, upTo)`：

  | 孤兒 pending P | 動作 |
  |---|---|
  | `P.epoch == S.epoch`、S 有 keyring、`check(P) == S.keyring.check` | 沒有 active@S.epoch ⇒ 提升為 active（舊版已提交的轉換）；已有 ⇒ 刪除 P |
  | 其他 `P.epoch ≤ S.epoch` 的情況 | 刪除 |
  | `P.epoch > S.epoch`、`S.transition?.id == P.id` | 保留：伺服器仍在暫存它，UI 以「其他裝置的轉換」提供中止 |
  | `P.epoch > S.epoch`、伺服器沒有這個轉換 | 刪除：它從沒提交，以後也不會 |

- 讀取失敗、Locked 而 keyring 缺失、或狀態是 Unknown 時，什麼都不刪。

#### 11.14.6 App 穩定裝置身分與裝置變更（第 6 項）

**伺服器契約**（伺服器已定案：`docs/spec/passkey.md` §15、OpenAPI 的 `DeviceInfo`；以伺服器為準）：

- **欄位**：請求中 `device` 物件內的 `installationId`，UUID 字串，選填。不是 UUID 時回 `400 bad_request`。
- **適用端點**：所有帶 `device` 的 App 請求，即 `POST /auth/login`、`/auth/register`、`/auth/passkey/verify`、`/auth/register/passkey/verify`、`/web/app-auth/complete`。App 交接的裝置資訊在 `/web/app-auth/complete` 帶入，`/auth/app/token` 兌換時沿用。
- **沿用規則**：伺服器把 `sync_device_id` 定為 `app-<installationId>`，走 web 的 `claimDevice` 路徑。同帳號、同 `installationId` 重新登入時，沿用同一個 `device.id` 與 `syncDeviceId`，換新的 session，舊的 access token 與 refresh token 立即失效。並行登入只會產生一列。
- **不認領的情況**：在裝置管理刪除過、或登出過的裝置不會被認領。被撤銷的列由新列取代（新的 id），舊列名下的暫存轉換隨舊列 cascade 刪除。所以 D9 的「繼續」只適用於**沒有登出就重新登入**（session 過期、reauth、refresh 失敗）。登出後再登入一定是新裝置，伺服器上的舊轉換也已經不存在。
- **其他與 App 相關的新行為**：
  - App 的 `POST /auth/logout` 只在權杖所屬的 session 是該裝置目前的 session 時才撤銷裝置。
  - `DELETE /devices/{id}` 若目標在請求期間重新登入，回 `409 conflict`。App 把它當成「狀態變了」：重讀清單後交給 UI。
  - 伺服器已不再為「設定提交結果無法確認」回 503；App 照一般的暫時性錯誤處理任何 503（`isTransient`，並尊重 `retryAfterSeconds`）。鎖內的單次請求（§11.14.8）遇到暫時性錯誤，就放開鎖、退避之後重試。

**產生與儲存**：

```kotlin
// feature-sync commonMain
public fun interface SyncInstallationIdStore { public suspend fun loadOrCreate(): String? }   // null：平台存不了，就不送（等同舊行為）
```

`SyncV3Service.create(..., installationIds: SyncInstallationIdStore)`。第一次需要時讀取，之後快取在記憶體。格式是小寫 UUID v4（36 字元）。讀到格式不符的值就當作不存在，重新產生並覆寫。

| 平台 | 位置 | 理由 |
|---|---|---|
| Android | `noBackupFilesDir/sync-installation-id`（先寫暫存檔再 rename，確保原子） | 不進 Auto Backup，也不隨裝置轉移，避免兩台裝置從同一份備份還原出同一個 id；解除安裝就消失 |
| iOS | Keychain：service `dev.shinsou.sync.installation`、account `installation-id`、`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`、不設 synchronizable（沿用 `IosSyncKeychain`） | ThisDeviceOnly 不會被 iCloud 鑰匙圈或換機搬到另一台；重新安裝後可能還在，可以接受（D18） |
| Desktop | 應用資料目錄（與內容資料庫同一層）下的 `sync-installation-id` 檔 | 它不是秘密，也不是驗證因素；把整個設定目錄複製到另一台機器會一起複製，列為限制 |

它不放在 `sync3_meta`（`clearAll` 會清掉），也不放在任何會隨登出或清除同步資料而刪除的地方。登出、換帳號、清除同步資料都不碰它。

**傳送**：`WireDeviceInfo(name, platform, appVersion, installationId)`，由 `deviceInfo()` 帶上。`PasskeyDevice` 新增 `installationId`；`AppAuthClient` 依伺服器規格，把它放進交接的裝置資訊，在 `/web/app-auth/complete` 送出。

**登入後 `deviceId` 改變時的既有日誌**（同一個帳號；換成別的帳號時照舊由 `clearAll` 清除）：

- `completeSignIn` **不改**日誌的 `device_id`。刪除 `resumeBinding` 中「改掛到目前裝置」的寫入（§11.12 第七輪第 12(b) 點作廢）。日誌的 `device_id` 永遠是**原擁有者**。
- `SyncBinding` 新增 `ownerDeviceId`：日誌列的 `device_id`；不是轉換的工作就等於 `deviceId`。`verify` 分兩部分比對：
  - session：url、user、`META_DEVICE_ID == deviceId`、sessionKey、generation；
  - 日誌：列存在、未結束、`row.device_id == ownerDeviceId`。

  `TransitionJournal.matches` 改為比對 `ownerDeviceId`。
- `binding.ownsTransition = (ownerDeviceId == deviceId)`。暫存上傳、提交、`full_pass` **只在 owns 時允許**。查詢、`DELETE`、收尾（adopt／superseded）與 settleMissing 不要求 owns，因為伺服器的查詢與中止對帳號內任何裝置開放（D8）。
- `resume()` 遇到 `!ownsTransition` 時不驅動暫存，改走 `resumeForeignOwner`：

  | 伺服器（`GET /transitions/{id}`；404 時走 settleMissing） | 動作 |
  |---|---|
  | `committed` | `finalize`：pending 金鑰是這台的，可以採用 |
  | `staging` | 日誌不動。可見階段 `Paused(DeviceChanged)`，UI 說明「這個加密變更是在先前的登入發起的，這次登入無法繼續」，只提供「中止」 |
  | `aborted`／`expired` | `discardLocked`（原因 `Expired` 或 `ClosedElsewhere`） |
  | 404，`stage == starting`，帳號仍在 `fromEpoch` | 在鎖內以**目前裝置**重送開始（§11.14.7）。201 或 200 之後，同一把鎖、同一個交易把 `device_id` 改成目前裝置。這是唯一允許改擁有者的地方：伺服器剛確認這台是建立者 |
  | 其他 404 | 依 §11.13.8 |

  App 登出時本機日誌與金鑰已被清除（§11.12 第 8 點），所以這張表只處理「沒有登出就重新登入、而 `deviceId` 變了」的情況：
  - 這台被另一台在裝置管理中刪除後重新登入：被撤銷的列不會被認領，伺服器的轉換已隨舊列刪除，結果是 404；
  - 沒有 `installationId`（存不了，或伺服器忽略它）：舊裝置列可能仍是登入狀態，才會遇到 `staging`。
- **中止入口**：`abortTransition(id)` 對不是 owns 的列照 §11.13.8 的流程處理：鎖內 `requestAbort` → 用目前的 session 送 `DELETE` → 204 時在鎖內 `discardLocked`；`409 committed` 時 `finalize`；404 時 `settleMissing(Abort)`。這樣伺服器上的暫存一定會被處理，不會只丟掉本機日誌，卻讓「每位使用者最多一個暫存轉換」擋住新的轉換。
- 新增 `E2eePauseReason.DeviceChanged`（含 zh-TW 與 zh-CN 字串）。`prepareTransition` 遇到這個帳號已有未結束的列（不論擁有者）時，丟 `E2eeStateException`，訊息為「先完成或中止進行中的加密變更」。這與既有唯一索引的行為一致，只是訊息改清楚。

**`FakeSyncServer` 改成預設照真實語意**：

- 刪除 `reuseDeviceOnRelogin`。裝置列新增 `installationId` 與 `revoked`。登入、註冊、Passkey 兌換讀取 `device.installationId`（不是 UUID 時回 400）：
  - 找到同帳號、未撤銷的列 ⇒ 沿用；換新 session，該裝置舊的 access token 與 refresh token 全部失效；
  - 找到已撤銷的列 ⇒ 刪除舊列與它的轉換（cascade），新建一列；
  - 沒有 `installationId` ⇒ 一律新建。
- `logout`：只在權杖的 session 是裝置目前的 session 時，才撤銷呼叫者的裝置列（`revoked = true`，權杖失效），不刪除轉換。
- `DELETE /devices/{id}`：同樣是撤銷；目標在請求期間重新登入時回 409。
- 轉換的上傳與提交只接受建立者裝置，其他裝置回 404（與伺服器 §10.3.6 一致）。查詢與 `DELETE` 接受同帳號的任何裝置。
- 新增 `ignoresInstallationId = false`，模擬不認得這個欄位的舊伺服器：忽略它，一律新建。

#### 11.14.7 鎖內核對與寫入（第 7 項）

**規則**：任何刪除日誌列、或改變它的擁有權或階段的寫入，必須與前面的 Binding 核對在同一把週期鎖內完成。

鎖外只允許三種寫入：意圖、逐批結果與 `full_pass`，以及 `staging` ⇄ `needs_decision` 的階段切換。這些寫入都以 `transitionId＋generation＋ownerDeviceId` 限定，並在 SQLite 交易內重驗。

**重送開始**：`settleMissing` 判定為重送時，不再回到鎖外。改為在 `settleMissing` 的同一把鎖內呼叫 `resendLocked(binding)`：

```
row = journal.load(id) ?: Ignored；verify(binding)；require(row.stage == starting)
require(row.to == none || keyStore.loadPending(id)?.epoch == row.toEpoch)，否則 → 放開鎖後 abortRemote(KeyLost)
POST /transitions（withSession(binding)、單次、LOCKED_REQUEST_TIMEOUT_MILLIS）→ 回應後 verify
交易{ 列仍是 starting 且擁有者相符 → stage = staging（不是 owns 時同時寫 device_id = binding.deviceId） }
```

之後才放開鎖，執行 `drive(binding')`。`begin()` 改名為 `beginLocked(plan)`：呼叫端必須持鎖，函式開頭先 `check(hooks.holdsCycleLock())`。`resend()` 刪除，`Settled.Resend` 不再離開 `TransitionSettler`。

**丟棄**：`abortLocal`、`discardLocal` 與 `TransitionSettler.discard` 合併成一個要求持鎖的函式：

```kotlin
suspend fun discardLocked(binding: SyncBinding, allowed: Set<TransitionStage>, reason: E2eeAbortReason): Settled   // 呼叫端持鎖
  verify(binding)                                  // generation、sessionKey、帳號、擁有者
  交易{ row = load(id)；條件：row != null && row.open && row.stage in allowed && 擁有者相符 && tokens.currentGeneration == binding.generation
        → 刪除這個轉換的 transition、consent、omission、rejection、deferred 列 }       // journal.discard(binding, allowed)
  成功才 keyStore.discardPending(url, user, id)    // 先刪列再刪金鑰：中斷只會留下孤兒金鑰，由 §11.14.5 的規則清理
```

允許的階段：

| 原因 | 允許的階段 |
|---|---|
| 中止（204）、`aborted`／`expired`、`KeyLost`、`AccountChanged`（伺服器明說沒有提交） | `{starting, staging, needs_decision, aborting, committing}`，不建立只留本機列 |
| §11.13.8 的 `else` 分支與 `noneUnknown`、沒有確定刪除的 `abortRemote` | 同上，但 `committing` 的列先依 §11.14.2 建立只留本機列（第八輪偏離紀錄第 2 點） |
| `committed`、`rebasing` | **永遠不丟棄**，只能收尾或被取代 |

現在不持鎖的呼叫點（`closed()`、`resumeWith` 的 expired 分支、`abortRemote`）改為 `hooks.withCycleLock { discardLocked(...) }`。`abortRemote` 的 `DELETE` 留在鎖外，回應之後才取鎖。

**重啟時的 Binding**：`resumeBinding()` 建立 `SyncBinding(row.serverUrl, row.userId, deviceId = META_DEVICE_ID, generation = 目前, sessionKey = 目前, transitionId = row.id, ownerDeviceId = row.deviceId)`，並驗證列的帳號部分等於目前的登入。這一步不寫任何東西。

**同裝置重新登入**：假設在舊工作等待安全儲存期間發生同裝置重新登入（generation 變了，帳號與裝置相同）。舊工作的整段丟棄都在鎖內，所以重新登入只能排在它之前或之後：排在之前，舊工作在鎖內 verify 失敗，什麼都不刪；排在之後，舊工作已經完成，新的 generation 看到的是一致的狀態。

#### 11.14.8 提交的鎖範圍（第 11 項）

現行 `commit(run)` 整段持鎖，改為兩段。

**A 段（不持鎖，可以很長）**：

1. `settleIntents(run)`，整體時限 `SETTLE_INTENTS_BUDGET_MILLIS = 10 分鐘`，逾時則 `Paused(Network)`。
2. `GET /transitions/{id}`，用 `requests.send`：重試與退避都在鎖外。
3. 依結果分流：`committed` ⇒ 收尾；不是 `staging` ⇒ Closed；`progress.pending > 0` ⇒ Incomplete；帳本（從資料庫讀）與 `progress.omitted`／`omittedFields` 不符 ⇒ Mismatch。

這段的所有寫入都是 `journal.update(binding)` 類的寫入（交易內重驗 generation、擁有者、列未結束），日誌階段維持 `staging`。

**B 段（持鎖，有上限）**：`hooks.withCycleLock { withTimeoutOrNull(COMMIT_LOCK_BUDGET_MILLIS = 45_000) { … } }`

```
verify(run.binding)；require(ownsTransition)
row = load；require(row.stage == staging && !row.abortRequested)，否則停下（AbortRequested 或 SignedOut）
require(journal.unresolvedIntents(id).isEmpty())，否則 → 回 A 段（不消耗額度）
ledger = journal.ledger(id)；require(ledger 與 A 段看到的 progress 相同)，否則 → 回 A 段
journal.update(binding) { stage = committing }       // §11.14.2(a) 的意圖點
answer = POST …/commit（withSession(binding)、單次、withTimeout(LOCKED_REQUEST_TIMEOUT_MILLIS = 20_000)）
  200 且相符 → journal.markCommitted(id, answer, keepLocal = true)
             → finalizeLocked(binding, evidence)（其中的 GET /me/e2ee 也是單次、20 秒）
  transition_incomplete／omitted_mismatch → 交易{ stage = staging }；放開鎖，回 A 段（消耗一輪額度）
  暫時性失敗、逾時、讀不懂的 2xx → 日誌留在 committing；放開鎖，鎖外退避後回 A 段
                                           （A 段的 GET 會說明是否已經提交）
  確定的 4xx（404、closed、epoch_conflict…）→ 照既有的 signal 處理（在鎖內 discardLocked 或 settleMissing）
}
withTimeoutOrNull 回 null（預算用完）→ 當作結果不明：日誌留在 committing，Paused(Network)，由 resume 收尾
```

- 同步週期與登入最多被一次 B 段擋住（不超過 45 秒），而不是 5 次 × 45 秒再加上退避。
- `beginLocked`、`resendLocked`、`settleMissing`、`finalizeLocked` 與重設在鎖內發出的請求，也都改為單次、`LOCKED_REQUEST_TIMEOUT_MILLIS`，重試一律在鎖外進行。
- `TransitionRequests` 新增 `sendOnce(binding, timeoutMillis)` 供鎖內使用：不重試，也不等待。

**為什麼不會重新引入 M8 與第 7 項的身分問題**：

- A 段沒有任何刪除、改擁有者或進入 `committing` 的寫入。它只寫以 transitionId＋generation＋擁有者限定、在交易內重驗的列，所以換帳號之後延遲到達的 A 段結果寫不進去。
- B 段開頭重新 verify，並重新從資料庫讀帳本與意圖，不信任 A 段的記憶體結果；A 段的 `progress` 只拿來比對。
- 提交與 `markCommitted` 在同一把鎖內，登入只能排在它之前或之後。

#### 11.14.9 資料表與 meta（format 4）

**決定：升到 format 4（新增第 4 步），不改寫 format 3。** 理由：

- 開發裝置上已經有 format 3（第七輪實作與測試跑過）。
- 本次要對既有的表 `sync3_e2ee_transition` 加欄位，而 `CREATE TABLE IF NOT EXISTS` 補不了欄位；改寫 format 3 會讓這些裝置缺欄位。
- 已經存在的 `resync` meta 要轉成義務，已被丟掉帳本的列要標成 `legacy_ledger = 'missing'`，這些都只能放在一個會在 format 3 裝置上執行的步驟裡。

第 3 步本身也一併修正（§11.14.5），給仍在 format 2 的裝置使用。

第 4 步 `addDurabilityJournals`，每一句都可以重做：

```sql
CREATE TABLE IF NOT EXISTS sync3_apply_intent(          -- §11.14.4
  pass_id TEXT NOT NULL, chunk INTEGER NOT NULL,
  outcomes_json TEXT NOT NULL, bindings_json TEXT NOT NULL DEFAULT '{}', works_json TEXT NOT NULL DEFAULT '[]',
  created_at INTEGER NOT NULL,
  PRIMARY KEY(pass_id, chunk)
) WITHOUT ROWID;

-- 第 9 項：已定位的拒絕（依來源版本）；寫入同意或來源 seq 改變時刪除
CREATE TABLE IF NOT EXISTS sync3_e2ee_rejection(
  transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, source_seq INTEGER NOT NULL,
  scope TEXT NOT NULL, fields_json TEXT NOT NULL DEFAULT '[]',
  reason TEXT NOT NULL, detail TEXT, local_key TEXT, located_at INTEGER NOT NULL,
  PRIMARY KEY(transition_id, kind, key)
) WITHOUT ROWID;

-- 第 9 項：二分預算用完、還沒定位的紀錄（依來源版本）
CREATE TABLE IF NOT EXISTS sync3_e2ee_deferred(
  transition_id TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL, source_seq INTEGER NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
  PRIMARY KEY(transition_id, kind, key)
) WITHOUT ROWID;

-- 第 10 項：一般 push 整批 422／413 時還沒定位的候選（已定位的照舊停放在 sync3_record.reject_reason）
CREATE TABLE IF NOT EXISTS sync3_push_deferred(
  kind TEXT NOT NULL, key TEXT NOT NULL, seq INTEGER NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0, since INTEGER NOT NULL,
  PRIMARY KEY(kind, key)
) WITHOUT ROWID;

-- 既有表的新欄位（先以 PRAGMA table_info 判斷是否已存在）
ALTER TABLE sync3_e2ee_transition ADD COLUMN legacy_ledger TEXT;                      -- NULL | partial | missing
ALTER TABLE sync3_e2ee_transition ADD COLUMN rounds_spent INTEGER NOT NULL DEFAULT 0;  -- 第 9 項：D2 額度持久化

-- 資料轉換
UPDATE sync3_e2ee_transition SET legacy_ledger = 'missing'
  WHERE stage IN ('committing','committed','rebasing') AND full_pass = 1
    AND NOT EXISTS (SELECT 1 FROM sync3_e2ee_omission o WHERE o.transition_id = sync3_e2ee_transition.id);
-- meta resync = 1 → sync.reconcile{reason = keep_all, appliedFrom = applied, target = e2ee_enc_epoch ?: applied}；刪除 resync
```

- `SyncV3.sq` 同步加入這些表與欄位，新安裝直接就是 format 4。`unrecordedVersion`：有 `sync3_apply_intent` ⇒ 4，有 `sync3_e2ee_transition` ⇒ 3，有 `sync3_remote_key` ⇒ 2，否則 1。
- `clearAll()` 加上 `sync3_e2ee_rejection`、`sync3_e2ee_deferred` 與 `sync3_push_deferred`。`sync3_apply_intent` 屬於書庫投影，處理方式見下。
- **登出、換帳號時的 `sync3_apply_intent`**：在 `clearAll` 之前、同一把鎖內先執行 `recoverApply()`（flush 之後提交或丟棄），再清表。flush 失敗時仍然清表，因為帳號資料必須清掉；代價是那些紀錄不再存在，但它們屬於即將被清除的帳號，沒有實際損失。
- 日誌的每一種結束（`markDone`、`discard`）都一併刪除該轉換的 `sync3_e2ee_rejection` 與 `sync3_e2ee_deferred` 列。

新的 meta 鍵（補進 §11.13.2 的表）：

| 鍵 | 內容 | 寫入／清除 |
|---|---|---|
| `session.slot` | `a` 或 `b` | 登入的交易寫入（§11.14.1）；`clearAll` 清除 |
| `sync.reconcile` | `ReconcileDue`（§11.14.3） | `request` 寫入；`runDue` 的最後一個交易（或修剪第二階段的交易）清除 |
| `prune.run` | 新增 `reconcile: ReconcileDue?` | 同 §11.13.2 |
| （移除）`resync`、`access_expires_at` | — | 第 4 步刪除 `resync`；`access_expires_at` 在權杖轉換時刪除 |

#### 11.14.10 啟動與週期入口的恢復順序

`SyncV3Service.start()`（不持鎖）：

1. `tokens.load()`：載入權杖槽，必要時轉換舊權杖（§11.14.1）。
2. `e2ee.restore()`：只依日誌設定可見階段（含 `Paused(DeviceChanged)`），並載入未判定區間。**不刪任何金鑰。**
3. 已登入而且有未結束的日誌列 ⇒ 呼叫 `resumeTransition()`（它自己取鎖）。

每個週期入口（`cycleBody` 第一行、`pullAll`、`applyUnapplied`、`pushAll`，全部持鎖）：

1. `recoverApply()`（§11.14.4）。
2. `recoverPrune()`：完成修剪的第二階段；`prune.run.reconcile` 存在時，在同一個交易內完成義務。
3. `beforeSync`：`refreshLocked`（§11.14.2 的結算 → 金鑰清理 → 孤兒處理）→ 閘門 → 補判定 → 必要時 `request` → `runDue()`（有義務就在這裡完成）。
4. pull 與 push；遇到 410 就呼叫 `handleGone`。

#### 11.14.11 實作清單（給 Sonnet）

**新增**

| 檔案或類別 | 內容 |
|---|---|
| `sync/v3/SyncReconciler.kt` | `ReconcileDue`、`ReconcileReason`、`EpochObservation`、`OwnCommit`、`ReconcileJudge.judge`（純函式）、`SyncReconciler.request/runDue/completionMark/completedSince/load` |
| `sync/v3/SyncApplyJournal.kt` | `sync3_apply_intent` 的存取（`put(passId, n, …)`、`commitUpTo(passId, n)`、`rows()`、`clear()`）；`AppSnapshot.withSyncApplyMarker(passId, n)`、`AppSnapshot.syncApplyChunk(passId)`；`recoverApply(repository, store)` |
| `sync/v3/SessionSlots.kt` | `StoredSession`（可序列化）、`slotKey`、舊鍵轉換 `migrateLegacyTokens` |
| `sync/v3/SessionView.kt` | `SessionView`，以及 `SyncSessionTokens.withSession(expected, block)` |
| `sync/v3/SyncInstallationIdStore.kt` | 介面，以及給測試用的 `InMemorySyncInstallationIdStore` |
| `composeApp/.../AndroidSyncInstallationIdStore.kt`、`IosSyncInstallationIdStore.kt`、`desktop/DesktopSyncInstallationIdStore.kt` | §11.14.6 的三種平台實作 |
| `sync/v3/DurabilityJournalsMigration.kt` | format 4 的第 4 步（§11.14.9） |

**修改**

| 類別 | 修改 |
|---|---|
| `SyncSessionTokens` | 依 §11.14.1 實作：權杖槽、提交點、`NonCancellable`、`withSession`、`load()`；刪除 `Held`、`restore`、`restoreValue`、`META_ACCESS_EXPIRES` |
| `SyncV3Service` | `completeSignIn` 回傳 `SyncBinding`，`commitIdentity` 與 `afterCommit` 分開；`logout` 改用 `withSession`，在 `clearAll` 之前先 `recoverApply`；`cycleBody` 移除 `META_RESYNC`；`resyncUnlessNewEpoch` 改為 `e2ee.handleGone(gone)`；`deviceInfo()` 帶 `installationId`；`create(..., installationIds)`；所有鎖外的 `authed` 改用 `withSession` |
| `SyncSignInIdentity` | `writeSignInIdentity(address, session, loginGeneration = sessionKey)` |
| `SyncPasskeyClient`、`AppAuthClient`、`PasskeyDevice` | 依 §11.14.1：在鎖內 `captureBinding`、`withSession(binding)`、PRF 的寫入帶 Binding；`installationId` 放進交接的裝置資訊 |
| `SyncWire` | `WireDeviceInfo.installationId: String? = null` |
| `SyncBinding` | 新增 `sessionKey`、`ownerDeviceId`、`ownsTransition`；`verify` 依 §11.14.6；`capture` 讀取 `login_generation` |
| `TransitionJournal` | `protectedLocalKeys(url, user)`；`discard(binding, allowed)`（交易內檢查 generation、階段、擁有者）；`requestAbort` 不改 `committing`；`keepOnThisDevice` 改為 internal；`finishOwn(due)`；`setOwner(binding, deviceId)`（只給 `resendLocked`）；`matches` 比對擁有者；結束時刪除 rejection 與 deferred 列；`rounds_spent` 與 `legacy_ledger` 的讀寫 |
| `TransitionSettler` | `settleCommittingLocked`；`adopt(…, fresh)`；`forgetOrphans(S)`；`discardLocked`；`resendLocked`；`noneUnknown` 改為保守建立只留本機列；`settleMissing` 內部處理重送；刪除 `rebased` |
| `E2eeTransitionRunner` | `beginLocked`；`resumeForeignOwner`；`commit` 拆成 A、B 兩段（§11.14.8）；`resumeBinding` 不寫入；`abortLocal` 改呼叫 `discardLocked`；刪除 `resend`；`spendRound` 寫入 `rounds_spent`（第 9 項可使用） |
| `TransitionStaging` | `TransitionRequests.sendOnce`；`settleIntents` 加整體時限 |
| `E2eeManager` | `restore()` 不刪金鑰；`refreshLocked` 依序：讀取 → `settleCommittingLocked` → `tidyKeys` → `forgetOrphans(S)` → 補判定；`rebaseToEpoch` 改走 `reconciler`；`handleGone(gone): ReconcileOutcome`；`beforeSync` 一律呼叫 `runDue`；新增 `captureBinding()`；`unlockWithPrf(binding, …)`、`addPrfWrap(binding, …)`、`changeKeyring(binding, …)`；`onSignedIn` 只在提交後被呼叫；刪除 `forgetOrphanedKeys`、`matchesAccount`、`evidenceFor`（改為 `OwnCommit`） |
| `E2eeStatusReader` | `adoptCandidateId` 只回報沒有日誌列的孤兒 |
| `SyncPuller` | 刪除 `resync`；`prune(seen, protect, finish)`；`keepUnseen(seen)`；投影改用 §11.14.4 的意圖與標記；`recoverPrune` 先呼叫 `recoverApply`；新增 `applyFault` |
| `SyncPruneLog` | `finish` 依 §11.14.4 的規則表；`PruneRun.reconcile`，在同一個交易內完成義務 |
| `TransitionJournalMigration` | 依 §11.14.5 轉換帳本、設定 `legacy_ledger` |
| `SyncV3Schema`、`SyncV3.sq`、`SyncV3Store` | format 4；新表與欄位的 DDL 與查詢；`clearAll` |
| `E2eeTransition.kt` | `E2eePauseReason.DeviceChanged` |
| `ui-sync/.../E2eeTransitionUi.kt`、`E2eeCard.kt` | `DeviceChanged` 的說明與只能中止的按鈕；登入未完成的訊息（zh-TW／zh-CN） |
| `FakeSyncServer`（測試） | 依 §11.14.6；`ignoresInstallationId`；兩台伺服器實例可以斷言收到的 Authorization |
| `InMemoryKeyValues`（測試） | `beforePut` 與 `afterPut` 可以丟例外或取消呼叫者 |

**刪除**：`SyncSessionTokens.Held/restore/restoreValue`、`META_ACCESS_EXPIRES`、`META_RESYNC`、`SyncPuller.resync`、`EpochChange`、`EpochEvidence.judge`、`E2eeManager.forgetOrphanedKeys/matchesAccount`、`E2eeTransitionRunner.resend/rebased`、`TransitionSettler.rebased`、`FakeSyncServer.reuseDeviceOnRelogin`、`resumeBinding` 裡改寫裝置的那一行。`KEY_ACCESS_TOKEN` 與 `KEY_REFRESH_TOKEN` 只留給舊權杖轉換讀取。

**每一項的修法對照**

| # | 修法（位置） |
|---|---|
| 1 | 權杖槽＋SQLite 指標作為唯一提交點，expiry 放進槽內，提交後 `NonCancellable`、不回滾；`withSession` 一次取出 URL 與權杖；PRF 寫入在鎖內核對 Binding（§11.14.1） |
| 2 | `committing` 只在鎖內寫入；提交回應先 `markCommitted`；`refreshLocked` 在任何對帳之前先 `settleCommittingLocked`；修剪的保護集合納入未結束日誌的帳本（§11.14.2） |
| 3 | 持久的 `sync.reconcile` 義務（目標、原因、證據）；`ReconcileJudge` 中 reset 不可撤銷；`handleGone` 回報已完成的對帳；410 的證據納入判定（§11.14.3） |
| 4 | 投影改為意圖 → 帶標記的快照 → `flushPersistence` → 提交；`recoverApply` 依磁碟上的標記往前完成；修剪的第二階段在投影落盤後不回滾（§11.14.4） |
| 5 | 遷移可辨識的整筆省略鍵並標記 `legacy_ledger`，缺保護資料就用 `commit_keep_unseen`；孤兒 pending 只在讀到權威狀態之後清理（§11.14.5） |
| 6 | `installationId`（三平台儲存）；日誌保留原擁有者，`ownerDeviceId` 區分可以做的事；`Paused(DeviceChanged)` 只能中止；`FakeSyncServer` 改成真實語意（§11.14.6） |
| 7 | `resendLocked`、`discardLocked` 在鎖內核對並寫入，限定 generation 與允許的階段；重啟時以原擁有者建立 Binding（§11.14.7） |
| 11 | 提交拆成 A 段（鎖外：掃描、重傳、退避）與 B 段（鎖內：核對、單次提交、收尾，45 秒上限）（§11.14.8） |

#### 11.14.12 必須新增的測試

新檔：`SyncV3SessionAtomicityTest.kt`、`SyncV3SnapshotDurabilityTest.kt`、`SyncV3E2eeSevenRoundTest.kt`，都放在 `feature-sync/src/desktopTest`，沿用 `SyncTestSupport` 與 `FakeSyncServer`；遷移的案例放在 `SchemaMigratorTest`。

除非另有說明，每個案例都要斷言：本機書庫（收藏、分類、進度、歷史）、`sync3_record`、金鑰（active 與 pending 的 epoch 集合）、日誌列、`sync.reconcile`、`sync3_apply_intent`，以及伺服器上的資料。

**A. 登入寫入的每一步失敗或被取消**（`SyncV3SessionAtomicityTest`）

1. 槽寫入失敗 ⇒ 舊身分與舊權杖仍可用（同步一次成功），generation 與記憶體狀態不變。
2. 槽寫入之後呼叫者被取消 ⇒ 同第 1 點；之後重新登入可以成功。
3. 槽寫入之後「行程結束」（丟棄 service，用同一個 store 與 keyValues 建新的）⇒ 舊帳號配舊權杖。
4. 身分交易失敗（換帳號時，`clearAll` 之後 `writeSignInIdentity` 丟例外）⇒ 舊帳號的資料還在，權杖是舊的，指標沒動。
5. 交易提交之後、記憶體切換之前結束 ⇒ 重啟後是新帳號配新權杖。
6. 提交之後 `afterCommit` 丟例外 ⇒ 新身分仍然生效，不回滾。
7. 舊槽刪除失敗 ⇒ 下次啟動時清掉。
8. 只有舊鍵與 `access_expires_at` ⇒ 第一次請求成功，權杖轉進槽 a，舊鍵被刪；轉換中途結束後重跑，結果相同。
9. 槽內的 `sessionKey` 與 `login_generation` 不符 ⇒ 當作過期，不使用。
10. 同帳號、同 `installationId` 的交易失敗 ⇒ 舊權杖在伺服器端已失效，下一次請求進入 `sessionExpired`，本機資料保留。
11. Passkey 管理：`listPasskeys` 在等 `authMutex` 時換到另一台伺服器的帳號 ⇒ 請求不會送到舊伺服器，也不會帶新權杖（兩台 `FakeSyncServer` 實例斷言收到的 Authorization）。
12. PRF：Passkey 登入 A 之後、`unlockWithPrf` 之前換成 B ⇒ B 不被解鎖，K_prf 被清除。`enrollPrf` 交接進行中換帳號 ⇒ 不寫 B 的 keyring。

**B. 提交成功但回應遺失，與同步週期競速**（`SyncV3E2eeSevenRoundTest`）

1. 轉成 `none`，帳本有整筆省略 X，提交的回應遺失，同步週期先拿到鎖 ⇒ X 仍在本機，`sync3_local_only` 有 X，轉換為 Finalized（伺服器有回 `lastResetEpoch`）。
2. 同上，但伺服器不回 `lastResetEpoch` ⇒ X 仍在，進入未判定區間，日誌仍是 `committing`；之後 `resume` 收尾，X 成為只留本機。
3. 轉成 e2ee，帳號已被別台推到更新的 epoch ⇒ `superseded`，X 保留。
4. 提交回 200，但之後的 `GET /me/e2ee` 失敗 ⇒ 日誌為 `committed`，X 已是只留本機；接著週期收到 410（`none`）⇒ X 不被修剪。
5. 日誌在 `committing` 時發生 `none` 對帳（用的是較早的狀態）⇒ 保護集合擋住 X。
6. `committing` 期間使用者要求中止 ⇒ 階段不變；提交已成功 ⇒ Finalized，UI 顯示「已完成，無法中止」。

**C. 410 夾著重設**

1. applied = 2；別台先重設到 3、再啟用到 4；這台收到 410（epoch = 4，lastResetEpoch = 3）⇒ 只做一次 reset 對帳、沒有任何修剪、全部重推。沒有可標髒欄位的乾淨列（只有刪除暫存器的墓碑等）仍然存在。
2. 未判定區間存在時收到 410 夾重設 ⇒ 重設在 `refreshLocked` 內完成，`handleGone` 不再跑 `none`（斷言 `completedSince` 與修剪次數為 0）。
3. 重設的完整拉取在第 n 頁中斷 ⇒ 重啟後伺服器的狀態缺 `lastResetEpoch`，仍然完成 reset，不修剪。
4. 410 的 `lastResetEpoch` 比 `GET /me/e2ee` 新（伺服器在兩次請求之間重設）⇒ 以 410 的觀察判定為 reset。
5. epoch 沒變的 410（游標過期）⇒ `none` 修剪照常；未判定時改為 `keep_all`。
6. `markAllRecordsDirty` 中途結束 ⇒ 重做。
7. 中斷在修剪第二階段之前 ⇒ `recoverPrune` 在同一個交易內完成義務，applied epoch 正確。
8. `META_RESYNC = 1` 的 format 3 資料庫 ⇒ 轉成 `keep_all` 義務，不修剪。

**D. 每個持久化寫入點之間被結束，包括書庫快照的落盤**（`SyncV3SnapshotDurabilityTest`）

使用真實的 `openSnapshotPersistence`、`SqlHotStateStore`（檔案型 JDBC SQLite），以及暫存目錄裡的 `SnapshotFile`。「結束」的做法是丟棄 repository 與 service：不呼叫 `closePersistence`，取消它的 scope，然後從磁碟重開。

1. 一般投影，在五個點結束：`AfterIntent`、`AfterPublish`（背景寫入者還沒寫）、`AfterPublish`（背景寫入者已寫出）、`AfterFlush`、`AfterCommit` ⇒ 重開之後，書庫收藏與 `sync3_record.unapplied` 一致，最終書庫有新的收藏。
2. 修剪（移除收藏，`applyHistoryRemoval` 移掉其他章節的歷史），在同樣五個點結束 ⇒ 已落盤的移除往前完成，歷史不會只還原一半；沒落盤的回滾後重新投影，書與歷史都在，因為磁碟上本來就在。
3. 兩種儲存模式各跑一次：C3（`keepsHotApart`）與 WholeJson（`OFF_SWITCH`）。
4. flush 失敗（`SnapshotFile.save` 丟例外）⇒ 週期失敗，意圖保留；下一次 flush 成功後完成。
5. 投影期間有本機編輯（CAS 失敗後重算）⇒ 標記只出現在成功的那一次。
6. 投影之後、第二階段之前有本機修改 ⇒ 保留墓碑加上髒欄位，不回滾。
7. §11.13.13 第 7 點（`rebasing` 期間修剪中斷）在真實持久化的書庫上重跑。
8. 登出時還有未提交的意圖 ⇒ 先處理意圖，再清表。

**E. format 2→3（以及 3→4）遷移於各階段**（`SchemaMigratorTest` 與 `SyncV3E2eeSevenRoundTest`）

1. 舊 meta 的 `phase` 為 `starting`、`staging`、`committing`，各搭配四種帳本：完整、部分（盲化項目缺 `localKey`，分有與沒有 remote key 對應）、缺少、無法解析 ⇒ 斷言 omission 列與 `legacy_ledger`。
2. `committing`，伺服器已提交，回應遺失 ⇒ 升級後 `resume`：帳本完整時，被省略的紀錄成為只留本機；`legacy_ledger` 不是 null 時走 `commit_keep_unseen`：沒被送來的存活紀錄都保留，墓碑刪除。兩種都沒有任何紀錄被修剪。
3. 舊 meta 無法解析、pending AMK 還在、伺服器已在那個 epoch ⇒ 冷啟動（還沒連線）之後 pending 仍在；第一次 refresh 之後提升為 active，狀態 Unlocked。
4. 同上，但伺服器仍在暫存那個 id（epoch 還沒到）⇒ 保留；伺服器沒有這個轉換 ⇒ 刪除。
5. format 3 的開發裝置：沒有 omission 列的 `committing` 列 ⇒ 第 4 步標為 `missing`。
6. 3→4 中途結束後再跑一次 ⇒ 結果相同。

**F. 真實語意下的同帳號重新登入**（`FakeSyncServer` 預設語意）

1. 有 `installationId`、沒有登出、session 過期後重新登入（轉換在暫存中）⇒ `deviceId` 不變，轉換繼續，提交成功。
2. 有 `installationId`，這台裝置被另一台在裝置管理中刪除（session 失效，`sessionExpired`，本機資料保留），之後重新登入 ⇒ 被撤銷的列不會被認領：新的 `deviceId`，伺服器的轉換已隨舊列刪除 ⇒ 日誌走 settleMissing：仍在 `fromEpoch` 且是 `starting` ⇒ 以目前裝置重送、改寫擁有者；是 `staging` ⇒ 丟棄（pending 刪除）。另測「先登出再登入」：登出已清掉本機日誌與金鑰（§11.12 第 8 點），新登入是新的 `deviceId`，可以直接開始新的轉換，伺服器上沒有殘留的暫存。
3. 沒有 `installationId`（`SyncInstallationIdStore` 回 null）、session 過期後重新登入 ⇒ 新的 `deviceId`，舊裝置列仍是登入狀態，伺服器的轉換還在 ⇒ `Paused(DeviceChanged)`，`resume` 不上傳；按「中止」⇒ `DELETE` 回 204，日誌與 pending 清除，之後可以開始新的轉換。
4. 同第 3 點，但舊轉換其實已提交（回應遺失）⇒ `resume` 自動 `finalize`，採用新金鑰。
5. 同第 3 點，伺服器忽略 `installationId`（`ignoresInstallationId`）⇒ 結果同第 3 點。
6. 換成另一個帳號 ⇒ `clearAll`，日誌被清除（行為不變）。
7. 登出、清除同步資料之後，`installationId` 不變；格式錯誤的檔案會被重寫；三個平台的儲存各有單元測試。
8. `theSameAccountSigningInAgainAtAnyRequestKeepsTheJournalAndGoesOnFromIt` 不再依賴 `reuseDeviceOnRelogin`，改成「有 `installationId`」與「沒有」兩組。

**G. 提交期間登入不被長時間阻塞**

1. A 段的 `GET /transitions` 被延遲（`onResponse` 掛鉤，等待 5 分鐘的虛擬時間），或連續 5xx 退避 ⇒ 另外發起的 `login()` 在 1 秒（測試時鐘）內完成。
2. B 段的 `POST commit` 被卡住 ⇒ 登入等待時間不超過 `COMMIT_LOCK_BUDGET_MILLIS`；預算用完後日誌留在 `committing`，之後 `resume` 收尾（伺服器實際已提交與未提交兩種都要測）。
3. A 段正在對大量來源跑 `settleIntents` 時登入 ⇒ 登入立即完成；A 段之後的寫入被交易拒絕（generation 變了），B 段 verify 失敗，新帳號沒有被寫入任何東西。
4. A 段期間同帳號重新登入 ⇒ 舊工作停止，新 generation 的 `resume` 從日誌接續，只提交一次。

**H. 鎖內核對（第 7 項）**

1. 判定要重送之後、`POST` 的回應回來之前，同帳號重新登入 ⇒ 回應之後 verify 失敗，不寫入 `staging`。
2. `abortLocal` 在等 `discardPending` 時（`KeyValueStore` 掛鉤延遲）發生同裝置重新登入，新 generation 恢復同一個 id ⇒ 舊工作不刪列。
3. `discardLocked` 拒絕 `committed` 與 `rebasing` 的列。
4. 重啟後的 Binding 帶原擁有者；`ownsTransition == false` 時不上傳。

§11.13.13 的全部測試仍須通過；用到 `reuseDeviceOnRelogin` 的案例依 F.8 改寫。

#### 11.14.13 仍存在的限制

- **登入仍可能等一個一般同步週期。** 大帳號的 pull 或 push 可能持有週期鎖好幾分鐘。本節只限制了轉換的 B 段，讓一般週期在步驟之間讓出鎖給登入，是另一項工作。
- **`installationId` 的複本。** 桌面設定目錄被複製到另一台機器時，兩台會共用同一個 id，伺服器會讓它們輪流把對方登出。iOS 的 Keychain 在重新安裝後可能還在（這是預期行為）。
- **舊伺服器或存不了 id 時，每次重新登入都會換裝置。** 舊轉換只能由使用者中止（`Paused(DeviceChanged)`）；已經提交的會自動收尾。
- **`commit_keep_unseen` 可能多保留一些只留本機列。** 只發生在遷移前帳本就遺失的列；這些列要等伺服器再送來同鍵的紀錄，或使用者修改它們，才會解除。
- **非 C3 儲存的 flush 成本。** 每 16 塊與回合結束時都要寫整份 JSON，大型初次同步會比以前慢。
- **同帳號、同 `installationId` 登入的交易失敗之後，舊工作階段已在伺服器失效。** 使用者必須再登入一次。
- **§11.13.14 的其他限制照舊**，只有兩條被取代：「書庫快照與同步表不在同一個交易」由 §11.14.4 取代；「補傳額度只在記憶體」由 `rounds_spent` 取代（由第 9 項的實作者決定是否使用）。

#### 11.14.14 取捨決定（2026-11-29 已決定）

D17–D21 已於 2026-11-29 由使用者決定，全部採用下表的建議選項。

另外，伺服器第九輪修正決定移除「設定提交結果無法確認時回 503」的機制：依政策判斷的路徑改在交易內直接讀設定。因此本章提到這個 503 的地方（§11.14.6 的契約、`FakeSyncServer.unconfirmedConfig`、§11.14.12 的 503 測試、§11.14.15）都不再適用。App 仍以一般暫時性錯誤處理任何 503。

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D17 | Schema 版本 | (a) 升到 format 4（新增步驟）；(b) 改寫 format 3 | **(a)**：開發裝置已有 format 3，而且要對既有的表加欄位 |
| D18 | iOS 的 `installationId` 放哪裡 | (a) Keychain ThisDeviceOnly（重新安裝後可能保留）；(b) App 容器內的檔案（可能隨 iCloud 備份還原到另一台） | **(a)**：不會被複製到另一台裝置；保留跨重新安裝反而少一個舊裝置列 |
| D19 | 提交在鎖內的上限 | (a) 單次請求 20 秒、整段 45 秒，逾時視為結果不明；(b) 不設上限 | **(a)**：登入最多等 45 秒，結果不明由既有的 `committing` 恢復路徑處理 |
| D20 | 帳本不完整的遷移列提交之後 | (a) `commit_keep_unseen`：沒被送來的存活紀錄全部只留本機；(b) 交給使用者逐筆決定 | **(a)**：只影響開發版升級的極少數情況，不會遺失資料 |
| D21 | 投影的落盤頻率 | (a) 每 16 塊與回合結束；(b) 每一塊；(c) 只在回合結束 | **(a)**：(b) 的成本太高；(c) 在大型同步中斷時要重做太多 |

#### 11.14.15 與伺服器契約的對照

本節新增使用的契約只有 `installationId` 與 `installationSecret`（伺服器 `docs/spec/passkey.md` §15、OpenAPI 的 `DeviceInfo`），內容如 §11.14.6 與第九輪的修訂（見 §11.12 第九輪偏離紀錄）；欄位放在 `device` 物件內，適用所有帶 `device` 的 App 請求。另外依伺服器第八輪的行為：

- App 登出只在 session 是裝置目前的 session 時才撤銷；
- `DELETE /devices/{id}` 遇到目標同時重新登入時回 409；
- 伺服器已移除「設定提交結果無法確認時回 503」；App 對任何 503 仍照一般暫時性錯誤處理。

§11.13.15 列出的其他契約沒有變。轉換的上傳與提交仍只允許建立者裝置，查詢與中止對帳號內任何裝置開放；本節的 `ownerDeviceId` 依賴這一點。若伺服器改成連查詢也限定建立者，非 owns 的 `GET /transitions/{id}` 會回 404，改走 settleMissing（先讀帳號狀態再判定），結果仍然正確，只是不會自動收尾已提交的舊轉換，要等使用者按「中止」，或下一次讀取狀態時以 check 採用。

### 11.15 同步憑證儲存與輪替（第九輪 App 複審，2026-11-29）

本節處理複審在憑證層找到的第 3、4、5、6、7、10 項，以及 Linux 無法登入的問題。本節取代 §11.12 第九輪偏離紀錄第 1、9、11 點中與儲存、讀取失敗、安裝密鑰儲存方式相關的規定，也取代 §11.14.6 表格裡「Desktop：id 檔」那一列。`SyncSessionTokens` 的提交點（§11.14.1）不變。

**共同原則**：同步憑證不再經過會把錯誤變成 `null` 的 `KeyValueStore.getString`。讀取結果一律分成三種：缺值、損毀、暫時不可用。只有「確認缺值」或「確認損毀」才能造成 expire 或重建。「暫時不可用」永遠保留原值、丟出可重試的錯誤。

#### 11.15.1 `SyncSecretStore` 與三種讀取結果（第 4 項）

```kotlin
// feature-sync commonMain：dev/shinsou/kmp/sync/v3/SyncSecretStore.kt
public sealed interface SecureRead {
    public class Present(public val value: String) : SecureRead { override fun toString() = "Present(***)" }
    public data object Missing : SecureRead
    public class Corrupt(public val reason: String, public val cause: Throwable? = null) : SecureRead     // 永遠讀不回來
    public class Unavailable(public val reason: String, public val cause: Throwable? = null) : SecureRead // 現在讀不到，之後可能可以
}
public enum class SecretProtection { Protected, PlainFile }
public interface SyncSecretStore {
    public val protection: SecretProtection
    public suspend fun read(key: String): SecureRead
    /** 成功才返回；失敗一律丟 [SecureStorageUnavailableException]。 */
    public suspend fun write(key: String, value: String)
    /** 刪除不存在的鍵視為成功；其他失敗丟 [SecureStorageUnavailableException]。 */
    public suspend fun remove(key: String)
}
internal suspend fun SyncSecretStore.readOrThrow(key: String): String? = when (val r = read(key)) {
    is SecureRead.Present -> r.value
    SecureRead.Missing -> null
    is SecureRead.Corrupt -> throw SecretCorruptException(key, r)       // 呼叫端依下表決定要清除還是重建
    is SecureRead.Unavailable -> throw SecureStorageUnavailableException(r.reason, r.cause)
}
```

- `SyncV3Service.create(..., secrets: SyncSecretStore)`。`SyncSessionTokens`、`E2eeKeyStore`、`SyncInstallationStore`（§11.15.3）改用它。`keyValues: KeyValueStore` 只留給非憑證用途。
- `SecureStorageUnavailableException` 在 `SyncSessionTokens` 的邊界統一轉成 `SyncApiException(0, "secure_storage")`（`isTransient == true`），呼叫端照一般暫時性錯誤退避。
- 鍵名不變（`sync.v3.session.token.a/b`、`sync.v3.access_token`、`sync.v3.refresh_token`、`sync.v3.session.a/b` 明文舊副本、`sync.v3.e2ee.credential.amk`），所以不必搬資料。各平台的 `SyncSecretStore` 包住**同一個**平台儲存實例，與外掛共用同一把鎖與快取。外掛仍然使用 `getString`，行為不變。

**例外對應**（各平台以純函式 `classifyReadFailure(Throwable): SecureRead` 實作，供單元測試使用）：

| 平台 | 缺值 `Missing` | 損毀 `Corrupt` | 暫時不可用 `Unavailable` |
|---|---|---|---|
| Android（`AndroidSyncSecretStore`，包 `AndroidPluginKeyValueStore`） | prefs 沒有這個鍵 | `KeyPermanentlyInvalidatedException`、`AEADBadTagException`、`BadPaddingException`、`UnrecoverableKeyException`、base64 或 payload 格式錯誤（`IllegalArgumentException`），以及有 `enc:v1:` 值但 Keystore 沒有 alias（讀取路徑**不得**產生新金鑰） | `KeyStoreException`、`ProviderException`（keystore2 守護程序）、`UserNotAuthenticatedException`、`IOException`、`commit()` 回 false，以及其他所有未知例外 |
| macOS／Windows（`DesktopSyncSecretStore`，包 `DesktopPluginKeyValueStore`） | 檔案或鍵不存在 | `AEADBadTagException`、base64 或 payload 格式錯誤，以及有 `enc:v1:` 值但 `masterKeyStore.read()` 回 null（讀取路徑**不得**產生新主金鑰） | `masterKeyStore.read()` 丟例外（鑰匙圈鎖定 `-25308`、使用者拒絕 `-128`、DPAPI 失敗）、`IOException`、`plugin-state.json` 無法解碼（整份檔案不覆寫，因為裡面有外掛資料）、其他未知例外 |
| iOS（`IosSyncSecretStore`，與 `IosPluginKeyValueStore` 用同一個 Keychain 項目、同一個 `IosPluginState.mutex` 與快取） | `errSecItemNotFound` | `errSecDecode`、資料不是 UTF-8 | 其他所有 `OSStatus`（`errSecInteractionNotAllowed` 等） |
| Linux／其他（`PlainFileSyncSecretStore`，§11.15.6） | 檔案或鍵不存在 | JSON 無法解碼（這個檔案只放同步憑證，可以覆寫） | `IOException`、權限修正失敗 |

**各憑證的處理**：

| 憑證 | Missing | Corrupt | Unavailable |
|---|---|---|---|
| 現行權杖槽 | `expireSession()` | 先刪除該槽，再 `expireSession()` | `loaded` 維持 false，丟 `secure_storage`，`held`、槽與 `signed_in` 都不動 |
| 非現行槽、明文副本 | 略過 | 刪除 | 略過，下次啟動再做 |
| 舊單鍵權杖 | 視為沒有舊權杖 | 刪除舊鍵，視為沒有舊權杖 | 丟 `secure_storage`，保留舊鍵 |
| 安裝紀錄 | 重建 | 重建 | 丟 `secure_storage`，不送 `installationId`，登入失敗並可重試（D23） |
| AMK | 這台未解鎖 | 視為未解鎖，下一次 `save` 覆寫整份 map | E2EE 閘門關閉（`Paused`，原因暫時性），不得導向重設或「沒有金鑰」的流程 |

#### 11.15.2 桌面儲存的單一實例（第 3 項）

- `DesktopPluginKeyValueStore` 改成 `private constructor`，只能透過 `DesktopPluginKeyValueStore.forDirectory(directory: Path): DesktopPluginKeyValueStore` 取得。`companion` 內以 `directory.toAbsolutePath().normalize()` 為鍵，用 `ConcurrentHashMap.computeIfAbsent` 保存實例，同一個路徑永遠是同一個實例。測試用的建構另開 `internal fun createForTest(...)`，並且一律使用暫存目錄。
- `getString`、`putString`、`remove` 以及 `SyncSecretStore` 的三個方法共用同一個 `synchronized(lock)`。讀改寫期間另外持有跨程序的檔案鎖：`FileChannel.open(directory/"plugin-state.lock", CREATE, WRITE).lock()`，在 `lock` 之內取得、在 `finally` 釋放，鎖檔以 0600 建立。暫存檔改為 `plugin-state.json.<16 hex 亂數>.tmp`，`Files.createFile` 時直接帶 0600 屬性（POSIX）。
- `Main.kt` 在 `openDesktopApp` 開頭建立一次 `val pluginStore = DesktopPluginKeyValueStore.forDirectory(DesktopAppDirectories.dataRoot)`，再傳給 `pluginKeyValueStore = pluginStore`、`syncSecrets = DesktopSyncSecrets.create(desktopPlatform, pluginStore)`、`syncInstallationIds = SyncInstallationStore(syncSecrets)`，以及 `DesktopShuYueMigrationSecretStore(pluginStore)`（後者目前自己 new 了第三個實例，一併改掉）。`ShinsouComposition` 新增參數 `syncSecrets: SyncSecretStore`。

#### 11.15.3 安裝紀錄：一筆紀錄、一次寫入（第 5 項）

```kotlin
@Serializable internal data class InstallationRecord(val v: Int = 1, val id: String, val secret: String)
public class SyncInstallationStore(
    private val secrets: SyncSecretStore,
    private val legacy: LegacyInstallationSource,   // 本輪兩鍵格式；各平台實作，讀取結果同樣是 SecureRead
) : SyncInstallationIdStore {
    override suspend fun loadOrCreate(): SyncInstallation   // 不再回 null；Unavailable 時丟 SecureStorageUnavailableException
}
public interface LegacyInstallationSource { suspend fun readId(): SecureRead; suspend fun readSecret(): SecureRead; suspend fun clear() }
```

- **鍵**：`sync.v3.installation.credential`，含 `credential`，所以會被當成秘密保護。值是 `InstallationRecord` 的 JSON，用一次 `write` 寫入，不存在「舊 ID＋新密鑰」的中間狀態。
- **位置與備份**：Android 放在 `shinsou-plugin-state.xml`，這個檔案已被 `data_extraction_rules.xml` 的 cloud-backup 與 device-transfer 排除；Keystore 金鑰也不會隨備份還原，還原到別台會讀成 Corrupt，於是重建。macOS／Windows 放在 `plugin-state.json`，以鑰匙圈或 DPAPI 的主金鑰加密；把資料夾複製到別台機器會讀成 Corrupt，於是重建（§11.14.13 的「id 複本」限制因此只剩 Linux）。iOS 仍放 Keychain，service `dev.shinsou.sync.installation`、account `record`，設 `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`、不設 synchronizable；由 `IosSyncSecretStore(service = SERVICE)` 的一個實例處理。Linux 放在 §11.15.6 的 0600 檔案。
- **驗證**：`SyncInstallationIds.valid(id)` 維持原本的 UUID v4 規則。`parseSecret` 改成嚴格版本：長度 43，只能出現 `[A-Za-z0-9_-]`，用 `Base64Url.decode` 解碼後必須剛好 32 bytes，而且再編碼回去要等於原字串（拒絕最後一個字元多餘位元不是 0 的非正規寫法）。任何一項不符，整筆紀錄就是 Corrupt。
- **流程**（在 `Mutex` 內）：
  1. `read(RECORD)`：Present 且通過驗證，直接回傳。Unavailable 就丟例外。
  2. Missing 或 Corrupt：讀 `legacy.readId()` 與 `legacy.readSecret()`。任何一個是 Unavailable 就丟例外，什麼都不寫，避免把還讀得回來的舊身分換掉。兩個都是 Present 而且都通過驗證，就合併成一筆紀錄，否則產生新的一組。
  3. `write(RECORD)` 之後讀回比對，接著 `legacy.clear()`（盡力而為；失敗也沒關係，下次以紀錄為準）。
- **舊格式來源**：Android 是 `noBackupFilesDir/sync-installation-id` 檔加上 `sync.v3.installation.secret`；Desktop 是 `dataRoot/sync-installation-id` 檔加上 `sync.v3.installation.secret`；iOS 是 account `installation-id` 與 `installation-secret`。讀檔時：`FileNotFoundException` 對應 Missing，其他 `IOException` 對應 Unavailable。

#### 11.15.4 refresh 輪替協定（第 6、7 項）

`SyncSessionTokens` 新增以下記憶體狀態（全部在 `authMutex` 下讀寫）：`unsaved: Boolean`（`held` 比槽內的值新）、`freshUntilMono: Long?`（依單調時間判斷 access token 何時之前不必 refresh）。`SyncV3Context` 新增 `monotonicMillis: () -> Long`，預設用 `TimeSource.Monotonic`，測試可以注入。

```kotlin
private suspend fun refreshOnce(look: Look.Refresh)       // 在 refreshMutex 內
private suspend fun sendRefresh(url: String, old: String): WireTokens   // 含寬限期內的一次重試
private suspend fun flushLocked()                          // unsaved 時寫回現行槽；失敗只記 log
suspend fun flush()                                        // authMutex + flushLocked；App 進背景與登出前呼叫
suspend fun refreshedView(rejected: SessionView): SessionView   // 串流用（見下）
```

1. **請求不受呼叫端取消影響**：`refreshOnce` 在 `refreshMutex` 內把 `sendRefresh` 與儲存一起交給 service scope 執行（`scope.async { ... }.await()`）。呼叫端被取消時，請求與儲存照樣跑完，結果仍會進 `held`。
2. **成功**：`withContext(NonCancellable) { authMutex.withLock { ... } }`。如果 `generation != look.generation`，丟棄結果（行為同現在）。否則依序執行：`held = updated`、`unsaved = true`、`freshUntilMono = mono + max(expiresAt - nowMillis() - TOKEN_REFRESH_MARGIN_MILLIS, FALLBACK_FRESH_MILLIS)`，其中 `FALLBACK_FRESH_MILLIS = 5 分鐘`，然後 `flushLocked()`。
3. **寫槽失敗**：`held` 保留新權杖，`unsaved` 維持 true，這次請求仍然成功。之後每次 `lookLocked` 開頭、`flush()` 被呼叫時都會重試寫入。任何路徑都不再送出被輪替掉的舊 token，因為下一次 refresh 讀的是 `held.refreshToken`。
4. **伺服器的寬限期（最終契約，冪等版）**：寬限期內（預設 60 秒，`refreshGraceSeconds`）重送剛被輪替的舊 token，回**同一個子 refresh token** 加上**新的 access token**，可重複、結果相同；使用過子 token、或超過寬限期才重試，都算重複使用：撤銷裝置、`401 refresh_token_reused`。原生重試的 body 必須帶相符的 `installationSecret`（缺漏、為 null、對不上、或裝置沒有密鑰雜湊都不走寬限；格式錯誤或空字串回 422）。只有最近一次收到的 `refreshGraceSeconds` 大於 0 才重試。App 在**送出之前**核對截止時間（第一次送出的時間寫進 meta `refresh.attempt`，所以重啟、排隊的 refresh 與串流重連都不會送出已過期的 token）、generation 與 token 仍是現行的、以及安裝密鑰；密鑰讀不到時回可重試的 `secure_storage`，絕不在沒有密鑰時送出請求。（以下為舊版的描述，保留作為演變紀錄：）環境變數 `SHINSOU_REFRESH_GRACE`，預設 60 秒（0 關閉）。同時符合「出示的是最近一次被輪替的那一代 token 而且它的子 token 沒用過」「距輪替不超過寬限期」「這個 token 還沒重試過」才算重試：發一組全新的 access 與 refresh、作廢先前可能遺失的子 token、**不撤銷裝置**、session_id 不變。只能重試一次：同一個舊 token 第二次出示（或兩個同時送出的重試中落敗者）回 `401 refresh_token_reused`，**裝置不被撤銷**；超過寬限期或更早世代才撤銷。App 收到 401 或 `refresh_token_reused` 時，如果記憶體裡已經有較新的權杖就改用它、不 `expireSession`，沒有才走重新登入（`rejectedForGood`）。
5. **回應遺失**：`sendRefresh` 在送出前記下 `sentAt = mono`。遇到 `status 0`、408、500、502、503、504 這類「伺服器可能已處理」的錯誤，而且 `mono - sentAt < GRACE_RETRY_MILLIS`（45 秒，比伺服器的 60 秒少 15 秒，預留給重試本身的傳輸時間）時，用同一個舊 token 重試**一次**。重試仍失敗就丟出暫時性錯誤，這次呼叫內不再送。429 代表伺服器沒有處理，不重試，帶著 `retryAfterSeconds` 丟出。
6. **401 或 `refresh_token_reused`**：generation 相同而且 `held` 仍是被拒絕的那個 token 時執行 `expireSession()`（見第 4 點）。
7. **程序重啟後槽裡只有舊 token**（寫槽一直失敗，或回應遺失後程序被結束）：照常 refresh。伺服器在寬限期內會成功；超過寬限期回 401，於是 `expireSession()`：刪除現行槽、`signed_in = "0"`，`SyncUiState.sessionExpired = true`。本機資料、髒資料與 AMK 都保留。設定頁沿用現有的「登入已過期」卡片，文字改為「這台裝置的登入已失效（可能是登入資訊未能及時儲存），請重新登入。書庫與尚未上傳的變更都會保留。」，zh-CN 同義。伺服器已經撤銷這台裝置，所以重新登入後是新的裝置列；進行中的轉換依 §11.14.6 走 `Paused(DeviceChanged)`。
8. **鎖的關係**：網路請求只在 `refreshMutex` 下送出，絕不持有 `authMutex`（§11.14.1 不變）。`held`、`unsaved` 與寫槽只在 `authMutex` 下操作。`replaceSession` 與 `forgetTokens` 讓 `generation++`，所以進行中的 refresh 結果會在第 2 步被丟棄。登出前先呼叫 `flush()`，讓伺服器登出請求用的是最新的權杖。
9. **判斷要不要 refresh**：`lookLocked` 在 `freshUntilMono != null` 時只看 `mono < freshUntilMono`，不看裝置時鐘。重啟後 `freshUntilMono` 為 null，才退回原本的牆鐘規則。這樣一來，裝置時鐘再怎麼偏，refresh 之後至少有 5 分鐘不會再 refresh。
10. **串流**：刪除 `onRefreshed = { triggers.restartStreamIfActive() }`。別的呼叫端 refresh 時，已開啟的串流不重連；串流斷線後重連時，再取當下的工作階段。`completeSignIn` 之後的 `restartStreamIfActive()` 保留，因為那是換成另一個登入。串流迴圈改成：

   ```text
   next: SessionView? = null
   loop:
     view = next ?: tokens.session()          // 暫時性錯誤（含 secure_storage、429）→ 退避後 continue；signed_in != "1" → 結束
     next = null
     api.stream(view) 拋 401        → next = tokens.refreshedView(view)，成功就立刻 continue（不退避；同一個 next 再被拒才退避）
                     StreamSignInChanged → 立刻 continue
                     其他錯誤        → 退避
   退避 = max(目前的指數退避 1 s→60 s, retryAfterSeconds)；只有 job 被取消或 signed_in != "1" 時才結束
   ```

   `refreshedView(rejected)` 等於先 `forceRefresh(rejected.accessToken, rejected.generation)`，再在 `authMutex` 內用同一個 generation 的 `held` 組出 `SessionView`，不再判斷一次時鐘。generation 變了就丟 401，迴圈下一輪改用 `session()` 取新登入的工作階段。

#### 11.15.5 冷啟動與登出清理（第 10 項）

**唯一依據**：SQLite 的 `user_id` 與 `session.slot`。新增 `SyncSessionTokens.reconcileAtStart()`，在 `authMutex` 內執行；`start()` 不論有沒有 `user_id` 都先呼叫它，而 `replaceSession` 在寫目標槽之前也先呼叫它，並把 `cleanupOwed` 清乾淨。

- **沒有 `user_id`**：刪除槽 a、b、明文副本 a、b、舊單鍵兩個，以及整個 `sync.v3.e2ee.credential.amk`（透過新的 `E2eeKeyStore.purgeAll()`）。任何一個刪除遇到 Unavailable，就設 `cleanupOwed = true` 並記 log。`start()` 照常返回；`replaceSession` 則丟 `secure_storage`，這次登入失敗，而且還沒寫入任何槽。
- **有 `user_id`、指標是 P**：
  1. 先依下方規則處理明文副本。
  2. `adoptSlot(P)`，依 §11.15.1 的表處理。
  3. 採用成功後，刪除非 P 槽與舊單鍵（盡力而為，每次啟動都會再做，所以涵蓋「舊單鍵在指標提交後刪除失敗」的情況）。
  4. 呼叫 `E2eeKeyStore.retainOnly(serverUrl, userId)`，刪掉其他帳號的 AMK 條目。
- **有 `user_id`、沒有指標**：照原本的方式遷移舊單鍵，但每一步改用 `readOrThrow`。寫入槽 A 之後先讀回比對，再提交指標，最後刪除舊鍵。
- **明文副本**：對每個 s ∈ {a, b} 讀 `plainKey(s)`。如果解碼失敗、s ≠ P，或 `sessionKey ≠ login_generation`，直接刪除，不搬。否則讀安全槽 `slotKey(s)`：已經是同一個 `sessionKey` 就以安全槽為準（它可能比較新），刪掉明文；其他情況（Missing、Corrupt、`sessionKey` 不同）就把明文寫進安全槽、讀回比對 `sessionKey` 與 `refreshToken`，然後刪掉明文。讀取遇到 Unavailable 就丟 `secure_storage`，明文保留。
- **登出**改成：`flush()` → 伺服器登出（盡力而為）→ 進入週期鎖：停止背景工作、`recoverApplyBeforeClear` → `tokens.commitSignOut { dirty.removeObserver { store.clearAll() } }`。`commitSignOut` 在 `authMutex` 內、`NonCancellable` 下先執行交易，再 `generation++`、`held = null`。交易本身就是**提交點**：清掉 `user_id` 等於留下清理義務（見 D22）。之後盡力刪除兩個槽、明文副本與舊鍵，再呼叫 `e2ee.onSignedOut()`，其中改為 `purgeAll()` 並重設記憶體狀態。

**中斷點**：

| 流程 | 中斷位置 | 留下的狀態 | 下一次啟動或登入時 |
|---|---|---|---|
| 首次登入 | 目標槽已寫入、交易未提交 | 沒有 `user_id`，有孤兒槽 | 沒有 `user_id` → 全部刪除 |
| 換帳號登入 | 目標槽已寫入、交易未提交 | 舊帳號的 P 與孤兒槽 | 非 P 槽刪除，舊帳號照常使用 |
| 登入 | 交易已提交、舊槽未刪 | 新 P 與舊槽 | 非 P 槽刪除；其他帳號的 AMK 刪除 |
| 舊單鍵遷移 | 槽 A 已寫入、指標未提交 | 舊鍵與槽 A | 重新遷移，覆寫槽 A |
| 舊單鍵遷移 | 指標已提交、舊鍵未刪 | P = A 與舊鍵 | 採用 A 後刪除舊鍵 |
| refresh | 新權杖在記憶體、寫槽失敗 | 槽是舊 token，`unsaved` | 程序還在：重試寫入；程序結束：§11.15.4 第 6 點 |
| 登出 | 交易前 | 仍是登入狀態 | 不變，使用者可以再按一次登出 |
| 登出 | 交易後、刪槽或 AMK 前 | 沒有 `user_id`，但槽或 AMK 還在 | 全部刪除；若 Unavailable 就設 `cleanupOwed`，下次登入前必須先清完 |
| 明文搬移 | 已寫入安全槽、明文未刪 | 兩份相同的副本 | 安全槽的 `sessionKey` 相符 → 刪除明文 |

#### 11.15.6 Linux 與沒有受保護儲存的平台

- `PlainFileSyncSecretStore(directory = DesktopAppDirectories.dataRoot.resolve("sync-credentials"))`，`protection = PlainFile`。
- **目錄**：用 `Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(rwx------))` 建立。如果目錄已經存在，先用 `NOFOLLOW_LINKS` 確認它是目錄而不是符號連結、擁有者是目前使用者，再設成 0700；任何一項不符就丟 Unavailable。
- **檔案**：`credentials.json` 是一份字串 map。寫入時用 `Files.createFile(tmp, asFileAttribute(rw-------))` 建立暫存檔，寫入並 `force(true)` 之後原子 rename。讀取時如果發現權限比 0600 寬，先改回 0600 再讀。
- **鎖**：與 §11.15.2 相同，一個路徑一個實例，`synchronized` 加上 `credentials.lock` 檔案鎖。
- **選擇**：`DesktopSyncSecrets.create(platform, pluginStore)` 在 `MAC_OS`、`WINDOWS` 時回 `DesktopSyncSecretStore(pluginStore)`，`LINUX`、`OTHER` 時回 `PlainFileSyncSecretStore`。iOS 在 `IosPluginState.keychainUnavailable` 時（只有未簽章的 debug 或模擬器）也用 App 容器內的 `PlainFileSyncSecretStore`。
- **E2EE** 依 §9 第 6 點繼續拒絕：`SecureStorageCapability` 不變。另外 `E2eeKeyStore.save/savePending` 遇到 `protection == PlainFile` 時丟 `E2eeStateException`，作為第二道防線。
- **提示**：`SyncUiState` 新增 `credentialsUnprotected: Boolean`，由 `secrets.protection == PlainFile` 決定。`SyncSettingsPane` 在兩個顯示 `InsecureLanWarning()` 的位置旁邊，加上 `UnprotectedCredentialsWarning()`：一處是登入表單的伺服器位址下方，一處是已登入帳號卡的伺服器位址下方。新增字串 `SYNC_CREDENTIALS_UNPROTECTED`，zh-TW 為「這台裝置沒有系統的安全儲存，同步的登入憑證以未加密的檔案存放在應用程式資料夾（只有你的使用者帳號可讀取）。端對端加密無法在這台裝置啟用。」，zh-CN 同義。

#### 11.15.7 瀏覽器交接的契約變更

- `PasskeyAuthenticator` 組 `/app-auth` 的 `device` 查詢參數時，不再放 `installationSecret`（刪除 `deviceJson` 中的 `put("installationSecret", …)`）。
- `WireAppTokenRequest` 新增 `val installationSecret: String? = null`，欄位名就是 `installationSecret`（伺服器最終定案），剛好 43 字元的 base64url；缺欄位當成新安裝，格式錯誤（含空字串）回 `422 validation_failed`，這個檢查在授權碼消耗之前，所以授權碼不會作廢、可以重試。`AppAuthClient.Handoff` 帶著 `PasskeyDevice`，兌換時填入 `handoff.device.installationSecret`；值是 null 時不輸出（`explicitNulls = false`）。
- `/app-auth` 的 `device` 查詢參數只能帶 `name`、`platform`、`appVersion`、`installationId`；**一定不能帶 `installationSecret`**（網頁在參數裡看到這個成員就整個拒絕）。原生登入、註冊、passkey verify 不變，仍在 `device` 物件裡；installationId 不合法或空字串回 400、密鑰格式錯誤或空字串回 422。伺服器以 user、installationId、密鑰雜湊三者定位裝置；已撤銷的裝置不會復活；撤銷裝置時伺服器在同一個交易裡把該裝置的 staging 轉換改成 aborted 並刪除暫存資料。
- `FakeSyncServer`：交接時以兌換 body 的密鑰判斷是否認領裝置，密鑰格式錯誤在消耗授權碼之前回 422；撤銷時一併中止 staging 轉換。`FakePasskeyBrowser` 檢查實際組出的 `/app-auth` 網址，`device` 參數裡出現 `installationSecret` 就失敗（防止回歸）。

#### 11.15.8 必須新增的測試

假儲存 `ScriptedSyncSecretStore`（`feature-sync` desktopTest）以鍵為單位排程結果：`script(key, vararg SecureRead)` 依序回傳（排完就回真實值），`failWrites(key, times)`、`failRemoves(key, times)` 丟 `SecureStorageUnavailableException`，`suspendWrite(key)` 讓寫入卡住以測試取消；`protection` 可設定；`ops` 記錄每一次讀、寫、刪。`FakeSyncServer` 新增 refresh 寬限期（假時鐘，60 秒；只接受上一代，並作廢上一次發出的子 token）以及 `dropRefreshResponses(n)`（伺服器已處理，但回應遺失）。

| 設計 | 測試 |
|---|---|
| 11.15.1 | `anUnavailableActiveSlotAtStartKeepsTheSessionAndTheFirstRequestReadsAgain`、`aCorruptActiveSlotExpiresTheSessionAndKeepsLocalData`、`anUnavailableLegacyTokenIsKeptAndReportedAsTransient`、`anUnavailableKeyStoreClosesTheE2eeGateWithoutReset`；平台分類純函式：`AndroidSecretErrorsTest`（KPI、AEADBadTag 對應 Corrupt；KeyStoreException、ProviderException 對應 Unavailable；alias 不在對應 Corrupt 而且沒有產生新金鑰）、`DesktopSecretErrorsTest`（主金鑰讀取丟例外對應 Unavailable；主金鑰為 null 但有密文時對應 Corrupt，且沒有產生新金鑰）、`IosSecretStatusTest` |
| 11.15.2 | `forDirectoryReturnsOneInstancePerNormalizedPath`、`pluginAndSyncWritersInterleavedNeverLoseAKey`（兩個協程各寫 200 個鍵）、`desktopAssemblyUsesOneStoreForPluginsSyncAndShuYue`（檢查 `openDesktopApp` 的組裝函式）、`writesUseAUniqueTemporaryFileCreatedOwnerOnly` |
| 11.15.3 | `aValidRecordIsUsedAsIs`、`bothLegacyValuesValidAreMergedIntoOneRecordAndTheLegacyKeysCleared`、`aLegacyIdWithoutASecretGivesAFreshRecord`、`anUnavailableLegacyValueWritesNothingAndThrows`、`aCorruptRecordIsRebuilt`、`theSecretMustDecodeTo32BytesCanonically`（43 字元但最後一位非正規、含 `=`、42 或 44 字元、非法字元） |
| 11.15.4 | `aFailedSlotWriteAfterARefreshNeverSendsTheRotatedToken`、`aCallerCancelledDuringRefreshStillKeepsTheNewTokens`、`aLostRefreshResponseIsRetriedOnceWithinTheGraceWindow`、`aSecondLostResponseDoesNotSendAThirdTime`、`aRateLimitedRefreshIsNotRetriedAndDoesNotExpire`、`aRestartWithTheOldTokenWithinGraceSucceeds`、`aRestartWithTheOldTokenAfterGraceExpiresTheSessionAndKeepsTheAmk`、`theStreamUsesTheViewItRefreshedEvenWithTheDeviceClockTwoHoursAhead`（伺服器 refresh 次數 == 1）、`aTransientSessionFailureDoesNotEndTheStream`、`anotherCallersRefreshDoesNotRestartTheStream` |
| 11.15.5 | `withoutAUserIdStartRemovesOrphanSlotsLegacyKeysPlainCopiesAndKeys`、`withAUserIdStartRemovesTheInactiveSlotAndOtherAccountsKeys`、`aLegacyKeyLeftAfterThePointerCommitIsRemovedOnTheNextStart`、`aPlainCopyOfAnotherSignInIsDroppedNotMoved`、`aSignOutInterruptedAfterTheTransactionIsFinishedOnTheNextStart`、`aSignInWhileCleanupIsOwedAndTheStoreIsUnavailableFailsWithoutWritingASlot`；中斷點表的每一列各一個參數化案例（`SyncV3CredentialInterruptionTest`） |
| 11.15.6 | `plainFileStoreCreatesItsDirectory0700AndFile0600`、`plainFileStoreRefusesASymlinkedDirectory`、`plainFileStoreWidenedPermissionsAreNarrowedBeforeReading`、`aLinuxDeviceSignsInWithoutEncryptionAndShowsTheWarning`、`theKeyStoreRefusesToSaveAnAmkInAPlainFileStore` |
| 11.15.7 | `theHandoffQueryCarriesNoSecretAndTheExchangeBodyDoes` |

#### 11.15.9 取捨決定（2026-11-29 已決定）

D22–D24 皆採建議 (a)。

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D22 | 登出後的 AMK 清理義務 | (a) 以 SQLite 狀態推導：沒有 `user_id` 就清除整個 AMK，有 `user_id` 就只保留該帳號的條目；清除 `user_id` 的交易本身就是義務。(b) 新增 `sync3_credential_cleanup` 表（`clearAll` 不清），與清除在同一個交易寫入，完成後刪列 | **(a)**：不必升 schema，也涵蓋換帳號時沒刪掉的舊 AMK。AMK 只在提交之後才會寫入（解鎖、PRF 都在 `completeSignIn` 之後），所以沒有 `user_id` 時不會有該保留的金鑰 |
| D23 | 登入時安裝紀錄 Unavailable | (a) 登入失敗並可重試（「安全儲存暫時無法使用」）；(b) 不帶 `installationId` 照樣登入（伺服器會建立新裝置） | **(a)**：(b) 每次都會多一筆裝置列，而且之後讀到舊紀錄時會和新裝置對不上 |
| D24 | 寫槽一直失敗時 | (a) 繼續用記憶體裡的權杖，每次請求重試寫入；(b) 連續失敗 N 次後停止同步，並提示使用者 | **(a)**：程序還在就不會出錯；程序結束後由寬限期或重新登入收尾。另外在 `lastError` 顯示 `secure_storage`，讓使用者知道 |

#### 11.15.10 refresh 嘗試識別碼（第十八輪高 3，2026-12-06）

**問題**：refresh 結果不明時，App 在寬限期內重送舊 token。但請求實際抵達伺服器的時間不在 App 控制之內，例如代理收下 POST 之後，過了寬限期才轉給伺服器；或者 App 取消了請求，已送出的位元組卻收不回來。這種晚到的重送會被伺服器當成重複使用，撤銷整台裝置。App 端的安全邊際（第 4 點的 15 秒、`sendGate`）都無法保證這種情況不發生。

**伺服器契約**（伺服器 `passkey.md` §16「嘗試識別碼與晚到的重送」、OpenAPI `refresh`）：

- `POST /auth/refresh` 的 body 帶 `refreshAttemptId`：至少 128 位元亂數的 base64url，格式 `^[A-Za-z0-9_-]{22,64}$`。
- 第一次輪替時，伺服器把識別碼的雜湊記在舊 token 的列上，保存到該列的 `expires_at`。
- 舊 token 再出現時依序判斷：
  1. 寬限期內而且子 token 沒用過：回同一個子 token（現行規則）。
  2. 識別碼相符，而且發送者綁定成立（裝置有安裝密鑰雜湊時，密鑰也要相符）：`401 refresh_retry_expired`，**不撤銷、不發 token**。
  3. 其他情況：`401 refresh_token_reused`，撤銷裝置。
- `Tokens.refreshAttemptIds = true` 表示伺服器支援這個機制；舊伺服器沒有這個欄位，視為 false。
- **竊取偵測不變**：攻擊者先輪替時，記下的是攻擊者的識別碼，App 之後送出的識別碼不符，照樣撤銷。第 2 種情況從不發 token。

**App 契約（定稿）**：

1. **一個父 token 一個識別碼**：
   - 識別碼是 32 bytes 亂數的 base64url（43 字元），在第一次送出某個父 token **之前**產生。
   - meta `refresh.attempt` 改為 JSON v2：`{v: 2, tokenHash, attemptId, sessionKey, firstSentWall, firstSentMono}`。其中 `tokenHash` 是父 refresh token 的 SHA-256（hex），`firstSentMono` 只在同一行程內有意義。
   - 這筆紀錄在**送出前**以單獨一個 SQLite 交易寫入；寫入失敗就不送出（可重試的錯誤）。
   - 同一個父 token 的所有重送（同一行程內或重啟之後）一律沿用同一個識別碼，**絕不換新**。如果換了，伺服器記下的是第一次的識別碼，換新的會被判成重複使用而撤銷。
   - 讀到的紀錄若 `tokenHash` 不等於目前 `held.refreshToken` 的雜湊，或 `sessionKey` 不符，就視為過時：丟棄，並為目前的 token 開一個新嘗試。這涵蓋「已寫入子 token，但還沒清掉紀錄就當機」的情況。
   - 收到 200 並把新權杖放進 `held` 之後清掉紀錄。順序照第 2 點：先放進記憶體，再寫槽；紀錄靠 `tokenHash` 判斷是否過時，所以不需要和槽的寫入保持原子。
2. **能力旗標**：`StoredSession` 新增 `refreshAttemptIds: Boolean`，和 `refreshGraceSeconds` 一起持久化；缺值或從舊版升級上來都視為 false。每次收到 `Tokens` 就更新。
3. **伺服器支援時（`refreshAttemptIds == true`）**：
   - 結果不明的嘗試，**任何時候都可以安全重送**，包括同一行程內與重啟之後。重送沿用同一個識別碼，並帶上安裝密鑰。
   - 取代第十七輪 App 第 3 點「重啟之後一律不重送」：有了伺服器的保證，最壞的結果也只是不撤銷裝置的 401。
   - 不再用寬限期截止時間判斷能不能重送，`sendGate` 的截止判斷只在不支援時套用。重送時機照一般 refresh 的退避（1 秒起加倍、上限 30 秒），429 時尊重 `Retry-After`。
   - 回應的處理：

     | 回應 | App 的處理 |
     |---|---|
     | 200 | 採用新權杖，清掉嘗試紀錄 |
     | 401 `refresh_retry_expired` | `expireSession(reason = RetryExpired)`。裝置**沒有**被撤銷，所以重新登入時以同一個安裝認領同一個裝置列，`deviceId` 不變，進行中的轉換**不會**進入 `Paused(DeviceChanged)` |
     | 401 `refresh_token_reused`、401 其他、422 | 照現行規則 `expireSession`（伺服器已撤銷裝置，或是 App 的錯誤） |
     | 暫時性錯誤 | 嘗試紀錄保留，稍後重送 |

   - 安裝密鑰讀不到時，回可重試的 `secure_storage`，不送出。有雜湊的裝置不帶密鑰送出會落到第 3 種情況（撤銷）。
4. **伺服器不支援時**（`false` 或沒有這個欄位）：維持第十七輪的規則：只在同一行程內、寬限期內重送；重啟之後要求重新登入，不送出。識別碼照樣帶上（舊伺服器會忽略它），讓升級後的伺服器拿到第一次的識別碼。
5. **UI**：`RetryExpired` 沿用「登入已過期」卡片，文字改為「這台裝置的登入更新結果無法確認，請重新登入。書庫與尚未上傳的變更都會保留，重新登入後仍是同一台裝置。」，zh-CN 與英文同義。`refresh_token_reused` 維持現有文字。
6. **FakeSyncServer**：
   - 實作 `rotated_attempt`、三種情況的判斷順序、發送者綁定、`refreshAttemptIds` 旗標（`attemptIdsSupported = true`，可關閉以模擬舊伺服器）。
   - 新增鉤子 `deliverLate(request, afterMillis)`：伺服器先處理、回應丟失，之後再把同一個請求重新交給伺服器。
7. **測試**：
   - `aRestartWithAnUnknownOutcomeRepeatsWithTheSameAttemptAndSucceedsWithinTheGrace`
   - `aRepeatPastTheGraceIsRefreshRetryExpiredTheDeviceStaysAndSigningInAgainKeepsTheDeviceId`
   - `aLateDuplicateOfAnAttemptAfterTheChildWasUsedLeavesTheSessionAlone`：App 已用子 token 換到下一代，晚到的請求回 401 `refresh_retry_expired`，App 不受影響、裝置不被撤銷。
   - `theAttemptIdIsStableAcrossRepeatsAndRestartsAndNewAfterASuccess`
   - `anAttemptRecordForAnotherTokenIsDiscarded`
   - `withoutServerSupportTheRoundSeventeenRulesApply`：旗標為 false 時，重啟之後不送出。
   - `anAttackerWhoRotatedFirstStillRevokesTheDevice`：識別碼不同，回 `refresh_token_reused`。
   - `noRepeatIsSentWhenTheInstallationSecretIsUnavailable`
   - `theAttemptRecordIsWrittenBeforeTheFirstSendAndAFailedWriteSendsNothing`

**偏離與理由**：

- 協調者建議第 2 種情況回 `401 reauth_required`，**改用新錯誤碼 `refresh_retry_expired`**。`reauth_required` 已經是 `403` 的既有語意（「需要近期驗證，驗證後重試同一個請求」），App 與網頁收到它會提示輸入密碼或 Passkey，而不是重新登入。沿用同一個碼會讓兩種處理混在一起。
- 第 2 種情況在裝置有安裝密鑰雜湊時，另外要求密鑰相符（發送者綁定）。只有竊得識別碼而沒有密鑰的人，仍然會觸發撤銷。

### 11.16 完整拉取快照與延後對帳（2026-12-03）

本節處理伺服器複審的 S1–S4 與 App 複審的 A2、A3。取代的內容：§11.12 第十二輪偏離紀錄第 2 點（`pull.full` 的格式與失效判斷）與第 4 點（延後時寫成 `reason = deferred` 的只留本機列），以及第十一輪第 2 點「延後時什麼都不做」的部分。伺服器契約見伺服器 `docs/spec/sync-semantics.md` §8（本節同步修訂）。

#### 11.16.1 問題與根因

| # | 現象 | 根因 |
|---|---|---|
| S1 | 帶 `pull=` 的任何 `since` 都略過 floor，增量拉取因此漏掉刪除 | 游標只綁使用者、epoch、重設，沒綁「下一個 since」與裝置 |
| S2 | 第 1 頁拿到存活列，之後別台刪除、墓碑在後面的頁之前被清掉，「沒出現＝刪除」刪不到這列 | 完整拉取沒有上界：中途變動的列跑到後面，被清掉之後就不會出現，而「沒出現」的判斷是對著**一個不存在的時間點**做 |
| S3 | 完整拉取之後的增量永遠 410 | watermark 取最後一頁的 `nextSince`（最後一筆存活列），可能低於被清掉的墓碑所提高的 floor |
| S4 | 網頁 E2EE 分頁沒用游標 | 網頁照舊實作 |
| A3 | 續拉的完整拉取遇到同 epoch 的 410，`pull.full` 留著，下次又用同一個位置 | 410 走 `handleGone` → `request()`，同 target 時不清 `pull.full` |
| A2 | 延後對帳把沒看到的本機列永久寫成只留本機，其中包含伺服器已刪除（墓碑已清）的列；`unapplied` 的列之後被投影進書庫，編輯時又整筆重推 | 「沒看到」被當成「要保留」的證據，而且保護沒有期限 |

#### 11.16.2 伺服器契約（摘要；以伺服器 spec §8 為準）

- **第 1 頁**：`GET /sync/changes?since=0[&limit]`，不帶 `pull`。伺服器在這頁的快照記下 `startSeq = users.sync_seq`。
- **快照頁**：只回 `since < seq ≤ startSeq` 的記錄，依 `seq` 遞增。**不檢查 floor**。
- **延續頁**（`hasMore = true`）回 `pullCursor`：簽章字串，綁定使用者、裝置（`devices.id`）、session、`epoch`、`lastResetEpoch`、`startSeq`、**下一個 since（= 這頁的 `nextSince`）**、開始時間。每頁換發新的游標；下一頁必須是 `since=<nextSince>&pull=<pullCursor>`。
- **最後一頁**（`hasMore = false`）：沒有 `pullCursor`；`pullCheckpoint = startSeq`，`nextSince = startSeq`。
- **有效期**：每張游標的到期時間是 `min(開始 + 24 小時, 簽發 + 1 小時)`。伺服器設定 `SHINSOU_TOMBSTONE_RETENTION` 至少 48 小時（低於就拒絕啟動）。
- **錯誤與檢查順序**：認證 → `limit` → `409 e2ee_client_required／e2ee_setup_required` → `409 e2ee_state_mismatch` → 游標：
  - `since=0` 帶 `pull`、格式或簽章錯、另一個使用者、另一台裝置或 session、`since` 不等於游標記下的 since：`400 pull_cursor_invalid`。
  - 游標的 epoch 或 `lastResetEpoch` 與帳號不同：`410 resync_required`，`reason = "epoch_changed"`。
  - 游標過期：`410 resync_required`，`reason = "pull_expired"`。
  - 沒帶 `pull` 且 `0 < since < floor`：`410 resync_required`，`reason = "floor"`。

  410 一律帶 `epoch` 與 `lastResetEpoch`；`reason` 只供診斷，用戶端不得依它分流。
- **追趕**：最後一頁之後，用戶端以一般增量從 `since = pullCheckpoint` 拉到 `hasMore = false`，floor 規則照常。

**為什麼這樣就完整（S2）**：令 T 為追趕最後一頁的快照時間。對 T 時伺服器上存在的任一記錄 R：

- 若 `R.seq > startSeq`：追趕會送到它。
- 若 `R.seq ≤ startSeq`：R 自開始以來沒變過（seq 只增不減），而且當時就在 `(0, startSeq]` 內，所以涵蓋它的快照頁一定送到了。

因此「T 時存在的每一筆都在 `seen` 裡」，沒在 `seen` 的就是 T 時已不存在（被刪而且墓碑已清，或從來沒有）。

S2 的情境：第 1 頁送了 R 的存活狀態，之後 R 被刪除，`seq` 移到 `startSeq` 之上。如果它的墓碑在追趕讀到之前就被清掉，`floor ≥ 它的 seq > startSeq`，追趕的第一個請求（或下一頁）就會 410，用戶端重來，不會在殘缺的 `seen` 上判定。中途跑到 `startSeq` 之上的列不在快照頁裡，這是設計上的結果：它們一律由追趕送到。

48 小時的保留期下限只保證**存活性**（追趕不會因為清理而 410），正確性不依賴它。快照頁不檢查 floor 也是安全的：被清掉而且 `seq ≤ startSeq` 的，一定是開始前就已經是墓碑的記錄。

**S3**：`floor ≤ sync_seq` 恆成立，所以開始時 `floor ≤ startSeq`；拉取期間 floor 只會因為清理 `seq ≤ startSeq` 的墓碑而上升（48 小時下限）。所以從 `pullCheckpoint` 起的追趕不會 410；只有轉換或重設會 410，而它們會換 epoch。

#### 11.16.3 App：完整拉取演算法

meta `pull.full` 改成 JSON（舊的 `cursor|since` 格式解析失敗就丟棄，從 0 開始）：

```kotlin
@Serializable internal data class FullPull(
    val v: Int = 2,
    val phase: String,          // "snapshot" | "catchup"
    val since: Long,            // 下一個請求的 since
    val cursor: String? = null, // 只在 snapshot 階段
    val epoch: Long,            // 開始時 gate 的 epoch；與目前 gate 不同就丟棄
)
```

`SyncPuller.pullAll(fromZero = true, seen, resume)`：

1. **起點**：`resume` 且 `pull.full` 的 epoch 等於 gate 的 epoch 就從它記的位置續拉，否則 `snapshot`、`since = 0`。修剪類對帳（`seen` 不持久）一律從 0 開始，與現在相同。
2. **快照階段**：
   - 送出 `since`，`since > 0` 時帶 `pull=cursor`，然後 `ingest(..., seen, fullPull = true)`。
   - `hasMore = true`：必須有 `pullCursor`，而且 `nextSince > since`，否則丟 `502 bad_response`。以單獨一個交易寫入 `{snapshot, nextSince, pullCursor}`。
   - `hasMore = false`：`checkpoint = pullCheckpoint ?: nextSince`。沒有 `pullCheckpoint` 表示舊伺服器，退回最後一頁的 `nextSince`。寫入 `{catchup, checkpoint}`。
3. **追趕階段**：從 `checkpoint` 起做一般增量頁，不帶 `pull`。記錄同樣進 `seen`；每頁只把位置寫進 `pull.full`，不寫 `META_CURSOR`。
4. **完成**：一個交易內 `META_CURSOR = 追趕的最終 nextSince`，並清掉 `pull.full`。之後才由呼叫端（`SyncReconciler.execute`）依 `seen` 判定「沒出現＝刪除」。這個順序與中斷的處理同 §11.14.3：義務還在，就重做。
5. **錯誤處理**（在 `pullAll` 內，任何階段都適用）：

   | 回應 | 動作 |
   |---|---|
   | `400 pull_cursor_invalid` | 清 `pull.full` 與 `seen`，從 0 重來 |
   | 410，而且 `epoch == gate.epoch`，`lastResetEpoch ≤ 本機已知值`（同 epoch，A3） | 同上 |
   | 410，epoch 或 `lastResetEpoch` 不同 | 清 `pull.full`，往外丟，由 `handleGone` 合併義務（`request()` 也清 `pull.full`） |
   | `409 e2ee_state_mismatch／setup_required` | 清 `pull.full`，往外丟，走既有的步驟 0（重讀 `/me/e2ee`） |
   | 暫時性錯誤 | 位置保留，往外丟 |

   同一次 `pullAll` 內重來最多 3 次，超過就丟暫時性錯誤 `full_pull_unstable`，下一個週期再試。

   `SyncReconciler.request()` 改為：只要呼叫來自 410（`handleGone`），不論 target 是否變大，都在同一個交易清 `pull.full`。
6. **增量拉取**（非完整）不變：不帶 `pull`；410 照舊進 `handleGone`。

#### 11.16.4 延後對帳：只在一輪內有效的「待確認」

**觸發條件不變**：破壞性理由（`Commit`、`None`、`CommitKeepUnseen`），而且這次完整拉取（含追趕）的 `seen` 有 `UNIDENTIFIED_LIVE`。

**新資料表**（`SyncV3Schema` format 5，`clearAll` 一併清空）：

```sql
CREATE TABLE sync3_unconfirmed (
  kind TEXT NOT NULL, key TEXT NOT NULL,
  target INTEGER NOT NULL,      -- 被延後的義務的 target epoch
  marked_at INTEGER NOT NULL,
  PRIMARY KEY (kind, key)
);
```

**延後的一輪**：`ReconcileOps.protectUnseen` 改名為 `holdUnseen(seen, due)`，在一個交易內執行：

1. 清空 `sync3_unconfirmed`。
2. 把下列記錄寫進去：沒在 `seen`、不在只留本機、不在 `protectedKeys`、`heldByServerBlinded` 為否、存活而且沒有髒欄位。
3. 執行 `finishOwn(due)`，讓自有提交的列結束。
4. meta `sync.reconcile.deferred` 改成 JSON：`{reason, target, attempts, retryAt}`。

義務保留，applied epoch 不前移。**不再**寫 `reason = deferred` 的只留本機列。

**待確認列的效果**：

| 路徑 | 行為 |
|---|---|
| 投影（`applyUnappliedInternal`） | 略過：`unapplied` 維持 1，`pendingReason = "unconfirmed"`，不進書庫。已經在書庫裡的列不動（不刪也不改） |
| 推送 | 沒有髒欄位，本來就不送；**不**走只留本機的整筆送出（`saveReleasingLocalOnly`） |
| 修剪 | 這一輪不修剪 |
| 收到伺服器的這筆（任何拉取的 `ingest`） | 從表中移除（伺服器確認存在），照一般規則投影 |
| 使用者編輯（`SyncPromoter` 產生髒欄位） | 從表中移除，成為一般的髒列，只推送髒欄位。整筆不會復活：被刪除的欄位依 `cleared` 規則不會回來，屬於 §7 已知的「離線期間修改已刪除記錄」限制 |
| 下一次完整對帳**沒有**延後 | 依 `seen` 照常判定：沒出現的修剪；`completeReconcile` 的同一個交易清空這張表 |
| 下一次仍然延後 | 依新的 `seen` 重算整張表（第 1 步會先清空） |
| 理由變成 `Reset` 或 `KeepAll` | `completeReconcile` 清空這張表（`Reset` 全部重推；`KeepAll` 什麼都不刪，照常投影） |

**重試節奏**：延後的義務不是每個週期都重跑完整拉取。`retryAt` 從 15 分鐘起每次加倍，最長 24 小時。以下情況立即重跑：新的 410 或新的 epoch 併入義務、這台裝置提交轉換，或使用者按「重新核對」（`SyncEncryption.retryReconcile()`）。等待期間，週期照常做增量拉取與推送：完整拉取完成時已採用 `cursor`，所以不會停在 0。

**已提交的轉換怎麼結束**：`finalize` 照 §11.14.2 執行（`adoptPending` → `committed`）。接下來的對帳若延後，`holdUnseen` 的同一個交易會執行 `finishOwn`（`rebasing → done`），轉換在 UI 上就是「已完成」。義務留著，`target` 是新的 epoch。之後再發起轉換時，`prepareTransition` 不受影響：它只檢查未結束的日誌列。新提交的 `OwnCommit` 依 §11.14.3 併入同一個義務，`appliedFrom` 取較小值、`target` 取較大值。所以一筆永遠解不開的紀錄只會讓修剪一直延後，不會擋住任何轉換。代價是這段期間被別台刪除的列，在本機不會出現在書庫裡（如果原本還沒投影），或留在書庫裡（如果早就投影了），但都不會被推回伺服器。

**UI**：`SyncUiState` 新增 `unconfirmedCount: Int`，`reconcileDeferred` 保留。設定頁的同步狀態卡在 `reconcileDeferred != null` 時顯示字串 `SYNC_RECONCILE_DEFERRED`（改寫）。zh-TW：「伺服器上有這台裝置解不開的加密紀錄，暫時無法確認 {n} 筆本機紀錄是否已在其他裝置刪除。這些紀錄先不加入書庫、也不上傳；其他資料照常同步。」下方有「重新核對」按鈕，zh-CN 與英文同義。加密卡的轉換狀態照常顯示「已完成」。

**遷移**（format 5）：`sync3_local_only` 中 `reason = 'deferred'` 的列移到 `sync3_unconfirmed`（`target` 取原列的 `epoch`），再從只留本機刪除；這些列下一次投影時就不會進書庫（已投影的不動）。`pull.full` 舊格式在讀取時丟棄。

#### 11.16.5 網頁（`web/src/e2ee/sync.ts`，S4）

- `fetchAndDecrypt` 從 0 開始（沒有 `base`，或 `base` 的 epoch 與 mode 不符）時，照 §11.16.3 的兩個階段執行：
  - 延續頁帶 `pull=`；
  - 最後一頁的 `pullCheckpoint` 設為 `snap.nextSince`；
  - 接著從那裡做追趕；
  - 新快照只由送到的記錄組成，所以「沒出現」本來就不在裡面。
- 有 `base` 時是一般增量，與現在相同。
- 410 時：
  - 帶別的 epoch，照舊丟 `state_changed`；
  - 同 epoch 而且還沒重來過（快照、追趕、增量任何階段），就用新快照從 0 重來一次；已經重來過就丟 `resync_required`。
- `400 pull_cursor_invalid`：從 0 重來一次。
- 409 照舊丟 `state_changed`。
- 不持久化拉取中的位置，重新整理頁面就從 0 開始。

#### 11.16.6 FakeSyncServer

- 完整照 §11.16.2 實作：
  - `startSeq` 上界；
  - 每頁換發的游標，以 JSON 加上測試用 HMAC 實作，claims 包含使用者、裝置、session、epoch、重設、`startSeq`、next since、開始時間、到期時間；
  - `pullCheckpoint`；
  - 四種錯誤與檢查順序；
  - 410 的 `reason`。
- 測試鉤子：
  - `clock`（游標到期）；
  - `gcTombstones(olderThanMillis)`：刪除墓碑並提高 floor，與伺服器的 `GCTombstones` 相同；
  - `beforePage: (since) -> Unit`：在任一頁之前插入別台的寫入或清理；
  - `legacyFullPull = true`：模擬舊伺服器（不回 `pullCheckpoint`、游標只綁 epoch）。
- 刪除第十二輪的「每頁回同一個游標、過期忽略」行為。

#### 11.16.7 實作清單（給 Sonnet）

1. `SyncWire`：`WireChanges.pullCheckpoint: Long? = null`。`SyncApi.changes` 維持 `pull` 參數。`SyncApiException` 加上 `reason`（解析 410 錯誤內容的 `reason`，只用於 log）。
2. `SyncPuller`：`FullPull` v2、`pullPages` 的兩個階段、§11.16.3 第 5 步的錯誤表、`finishPull` 採用追趕終點。`ingest` 釋放 `sync3_unconfirmed`；`applyUnappliedInternal` 略過待確認列；`holdUnseen` 取代 `protectUnseen`。
3. `SyncReconciler`：`deferred()` 呼叫 `holdUnseen`，`META_DEFERRED` 改為 JSON 並加上重試節奏；`runDue(force: Boolean = false)`；`request(fromGone)` 清 `pull.full`；`completeReconcile` 清 `sync3_unconfirmed`。
4. `SyncPromoter`：產生髒欄位時呼叫 `store.releaseUnconfirmed(kind, key)`。
5. `SyncV3Store`、`SyncV3.sq`：`sync3_unconfirmed` 的 CRUD；format 5 遷移 `UnconfirmedMigration`（建表、搬移 `deferred` 列）；`clearAll` 加上這張表。
6. `SyncUiState.unconfirmedCount`、`SyncEncryption.retryReconcile()`、`SyncSettingsPane` 的按鈕與字串（zh-TW、zh-CN、英文）。
7. `FakeSyncServer` 依 §11.16.6 改寫。

#### 11.16.8 必須新增的測試（App，`SyncV3FullPullSnapshotTest`、`SyncV3DeferredHoldTest`）

| 情境 | 測試 |
|---|---|
| 拉取中刪除（S2） | `aRecordDeletedDuringTheFullPullIsPrunedAfterTheCatchUp`：`beforePage(2)` 讓別台刪除第 1 頁已送的列，對帳後本機沒有 |
| 拉取中刪除並清理 | `aTombstoneCollectedBeforeTheCatchUpReadsItMakesTheCatchUp410AndThePullStartsOver`：重來之後正確修剪，`restarts == 1` |
| 拉取中清理舊墓碑 | `collectingOldTombstonesDuringTheSnapshotDoesNotStopIt`：快照頁不 410，墓碑對應的本機列被修剪 |
| 中途移到上界之上 | `aRecordChangedDuringTheSnapshotArrivesInTheCatchUpAndIsSeen`：不被修剪，值是新的 |
| S3 | `afterAFullPullWhoseNewestRecordsWereCollectedTheNextIncrementalPullIsNot410`：`cursor == pullCheckpoint` |
| 游標用於別的 since 或裝置 | `aCursorReplayedWithAnotherSinceOrFromAnotherDeviceIs400AndThePullStartsOver` |
| 過期與 410（A3） | `aResumedFullPullWithAnExpiredCursorClearsItsPositionAndSeenAndStartsFromZero`：`pull.full` 不殘留，第二輪不再用舊位置 |
| 同 epoch 的 410 在追趕 | `aSameEpoch410DuringTheCatchUpRestartsTheWholePull` |
| 新 epoch | `anEpochChangeDuringTheFullPullDropsThePositionAndMergesTheObligation`（410 與 409 各一個案例） |
| 中斷 | `aFullPullStoppedInTheCatchUpResumesTheCatchUpForANonDestructiveReconcile`、`aDestructiveReconcileStartsOverFromZeroAfterARestart` |
| 舊伺服器 | `withoutAPullCheckpointTheLastNextSinceIsTheCheckpoint` |
| 延後（A2） | `aDeferredReconcileHoldsUnseenRecordsWithoutProjectingOrPushingThem`、`anUnappliedHeldRecordIsNotProjected`、`aHeldRecordTheServerSendsIsReleasedAndProjected`、`editingAHeldRecordReleasesItAndPushesOnlyTheEdit`、`theNextCompleteReconcilePrunesHeldRecordsTheServerNoLongerHas`、`aCommittedTransitionFinishesWhileDeferredAndTheNextTransitionCanStart`、`aDeferredReconcileWaitsForItsRetryTimeButRunsAtOnceOnANewEpoch`、`migrationMovesDeferredLocalOnlyRowsToUnconfirmed` |
| UI | `theSettingsShowTheHeldCountAndRetryRunsTheReconcileNow` |

#### 11.16.9 仍存在的限制

- 一筆永遠解不開的存活盲化紀錄還在伺服器上時，修剪一直延後。被別台刪除的列在本機留著（已投影的）或看不到（未投影的），但不會被推回伺服器。
- 完整拉取超過 24 小時，或閒置超過 1 小時，就從 0 重來。極大的帳號在慢速網路上可能要重來幾次；每次重來都是正確的。
- 網頁不持久化拉取中的位置。

#### 11.16.10 取捨決定

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| D25（已決定 2026-12-03：(a)） | 使用者編輯待確認列 | (a) 解除待確認，照一般髒列只推送編輯（可能讓伺服器已刪除的記錄以部分欄位重新出現，屬既有的離線限制）；(b) 編輯也一併保留、不推送，直到完整對帳判定 | **(a)**：(b) 遇上永遠解不開的紀錄時，使用者的編輯會永遠送不出去，而且沒有任何提示 |
| D26（已決定 2026-12-03：(a)） | 游標的有效期 | (a) 閒置 1 小時、總長 24 小時，保留期下限 48 小時；(b) 只有總長 1 小時（現況） | **(a)**：正確性不依賴有效期；(b) 會讓大帳號在慢速網路上永遠拉不完 |

### 11.17 網頁改用不輪替的伺服器端工作階段（伺服器第十七輪高 1，2026-12-06）

**決定**（使用者已核准方案 (a)）：網頁前台不再把會輪替的 refresh token 放在 cookie。

- 伺服器為每個瀏覽器保存一筆網頁工作階段（`web_sessions`，只存不透明亂數 ID 的 SHA-256）。
- cookie `__Host-shinsou_session` 在存活期間**不輪替**。
- 頁面用它呼叫 `POST /web/refresh` 換 access token：可重複、可並行，沒有重複使用偵測，也不撤銷裝置。
- 閒置上限 `SHINSOU_WEB_SESSION_IDLE` 預設 7 天，最小值 `max(1h, 2 × access TTL)`；絕對上限 `SHINSOU_WEB_SESSION_MAX` 預設 30 天，必須 ≥ 閒置上限、≤ 400 天。
- 滑動更新最多每 `min(5m, idle/4)` 寫一次。
- 完整規格在伺服器 `docs/spec/web.md` §1：cookie 屬性、CSRF、撤銷表、migration `00015_web_sessions.sql`、端點與 Postman 清單、測試要點。
- `passkey.md` §16 已註明寬限期只適用原生。

**理由**：舊設計在多分頁或回應遺失時，重放已輪替的 cookie 會觸發重複使用偵測，撤銷整個裝置。§16 的冪等寬限與跨分頁租約只能縮小這個窗口：被暫停的分頁仍可能讓 cookie 亂序。工作階段的權杖不輪替，這一類問題就不存在。

**與原生的界線（App 不變）**：

- 原生 refresh token 的輪替、60 秒冪等寬限（`installationSecret` 綁定）、`jti`、`refreshGraceSeconds` 與管道檢查全部不變。§11.15 與 §11.12 第十一輪以後的 refresh 協定不受影響。
- `refresh_tokens.channel = 'web'` 不再產生（migration 刪除既有的列）。`/auth/refresh` 對網頁工作階段權杖與殘留的舊網頁列回 `401 unauthorized`（不撤銷）；`/web/refresh` 不接受 refresh token。
- 瀏覽器交接（`/app-auth`）頁面用的是網頁工作階段換來的 Bearer。規則不變：頁面沿用既有工作階段時，`/web/app-auth/complete` 仍需 5 分鐘內的近期驗證（`403 reauth_required`）；App 端的 PKCE、`/auth/app/token` 兌換與安裝密鑰（放在兌換的 body）都不變。

**撤銷**：

- 登出、同瀏覽器重新登入、`DELETE /devices/{id}`、撤銷全部裝置（停權、重設密碼、復原連結、管理員）都在同一個交易刪除對應的工作階段。
- 改密碼時刪除其他裝置的工作階段。
- 刪除 Passkey、移除密碼、E2EE 的 epoch 變更或重設都不影響工作階段，與原生相同。

**遷移**：直接要求網頁重新登入一次。舊的輪替 cookie 可能在各分頁持有不同世代，轉換就得保留整套輪替判斷；裝置列不撤銷，重新登入沿用同一個裝置與 `syncDeviceId`。

**App 端工作**：沒有程式碼變更。`FakeSyncServer` 沒有模擬網頁 cookie 端點，不需要調整。§2 的現況描述（「網頁：HttpOnly cookie 加 CSRF（`HMAC(csrfKey, refreshToken)`）」）是 2026-11-27 的快照，以本節為準。
