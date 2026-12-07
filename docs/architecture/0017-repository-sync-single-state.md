# 0017 套件庫同步：單一狀態與發送時組裝

狀態：已採納（2026-12-04）；§8 Q1–Q6 全部依建議決定（Q1=A、Q2 維持現行、Q3 留在本機、Q4 另開文件、Q5 部分回退並先 commit 檢查點、Q6 加斷言）
取代：0016「已知殘留」第 6 項；以及工作區（對 HEAD `17501a8c` 未 commit）中 sync v3 對 REPOSITORY 的三輪逐項修補。
範圍：只改 `REPOSITORY` kind。其他 kind（library、unit、history、progress、category、setting、package）的 `sync3_dirty → SyncPromoter → sync3_record → SyncPusher` 管線不動。

---

## 1. 問題與不變量

### 1.1 需求

- 只有 https **且**固定到發佈者（publisher pin）的套件庫可以上傳到帳號。
- 本機、http、未簽章、開發用套件庫永不上傳，墓碑也不行，網址不得外洩到帳號。
- 使用者明確「從帳號移除」時，只要帳號確實持有該紀錄，就要送出移除。
- 暫時性失敗（網路、401、410 resync、中途解除固定）不可遺失變更，也不可讓本機與帳號永久分歧。

### 1.2 根本原因

一個套件庫「要不要送、送什麼」目前由四處狀態拼出來：`sync3_dirty` 標記、`sync3_record` 的 dirty 欄位與 `seq`、外掛層的信任固定、本輪下載的 `seen` 集合。
修補時又在其中加入了持久化的中間判定：`withholdExcludedRepositories` 會丟掉編輯，`unheld` 會把 seq 歸零，另外還有本機移除紀錄、`META_REPAIR_PULL`、延後移除判定。
固定狀態只是一個「當下的閘門」，卻被寫成了持久狀態，而且是分好幾次寫在不同時間點。每個網路空檔（下載、401 重試、分頁之間）都能插入使用者動作或解除固定，讓這些持久判定過期。第三輪審查的 6 個問題全都屬於這一類。

### 1.3 不變量（每條都要能寫成測試斷言）

| # | 不變量 |
|---|---|
| I1 | 任何 request body 裡的 REPOSITORY 紀錄，都是在該次 HTTP 嘗試（包含 401 重試的每一次）開始前，依**該次讀到的固定狀態**與**同一個 DB 交易讀到的意圖與帳號鏡像**組出來的。不會重用先前組好的 body。 |
| I2 | 不可同步的網址（非 https、未固定、固定讀取失敗）若出現在 body，只能是「只有 `deleted=true`、沒有任何欄位」的墓碑，而且組裝當下帳號鏡像顯示帳號持有**存活**紀錄。盲化帳號例外：墓碑保留以同一把帳號金鑰封裝的 `ident`，不帶其他欄位（見 §9.36）。 |
| I3 | 固定狀態永遠不寫進同步資料表，也不會刪除或改寫使用者意圖。解除固定只影響「這一次送不送」。 |
| I4 | 送出存活紀錄時一定是**整筆**：`deleted=false` 加上 `url`、`name`、`trustedPublishers` 三個欄位與各自的時鐘。不會只送單一欄位。 |
| I5 | 移除只在帳號鏡像為存活時送出。鏡像是墓碑或不存在時，什麼都不送。判定「帳號是否持有」不需要額外的完整下載。 |
| I6 | 使用者意圖（加入、改名、換指紋、從帳號移除）只會被更新的使用者意圖，或帳號上時鐘更新的值（LWW）取代。不會因為網路失敗、resync 或固定變動而被丟棄。 |
| I7 | 「待同步數量」與發送用的是同一個純函式與同一個退避判定（`isRepositoryParked`）。依定義永遠送不出的項目（例如 http 的存活意圖、拒絕退避中的意圖）不計入；閘門結果未知（`last_gate` 為 NULL）時保守視為不可送，不計入。 |
| I8 | 帳號鏡像至少完成過一次完整下載之前，不送任何 REPOSITORY 紀錄。 |
| I9 | 只有 https 且固定到發佈者的套件庫網址，才可以出現在**任何**上傳內容：REPOSITORY 紀錄、`package` 紀錄的 `repositoryUrl`、作品描述（work）的 `repositoryUrl`。後兩者在每次 HTTP 嘗試（含 401 重試）開始前，依當次讀到的固定狀態組出（見 §9.5）。 |

---

## 2. 單一狀態模型

### 2.1 拆成「意圖」與「鏡像」，判定交給純函式

| 元件 | 內容 | 誰寫 |
|---|---|---|
| **意圖** `sync3_repo_intent`（新表，每個 URL 一列） | 本機使用者要什麼，以及本機看到的欄位值與時鐘 | 本機標記、`forgetRepository`、ingest（只寫遠端較新的欄位與移除下限） |
| **帳號鏡像** `sync3_record`（kind=REPOSITORY） | 帳號持有的合併狀態與 `seq`。**永遠 `has_dirty=0`**，不再存本機編輯 | 只有 ingest（下載、push 回應）與 resync 修剪 |
| **閘門** `RepositoryGate` | 發送前讀的固定狀態，`Map<url, Boolean>`。讀取失敗的視為 `false` | 不持久化（只快取最後結果給 UI 計數用，見 I7） |
| **計畫** `planRepository(intent, mirror, gate, mirrorComplete): RepoSend?` | 純函式，回傳 `SendLive`、`SendTombstone` 或 `null` | — |

REPOSITORY 不再使用 `sync3_dirty`，也不再使用 `sync3_record` 的 dirty 欄位。「要不要送」不存成旗標，而是每次由「意圖」對「鏡像」比對時鐘推導出來。這樣就沒有可以過期的持久判定。

### 2.2 `sync3_repo_intent` 欄位

```sql
CREATE TABLE IF NOT EXISTS sync3_repo_intent(
  url TEXT NOT NULL PRIMARY KEY,
  want TEXT NOT NULL,            -- 'none' | 'live' | 'forget'
  want_clock TEXT NOT NULL,      -- 最近一次 want 轉移的 HLC
  name TEXT, name_clock TEXT,    -- 本機合併後的欄位值與時鐘（LocalState 語意）
  fp TEXT, fp_clock TEXT,        -- trustedPublishers
  url_clock TEXT,
  removed_floor TEXT,            -- 帳號上看過的最大移除時鐘（deleted=true 或 cleared）；鏡像被清除後仍保留
  reject_reason TEXT, reject_at INTEGER,
  last_gate INTEGER              -- 最後一次閘門結果，只供 UI 計數；不參與發送判定
) WITHOUT ROWID;
```

約束：`want='live'` 時，`url_clock`、`name_clock`、`fp_clock` 都要 ≥ `want_clock`。每次重新加入都會把三個欄位一起蓋上新時鐘。

### 2.3 `want` 狀態機

| 從 → 到 | 觸發 | 寫入者／交易 |
|---|---|---|
| `none` → `live` | 本機清單新增此 URL | `SyncDirtyTracker`，在 `clocks.marking { }` 交易內：`want_clock`＝新時鐘，三個欄位以快照值和同一個新時鐘寫入，清掉 reject |
| `forget` → `live` | 從帳號移除後又在本機加回 | 同上（這是一次重新加入） |
| `live` → `live` | 改名或換指紋 | 同上，只改對應欄位與它的時鐘 |
| `live` → `none` | 本機刪除此 URL | 同上。帳號不受影響（維持現行語意：本機刪除不送墓碑） |
| `none`／`live` → `forget` | `forgetRepository(url)` | `SyncDirtyTracker.markRepositoryForgotten`，在 `marking` 交易內，`want_clock`＝新時鐘 |
| `forget` → `forget` | 本機刪除 | 不變（從帳號移除優先） |
| 首次登入 | `markAll` | 每個本機套件庫寫 `want='live'`，時鐘用 `clockAt(0)`，讓帳號上既有的移除或較新值勝出（沿用現行語意） |

ingest（`SyncPuller.ingest`，與鏡像寫入在同一個交易）：

- 鏡像的 `deleted=true` 或 `cleared` 更新時，令 `removed_floor = max(removed_floor, 該時鐘)`。
- 遠端欄位時鐘 ≥ 意圖欄位時鐘時，以遠端的值與時鐘覆蓋意圖欄位。這和 `LwwMerge.applyRemote` 一樣：時鐘相等時遠端勝。

ingest 永遠不改 `want`。

完整下載結束時，鏡像中原本有、但這次下載沒有列出的 REPOSITORY 紀錄會被修剪。若該意圖存在，在**同一交易**內把它的 `removed_floor` 提高到被刪鏡像看過的最大時鐘（各欄位時鐘、`deleted` 時鐘與 `cleared`），視為帳號已移除（被其他裝置移除，且墓碑在本機看到之前就被伺服器清除）。只有 `want_clock` 比該時鐘新的重新加入才會再送出（§9.1）。

刪列：`want='none'`、`removed_floor IS NULL`，而且鏡像不存在時，才可以刪除這一列。

### 2.4 `planRepository`（唯一的判定點）

```
plan(i, m, gate, mirrorComplete):
  if !mirrorComplete → null                                         // I8
  when i.want:
    none   → null
    live   →
      if !(isSyncableRepositoryUrl(i.url) && gate[i.url] == true) → null        // I2、I3
      if i.removed_floor ≥ i.want_clock → null                       // 已被帳號移除取代，等使用者重新加入
      if m is TOMB && m.del_clock ≥ i.want_clock → null
      if m is LIVE && 每個欄位 f: i.clock_f ≤ m.clock_f → null          // 帳號已有
      → SendLive(deleted=false@want_clock, 三欄位全帶各自時鐘)            // I4
    forget →
      if m is LIVE && m.del_clock(可為 null) < i.want_clock → SendTombstone(deleted=true@want_clock, 無欄位)  // I2、I5
      else → null
  若 i.reject_reason 未到重試時間 → null（沿用 retryAfterMillis）
```

`live` 的最後一道判斷是「模擬伺服器合併」：以真正的 `LwwMerge.merge`（含 `cleared` 會丟掉時鐘 ≤ cleared 的欄位）對帳號鏡像套用這次要送的內容，只有結果會讓帳號**實際改變**（有欄位落地，或墓碑變回存活）才送。帳號持有殘缺的存活紀錄、而本機沒有比 `cleared` 新的值時，送出什麼都不會改變帳號，所以不送，也不會為了補欄位而用新時鐘蓋上舊世代資料；使用者的重新加入或編輯時鐘較新，會照常落地（§9.3）。

「從帳號移除」不看閘門。理由是 I5：鏡像存活就表示網址本來就在帳號上，送墓碑不會讓網址新外洩。

---

## 3. 發送時組裝

### 3.1 流程（`SyncPusher.pushRepositories`，在其他 kind 的批次之後、獨立成自己的 request）

```
loop:
  response = tokens.authedRequest(
    build = {                                   // 每次嘗試（含 401 重試）都重跑
      urls  = store.repositoryCandidates()      // 唯讀：want≠none 的 URL
      gate  = readGate(urls)                    // suspend；在任何 DB 交易之外
      store.transaction {                       // 一個交易：讀意圖 + 鏡像 + cursor，算 plan，回寫 last_gate
        plans = urls.mapNotNull { plan(intent(it), mirror(it), gate, mirrorComplete()) }.take(MAX_PUSH_RECORDS)
        WirePushRequest(newBatchId, cursor, works=[], plans.toWire())
      }
    },
    send = { token, req -> if (req.records.isEmpty()) null else api.push(url, token, req) },
  ) ?: break
  ingest(response)                              // 鏡像與 removed_floor 更新後，plan 自然變成 null
  rejected → 寫 intent.reject_reason/reject_at
```

- `SyncSessionTokens` 新增 `authedRequest(build, send)`，在每次嘗試前都呼叫 `build`。push 改用它，現有 `authed { }` 只留給沒有副作用的讀取。從型別上就無法重送舊 body（解 P1-1）。
- 每次重組都換新的 `batchId` 與 `cursor`。401 代表伺服器沒有合併，不會重複套用。
- 分頁：每一頁都重跑 `build`。上一頁的結果已經 ingest 進鏡像，所以不需要 `skipped` 參數或分頁略過邏輯。工作區在 `pushableRecords` 加的分頁略過可以回退。
- 拆成獨立 request，其他 kind 的批次就完全不需要讀閘門。
- 每個 request 的筆數上限 `MAX_PUSH_RECORDS`（500），另有序列化後 UTF-8 位元組上限 `MAX_PUSH_BYTES`（800,000，伺服器的 body 上限是 1 MiB）：放不下的留給下一頁，下一頁在重新組裝時自然排到（§9.4）。
- 回應中的拒絕（`rejected:*`、`no_result`、`no_record`）只在**同一個交易**內確認意圖仍是送出時的版本（同種轉移、相同的 `want_clock`、欄位值與欄位時鐘）才寫入。回應途中使用者改了意圖（例如按「從帳號移除」），舊請求的拒絕不會停在新的意圖上（§9.2）。

### 3.2 原子性

固定狀態存在外掛層（`PublisherTrustStore`，KeyValueStore），不能和 sync DB 放在同一個交易裡。可以保證的是：

1. 閘門讀取 → DB 組裝 → 送出之間，不會穿插任何其他網路往返或 `suspend` 等待（除了 HTTP client 本身建立連線）。
2. 組裝在單一 DB 交易內，所以意圖、鏡像、cursor 彼此一致。
3. 使用者意圖在組裝之後才改變（例如剛組好存活紀錄就按了「從帳號移除」），由 LWW 收斂：新意圖的時鐘較新，下一輪會送出並勝出。只有固定狀態不能靠 LWW 收斂，所以閘門必須在每次嘗試時重新讀取。

### 3.3 剩餘時間窗（界定與接受）

- **定義**：從 `readGate` 回傳，到該 request 的 body 位元組寫進 socket 為止。中間包含 DB 組裝（毫秒級）、序列化，以及 Ktor 建立或重用 TLS 連線的時間。
- **影響上限**：在這個時間窗內解除固定，最多讓**一個** request 帶出解除前已允許的內容。下一次嘗試一定會看到新的固定狀態。
- **接受理由**：解除固定是使用者在本機的動作，和送出是同時發生的，不存在有意義的先後。舊設計的問題是時間窗長達數秒（下載加上 401 重試），而且判定是持久的。這裡縮短為一次送出的長度，而且不留下任何持久判定。
- 完全消除的選項見 §8 Q1。

---

## 4. 帳號持有判定

依據是伺服器規格 `shinsou_sync_service/docs/spec/sync-semantics.md` §7 與 `internal/jobs/jobs.go`：

1. 伺服器只會清除 **`deleted=true` 且超過 90 天**的紀錄，存活紀錄永遠不會被清除。
2. 清除時會把 `sync_floor_seq` 提高到被清除紀錄的最大 seq。之後凡是 `since < floor` 的**下載或推送**都回 410。

由此推得：

- **鏡像為 LIVE**：帳號持有該紀錄。也可能帳號之後已改成墓碑，甚至已清除；但只要清除的是本機 cursor 之後的墓碑，floor 就會超過 cursor，這次 push 會收到 410，不會被合併。所以依鏡像 LIVE 送墓碑是安全的：網址本來就在帳號上（I5）。
- **鏡像為 TOMB**：帳號已移除，也可能已清除。不需要再送任何東西。這正是 FakeSyncServer 中 `purgeRecord`（清除 cursor 之前的墓碑而不回 410）的情境。
- **鏡像不存在，且 `mirrorComplete`**：帳號在 cursor 時不持有這筆紀錄。之後才被其他裝置加入的，會在下次下載出現。
- **`mirrorComplete`**：新增 meta `repo_mirror_complete=1`，由 `resync`（每一次從 0 開始的完整下載：首次登入、410、時鐘校正、遷移後的重建）完成時設定，或由遷移對 HEAD 形狀的資料直接設定（§6.2 第 4 步），登出時清除。在它成立前不送 REPOSITORY（I8）。
- **410 resync**：重建鏡像，刪掉沒看到的 REPOSITORY 列（不論 kind 是否啟用，因為鏡像只是帳號副本）。意圖不動，但 `removed_floor` 會提高到被刪鏡像看過的最大時鐘（§2.3），所以即使裝置從來沒收到過墓碑（墓碑在 410 之前就被清除），鏡像被刪掉後仍然阻擋過時的存活意圖。
- **完整下載的分頁**：從 `since=0` 開始的整串分頁，每一頁都帶 `full=1`，伺服器略過 410 的 floor 檢查（§9.1.1）。
- 不確定時採保守策略：閘門讀取失敗視為不送；`mirrorComplete` 不成立時不送。兩者都不改狀態，下一輪自動重試。

`FakeSyncServer.purgeRecord` 目前也能清除**存活**紀錄，這和伺服器規格不符。依賴這個行為的測試要改成先送墓碑再清除（見 §7）。

---

## 5. 已知問題在新模型下為何不會發生

| 問題 | 舊機制失效點 | 新模型 |
|---|---|---|
| **P1-1** 401 重送舊 request | body 在 `authed` 外組好，重試時沿用 | `authedRequest` 每次嘗試都重讀閘門並重新組裝（I1） |
| **P1-2** 下載途中解除固定，重新加入被下一輪 `dropLocalEdits` 丟掉 | 閘門結果被寫成「丟棄編輯」 | 閘門不寫狀態（I3）；`want=live@新時鐘` 一直保留，重新固定後就整筆送出，而且新時鐘大於帳號墓碑 |
| **P2-3** resync 把 seq 歸零，對已不持有的帳號送墓碑 | 以 seq 和 syncable 判定是否持有 | 只依鏡像 LIVE 判定。resync 後鏡像不存在或為 TOMB 就不送（I5） |
| **P2-4** resync 中改名，只上傳 name | 送 dirty 欄位 | 存活一律送整筆（I4） |
| **P2-5** 確認用完整下載每輪都跑，卻永遠送不出 | 觸發條件和放行條件是兩套 | 不需要確認下載（§4），也沒有觸發條件可以分歧 |
| **P3-6** http 重新加入標記永遠計入待同步 | 計數只看 dirty | 計數用同一個 `plan`；非 https 的 `live` 恆為 null（I7） |

先前已修好的情境（依測試名稱）：

- `aPinReleasedDuringThePull…`、`…DuringTheConfirmingPull…`：閘門在送出時才讀取。
- `anEditMadeWhileTheCheckFails…`、`aQueuedUnsignedRecordIsHeldBackWhileTheCheckFails`：讀取失敗就不送，意圖保留。
- `anHttpsRepositoryGoesUpOnlyOnceItsPublisherIsPinned`、`aRepositoryPinnedWithANewFingerprint…`、`aRepositoryAddedBackBeforeItIsSigned…`：存活意圖一直都在，固定後整筆送出。原本的 `markSyncableRepositories` 補種機制因此可以刪除。
- `aPendingRemovalIsNotSeededBack`、`aRemovalMadeBeforeTheRepositoryWasSigned…`、`removingAgainWhatWasRemovedHere…`：`want=forget` 就是抑制狀態，不需要「本機移除紀錄」。
- `…ServerPurged…`、`…PurgedWithoutA410…`、`removingALocalRepositoryTheAccountAlreadyRemoved…`：鏡像 TOMB 或不存在就不送（§4）。
- `aRemovalOfARepositoryTheAccountRevivedStillGoesOut`、`aRemovalBeforeThisDeviceFirstPulled…`：先下載再組裝，鏡像為 LIVE 時送出移除。
- `aRenameMadeBeforePullingARevivalGoesUp`：改名的時鐘較新，下載到復活後 plan 會送出。
- `aRecordTheServerLostGoesUpWithAllItsFields`：整筆送出（I4）。
- `heldBackRecordsDoNotStopTheRestOfThePush`：REPOSITORY 拆成獨立 request。
- `reseedingRevives…`：`SEEDED_KINDS` 升版時，對本機套件庫重寫 `want_clock` 為新時鐘（明確的復活政策）。`want=forget` 的意圖（含剛由遷移產生的）不在此列，重新補種不會蓋掉使用者的移除（§9.1.2）。

---

## 6. 遷移

### 6.1 Schema

`SyncV3Schema.version` 從 1 升到 2。`SyncV3.sq` 加 `CREATE TABLE IF NOT EXISTS sync3_repo_intent`（DDL 本身是冪等的，沿用現有 create 步驟）。

### 6.2 資料（需要應用程式快照，所以不在 SchemaMigrator 裡做）

在 `cycleBody` 開頭，若 meta `repo_intent_version` ≠ `"1"`，就在**單一交易**內做完以下步驟：

1. 對每個 URL（本機快照 ∪ `sync3_dirty` 的 REPOSITORY ref ∪ `sync3_record` 的 REPOSITORY 列）建一列意圖：
   - `want`：最新的 `~deleted` 標記為 `aux=true` → `forget`；為 `aux=false` → `live`。沒有標記時，若 record 的 `deleted.dirty && value` → `forget`；在快照中 → `live`；都不是 → `none`。
   - 時鐘：優先用該欄位的 dirty 標記或 dirty 欄位時鐘。沒有的話，鏡像值和快照值相同就用鏡像時鐘，否則用 `clockAt(0)`（保守：會輸給帳號上的值，不會外洩，也不會覆蓋帳號）。
   - `removed_floor`：取 record 的 `cleared` 和 `deleted=true` 時鐘中較大者。
2. 工作區引入的**本機移除紀錄**（`seq=0`、`deleted=true`、非 dirty、沒有欄位）轉成 `want=forget@該時鐘`，並從 `sync3_record` 刪除。
3. 刪除 `sync3_dirty` 中所有 REPOSITORY 列。REPOSITORY 的 `sync3_record` 只保留非 dirty 的欄位與 deleted，並把 `has_dirty` 清為 0。`seq=0` 而且清理後沒有內容的列直接刪除。
4. 刪除 meta `repair_pull`。鏡像：
   - **HEAD 形狀的資料**（舊版本、`cursor > 0`、沒有 `repair_pull`、沒有本機移除紀錄、沒有未送出的 `deleted` 暫存器）：舊版本把帳號的每筆 REPOSITORY 紀錄都下載到 cursor 為止，所以 `seq > 0` 的紀錄去掉本機未送出的欄位與移除之後，就是帳號在 cursor 時的副本。直接當作鏡像，設 `repo_mirror_complete=1`；**不下載、不動 cursor**。只有 dirty 值、帳號上沒有該欄位的欄位，意圖會帶著它的值與標記時鐘，鏡像則沒有這個欄位，計畫會整筆送出（與步驟 1 的時鐘規則一致）。
   - **工作區舊修補版本的資料庫**（有 `repair_pull` 或本機移除紀錄）、**帳號上的狀態無法從本機推出的資料**（紀錄上有未送出的 `deleted` 暫存器，它取代了帳號的暫存器，不知道帳號是存活還是已移除）、**從未下載過**（`cursor = 0`）：清除 `repo_mirror_complete`，並寫入 `resync` 的持久標記（`META_RESYNC`），由既有的 `resync` 重建（§9.9）。
5. 設 `repo_intent_version=1`。

舊版（HEAD）裝置的資料只會有步驟 1、3 的形狀。步驟 2、4 只影響跑過工作區版本的開發機與測試 DB，成本很低，所以一併處理。

### 6.3 時鐘重設

`SyncClockKeeper.rebaseClockIfAhead` 要把意圖列中高於目標的時鐘（`want_clock`、三個欄位時鐘）一併重設為新時鐘。鏡像時鐘一定 ≤ floor ≤ 目標，所以重設後的比較結果不變。

---

## 7. 實作分階段

### 階段 0：處置工作區（建議：部分回退到 HEAD 再重做，不在修補之上重構）

理由：sync 端的修補都是在建立第 1.2 節所說的中間持久判定。新模型的第一步就是把它們全部移除，在上面重構等於先拆後蓋，而且容易留下半套的舊機制。外掛端與組合端的修改是獨立的信任修正，應保留。

- **保留**：`feature-plugin/**`（含新測試檔）、`ShinsouComposition.kt`、`PluginSubsystem.syncableRepositories`（原 `isRepositorySyncable`，§9.10）、`isSyncableRepositoryUrl` 與大寫 scheme、`SyncStatePublisher` 的 https 過濾、`SyncV3Service` 建構子的 `repositoriesSyncable` 參數（批次，§9.10）、`FakeSyncServer` 的新 hook、`TestFileSqliteDriver`、`SyncTestSupport` 的參數、`SyncV3RepositorySettingTest` 的情境（當成規格，見下方分類）。
- **回退到 HEAD**：`SyncPromoter`、`SyncPuller`（`unheld`、resync 改動）、`SyncV3Service.cycleBody` 與 withhold／confirm／`holdBackAtPush`／`pullFromStart`、`SyncPusher.pushAll(holdBack)`／`isDue`、`SyncV3Store` 的分頁略過與 `dirtyRecordsOf`、`SyncDirtyTracker` 的補種、`RepositorySyncability`。
- 依記憶中的慣例，開始前先在本機 commit 目前的工作樹作為檢查點，**不 push**。是否這樣做由使用者決定（Q5）。

### 階段 1：資料層與純函式

- 檔案：`SyncV3.sq`、`SyncV3Store.kt`（意圖 CRUD、`repositoryCandidates`、schema v2）、新增 `SyncRepositoryPlan.kt`（`planRepository`、`RepoSend`）。
- 測試：新增 `SyncRepositoryPlanTest`，以表格窮舉 `want` × 鏡像（無／LIVE／TOMB × 時鐘先後）× 閘門 × URL scheme × `removed_floor` × `mirrorComplete`。同時加一條**性質測試**：對所有組合斷言 I2、I4、I5。

### 階段 2：寫入路徑

- 檔案：`SyncDiff.diffRepositories`／`markAll`、`SyncDirtyTracker`（改寫意圖，刪除 `markSyncableRepositories`）、`SyncV3Service.forgetRepository`、`SyncPuller.ingest`／`resync`（同一交易更新意圖下限；resync 修剪 REPOSITORY 鏡像，不看 enabled）、`SyncProjection.applyRepository`（改用意圖時鐘判斷本機較新的欄位，取代 `dirtyFields`）、`SyncStatePublisher`／`SyncV3Context` 計數（加上 `plan` 非 null 的意圖數）、`SyncClockKeeper`。
- `SyncPromoter` 移除 REPOSITORY 分支，`dirtyRefs` 不會再出現 REPOSITORY。

### 階段 3：發送路徑

- 檔案：`SyncSessionTokens`（`authedRequest`）、`SyncPusher`（`pushRepositories`，push 一律在 `build` 內組 body）、`SyncV3Service.cycleBody`（順序：下載 → 必要時 rebase → 其他 kind push → `pushRepositories`；410 時 resync 後重跑兩者）。
- 外掛端：`syncableRepositories(urls)` 在 publisher store 的同一把短鎖內一次判定整批（§9.10）。

### 階段 4：遷移與清理

- 依 §6 實作，並刪除 `META_REPAIR_PULL` 與所有舊 helper。更新 0016 文件，將第 6 項標記為「由 0017 取代」。

### 測試處置（`SyncV3RepositorySettingTest`）

- **原樣保留（黑箱情境）**：
  - 新增、移除、遺忘、加回：`anAddedRepository…`、`removingARepositoryHere…`、`forgettingARepository…`、`addingARepositoryBack…`
  - 遠端變更：`aRemoteTombstoneAndA410…`、`aRemoteRename…`
  - http、未簽章、固定：`aPlainHttp…`、`anHttpsRepositoryGoesUpOnlyOnce…`、`anUnsigned…`、`anHttpRepositoryTheAccountHolds…`、`aRepositoryAnEarlierVersionUploaded…`、`anEditMadeWhileTheCheckFails…`、`aRepositoryPinnedWithANewFingerprint…`
  - 移除與清除：`anExcludedRepositoryOnTheAccountSendsItsRemoval…`、`aRemovalOfALocalRepositoryTheAccountNeverHeld…`、`aRemovalOfALocalRepositoryTheServerPurged…`、`aRecordPurgedWhileRepositoriesWereOff…`、`removingALocalRepositoryTheAccountAlreadyRemoved…`、`aRemovalOfARepositoryTheAccountRevived…`、`aRemovalBeforeThisDeviceFirstPulled…`
  - 抑制與加回：`aPendingRemovalIsNotSeededBack`、`aRemovalMadeBeforeTheRepositoryWasSigned…`、`aRepositoryAddedBackBeforeItIsSigned…`、`removingAgainWhatWasRemovedHere…`、`aRenameMadeBeforePullingARevival…`
  - 解除固定：`aPinReleasedDuringThePull…`、`aPinReleasedDuringTheConfirmingPull…`（改名為「完整下載期間」）
  - 其他：`anUpperCaseScheme…`、`signingOut…`、`aRecordThatIsNotAWebAddress…`、settings 系列
- **改寫（原本直接塞 `sync3_dirty` 或 dirty `StoredRecord` 的）**，改成以 HEAD 形狀的資料執行遷移，再驗證行為：
  - `reseedingRevives…`、`aRecordAnEarlierVersionQueued…`、`aQueuedUnsignedRecord…`、`aQueuedRecordOfARepositoryRemoved…`、`anExcludedRecordWithQueuedEdits…`、`aRecordTheServerPurgedWithoutA410…`、`removingALocalRepositoryWithAQueuedReAdd…`、`aRecordTheServerLost…`、`aRemovalOfARecordPurgedWithoutA410`、`anUndecidedRemovalOfARecordPurged…`、`heldBackRecordsDoNotStop…`
  - 依賴「清除存活紀錄」的測試，改成先送墓碑再 `purgeRecord`（§4）。
- **刪除（測的是被移除的機制）**：`aFailedPullAfterDroppingEdits…`、`aRemovalIsConfirmedWithASinglePull…`、`aResyncAfterDroppedEditsIsTheRepairPull`、`aPurgeDuringTheRepairPull…`、`aRemovalWaitingWhileRepositoriesAreOff…`、`theRepairPullAlsoConfirmsRemovals`、`aRemovalThatMayNotGoUpNeedsTheAccountSeenHoldingIt`。改用一條新斷言取代：「REPOSITORY 判定永遠不會觸發額外的完整下載」（`server.fullPulls` 不變）。

### 新增交錯測試（FakeSyncServer 加 `onPush`／`onPull` hook 與一個全域守衛）

- **全域守衛** `server.repositoryGuard = { url -> pinned(url) }`：伺服器收到每個 push 時，對 REPOSITORY 紀錄檢查 I2、I4，違反就讓測試失敗。所有 repository 測試預設開啟，任何一個情境外洩都會被抓到。
- P1-1：第一次 push 回 401，同時在 hook 內解除固定並 `expireAccessTokens()` → 重試的 body 不含該 URL，改名仍保留在意圖中。
- P1-2：重新加入後，在下載 hook 中解除固定 → 本輪不送；再跑兩輪仍不送且意圖不變；重新固定 → 整筆送出、帳號為存活。
- P2-3：待送移除時遇 410，且帳號已清除該墓碑 → 不送墓碑。
- P2-4：resync 期間改名 → 帳號紀錄含三個欄位。
- P2-5：被阻擋的移除連跑 3 輪 → `fullPulls` 不增加。
- P3-6：http 重新加入 → `pendingCount == 0`。
- 分頁：`pageLimit=1`，在第二頁之前解除固定 → 第二頁不含該 URL。
- push 回應遺失（`loseNextPushResponse`）→ 下一輪先下載，不重複送也不遺失。

### Mutation check 點（逐一改壞實作，確認對應測試會失敗）

| 改壞的地方 | 應失敗的測試 |
|---|---|
| (a) 把 `build` 移出 `authedRequest`，在外面組好再傳入 | P1-1 |
| (b) `SendLive` 只送比鏡像新的欄位 | P2-4、`aRecordTheServerLost…` |
| (c) `forget` 在鏡像 TOMB 或不存在時也送出 | P2-3、purge 系列、全域守衛 |
| (d) 閘門為 false 時把 `want` 改成 `none` | P1-2 |
| (e) 計數不經 `plan` | P3-6 |
| (f) 拿掉 `removed_floor` 判斷 | `removingALocalRepositoryTheAccountAlreadyRemoved…`、resync 清除後的復活測試 |
| (g) 拿掉 `mirrorComplete` 判斷 | `aRemovalBeforeThisDeviceFirstPulled…` 的變體（第一次完整下載失敗時，不可送出 `clockAt(0)` 的存活紀錄） |

---

## 8. 風險、取捨、開放問題

### 風險與取捨

- **REPOSITORY 與其他 kind 走兩套管線**：維護成本增加。換來的是：REPOSITORY 是唯一涉及外洩的 kind，隔離後其他 kind 完全不受閘門影響。
- **依賴伺服器規格「存活紀錄不會被清除」**：若伺服器將來加入刪除帳號資料、管理員清除等功能，必須同時提高 floor 或撤銷 token，否則 I5 不成立。要在伺服器規格中把這點寫成不變量。
- **一次性完整下載重建**：只有 §6.2 第 4 步列出的資料（工作區舊修補版本、帳號狀態不明、從未下載）遷移後的第一輪會多一次完整下載（全部 kind），走 `resync`。HEAD 形狀的資料不下載。
- **整筆送出**：每次多送兩個欄位（各不到 200 字元），可忽略。

### 開放問題（需使用者決定）

| # | 問題 | 選項 | 建議 |
|---|---|---|---|
| Q1 | 是否要完全消除 §3.3 的時間窗 | A：接受（一次 request 的長度）。B：sync 提供 `RepositorySendGate` 互斥鎖，送出 REPOSITORY request 時持有到收到回應；外掛端解除固定在 trust 鎖之後、store 鎖之前取得它（鎖順序：trust 鎖 → gate → store 短鎖；sender：gate → store 短鎖）。代價是解除固定最多要等一個 push 逾時 | **A**，先上線。若之後要求嚴格保證再做 B。B 要改 publisher store 寫入點，風險在鎖順序 |
| Q2 | 已在帳號上、但現在不可同步的舊紀錄（舊版上傳的 http 或未簽章） | 維持現行：留在帳號、不建議給其他裝置，使用者可以手動「從帳號移除」；或自動送墓碑 | **維持現行**。自動送墓碑會用到使用者沒要求的網址 |
| Q3 | 被帳號移除取代的本機改名（`removed_floor ≥ want_clock`） | 留在本機不送；或視為重新加入 | **留在本機**（現行語意）。要重新出現在帳號，必須明確重新加入 |
| Q4 | 「整筆送出」是否推廣到其他 kind（resync 後只送 dirty 欄位也會產生殘缺紀錄，HEAD 就有此問題） | 本文件不處理；或另開 0018 | **另開文件**。本次範圍只限 REPOSITORY |
| Q5 | 工作區處置 | 部分回退到 HEAD 再重做（§7 階段 0）；或在修補之上重構 | **部分回退**。開始前先在本機 commit 檢查點（不 push），需要使用者授權 |
| Q6 | `FakeSyncServer.purgeRecord` 能清除存活紀錄，與規格不符 | 加斷言，只允許清除墓碑；或保留但標示為非規格行為 | **加斷言**，並依 §7 改寫依賴它的測試 |

---

## 9. 審查修正（2026-12-04）

實作後的審查提出 9 項，使用者全部同意修正。以下是每一項最後的設計。

### 9.1 帳號端狀態與下載

1. **完整下載分頁在伺服器清除墓碑後永久 410（P1）。** 第一頁（`since=0`）成功後，第二頁用 `nextSince`；若伺服器已把 `sync_floor_seq` 提高到超過它，就回 410，resync 重來又是同樣結果，所有 kind 永遠到不了 push（遷移強制完整下載，每個升級使用者都可能碰到）。
   伺服器的 `GET /sync/changes` 新增 query `full=1`，帶此參數時略過 floor 檢查（規格 §7 有說明）。用戶端在 `resync` 的每一頁都帶它（`resync` 是唯一從 0 開始的完整下載，§9.9）。安全理由：清除只會移除墓碑；完整下載結束時，REPOSITORY 鏡像與其他 kind 都在 `resync` 內修剪未列出的紀錄（只修剪已啟用的 kind、沒有未送出編輯的紀錄）。
   已關閉的 kind 不修剪，與 `resync` 原本的行為相同。舊伺服器忽略未知參數，行為與現在相同。
2. **遷移後同一次啟動的重新補種蓋掉 Forget（P1）。** `reseedRepositories` 對 `want=forget` 的意圖不動。遷移先把待送的移除轉成 `forget`，同一次 `ensureSeeded()` 的補種不再把它改成 `live`。
3. **未看過墓碑的裝置在 410 後復活帳號已移除的套件庫（P1）。** 見 §2.3：完整下載修剪鏡像時在同一交易提高 `removed_floor`。連帶的語意（與 Q3 一致）：帳號端遺失的紀錄（伺服器端資料遺失，或被其他裝置移除後清除）無法區分，一律視為被移除；本機之後的改名留在本機，只有使用者明確重新加入（刪除再加入，`want_clock` 較新）才會再送。原本的 `aRecordTheServerLostGoesUpWithAllItsFields` 因此改為 `aRecordTheAccountLostIsAddedBackOnlyByAnAddMadeAfterIt`。
   同一個交易內也處理 `TOMB` 鏡像（時鐘取墓碑與 `cleared`），與 ingest 當時記下的下限一致。

### 9.2 拒絕只記到送出時的意圖

`rejectRepository` 在 push 回應的處理交易內，比對 `RepoSend.sentFrom(intent)`：`want`、`want_clock`、欄位值與欄位時鐘都相符才寫入拒絕。否則舊請求的永久拒絕（例如 `invalid_record`）會停在使用者回應途中才按下的「從帳號移除」上，墓碑從此送不出去。

### 9.3 計畫的收斂性

`planLive` 最後以真正的 `LwwMerge.merge` 模擬帳號合併（§2.4）。性質測試對 `want` × 鏡像 × `cleared`（無、早於、介於、晚於所有欄位）× `removed_floor` × 閘門的所有組合斷言：計畫送出、帳號以 `LwwMerge` 合併之後，用相同輸入再算一次必為 `null`。

### 9.4 位元組大小切批

見 §3.1。測試以 400 個 2000 字元網址的套件庫確認會拆成多個請求，每個 body 小於 1 MiB；`FakeSyncServer` 對超過 1 MiB 的 body 回 413。

### 9.5 其他上傳內容中的套件庫網址（I9，原不在本文件範圍）

- **作品描述的 `repositoryUrl`**：`SyncPusher` 在每次 HTTP 嘗試開始前（`authedRequest` 的 `build`），對該請求的所有 work 重新詢問閘門，不可離開裝置的套件庫網址留空。伺服器的 `works` 以 `coalesce(excluded.repository_url, works.repository_url)` 合併，null 不會清掉既有值，所以留空不會引發清除。已經在帳號上的網址無法由用戶端移除（沒有清除的語意），這是既有資料。描述的重送由 `sourcesFingerprint` 變動觸發，固定狀態改變本身不觸發重送：固定之後，新的作品描述才會帶網址。
- **`package` 紀錄**：`repositoryUrl` 是紀錄欄位，伺服器的 `package` 記錄以 LWW 合併，省略欄位與清除是兩回事，而且缺少它的紀錄對其他裝置沒有用處（無法預安裝）。所以**整筆不送**：發送時該紀錄留在佇列，固定之後的下一輪才送。`http` 的套件庫在 `markPackages` 就不會標記（永遠送不出，不應計入待同步）。
- 判定與 REPOSITORY 相同：`isSyncableRepositoryUrl && PluginSubsystem.syncableRepositories`（`SyncV3Service.repositoriesMayLeave`，批次）。`PluginSubsystem.installedAccountPackages` 與 `SyncIdentity` 不改：它們只在本機回報與描述，閘門在發送時才讀。

### 9.6 待同步計數與發送一致

`pendingRepositoryCount(nowMillis)` 與發送共用 `planRepository` 與 `isRepositoryParked(intent, nowMillis)`；`last_gate` 未知視為不可送。

### 9.7 測試守衛

`FakeSyncServer.repositoryGuard`：(a) 任何 REPOSITORY 墓碑，在到達時伺服器沒有持有存活紀錄就違規，不論網址是否可同步（被 floor 擋下的 410 請求不合併，不算）；(b) 任何 push 的 `package` 紀錄的 `repositoryUrl` 欄位與作品描述的 `repositoryUrl`，若不可同步（非 https，或守衛說未固定）即違規。

### 9.8 第二輪審查（2026-12-05）

1. **完整下載結束時的游標（伺服器）**：帳號 seq 最大的幾筆是已清除的墓碑時（存活紀錄最高 seq=2，seq 3 的墓碑已清除，floor=3），完整下載末頁的 `nextSince=2` 低於 floor，緊接著的 push（仍檢查 floor）一直回 410。`GET /sync/changes` 對 `since=0` 或 `full=1` 的請求，在 `hasMore=false` 的最後一頁把 `nextSince` 取 `max(最後一筆 seq, floor)`（與紀錄同一個 RepeatableRead 快照）。大於 floor 的紀錄都已回傳，所以不會漏。push 與增量下載的檢查不變。`FakeSyncServer` 也改成這個語意，並且最後一頁的游標改為真實伺服器的「最後一筆的 seq」（原本回傳帳號 head，會遮住這個問題）。
2. **（已由 §9.9 取代）** 這一輪曾讓 `pullAll` 在每次從 0 開始的下載結束時修剪所有 kind；第三輪收回，所有從 0 的下載改走 `resync`，修剪只在 `resync` 內做。
3. **被閘門擋下的 `package` 不佔批次**：`pushableRecords` 新增 `after`（kind, key）游標。`SyncPusher.assemblePush` 在套用大小預算之前就跳過當次不可送的 `package`，並回報這一輪看到哪裡（`reached`），下一輪從游標之後取，被擋下的留到下個週期重試。401 重試時 `assemblePush` 整個重做：重新讀紀錄、重新讀閘門。
4. **只有以原樣寫法就是正規化形式的網址可離開裝置**：信任層把 `…/index.json?token=…` 簡化成固定的金鑰，上傳卻帶原字串。`isSyncableRepositoryUrl` 現在也要求沒有 `?`、`#`、帳密、結尾 `/` 與索引檔名；`PluginSubsystem.syncableRepositories`（`repositoriesMaySync`）要求信任金鑰就是寫出來的字串（scheme 大小寫除外）。REPOSITORY 的 key 不改寫。測試：feature-plugin 的 `RepositoryMaySyncTest` 走真實的 `syncableTrustKeyOf` 與 `PublisherTrustStore`；feature-sync 的 `anAddressThatTheTrustLayerReduces…` 驗證 REPOSITORY、PACKAGE、work 三條路徑的 body 都不含該字串。（`PluginSubsystem` 的建構子是私有的，也無法跨模組測試，所以拆成兩個測試。）
5. **（已由 §9.10 取代）結果不明的 push（`inflight_clock`）**：第四輪移除，原本的設計如下，僅供參考。意圖多了 `inflight_clock`。`assembleRepositoryPush` 在組裝 request 的同一交易寫入送出的 `want_clock`（只有 Live）；收到該紀錄的回應（接受或拒絕）、或 ingest 到帳號上任何該網址的紀錄時清除。完整下載結束時（`completeRepositoryMirror`），仍有標記的意圖若在列表中就清除，不在列表中就把 `removed_floor` 提高到標記的時鐘（`settleInflight`）。連線失敗、回應遺失都算結果不明。代價：請求根本沒到伺服器、又在重試前碰上完整下載時，也會被當成「已被移除」，使用者要重新加入一次（刪除再加入）。這只發生在失敗之後、重試之前剛好有完整下載的情形（一般失敗後的下個週期是增量下載並重試，不受影響）。更精確的區分（用同一個 `batchId` 重送查詢）做不到：伺服器只保留一天的批次，而這個情形正是離線超過 90 天的裝置。
6. **401 測試與守衛**：`FakeSyncServer` 在驗證 token 之前就記下每個 push HTTP 嘗試（`pushAttempts`，含 401）並執行守衛，新增 `onPushAttempt` hook。測試逐次斷言：第一次帶出原本允許的 PACKAGE 與 work 網址，重試時 PACKAGE 延後、work 仍送出但不含網址、REPOSITORY 不再出現。

### 9.9 第三輪審查（2026-12-05）：收回範圍

原則：完整下載只走 HEAD 原本的 `resync` 路徑，不再擴大。

- **A 遷移不強制完整下載**：見 §6.2 第 4 步。HEAD 形狀的資料直接把去掉本機未送內容的副本當鏡像，設 `repo_mirror_complete=1`，不動 cursor，也不發出 `since=0` 的請求。原本「遷移清掉鏡像標記、下一次一律從 0 下載」會讓新用戶端配不認得 `full=1` 的舊伺服器卡在 410（第二頁起）。
- **B 所有從 0 的下載統一走 `resync`**：`pullAll` 只做增量下載。首次登入與鏡像未完成（`!repositoryMirrorComplete()`）、持久標記 `META_RESYNC`、410、時鐘校正（`rebaseClockIfAhead` 的 `pullFromZero`）都呼叫同一個 `SyncPuller.resync()`。標記在開始時寫入，修剪與 `applyUnapplied` 完成後才清除；下載途中中斷時，即使 cursor 已前移，標記還在，下一輪從 0 重做。`pullAll` 內的修剪、獨立的鏡像重建路徑已移除。
- **C 修剪前先提升標記**：`pruneUnseen` 在同一交易內先呼叫 `SyncPromoter.promoteAll`，把下載期間才產生的 `sync3_dirty` 標記變成紀錄的 dirty 欄位，再用 `hasDirty()` 判斷。對照 `dirtyRefs` 的 kind/key 對應的工作交給 `promoteRef`（它已經處理分類、作品、章節與設定的 ref 與 key 的對應）。有標記的紀錄不修剪，留到下一輪推送。這也修正 HEAD 原有的同一個問題。
- **D 完整下載的換頁一致性**：`GET /sync/changes` 的每一頁帶 `floor`（與該頁同一個快照）。`resync` 記下第一頁的 floor；之後任何一頁的 floor 較高（兩頁之間有墓碑被清除，前面頁看過的紀錄可能已被刪除並清除），整個下載從 0 重做，最多 `MAX_DOWNLOAD_ATTEMPTS`（3）次，超過就讓本輪失敗（`503 unstable_account`，標記還在，下一輪再試）。沒有 `floor` 欄位的舊伺服器維持現行行為。
- **（已由 §9.10 取代）E 明確遭拒時撤銷 `inflight_clock`**：每次 HTTP 嘗試各自記下它寫入了哪些 `(url, clock)` 與寫入前的值（`InflightWrite`）。回應是 4xx（401、410、400、413、429……：伺服器在合併前就拒絕）時，`sendRepositories` 把這次寫入還原成寫入前的值，保留更早、結果仍不明的標記。連線錯誤、逾時、5xx、回應遺失仍算結果不明。401 重組時被跳過的紀錄，它上一次嘗試的標記因為該次嘗試 401 而被還原。
- **F 兩個佇列各自維護游標**：`SyncV3Store.pushableBatch` 回傳一般佇列與到期重試佇列，各自從自己的 `(kind, key)` 游標掃描；`pushAll` 依這一輪走到哪裡（`PushAttempt.reached`）分別推進。一般佇列取滿（500 筆被擋下的 package）時，下一圈才輪到到期的紀錄，不會被一般佇列的游標跳過。
- **G**：`FakeSyncServer` 的守衛要求存活紀錄的 `fields.url` 是字串、等於 key，並且符合允許條件。Go 測試在加入 seq 5 之前請求續頁，斷言空頁的 `nextSince` 等於 floor。

### 9.10 第四輪審查（2026-12-05）

- **移除 `inflight_clock`（取代 §9.8 第 5 項與 §9.9 E）**：欄位、`InflightWrite`、`settleInflight`、4xx 撤銷邏輯與相關測試全部移除；欄位是這批未 commit 的工作才加的，schema 直接拿掉。結果不明的推送（沒有回應、逾時）照 HEAD 處理：意圖保留，下一輪重送。
  - **明確接受的取捨**：首次推送的回應遺失，之後別台裝置從帳號移除，墓碑又在本機重新下載前被伺服器清除，這時本機的下載看不到這筆紀錄，會把它重新加回帳號。這不算外洩：網址本來就是 https 且已固定，是允許同步的；使用者的移除被復原，但只限這個罕見的組合（首次推送的回應遺失，加上離線期間被移除並清除）。
  - 移除的理由：標記要在每一種失敗（連線錯誤、4xx、5xx、401 重組、遷移）下都維持正確，審查反覆找到它的狀態在某個路徑上與實際不符（例如首次新增遇到 410 被當成已移除），維護成本高於它保護的罕見情境。
  - 測試：`anAcceptedTradeoff…` 斷言重新加回。
- **佇列游標的夾取**：`pushAll` 依這一輪走到哪裡推進兩個佇列的游標時，各自夾在 0 到該佇列大小（`consumed` 小於一般佇列大小時，不再對到期佇列取負數）。測試：大小預算在一般佇列中途截斷、401 重組後截斷、同時有到期紀錄。
- **整批一次讀固定狀態**：`PluginSubsystem.syncableRepositories(urls)`（`PublisherTrustStore.pinnedRepositories` 在同一把鎖內讀完整批）取代逐一的 `isRepositorySyncable`；`SyncV3Service` 的 `repositoriesSyncable: (Set<String>) -> Set<String>`。每次 HTTP 嘗試先確定這次嘗試可能出現的全部網址（REPOSITORY 的意圖、`package` 的網址、每筆紀錄的作品描述的網址），一次問完，才進 DB 交易組裝；中間沒有逐筆的 suspend 查詢。401 重組時整批重讀。問不出來（例外）視為整批不可送。
- **恢復 `unheld`**：`resync` 修剪時，因 dirty 而保留、但帳號已不持有的紀錄（沒出現在 `seen`），比照 45219790 的 `SyncPuller.unheld`：seq 歸零；存活紀錄把所有既有欄位與存活標記都標成 dirty，整筆重送，帳號才不會只拿到被編輯的欄位。只對已啟用的 kind；已關閉的 kind 沒有恢復 HEAD 的「seq 歸零」（那是 HEAD 為了 REPOSITORY 的已移除判定而做的，REPOSITORY 現在由鏡像處理）。
- **刪除前再確認**：（第五輪改寫，見 §9.11）原本在寫完墓碑之後另開一個確認交易，投影等待來源解析期間的編輯仍會遺失；已改成在每一批投影真正取快照之後確認。
- **舊伺服器**：用戶端不做相容補救。**部署順序：先升級伺服器（`full=1`、每頁 `floor`、完整下載末頁的游標），再發佈這版用戶端。** 舊伺服器上，跨 floor 的分頁完整下載會在第二頁回 410，行為與 HEAD 相同（HEAD 既有限制）。`FakeSyncServer.legacyServer` 完整模擬舊版：不認 `full=1`、不回 `floor`、`since=0` 也不抬 `nextSince`；`aServerFromBeforeTheFullParameter…` 只記錄這個行為。

### 9.11 第五輪審查（2026-12-05）（合成墓碑與 `confirmRemovals` 已由 §9.13 取代）

- **投影刪除前的最後確認，移到取快照之後（取代 §9.10 的「刪除前再確認」）**：`resync` 合成墓碑的交易提交後，不再另開確認交易。`applyChunk` 對每一批：先解析來源（`creatableFor`，會 suspend），然後**在每次嘗試取得 `currentSnapshot` 之後、計算與寫入之前**呼叫 `confirmRemovals`：（第六輪改為唯讀，見 §9.12）檢查這一批裡的合成墓碑對應的紀錄是否已變成 dirty，或在 `sync3_dirty` 有標記。有的話，紀錄還原成原本的紀錄加上新的 dirty 欄位，並 `unheld`（seq 歸零、存活欄位整筆標 dirty），並且從這一批拿掉，不投影、不刪除。
  - 為什麼這樣沒有空檔：這個區段從取快照到寫入快照（`replaceSnapshotFromSyncIfRevision`）之間沒有任何等待。使用者的編輯是先寫標記、再提交快照，提交會改變快照版本，所以在確認之後才發生的編輯，會使寫入因版本衝突而被拒絕，下一次嘗試重新取快照、重新確認（每次嘗試都確認，已還原的紀錄記在 `putBack`，不會被舊的批次清單再套用）。在確認之前發生的編輯，會被確認看到。
  - 最後只刪除「已成功投影（`unapplied=false`），而且仍是原本寫下的合成墓碑（非 dirty、非存活）」的紀錄。被還原的、沒有投影成功的都留著。
  - 殘留（與 HEAD 相同）：投影因本機編輯競爭而一直失敗（`starved`）時，合成墓碑留在表裡（`unapplied`），下一輪的一般套用會當成一般墓碑處理，沒有確認。
  - 測試用的 seam：`SyncV3Service.onRemovalsWritten`（寫完墓碑、開始投影之前）、`TestDevice.onResolveSource`（來源解析暫停時）。
- **PACKAGE／work 批次組裝在交易內**：`assemblePush` 先在交易外讀紀錄、收集這次可能出現的全部網址、一次問完閘門；再用一個 `store.transaction` 重讀紀錄、建立請求（含縮減來源描述的寫入、拒絕狀態的寫入、游標），全部成功才提交。中途失敗會整批回滾，沒有 HTTP 送出。交易內重讀時，紀錄若出現這次閘門沒問過的網址，該網址不在答案裡，一律拒絕：`package` 延後（留在佇列），work 的描述不帶網址。

### 9.12 第六輪審查（2026-12-05）：確認只讀，原始紀錄持久備份（備份部分已由 §9.13 取代）

- **確認與修剪都不再提升標記（修正 §9.11 的 `confirmRemovals`，以及修剪開頭的提升）**：提升（`promoteAll`）會用「呼叫當下」的快照取值，並消耗標記。在 resync 的確認裡這樣做有兩個問題：(1) 編輯的標記已寫入 `sync3_dirty`，但它的快照還沒發布（`beforeCommit` 之後、發布之前），提升會讀到舊值並用掉標記，之後快照 CAS 失敗重試，推送送出的是舊分類；(2) 它會把同一批裡別的紀錄（例如 Y）的標記一起消耗掉，之後用批次開頭載入的舊紀錄投影，Y 的遠端欄位蓋掉使用者的編輯，本機與帳號長期不一致。
  - 新的做法：`SyncPromoter.pendingKeys(snapshot)` 只讀：把 `sync3_dirty` 的 ref 對應回紀錄的 `(kind, key)`（類別用既有的繫結，作品用 `identity.workOf`，章節用 `unitRemoteId`，設定與套件直接用 ref，移除用 `tombKey`），不寫入、不讀值、不消耗任何標記。確認與修剪開頭都用它：紀錄 dirty，或在這個集合裡，就不移除，還原成原紀錄並 `unheld`（seq 歸零、存活欄位整筆標 dirty），標記保留，由下一輪週期開頭的 `promoteAll` 用當時最新的快照合併（標記的時鐘比原欄位新，值取新的）。所以這種紀錄在這一輪先以舊值整筆送出，下一輪再送出新值。
  - 修剪開頭原本的 `promote()` 也拿掉：它有同樣的舊快照風險。HEAD 的週期開頭 `promoteAll` 不在這裡，不改。
  - 其他標記完全不動，所以投影時 `dirtyFields`（讀 `sync3_dirty`）仍然看得到 Y 的標記，不會用遠端欄位覆蓋。
- **原始紀錄持久備份**：新表 `sync3_prune_backup(kind, key, record)`（這批未 commit 的工作才加的，直接在 `CREATE` 裡）。寫合成墓碑的同一交易，把原紀錄完整存進去（`StoredRecordCodec`：欄位、時鐘、dirty、`deleted`、`cleared`、seq、工作描述等）。投影成功並 `deleteRecord`，或還原（確認發現編輯）時，在同一交易刪除備份。`resync()` 開始時若發現殘留的備份（上一次在寫入墓碑之後、刪除之前中斷，`META_RESYNC` 因此還在），先把全部備份還原回 `sync3_record`，保留還原前已寫入紀錄的 dirty 欄位與 dirty 的 `deleted`（中斷後使用者的編輯與原紀錄合併），再重做完整下載與修剪。確認的還原也從備份取原紀錄，不依賴記憶體。
  - 殘留：投影一直失敗（`starved`）時，備份在這一輪結束時刪除，合成墓碑留在表裡，由下一輪的一般套用處理（沒有確認），與 HEAD 相同。
  - 已經建過沒有這張表的版本 2 資料庫（只有這批未 commit 的開發機）需要重建，與前面新增欄位的情況相同。
- **測試用的 seam**：`SyncV3Service.onMarksStored`（編輯的標記已寫入、快照尚未發布）。

### 9.13 第七輪：resync 的清理改成「先刪本機，再刪同步紀錄」（2026-12-05）

第七輪的三項 P1 都來自合成墓碑與 `sync3_prune_backup` 在中斷後留下的半完成狀態：(1) 備份還原後 `unapplied=false`，帳號用相同內容重新加入時不會再投影；(2) 合成墓碑的 `nextClock()` 沒有持久化，且週期開頭的 `promoteAll` 早於備份還原，重啟後第一次編輯被 `cleared` 丟掉；(3) `retryPendingRemote` → `applyUnapplied` 在記憶體中的清單已不存在時跳過確認，直接刪掉剛編輯的收藏。與其繼續補狀態，改成不產生半完成狀態的結構。

- **移除**：`sync3_prune_backup` 表與其查詢、`StoredRecordCodec`、合成墓碑、`removals`／`putBack`／`confirmRemovals`／`putBackInterruptedRemovals`、`withEditsOf`。schema 版本 2 仍只新增 `sync3_repo_intent`。
- **新流程（`SyncPuller.pruneUnseen` → `removeChunk`，所有已啟用的 kind，REPOSITORY 除外）**：`resync` 的順序是下載 → `applyUnapplied`（建立新作品、解析來源，會 suspend）→ 清理 → `completeRepositoryMirror` → 清除標記。清理以唯讀方式找出「mirror 有、這次完整下載沒列出」的 `(kind, key)`，分批處理，每一批在不 suspend 的一段內（唯一的等待點是快照 CAS 本身）依序：
  1. 取快照；在一個交易內以 `SyncPromoter.pendingKeys`（只讀）與目前的紀錄最後確認：紀錄 dirty 或 `sync3_dirty` 有它的標記，就跳過（不刪本機、保留紀錄與標記），並 `unheld`（seq 0，存活時所有欄位標髒），由一般流程整筆推送。
  2. 在記憶體中把其餘紀錄當成墓碑交給 `SyncApplier` 計算本機刪除，不寫任何墓碑、不改 `sync3_record`。
  3. `replaceSnapshotFromSyncIfRevision(snapshot.revision, …)`：版本不符（確認之後有本機編輯）就整批重做，重新確認；`APPLY_ATTEMPTS` 次都輸掉就丟 503，標記留著，下一輪重來。
  4. 本機已替換之後，才在一個交易內刪除 `sync3_record`（與類別繫結）。
- **為什麼選刪除紀錄，而不是改成「已刪除」終態**：HEAD 的 resync 最後也是 `deleteRecord`；留下墓碑紀錄需要時鐘，而這個時鐘沒有持久化，就是第二項 P1 的根源。刪除之後帳號若重新持有這筆，下次下載會視為新紀錄正常投影。
- **中斷復原不依賴記憶體**：`META_RESYNC` 還在就整份重做。「本機已刪、紀錄還在」時，紀錄既不在下載列表也沒有本機實體，清理只是再算一次（本機刪除是冪等的）並刪紀錄，不會產生墓碑，所以不會推出任何東西。為處理第一項 P1：標記在 `resync` 開始時已是 `1`（上一次沒完成），就把這次下載的每筆紀錄都重新投影（`projectAll`），帳號用相同內容重新持有的紀錄才會回到本機；投影仍尊重 `dirtyFields`。
- **CAS 與逐筆刪除不會互相覆蓋**：本機刪除就是快照替換本身（沒有別的手段），所以「確認 → 計算 → 替換」在同一個無 suspend 區段，替換以取快照時的 revision 為條件。確認之後才發生的編輯會先寫標記再發布快照，使替換被拒，整批重新確認。
- **測試 seam**：`SyncV3Service.onRemovalsWritten`（現在的意思是「下載與套用之後、清理之前」）、`onEntitiesRemoved`（本機已替換、紀錄尚未刪除）。
- **代價**：（1）清理在 `applyUnapplied` 之後，原本「同批次的移除與新作品」的情境不再同批，來源解析期間的編輯由標記保護。（2）中斷後第一次 resync 會重新投影整份下載，只發生在上次沒完成的罕見情形。

### 9.14 第八輪審查（2026-12-05）

1. **本機刪除要先落盤，才刪同步紀錄**：`replaceSnapshotFromSyncIfRevision` 只發布記憶體快照，落盤在背景排程；紀錄是「這筆該被移除」唯一的痕跡，所以 `removeChunk` 在快照替換之後、刪 `sync3_record` 與類別繫結之前，呼叫 `ShinsouRepository.flushPersistence()`（既有的方法：繞過 debounce、寫出最新快照、失敗時把錯誤丟給呼叫端）。落盤失敗或被取消時，例外往外傳，紀錄與 `META_RESYNC` 都留著，下一輪重做。等待在交易與無 suspend 的確認／替換區段之外，不持有我們的鎖；`flushPersistence` 只用資料層自己的寫入互斥，不碰 repository 的 mutex，所以不會與快照替換互鎖。快照沒有變動（上一輪替換過但沒落盤）時也會 flush，所以重做的那一輪同樣要等落盤。這也讓「先刪本機、再刪紀錄」的順序有了測試覆蓋（上一輪 R4）。
2. **分類繫結指到已不存在的實體**：`SyncApplier.boundCategory` 先檢查繫結指的 id 在快照裡還在不在，不在就視為未繫結，紀錄重新建立分類，新的繫結（`INSERT OR REPLACE`）取代舊的一列。id 被重用（新 id 是最大值加一，所以刪掉最大 id 之後新分類會拿到同一個 id）時，繫結本身無法證明身分，沒有穩定屬性可比；名稱會因改名而變。所以：一般週期只做存在檢查（避免對正常的改名重複建立分類）；resync 在重做中斷的那一輪（`projectAll`，`SyncApplyContext.verifyBindings`）時，繫結必須對上紀錄的名稱（不分大小寫），否則視為失效，不碰那個分類，重新建立。（名稱檢查與 `verifyBindings` 已在 §9.15 移除。）~~限制：~~ 另外，使用者在中斷之後才建立、拿到重用 id 的分類，在下一輪週期開頭被提升時會以舊的 UUID 為鍵（`categoryKeyFor` 只看繫結），這是既有的繫結模型限制，這輪沒有改。繫結表只有分類在用；其他 kind 以 `workIndex` 解析，該索引已檢查實體仍在（`mangaIdFor`）。
3. **HISTORY 清理不可帶走 PROGRESS 的閱讀位置**：選 (a)。`History` 的列同時承載 `lastRead`（HISTORY）與 `lastLocator`（PROGRESS），清理搬到 `applyUnapplied` 之後，HISTORY 的移除會刪掉整列，連剛套用好的 locator 一起。`removeChunk` 在刪 HISTORY 紀錄的同一個交易內，把同一作品鍵的 PROGRESS 紀錄標成 `unapplied`；`resync` 最後的 `applyUnapplied` 會重新投影它（`addHistory(chapter, 0, locator)`，與 HEAD 的順序結果相同）。中斷時，標記（`META_RESYNC`）還在，下一輪 `projectAll` 重新投影所有下載的紀錄，所以不依賴標記有沒有一起落地。選 (a) 而不選 (b) 的理由：(b) 要讓 `History` 的列拆成兩份擁有權，會改動投影的資料模型。檢查過其他 kind 的從屬關係：LIBRARY 移除只取消收藏與分類連結；UNIT 的移除是 no-op；CATEGORY 移除會把受影響的作品改回預設分類，與 HEAD 的結果一致（LIBRARY 紀錄的 `categoryIds` 本來就過濾掉已不存在的分類）；只有 HISTORY 與 PROGRESS 共用 `History` 列。
4. **測試**：`theRecordsOfARemovalStay…`（延遲落盤失敗，紀錄與標記留著，之後成功才刪；`TestDevice(withStorage = true, onPersist)`）、`aCategoryDeletedHere…`、`aBindingToAnIdAnotherCategoryHasTaken…`、`aReadingPositionTheAccountKeeps…`。

### 9.15 第九輪審查（2026-12-05）：清理待辦清單（prune journal）（id 重用的判斷已由 §9.16 取代）

- **問題**：(1) 分類在本機刪除並落盤後中斷，舊 UUID 繫結還在；使用者新建分類 B 拿到被釋放的 id；下一輪週期開頭的 `promoteAll` 用繫結把 B 以 A 的 UUID 整筆推上去，已刪除的帳號紀錄被復活。(2) §9.14 為了防 id 重用而加的名稱比對，會讓遠端正常改名在「重做中斷的 resync」時產生重複分類，相對 HEAD 是退步。(3) resync 補回的閱讀位置（以及它建立的作品）只在記憶體標成已套用，標記 `META_RESYNC` 就被清掉。
- **新表 `sync3_prune_pending(kind, key, local_id)`**（schema 版本 2 內，與 `sync3_repo_intent` 一起新增；只記「要清哪些」，不記內容、不還原、不寫墓碑）。`removeChunk` 在每次嘗試替換快照之前，用一個交易先清掉這批 key 的舊列，再寫入這次確認過的待移除項目（分類並記下它繫結的本機 id）。快照落盤成功後，在刪 `sync3_record`、繫結的同一個交易刪掉對應的 journal 列。
- **處理殘留的 journal**（`SyncPuller.settlePruneJournal`，在 `cycleBody` 裡早於 `promoteAll` 與任何提升本機編輯的步驟）：先 `flushPersistence()`，使記憶體等於磁碟（落盤失敗就整輪失敗，不動 journal，也不會提升任何東西）；之後對每一列：
  - 分類：記下的本機 id 在快照裡已沒有分類，**或**該 id 在 `sync3_dirty` 有標記（`k:<id>`）→ 刪 record 與繫結（繫結仍指向該 id 才刪），新分類之後以新的 UUID 提升。
  - 分類：id 仍有分類且沒有標記 → 是原本那個（中斷在本機刪除之前），只刪 journal 列，其餘由 resync 重做。
  - 其他 kind：作品由內容找回（`workIndex`，不靠 id 繫結），沒有 id 重用問題；只刪 journal 列，紀錄由仍在的 `META_RESYNC` 重做。
  - 冪等：全部在一個交易內，重跑沒有東西可做；沒有寫入內容，所以不會產生墓碑。
- **（已由 §9.16 取代）怎麼區分「id 存在，但已是 B」**：記下刪除時的本機 id，並利用一個不變量：確認階段（`confirmedRemovals`）保證被移除的紀錄當時沒有標記，快照一旦替換，原實體就不可能再被編輯；所以事後在同一個 id 上出現的標記，只可能來自新建立的實體（建立本身一定產生標記，而標記不會碰繫結），而且處理 journal 早於提升，這些標記還在。已知的次要情形：中斷在替換之前、使用者又編輯了原分類（有標記）時，也會被當成新分類，原紀錄與繫結被刪、編輯以新 UUID 推上去。結果仍然一致，只是帳號上多一筆新的分類紀錄。
- **`verifyBindings` 與名稱比對已移除**；`boundCategory` 只保留「實體不存在 → 重建」。正常遠端改名恢復成 HEAD 的就地更新。
- **其他 kind 的 id 重用**：繫結表只有分類在用；作品、章節以內容（來源鍵、URL）解析，不靠本機 id；`rememberWork` 只用來為被刪的作品產生墓碑，與這裡無關。
- **resync 結尾先落盤才清標記**：`applyUnapplied` 之後、清除 `META_RESYNC` 之前呼叫 `flushPersistence()`，失敗就保留標記。這涵蓋 resync 內所有「標成已套用」的寫入（補回的閱讀位置、新建立的作品、其他紀錄的投影）。一般增量同步沒有這個標記，行為與 HEAD 相同（`setApplied` 先於落盤，與 HEAD 一致，這輪沒有改）；被殺掉時最多重新套用一次，不會遺失遠端資料。

### 9.16 第十輪審查（2026-12-05）：分類 id 永不重用；本機網路主機不上傳

- **分類 id 永不重用（取代 §9.15 的「有標記就當新分類」）**：`AppSnapshot.categoryIdHighWater` 持久化「發出過的最高分類 id」，序列化進快照 JSON。`nextCategoryId()` = `max(高水位, 現有最大 id) + 1`，`createCategory`、`upsertCategory`、同步投影建立分類（`SyncApplier`，用被替換的快照的高水位）都改用它。`withRequiredDefaults()` 會把高水位升到現有最大 id，所以沒有這個欄位的舊快照（讀成 0）載入時自動補成最大 id；每個替換快照的路徑（`replaceSnapshot`、`replaceSnapshotIfRevision`——備份還原、同步、匯入都經過它——與原子變更）都 `keepingHighWaterOf(目前快照)`，高水位不會倒退。`applyUnapplied` 與 `removeChunk` 產生的新快照也帶著它。
- **`settlePruneJournal` 簡化**：記下的 `local_id` 已沒有分類 → 刪 record 與繫結；分類還在 → 一定是原本的 A，只刪列（有編輯標記也一樣，之後以 A 原本的 UUID 推送）。拿掉「有標記」的判斷。
- **`SyncDiff.diffCategories` 刪除時讀到的 UUID 屬於同一個實體**：id 不會再給第二個實體，所以繫結表裡 id → UUID 的對應只可能是該 id 當初的那個分類。中斷後新建再刪除的分類 B 有自己的 id、沒有繫結，不會產生任何墓碑；A 的墓碑只由 A 自己的移除產生。測試 `theUuidOfADeletedCategory…`、`aCategoryMadeAndDeletedAfterAStop…`。
- **其他以本機 id 當身分的 kind**：作品／章節靠 `workIndex`、`unitRemoteId` 以內容（來源鍵）解析，不經過繫結表；`rememberWork`（manga id → record key）只在作品被刪時為它產生墓碑，而且作品 id（`nextId`）仍是最大值加一。若作品 id 被重用，`rememberWork` 的舊對應可能在 `forgetWork` 前被讀到；這與本機刪除路徑一樣是 HEAD 既有行為，這輪沒有改。
- **本機網路主機不上傳**：`isSyncableRepositoryUrl`（REPOSITORY 的計畫、package、work 三條路徑的共用閘門，`repositoriesMayLeave` 都先經過它）新增 `isLocalRepositoryHost`：localhost、`*.localhost`、`*.local`、`*.lan`、`*.internal`、`*.home.arpa`、沒有點號的單一標籤、127/8、0.0.0.0、10/8、172.16/12、192.168/16、169.254/16、`::`／`::1`、fe80::/10、fc00::/7（含 IPv4 映射位址），以及舊式數字主機（`2130706433`、`0x7f.1`）。IP 以解析後的數值判斷（IPv6 含中括號、壓縮、嵌入 IPv4），大小寫與結尾 `.` 不影響；不做 DNS。帳號已持有的舊紀錄被明確移除時，`planRemoval` 不看閘門，仍送墓碑。`FakeSyncServer.repositoryGuard` 本來就用 `isSyncableRepositoryUrl` 檢查存活紀錄、package 與 work 的網址，自動涵蓋這條規則。
- 注意：解析後等於本機位址的公開網域（DNS 指向 127.0.0.1）無法在不做 DNS 的前提下辨識，沒有處理。

### 9.17 第十一輪審查（2026-12-06）（還原備份／匯入的分類處理與 `forgetAll(alsoMatching)` 已由 §9.18 取代）

- **舊式 IPv4 寫法（`RepositoryHost.kt`）**：只有標準寫法（四段十進位、每段 0–255、沒有前導零，`0` 本身除外）才算位址。`012.0.0.1`（inet_aton 讀成八進位 `10.0.0.1`）、`1.2.3.04`、`10.1`、`0x0a.0.0.1`、`0x7f.1`、`2130706433` 一律不可同步；含非 ASCII 字元的主機（IDN）一律不可同步。公開的 `1.2.3.4` 放行。
- **（已由 §9.18 取代）還原備份／匯入與分類繫結**：
  - HEAD（17501a8c）的做法：公開的 `ShinsouRepository.replaceSnapshot`（備份還原 `restoreBackup`、匯入 `importSnapshot`、reset 都走這裡）以 `notifyMutationObserver = true` 呼叫 `SnapshotMutationObserver.beforeCommit(previous, next)`，同步層（`SyncDirtyTracker`）對前後兩份快照做依 id 的 diff：id 在新快照消失就用繫結產生分類墓碑，id 還在但內容不同就產生改名標記；不重設繫結、不觸發 resync。也就是說，還原備份之後 id 7 若從 A 變成 B，B 的名稱會以 A 的 UUID 改名推上去（A 的帳號紀錄被改成 B），這與中斷無關，是 HEAD 既有的問題；中斷與 id 重用只是讓它更容易發生。
  - 修法：`SnapshotMutationObserver` 新增有預設實作的 `beforeBulkReplacement(previous, next)`（預設呼叫 `beforeCommit`，不影響其他實作），整份替換（非同步來源）改呼叫它；`SyncDirtyTracker` 覆寫：不為分類產生任何標記、清除所有分類繫結與 prune journal，並設 `META_RESYNC` 與 `categories_remapped`。下一輪週期在 `promoteAll` 之前先做整份 resync（依名稱把帳號的分類對應到本機分類，帳號有、本機沒有的投影回來，帳號的墓碑不會因 id 而誤送），之後 `markUnboundCategories` 把仍沒有繫結的本機分類標成新增，以新的 UUID 提升推送。選用既有的 observer 介面加一個預設方法，而不是來源旗標或新介面：observer 已經在 repository 的互斥鎖內、快照發布之前被呼叫，與繫結清除同一個交易，沒有另開一個通知管道。
  - `upsertCategory` 帶正數 id 的呼叫者：主程式裡沒有（只有測試）；備份還原與匯入走 `replaceSnapshot`，由上述機制涵蓋。
- **同時從帳號移除（`PluginExtensionManagement.removeRepository`）**：先呼叫 `AccountRepositoryDirectory.forgetAll(所有拼法, 同一個倉庫的判定)`，再刪本機套件庫與儲存忽略狀態。`forgetAll` 在同步端是 `SyncV3Service.forgetRepositories`：一個交易寫入全部拼法的 `Forget` 意圖（`markRepositoriesForgotten`），因此中斷時全有或全無。forget 已寫入、本機刪除前中斷：本機套件庫還在、意圖是 `Forget`（重新補種與編輯都不會把 `Forget` 翻回 `Live`），下一輪送出墓碑，使用者再按一次移除也能完成。
- **本機網路主機的舊帳號紀錄的鍵**：`forgetRepositories` 從**完整的帳號鏡像**（`sync3_record` 的 REPOSITORY 鍵，不經閘門過濾）找出所有符合同一個倉庫的原始鍵，一起 forget，所以帳號持有 `…/repo/index.json`、本機是 `…/repo` 時，送出的是原始鍵的墓碑。UI 的建議清單（`SyncStatePublisher`）仍維持過濾。
- **分類 id 溢位**：`nextCategoryId()` 在高水位或現有最大 id 到達 `Long.MAX_VALUE - 1` 時改用「最小未使用的正 id」（極端情況下可能重用，換取不溢位、不變負數、不落入系統分類範圍）。同步投影建立分類也呼叫同一個配置器（`original.copy(categories = …).nextCategoryId()`）。`withRequiredDefaults` 只做比較與複製，沒有算術，遇到大高水位不會溢位。

### 9.18 第十二輪審查（2026-12-06）

設計：`/tmp/0017-round12-design.md`（opus）。下列是實作的結果；與設計的偏差列在最後。

- **整份替換的語意必須明確（取代 §9.17 的 `beforeBulkReplacement` 與 resync 式的重新對應）**：新增 `SnapshotChange { EDIT, WHOLE_REPLACEMENT }`，**沒有預設值**。`SnapshotMutationObserver.beforeCommit` 與 `beforeAtomicHostCommit` 都帶 `change`，並新增 `afterCommit`（快照發布之後、宿主交易提交之後，在 repository 的鎖內）。`replaceSnapshot`（匯入、還原備份 v1、reset 都走這裡）、`replaceSnapshotAcrossSyncedDevices`、`commitSnapshotMutationAtomically`（備份 v2，新增必填參數 `change`）傳 `WHOLE_REPLACEMENT`；一般編輯與兩處舊遷移（`PluginBrowseRepositories`、`BiliMangaStandaloneMigration`）傳 `EDIT`。整份替換在發布之後、回傳之前同步 `flush`。
- **分類對應（`CategoryRemap`，純函式，在 observer 的同一個交易內）**：id 與名稱（trim、不分大小寫）都相同才是同一個實體；剩下的以「名稱在前後各恰好一筆」配對為「轉移」（uuid、尚未提升的標記跟著走），但 uuid 在 prune journal 裡（帳號已不持有）的不轉移也不產生墓碑；其餘的前者是「移除」（有繫結且不在 journal 才寫帶自己 key 的墓碑），後者是「新增」（uuid 在提升時才建立）。受影響的 id（轉移的兩端、移除、新增）全部先清掉殘留標記與繫結，再寫入結果，所以兩個 id 互換名稱也各自保留自己的 uuid。凡是連到受影響 id 的收藏（前後任一邊）都標記 `categoryIds`。不設 `META_RESYNC`、不做 resync、不依名稱延後猜測。`reset()` 與 HEAD 一樣對所有已繫結的分類送墓碑。
  - 分類或收藏同步關閉時標記照常寫入，留在 `sync3_dirty` 等開關；因為沒有全量投影，`setLinks` 不會把作品移回預設分類。
  - 整份替換時 observer 丟出的例外不再吞掉（吞掉會讓之後的標記沿用舊繫結）：替換不發布，v2 宿主交易一起回滾。一般編輯維持原做法。
  - 移除 §9.17 的 `beforeBulkReplacement`、`forgetCategoryBindings`、`markUnboundCategories`、`categories_remapped` 與 `cycleBody` 裡對應的那段。
- **投影端的繫結與快照在同一個臨界區**：`replaceSnapshotFromSyncIfRevision(expected, imported, onPublish)`，`onPublish` 在 mutex 內、版本檢查之後、發布之前寫入 `setApplied`、新繫結與解除的繫結（同一個 store 交易）。失敗就不發布。
- **持久性**：`installObserver` 先刪掉指向快照中不存在 id 的繫結（磁碟上的快照落後於同步資料表時，這種繫結會被配給之後的新分類）。
- **`signalDirty` 移到 `afterCommit`**：observer 在交易內寫了東西就設旗標，快照發布（以及 v2 宿主交易提交）之後才通知，所以只動到分類的還原也會觸發同一輪，而且同步週期不會讀到尚未提交的狀態。
- **DNS 閘門（`RepositoryAddressGate`）**：`repositoriesMayLeave` 的最後一步（語法 → 發佈者固定 → 位址），不持有任何鎖。主機名稱用平台的外掛解析器解析（`PluginSubsystem.resolveHostForSync`，沒有新的 expect/actual），答案必須是標準 IP 字面值、至少一筆、不超過 32 筆、每一筆都不在 `core-network` 的 `isBlockedNetworkAddress` 範圍內（私有、loopback、link-local、100.64/10、ULA、多播、文件網段、6to4、Teredo、IPv4 映射）；`64:ff9b::/96`（NAT64）的答案改以它內嵌的 IPv4 判斷。逾時：單一主機 3 秒、整批 5 秒，平行最多 8 個；快取：記憶體、最多 256 個主機、60 秒，允許與因私有位址拒絕的結果都快取，解析失敗或逾時不快取。位址字面值不查 DNS。`planRemoval` 不看 DNS（網址已在帳號上，I5），帳號既有紀錄不會因 DNS 改變而被刪除。待同步計數讀的是 `last_gate`，是三道檢查的綜合結果（I7）。這個閘門防止「在本機網路解析成內網的名稱」外洩，不保證名稱真的是內部名稱（split-horizon DNS 的外部視角若有公開紀錄，會被視為公開）。
- **移除範圍持久化（`sync3_repo_forget_scope(identity, want_clock)`，schema 第 2 版內）**：`forgetRepositories(urls, identity)` 在同一個交易內寫入各鍵的 `Forget`（目前鏡像中身分相同的鍵與給定的 urls），並記下身分與時鐘；`SyncPuller.ingest` 對之後下載到、身分在範圍內、而且 `deleted` 時鐘不晚於移除的存活紀錄補上 `Forget(scope 時鐘)`；同一身分的任何網址在本機重新加入時刪除該列；`clearAll` 清空。身分由 `PluginSubsystem.repositoryIdentityOf`（trust key）提供，`AccountRepositoryDirectory.forgetAll(urls, identity)` 取代 `alsoMatching`。
- **偏差與備註**：
  - 設計的「WHOLE 下 observer 例外 → v2 宿主回滾」只測了 `replaceSnapshot` 路徑（`sync3_dirty` 寫入失敗，快照不發布）；v2 宿主交易回滾由 data-repository 既有的原子提交測試涵蓋。
  - 備份 v2（`commitSnapshotMutationAtomically`）的整份替換在發布之後也會同步 `flush`，但**寫檔失敗不讓還原失敗**（設計是丟給呼叫者）：宿主交易已把熱資料列與 journal 寫進資料庫，下次啟動會重播還原，既有的 `aRestoreCutShortBeforeItsJsonIsWrittenIsReplayedOnTheNextStart` 就是這個契約；寫檔失敗由背景寫入重試並經 `persistenceFailure` 公開。`replaceSnapshot` 等其他整份替換仍把失敗丟給呼叫者。
  - 測試 12（觀察者已提交、未落盤時被終止）以「直接建立指向不存在 id 的繫結，再 `start()`」模擬重啟後的狀態，沒有真的重啟程序。
  - 測試 5（重名不轉移）以 `CategoryRemap.plan` 的單元測試做：函式庫本身不允許兩個同名分類，整合情境建不出來。
  - 分類 UUID 隨備份保存（設計 H-Q3）不做；已在 0016 新增待辦。

### 9.19 第十三輪審查（2026-12-06）

- **位址字面值走同一個判斷（`RepositoryAddressGate.judged`）**：以數字寫的主機（`100.64.0.1`、`198.18.0.1`、`169.254.x`、`[fc00::1]`、`[64:ff9b::a00:1]`、`::ffff:` 映射位址…）與 DNS 的答案共用 `isBlockedNetworkAddress`（NAT64 先換成內嵌的 IPv4）；`RepositoryHost.isLocalRepositoryHost` 的字面判斷保留為前置。
- **DNS 等待期間撤銷固定**：`repositoriesMayLeave` 的順序是 語法 → 固定 → DNS（不持鎖）→ 若真的等過 DNS，再讀一次固定並取交集。送出前的 payload 組裝（`assemblePush`、`readRepositoryGate`、`withSyncableRepositories`）都用這個最終結果。沒有等 DNS（全命中快取）時不重問，所以固定狀態只問一次。
- **解析在獨立 scope**：閘門有自己的 `CoroutineScope(SupervisorJob + dispatcher)`，呼叫端（持有 `cycleMutex`）只以 `withTimeoutOrNull(5 秒)` 等 `Deferred.await()`；逾時後呼叫端不再等，解析結果丟棄（一個永遠不回的阻塞式解析只佔住它自己的執行緒；信號量是每一批各自一個，不會被卡死的解析耗盡）。沒有答案的名稱不寫快取，也標為 `undecided`。
- **DNS 暫時失敗不丟失 work 描述的網址**：因為「名稱沒解析出來」（`undecided`）而被省略的 work 網址，不算永久不合格：`refreshDescriptors` 不寫 `META_DESCRIPTORS` 指紋，隨紀錄送出的 work 則在組裝時把 `META_DESCRIPTORS` 清掉，下個週期重送帶網址的版本。DNS 給了否定的答案（私網）、未固定、非 https 則維持不帶網址、不重試。
- **待同步計數（I7）**：`RepositoryGateMemory` 記下閘門對每個位址最近一次的確定結果（允許／拒絕；`undecided` 不改變它），`pendingLocalCount` 扣掉被拒絕的套件庫的 `PACKAGE` 紀錄（`SyncV3Store.refusedPackageCount`），所以 DNS 暫時失敗不會讓計數跳動。
- **還原備份在落盤之前中斷（本條的 `pending_remap`／`settlePendingRemap` 回退設計已由 §9.21 取代）**：`SnapshotMutationObserver.afterDurable`（快照寫進檔案後才呼叫，失敗不呼叫）。`SyncDirtyTracker` 在整份替換的同一個交易內寫 `pending_remap`：此次替換的 revision、替換前的繫結表、這次寫下的移除墓碑標記（保留第一次尚未落盤的繫結，之後的替換只追加墓碑）。`afterDurable` 把它清掉。`installObserver` 先 `settlePendingRemap(磁碟上的快照)`：磁碟 revision 已到 → 清掉紀錄；沒到 → 繫結回復成替換前、刪掉那些墓碑標記、`remap_rev` 調回磁碟 revision。其餘標記（其他 kind、分類的新增與欄位）不回復：它們提升時都依實際快照解析，與一般編輯在落盤前中斷的既有行為相同。
- **提升與整份替換交錯**：整份替換在同一個交易內寫 `remap_rev = next.revision`。`promoteAll` 先讀快照，每個區塊的交易內核對 `snapshot.revision >= remap_rev`；不成立（替換已記錄但快照還沒發布，或在讀快照之後才發生）就不消耗任何標記、本輪放棄，下一輪用新的快照重來。
- **只改繫結的投影也走 CAS**：`applyChunk` 在 `result.changed` 或有實際變動的繫結（新增、或解除一個確實綁定的）時走 `replaceSnapshotFromSyncIfRevision`（`onPublish` 寫繫結）；revision 不符就重算，繫結不寫。代價是這種投影會把快照 revision 加一。
- **時鐘校正與移除範圍**：`rebaseClockIfAhead` 把 `sync3_repo_forget_scope.want_clock` 高於目標的項目一併平移到新的時鐘（`setForgetScope` 直接覆寫，`putForgetScope` 只往新的更新）。
- **整份替換的預設分類**：`remapCategories` 比對 id 0 的 `flags`，不同就標記 `k:0 flags`（HEAD 的 `diffCategories` 會做，整份替換改走 `CategoryRemap` 時漏掉）。
- **移除範圍與掃描同一個交易**：`markRepositoriesForgotten` 在寫 `Forget` 意圖與 scope 的同一個交易內掃描鏡像中身分相同的鍵，與 `ingest` 互斥。
- **iOS／共用程式碼**：`RepositoryAddressGate` 的 `synchronized` 改 `SynchronousLock`（`:core`）；`RepositoryIntentMigration` 的 `putIfAbsent` 改 `in` 檢查。掃過 `feature-sync`、`feature-plugin`、`data-repository`、`feature-library`、`domain` 的 `commonMain`，沒有其他 JVM 專用 API。
- 測試：`SyncV3Round13Test`（16 個）。

### 9.20 第十四輪審查（2026-12-06）

- **還原落盤前中斷，回退時把標記一起還原（`pending_remap`）（已由 §9.21 取代：`o:`／`a:` 回退整套刪除，改為延後套用）**：日誌除了替換前的繫結表，還記這次 remap 動到的 `sync3_dirty` 標記：`o:` 是 remap 之前的原件（被清掉的受影響 id 的標記，以及被新標記覆蓋的同鍵標記），`a:` 是 remap 寫入的全部標記（不只墓碑）。回退時刪掉 `a:`、放回 `o:`，所以還原前尚未提升的排序編輯仍在磁碟快照所擁有的那個分類上。同一個 id 在落盤前連續兩次 remap：保留第一次的繫結與原件，只追加後者的 `a:`，且前一次寫的標記不算原件。
- **落盤前不送出 remap 產生的標記（整輪不 promote 的做法已由 §9.21 取代：只擋 CATEGORY／LIBRARY；`afterDurable` 的呼叫點也改為統一在寫檔的 `persistIfNewer`）**：`promoteAll` 在 `pending_remap` 還在時整輪不消耗任何標記（連同 `remap_rev` 的檢查，兩者都在區塊交易內判斷）。背景寫入器：`SnapshotPersistenceWorker` 在背景寫入成功之後呼叫 `SnapshotMutationObserver.afterDurable(durable)`（介面改為只帶那份已落盤的快照），所以「立即 flush 失敗、之後背景重試成功」也會清掉 `pending_remap`；原本只有替換自己的 flush 會清。
- **DNS 結果不完整**：外掛平台新增 sync 專用的 `createPlatformSyncHostResolver`（不改外掛網路既有的 `createPlatformPluginHostResolver`）：JVM／Android 用 `InetAddress.getAllByName`（兩個位址族都有，沒有位址文字就失敗）；iOS 的 `getaddrinfo` 不帶 `AI_ADDRCONFIG`（避免因本機網路沒有 IPv6 而濾掉私網 AAAA），任何一筆答案轉不成標準字面值就丟例外。共用的 `judge`：只要有一個答案不是標準字面值、為空或超過 32 筆，整個 host 為 `undecided`（本輪不上傳、不快取），不是只看其餘答案。
- **公開位址白名單（`isPubliclyRoutableAddress`，feature-sync 內，不改 `core-network`）**：IPv4 用 `isBlockedNetworkAddress` 的清單（已含 0/8、10/8、100.64/10、127/8、169.254/16、172.16/12、192.0.0/24、192.0.2/24、192.168/16、198.18/15、198.51.100/24、203.0.113/24 與 224/3，即多播、240/4、255.255.255.255）；IPv6 只放行 2000::/3 的全球單播，並排除 2001::/23（Teredo、benchmarking、ORCHID 等 IETF 特殊用途整段，不逐一判斷是否 globally reachable：這些位址不會是存放套件庫的主機）、2001:db8::/32、3fff::/20、2002::/16（6to4：內嵌的 IPv4 可以是任何人控制的位址，整段拒絕，不依內嵌位址判斷）；IPv4 映射位址與 NAT64（64:ff9b::/96）依內嵌 IPv4 判斷；64:ff9b:1::/48 與 2000::/3 以外一律拒絕。位址字面值、單一答案、混合答案都用同一個函式。
- **一個卡住的名稱不拖住別的名稱**：每個名稱各自等自己的 `Deferred`，批次總逾時到了，已完成的照常採用，沒完成的不在結果裡（`undecided`）；進行中的查詢以名稱為鍵跨批次共用（下一批等同一個，不重新啟動）；阻塞解析的併發上限是閘門層級的 `Semaphore`（不是每批新建）。代價：一個永遠不回的阻塞式解析會一直佔住它的許可與執行緒；許可只有八個，全被卡住之後閘門對新名稱都會逾時（回 `undecided`，不會誤放行），要等那些查詢自己結束。
- 測試：`SyncV3Round14Test`（6 個）。

### 9.21 第十五輪審查（2026-12-07）：還原的分類 remap 延後到落盤後才套用

§9.19／§9.20 的「先寫繫結與標記，失敗再回退」邊界太多（多次還原、時鐘校正、各種落盤路徑），改成**延後套用**。取代並刪除：`pending_remap` 的 `b:`／`o:`／`a:` 單筆回退日誌、`keepForUndo`、`settlePendingRemap` 的回退分支（`restoreCategoryBindings` 不再被呼叫）、`promoteAll` 在日誌存在時整輪不消耗標記。

- **日誌（`RemapJournal`）（「整份替換的標記即時寫入 `sync3_dirty`」與「`activateSession` 以時鐘已安裝為已初始化」已由 §9.23 取代）**：WHOLE_REPLACEMENT 的 `beforeCommit`／`beforeAtomicHostCommit` 只做一件事：在同步 DB 的同一個交易內把一筆 `RemapEntry` 加進 `META_PENDING_REMAP`（revision、行程代號 `session`、受影響的 id、要搬走的 `moves(from, to, uuid)`、要寫的標記樣板）。此時不改繫結、不寫任何 dirty 標記，只寫 `remap_rev`（`revision:session`）。一個 revision 一筆。**偏離**：用一個 meta 值裝清單，沒有新增資料表（新增資料表要升 schema 版本並寫 migration；語意相同，整個清單在同一個交易內讀寫）。
- **計畫的基礎**：`CategoryRemap.plan` 用「prev 時刻的繫結 + 前面仍未套用的日誌」推導（`RemapJournal.bindingsAfter`，與實際套用用同一個函式 `bindAfter`），所以連續多次還原彼此一致。日誌不存時鐘：墓碑與新標記是樣板，套用當下才蓋 `clocks.nextClock()`；要搬的標記不複製進日誌，套用時才從 `sync3_dirty` 讀（所以時鐘校正平移過的標記照樣被搬）。
- **落盤確認（`afterDurable(durable)`，可重複呼叫）（`applyDurable` 只處理本行程條目的部分已由 §9.23 取代）**：統一在 `SnapshotPersistenceWorker.persistIfNewer`（持有 `writeMutex`）成功之後，或發現快照已寫過時呼叫；立即 flush、背景寫入器、顯式 `flushPersistence()`、checkpoint、`close`、v2 還原（`replaceSnapshotAtomically` 的 flush）都經過它。沒有儲存空間的 repository 在發布時直接呼叫。`afterDurable` 依 revision 由小到大套用所有 `revision <= durable.revision` 且是本行程寫的日誌：清除並解除受影響 id 的繫結與標記、搬繫結與標記、寫樣板（蓋當下的時鐘），刪掉該日誌，最後 `signalDirty()`。寫日誌、套用、時鐘校正都在 `clocks.marking`（同一個 DB 交易 + `markLock`）內序列化。套用失敗：日誌保留、寫 `last_error`，下一次落盤再試，不算檔案寫入失敗。
- **啟動（`installObserver` → `settlePendingRemap(repository.openedRevision)`）**：磁碟快照的 revision 取 `ShinsouRepository.openedRevision`（開檔時的 revision）。其他行程留下的日誌：`revision <=` 它就依序套用，`>` 它就丟棄（那次還原等於沒發生），同時把屬於其他行程、高於磁碟 revision 的 `remap_rev` 調回磁碟 revision。**revision 是否會重置**：不會，revision 與熱資料列一起寫進檔案（「重啟後不會再發同一個 revision」），單調遞增；但「重啟後觀察者還沒安裝，使用者編輯讓 revision 追上遺失的那一筆，再安裝」會把遺失的還原誤判為已落盤，所以日誌與 `remap_rev` 都帶行程代號 `session`（隨機 UUID，每個 `SyncDirtyTracker` 一個）：其他行程的日誌只由啟動的 `settlePendingRemap` 判斷，`afterDurable` 只套用本行程的。
- **日誌未套用期間的分類編輯**：確認原先「照常依 local id 記錄」**不成立**：繫結還沒搬，刪除會用舊繫結寫出錯的墓碑 uuid，`forgetCategory` 會解除一個之後才會綁定的 id，編輯標記會與還原前尚未提升的標記在同一個 `(kind, ref, field)` 互相覆蓋。所以日誌非空時，分類（`diffCategories`）的變動也進日誌（`editEntry`：用「套用後的繫結」當 `SyncDiffEnv`、時鐘留空），其餘種類照常即時標記。順序：日誌依 revision 套用，所以刪除的墓碑 uuid 是還原搬過去的那個。
- **`promoteAll`（日誌非空時只略過 `CATEGORY` 與 `LIBRARY`、其他種類照常提升的做法已由 §9.22 取代：週期整個暫緩）**：日誌非空時只略過 `CATEGORY` 與 `LIBRARY`（讀分類繫結的兩種），其他種類照常提升，不會整個同步卡住；套用後 `signalDirty()` 觸發一次。`remap_rev` 的檢查保留（讀了舊快照的提升仍不消耗標記），其值改為 `revision:session`。
- **Android DNS（項目 1）**：Android libcore 的 `getAllByName` 帶 `AI_ADDRCONFIG`。`createPlatformSyncHostResolver` 的 actual 從 `jvmCommonMain` 拆成 `androidMain` 與 `desktopMain`。Android 用 `android.net.DnsResolver`（API 29，即 minSdk 29，不需要舊版本的退路），預設網路上分別查 `TYPE_A` 與 `TYPE_AAAA`；NXDOMAIN 或 NOERROR 但沒有資料算「確定沒有」（空清單），其他 rcode、逾時、解析錯誤算失敗（整個名稱 `undecided`）；兩種都沒有就是空答案，閘門照舊拒絕。桌面 JVM 的 `getAllByName` 不帶 `AI_ADDRCONFIG`（原生查詢只用 `AI_CANONNAME`），但在 `-Djava.net.preferIPv4Stack=true` 時會看不到 AAAA，所以那時直接失敗（`undecided`）而不是回一半的答案。**限制**：Android 的 `DnsResolver` 沒有在實機執行過，只做了編譯檢查。
- **DNS 去重競態（項目 5）**：`RepositoryAddressGate.verdictsOf` 在同一個鎖區段內依序：查有效快取 → 沿用進行中的查詢 → 登記新查詢（`newLookup` 為 LAZY，鎖外才 `start`）。原本快取檢查與登記是兩個鎖區段，中間若查詢剛好完成並離開 `inFlight`，會對同一個名稱再問一次。
- 測試：`SyncV3Round15Test`。

### 9.22 第十六輪審查（2026-12-07）：remap 屏障，journal 非空時同步週期不動快照

§9.21 讓還原的繫結與標記延後到落盤後才套用，但同步週期仍在跑：下載投影、resync 的清理與 promote 都會在記憶體裡的快照（還沒落盤、繫結還沒搬）上動手。不再逐項補洞，改成一道全域屏障：**journal 非空時，整個同步週期都不能動快照**。取代：§9.21 的「journal 非空時只略過 CATEGORY／LIBRARY」。保留：§9.21 的 journal、`editEntry`、`afterDurable` 的統一呼叫點、啟動時的 `settlePendingRemap`。

- **週期開頭的屏障（`SyncV3Service.remapStillWaiting`）**：週期（自動、手動、背景 `runBackgroundSync`、`syncQueued` 都走同一個 `lockedCycle`）開始時若 journal 非空：（實作在 `RemapBarrier`）先取 `revision = currentSnapshot.revision`，呼叫 `repository.flushPersistence()`（`persistIfNewer` 不論有沒有真的寫，成功後都會通知 `afterDurable`，所以「已寫過也通知」成立，上次失敗的 `applyDurable` 交易也在這裡重試）；flush 沒有丟例外時再用開始前取的 revision 呼叫一次 `applyDurable(revision)`（沒有儲存空間的 repository 的 flush 是空操作，靠這一步）。做完 journal 仍在 → 本輪整個跳過：不 pull、不投影、不 prune、不 promote、不 push，連 `ensureSeeded` 與時鐘校正都不做。
- **「暫緩」結果**：新增私有的 `CycleOutcome.Deferred`（不新增公開狀態）。它不是成功：不寫 `META_LAST_SYNC`、不清 `META_ERROR`、不計入失敗與失敗退避（所以 UI 不會顯示「同步完成」，也不會顯示錯誤）。對外：`runCycle`／`syncQueued` 回 `false`；`runBackgroundSync` 回既有的 `SyncBackgroundResult.RetryLater`；`syncFromUser` 回既有的 `ManualSyncResult.InProgress`（UI 把它當「有同步在進行」，不是「已同步」）。**偏離**：沒有新增 `ManualSyncResult` 值，避免所有 `when` 都要改；用既有的 `InProgress`。
- **有退避的重試**：暫緩時在 `scope` 內排一個重試（2、5、15、60 秒，之後固定 300 秒，每次暫緩前進一步，一個週期真的跑起來就歸零），到時間執行一個自動週期（同一條路徑，所以它自己也先過屏障）；同時只有一個在等；`close()` 取消它。`remapRetryMillis` 是測試接縫。
- **週期已經在跑時剛好發生還原**：所有寫快照的同步路徑在寫之前、以及在 `replaceSnapshotFromSyncIfRevision` 的 `onPublish`（repository 的臨界區，與寫 journal 的 `beforeCommit` 同一把 `mutex`，所以不會漏）再檢查一次 journal（`SyncPuller.requireNoRemapWaiting`）：`applyChunk`（投影；也涵蓋 `projectAll` 與只改繫結的批次）、`removeChunk`（`pruneUnseen` 的清理）。非空就丟 `RemapPendingException`：什麼都沒寫、`unapplied` 與 `META_RESYNC` 留著，週期以「暫緩」結束。
- **`promoteAll` 整輪擋**：交易內 journal 非空 → 不消耗任何標記（所有種類，不只 CATEGORY／LIBRARY：整份替換同時寫了 UNIT 等其他種類的標記）。`remap_rev` 的檢查保留。這些標記落盤後才被提升，屆時讀到的是已落盤的值。
- **落盤前中止的冪等性**：程序在落盤前中止，標記留在 sync DB，快照回到舊值；啟動時 journal（其他行程、revision 高於磁碟）被丟棄，`promote` 讀的是目前（舊）快照，上傳的就是舊值，所以是冪等的（同一個值以新時鐘再宣告一次）。測試以「不經觀察者發布舊快照 + `settlePendingRemap`」模擬重啟後的狀態。**限制**：這等於以較新的時鐘重新宣告舊值，若另一台裝置在這段時間改了同一欄位，舊值會以較新的時鐘蓋過去——與「使用者在落盤前當掉」的一般編輯行為相同，沒有另外處理。push 在週期內已拿到的紀錄是 promote 之前（還原前已落盤）的狀態，照送沒問題；屏障之後的週期才會看到還原。
- **HEAD（17501a8c）是否本來就會在落盤前上傳**：是。HEAD 的 `replaceSnapshot` 只 `enqueue`（去抖動寫入），沒有 flush，`beforeCommit` 同一個交易就寫了標記，`afterCommit` 前後任何一個週期都會讀記憶體裡的快照並上傳。所以第 4 項（UNIT 等標記在落盤前被送出）是 HEAD 既有的行為，這一輪的整輪擋屬於加強，不是修退步。
- 測試：`SyncV3Round16Test`（9 個）；`SyncV3Round14Test`／`SyncV3Round15Test` 中「窗口內同步仍會送出其他種類」的測試依新行為改寫或移除。

### 9.23 第十七輪審查（2026-12-07）

- **啟動清理失敗不再卡死舊行程的 journal**：`SyncV3Service.sessionActive` 取代「時鐘已安裝」當作已初始化；它只在時鐘安裝、`ensureSeeded`、`installObserver`（含 `settlePendingRemap` 與 `dropDanglingCategoryBindings`）全部成功後才為 true，`activateSession` 開頭先清成 false。任一步丟例外，週期以失敗結束，下一輪重跑全部，用的仍是 `repository.openedRevision`（開檔時的 revision，不會變）。`installObserver` 用 `finally` 裝上觀察者：清理失敗時使用者的編輯仍會被記錄。`RemapBarrier`／`applyDurable` 也會先做同一個判斷（`settleEarlier`：其他行程的條目 `revision <= openedRevision` 就套用，否則丟棄），所以即使清理漏掉，屏障也會清掉。計畫用的繫結（`bindingsAfter`）略過其他行程中 revision 高於磁碟的（遺失的）條目。
- **整份替換的所有標記延後到落盤後才寫入（取代 §9.21 的「只有分類標記進 journal」）**：整份替換，以及 journal 非空時的任何編輯，`SyncDiff.diff` 算出的非分類標記（LIBRARY 的墓碑、UNIT、HISTORY、SETTING、PACKAGE…，每一種）連同分類計畫存進同一筆 `RemapEntry.fresh`（時鐘留空），不寫 `sync3_dirty`；`applyDurable` 落盤後才以當下的時鐘寫入。重啟後 journal 被丟棄，等於這次還原沒發生過，不會留下任何標記。採「直接存標記」而非「存差異鍵、套用時重算」：墓碑需要替換前的快照才算得出（`removedRef` 要的 record key、work hash 只有替換前的作品列有），重算做不到；代價是條目隨變動量成長，標記欄位以 `%` 跳脫 `|`、換行（`RemapJournal.esc`）。**儲存庫意圖也一樣延後（已修，原本的缺口）**：snapshot 衍生的 REPOSITORY 意圖（`applyRepositoryMarks` 的新增／編輯，含新增時刪除的 `forget_scope`，以及 `markRepositoriesDeletedHere`）在 hold 時存進 `RemapEntry`（`repoMarks`、其對應的 `ExtensionRepo`、`deletedRepos`，時鐘留空），落盤確認後 `applyEntries` 才以當下的時鐘、當下的意圖狀態套用同一組函式；重啟丟棄 journal 後意圖維持還原前的狀態。其他寫入 `sync3_repo_intent` 的路徑：使用者手動新增／移除（`PluginBrowseRepositories` 呼叫 `upsertExtensionRepository`）是一般的快照編輯，走同一個觀察者，journal 非空時同樣進 journal；「從帳號移除」（`forgetRepository(ies)`，寫 `Forget` 意圖與 forget_scope）不是快照的函式，是使用者對同步 API 的明確動作，不依賴還原後的快照，所以即時寫入（之後套用的 `deletedHere` 只動 `Live` 的意圖，不會蓋掉它）；`ingest`、`SyncPusher`、`SyncClockKeeper` 處理的是帳號端與推送狀態，與快照無關。
- **§9.22 的「promote 全擋」保留**作為雙保險：現在 journal 非空時 `sync3_dirty` 裡沒有該次替換的標記，但替換之前就在的標記仍在，promote 不能以尚未落盤的快照消耗它們（`remap_rev` 的檢查同理）。
- **允許結果不再跨次上傳快取**：`RepositoryAddressGate` 只記住拒絕（`TTL_MILLIS`，減少重查，最多卡 60 秒），允許的答案不寫快取：每次組裝上傳都重新解析；同一個名稱同時進行中的查詢仍共用（`inFlight`）；解析之後重讀固定的邏輯保留（`waited` 對每個名稱都成立）。`RepositoryGateMemory` 只用於待同步計數，不變。代價：每次推送每個名稱多一次 DNS。
- **`removeChunk` 的決策與 prune journal 同一個提交邊界**：`requireNoRemapWaiting()`、快照 revision 驗證、`confirmedRemovals`、prune journal 的寫入在同一個 `store.transaction`；journal 非空丟 `RemapPendingException`（回滾、暫緩），revision 不符丟內部的 `StaleSnapshot`（回滾、用新快照重做），`doomed` 為空也會檢查。**偏離**：revision 不符時沒有丟 `RemapPendingException`（那會讓一般的本機編輯也使週期暫緩），而是重做決策。
- **設定頁的「已有同步正在執行」**：`syncBusy` 以 `LaunchedEffect(state.syncing, state.lastSyncAt)` 清除：之後任何同步開始或完成（包括暫緩的週期自動重試成功）就消失。沒有新增可觀察狀態。`:ui-sync` 沒有測試原始碼，這一項沒有自動測試。
- 測試：`SyncV3Round17Test`（6 個）；因快取行為改變，改了 `SyncV3Round14Test`、`SyncV3Round15Test`、`SyncV3RestoreAndGateTest` 各一個斷言（允許的答案每次重問），`SyncV3Round16Test` 兩個測試改為檢查 journal 內的標記。
- 儲存庫意圖的測試：`SyncV3Round18Test`（3 個）：還原不含 R 的備份、落盤前中止並重啟，R 的意圖與帳號都不變；落盤後意圖為 `None`（本機刪除不動帳號，§2.3）；還原新增的儲存庫落盤前沒有意圖。

### 9.24 第十八輪審查（2026-12-07）

- **較晚的「從帳號移除」勝出**：`forgetRepository(ies)` 在寫 `Forget` 意圖與 `forget_scope` 的同一個交易內，把所有未套用 journal 條目中同網址（或同 identity）的 `repoMarks`、`repos`、`deletedRepos` 剔除（`withdrawAddsFromJournal`）。反向順序（先移除、之後才由還原或編輯新增）：那筆新增是在移除之後才寫進 journal，不受影響，重播後為 `Live` 並清掉 scope。
- **DNS 不讓卡住的名稱佔住許可**：(a) `assembleRepositoryPush` 只把「`planRepository` 在假設閘門放行時仍有東西要送」的意圖交給閘門（已同步、沒有待送變更的不解析）；(b) 查詢持有的併發許可最多 `hostTimeoutMillis`：逾時後許可釋放，查詢本身（阻塞式解析無法取消）留在自己的執行緒、以名稱為鍵只留一個，所以 8 個卡住的名稱不會讓第 9 個名稱永遠等不到。送出前重讀意圖與 pin 的邏輯不變。**偏離**：沒有做輪替順序，因為許可限時釋放已保證每個名稱都輪得到。代價：卡住的執行緒可能超過 8 條（每個名稱最多一條，直到它自己結束）。
- **journal 模式下寫不進 journal 就不發布**：HEAD（17501a8c）的一般編輯在寫標記失敗時**不拒絕**：記 `last_error`、把 `initial_done` 設為 0 以重掃（rescan），編輯照常發布。一般模式（journal 為空）維持 HEAD 行為；journal 非空或整份替換時，`beforeCommit` 改為丟出例外、快照不發布（刪除這種重掃找不回的意圖不能靠 rescan）。
- **`markPackages` 在 journal 非空時進 journal**（附加條目，落盤後才寫入 `sync3_dirty`）。重啟丟棄 journal 後，下一次 `ensureSeeded` 的 `markPackages` 會依已回報的套件重新標記，所以不會遺失。
- **損壞的 journal**：一個條目只要有一行讀不懂（含 `P|` 的 JSON 無效、標頭損壞、標頭之前的行），整個條目視為損壞，不部分套用：記 log、丟棄該條目、`initial_done = 0` 觸發完整重掃、寫 `last_error`；整段 meta 讀不出任何條目時清空 meta，屏障不會永遠暫緩（`journalEntries`）。**代價**：損壞條目中的墓碑可能遺失（重掃只標記現存的實體，已被還原刪掉的作品不會再被標記為刪除，帳號上會留著）。
- **REPOSITORY 待同步計數三態**：`readGate` 不把 `undecided` 的名稱放進回答，`assembleRepositoryPush` 因此不寫 `lastGate`，計數沿用上一次確定的判定（從沒確定過的仍是 `null`，等於未放行、不計）。
- **EDIT 條目合併（已由 §9.25 取消，回到每個 revision 一筆）**：新增 EDIT 條目時，若最後一筆是同行程、未套用的 EDIT（不是 WHOLE），就合併：revision 取較大者，同一個 `(kind, ref, field)` 後者覆蓋前者，`repos` 依網址覆蓋，後來的新增取消同網址較早的 `deletedRepos`。WHOLE 條目（`RemapEntry.whole`，序列化為 `|W`）不參與。
- 測試：`SyncV3Round19Test`（12 個）。

### 9.25 第十九輪審查（2026-12-07）

- **取消 EDIT 條目合併（項目 1，取代 §9.24 的合併）**：合併讓條目的 revision 取較大者，較早、已經落盤的編輯（例如刪除分類）會被較晚、尚未落盤的編輯拖住：重啟時磁碟 revision 只到前者，合併後的條目整筆被判為「遺失」丟棄，墓碑就不會送出。`RemapJournal.append` 現在一律 `entries + entry`，每個快照 revision 一筆。不做任何壓縮：整份替換等待落盤期間，journal 隨編輯一筆一筆成長，這是**已接受的限制**（等待通常以秒計；落盤或重啟後整份清空；上限由編輯速度與等待時間決定）。測試：分類刪除落盤、之後的編輯未落盤即重啟，墓碑仍送出，後者沒有留下任何標記。
- **DNS 阻塞呼叫不佔共用執行緒（項目 2）**：桌面的 `getAllByName` 改在專用、固定四條的 daemon 執行緒池（`syncLookupDispatcher`，名稱 `sync-dns`）上跑；iOS 的 `getaddrinfo` 改在 `Dispatchers.IO.limitedParallelism(4)`（不再用 `Dispatchers.Default`，閘門自己的計時與協調在那裡）；Android 的 `DnsResolver` 本來就是非阻塞的回呼，不佔執行緒，沒有改。逾時計時仍在呼叫端的 dispatcher（閘門的 `scope`），不在查詢池上。`RepositoryAddressGate` 只在「進行中（含卡住、尚未離開 `inFlight`）的查詢數」低於 `maxInFlight`（8）時才接受新名稱；沒有空位的名稱不排隊、不問，立即 `undecided`（`waited = false`）。**取代 §9.24 的「許可限時釋放」**：移除 `Semaphore` 與計時釋放，改成上限。一次需要查詢的不同名稱超過 8 個時，超過的部分同樣是 `undecided`，分批（每批最多 8 個）在之後的週期決定（已送上帳號的不會再被查）。**代價**：8 個名稱同時卡住（阻塞呼叫要等到自己結束，最久是系統的解析逾時）期間，新的名稱一律 `undecided`，該次不上傳這些儲存庫，等卡住的結束後恢復。測試：`SyncHostResolverDesktopTest`（40 個永不回答的名稱只佔四條 `sync-dns` 執行緒，IO 與 Default 的工作照常完成）、`SyncV3Round19Test`（上限）。
- **讀不到 journal 就拒絕發布（項目 3，取代 §9.24 對「讀取失敗」的處理）**：`DirtyObserver.observe` 的 `held` 預設為 `true`，只有在同一個交易內成功讀完 journal 並確認為空（且不是整份替換）後才設為 `false`；之後才失敗（寫標記失敗）仍走 HEAD 的行為（記 `last_error`、`initial_done = 0`、編輯照常發布）。讀取 journal 失敗時丟出例外、不發布：journal 裡可能有編輯必須排在其後的整份替換。**副作用**：`clocks.marking` 本身在讀 journal 之前失敗也會拒絕編輯（比 §9.24 保守）。測試：以 `failRead` 讓 `sync3_meta` 的讀取失敗，編輯被拒。
- **journal 內容在解碼時完整驗證（項目 4）**：標頭的 revision 必須是非負數、session 不可為空、旗標只能是 `W`，且沒有多餘欄位；標記必須是八個欄位、種類存在、`ref` 的前綴符合種類（LIBRARY／HISTORY／PROGRESS 為 `m:`、UNIT 為 `c:`、CATEGORY 為 `k:`、REPOSITORY 為 `r:`、SETTING 為 `s:`、PACKAGE 為 `p:`）且前綴後有內容、欄位名不可為空、時鐘為空（範本）或可解析；`fresh` 不可含 REPOSITORY、`repoMarks` 只能是 REPOSITORY；`P|` 的 JSON 要能解析且 `baseUrl` 不可為空；`D|` 的網址不可為空；數字要能解析。任何一行不合格，整個條目丟棄（不部分套用）、`initial_done = 0`、寫 `last_error`。**重播時的程式錯誤也視為損壞**：`applyDurable` 與 `settlePendingRemap` 遇到 `IllegalArgumentException`／`IllegalStateException`／`IndexOutOfBounds`／`NoSuchElement`／`Arithmetic`／`UnsupportedOperation`／`ClassCast` 這類程式本身的例外（不是磁碟或資料庫錯誤）時，批次交易已整個回滾，接著**逐筆**各用一個交易重播：成功的套用，失敗的丟棄並重掃；磁碟類錯誤仍保留條目等下一次（與原本相同）。否則一個永遠重播失敗的條目會讓屏障永遠暫緩。測試接縫：`SyncDirtyTracker.beforeReplay`。測試：空 `ref`、只有前綴、前綴與種類不符、未知種類、空網址、空 session、壞時鐘，以及重播丟例外的條目被丟棄而其他條目照常套用。
- **分類對話框等待提交結果（項目 5）**：`LibraryScreen` 與 `SettingsScreen` 的新增／重新命名分類回呼改為 `suspend (String) -> Boolean`；`ShinsouAppPanes` 用新的 `UserActions.committed`（在 store 上執行、失敗時顯示 snackbar、回傳是否成功）。對話框狀態抽成 `ui-core` 的 `CategoryNameDraft`：只有提交成功才關閉；失敗（含例外）時保留輸入的名稱、對話框不關，欄位顯示「操作無法完成」，確認鍵在提交期間停用，輸入後清除錯誤。測試：`CategoryNameDraftTest`（4 個，純 Kotlin，不需要 Compose 測試環境）。**其他仍會在被拒絕時遺失輸入的對話框（列出，未修）**：附加儲存庫網址（`ExtensionsPane`，送出就清空並關閉；它走 browse 的操作狀態與 `repositoryBusy`，錯誤顯示在那裡，但輸入已清空）、作品備註（`MangaDetailScreen`，`onUpdateNotes` 後立即關閉）、追蹤設定與其他寫入 repository 的輸入。這些回呼都是 fire-and-forget；改成等待結果需要一併改它們的呼叫鏈，留給後續。
- **`packagesChanged` 失敗不終止收集器（項目 6）**：`SyncV3Service.packagesChanged` 先保存最新的套件清單，再把標記寫入包在 try／catch（取消例外照常拋出）：失敗時記 log、寫 `last_error`，並照常 `signalDirty()`；每個週期的 `ensureSeeded` 都會把已回報的套件與儲存的紀錄重新比對，所以下一輪（或之後任何一次事件）就會補上，不需要額外的退避。`ShinsouComposition` 的收集器對 `installedAccountPackages()` 也包了 `runCatchingCancellable`，`sourcesChanged()` 照常觸發。測試：第一次寫入失敗不丟例外、之後的事件照常處理並標記、最後送上帳號；只有一次事件且寫入失敗時，下一個週期補標記並送出。
- **偏離設計之處**：(a) 沒有做 journal 壓縮，只記為已接受的限制；(b) 專用執行緒池只在桌面（固定四條）與 iOS（`limitedParallelism(4)`，是 IO 池的受限視圖，不是獨立的執行緒池），Android 不需要；(c) DNS 閘門以「上限」取代「許可限時釋放」；(d) 重播失敗的隔離只針對程式類例外，磁碟類仍保留；(e) 其他對話框只列出，未修。
- 測試：`SyncV3Round20Test`（7 個）、`SyncV3Round19Test`（改寫 2 個）、`SyncHostResolverDesktopTest`（+1）、`CategoryNameDraftTest`（4 個）。

### 9.26 第二十輪審查（2026-12-07）

- **DNS 名額公平（項目 1）**：`RepositoryAddressGate` 保留一個有界（256、最舊的先出）的「上次因沒有名額被跳過」的名稱集合（`skipped`）。每批在同一個鎖區段內先受理這些名稱，再依字典序、並從每批前進一格的起點（`rotation`）受理其他名稱；被受理（或已有快取、或已在進行中）的名稱離開集合。所以名稱多於名額時每個名稱都輪得到：9 個名稱都立即回答時兩批內全部有答案；前 8 個每次都回空答案時第 9 個也會被問到。**work descriptor 的重送**：`SyncPusher.refreshDescriptors` 只重送「仍欠」的 work：一個 work 帶著儲存庫網址送出，或依規則不帶網址送出，就退出重試集合；只有儲存庫名稱未決的才留著（`descriptorRetry`，依來源指紋；程序重啟時是空的，會整批重送一次）。`assemblePush` 因名稱未決而讓 descriptor 重送時，若重試集合已存在就併入該 work。**未自動測試**：descriptor 的重試集合沒有測試（測試底座只有一個來源，無法讓兩個 work 的儲存庫一個已決定、一個未決）。
- **逐筆隔離重播每一筆都重讀（項目 2）**：`quarantine` 對每一筆在自己的交易內重讀目前的 journal，以（revision、行程、是否整份替換）找到「仍在」的那一筆（用重讀到的版本，可能已被 `withdrawAddsFromJournal` 剔除了被移除的儲存庫），套用與移除在同一個交易；找不到就略過。測試接縫 `afterQuarantineRead`：讀取之後、改動之前插入「從帳號移除」，意圖維持 `Forget`。
- **丟棄分類 remap 條目要連 binding 一起處理（項目 3）**：被丟棄的條目若是整份替換、或含 `affected`／`moves`／分類標記（`RemapEntry.touchesCategories`），在同一個交易內：條目及其後所有條目（它們是依這次 remap 推導的）一起移除，所有被這些條目點名的 local id（`categoryIds`：`affected`、`moves` 的兩端、分類標記的 id）的分類 binding 刪除，`initial_done = 0`。解碼損壞（`RemapJournal.read`）同樣處理：損壞區塊若可能動到分類（標頭讀不懂、是整份替換、或有 `A|`／`M|`／分類標記行），其後的條目一起丟棄，並刪除能讀出的 id 的 binding；任何一個 id 讀不出來（標頭壞、數字壞）就**刪全部分類 binding**（保守）；確定沒動到分類的損壞區塊（例如只有設定標記）不動 binding。**重掃後的行為（已確認）**：投影遇到沒有 binding 的帳號紀錄時，會依名稱（忽略大小寫）採用同名的、尚未綁定的本機分類並綁上舊 UUID，否則新增一個本機分類；沒有 binding 的本機分類由 `promote` 取得新 UUID。**不會誤刪本機分類**：帳號上的墓碑對沒有 binding 的紀錄什麼都不做（`applyCategory`）。**代價**：刪掉的墓碑不會送出，帳號上舊 UUID 的紀錄可能留成孤兒（被改名的分類以新 UUID 出現，舊紀錄仍在）；被刪掉的分類若帳號還有，會被重新拉回本機。測試：id 1 的「A」被整份替換成同 id 的「B」，重播失敗；B 不會寫進 A 的帳號紀錄，而是另一筆。
- **套件清單讀取失敗不遺失事件（項目 4）**：新增 `InstalledPackagesRelay`（composeApp）。收集器每次事件呼叫 `changed()`：先取消尚在等待的重試，讀取清單並交給 `sync.packagesChanged`；讀取失敗時在 `trackingScope` 內排程重試（2、5、15、60 秒，之後固定 300 秒），直到讀取成功為止；較新的事件取代等待中的重試。重試不經過 `distinctUntilChanged`（它在流上，重試在流外）。**沒有新增並行邊界**：重試是 `trackingScope` 內的單一 job，同時只有一個。
- **分類對話框提交期間的輸入（項目 5）**：提交期間輸入欄、取消鈕、`onDismissRequest` 都停用；`CategoryNameDraft.edit` 在提交中被忽略。每次 `start` 增加「開啟次數」，`submit` 記下它；對話框關閉再開啟後，舊請求的結果不會改動新對話框，也不會讓它關閉（回傳 false）。測試：`CategoryNameDraftTest`（+2）。
- **journal 解碼更嚴格（項目 6，P2）**：`MOVE` 必須剛好三個欄位；標記的欄位名稱要在該種類的合法清單內（`RemapMarkRules`：LIBRARY `~deleted`／`addedAt`／`categoryIds`、UNIT `read`／`bookmarked`／`lastPageIndex`、HISTORY `~deleted`／`lastReadAt`／`unitRemoteId`、PROGRESS `~deleted`／`unitRemoteId`／`locator`／`progression`、CATEGORY `~deleted`／`name`／`order`／`flags`、REPOSITORY `~deleted`＋`url`／`name`／`trustedPublishers`、SETTING `value`、PACKAGE 的五個欄位）；`ref` 依 promoter 的解析規則：分類、作品、章節的 id 必須是數字（`k:`／`m:`／`c:`，帶 `#` 的移除形式要有非空的紀錄 key），套件 key 符合 `PACKAGE_KEY`，儲存庫與設定的 ref 要有內容；`~deleted` 的 `aux` 必須是 `true` 或 `false`，帶 `#` 的移除必須是 `true` 且 `tombKey` 等於 ref 中的紀錄 key。任一項不合格，整筆條目走損壞路徑（含上述 binding 處理）。測試：`SyncV3Round21Test`。
- **偏離設計之處**：(a) 損壞時刪「全部」binding 的情形只在標頭或數字讀不出來時發生，其餘依讀得出的 id；(b) 重播隔離對「程式類例外」才丟棄（同 §9.25）；(c) `descriptorRetry` 只存在記憶體；(d) 其他仍可能在被拒絕時遺失輸入的對話框（§9.25 列出）本輪未動。
- 測試：`SyncV3Round21Test`（9 個）、`CategoryNameDraftTest`（+2）、`InstalledPackagesRelayTest`（2 個）。

### 9.27 第二十一輪審查（2026-12-07）

- **隔離丟棄分類條目後不得依名稱綁回舊 UUID（項目 1，P1）**：`SyncDirtyTracker.forgetCategoryBindings` 在丟棄條目、解除 binding 的同一個交易裡，把這些本機分類 id 寫入 `sync3_meta` 的「禁止依名稱採用」集合（`no_adopt_categories`）；`SyncV3Store.bindCategory` 在重掃替該分類綁定新 binding 時才把 id 移出集合。`SyncApplyContext.noAdoptCategories` 由 `SyncPuller.applyChunk` 每個 chunk 讀入，`createCategoryFromRecord` 的同名採用條件加上 `it.id !in noAdoptCategories`，所以名稱相同的舊紀錄會另成一個分類，而不是綁到「現在已是另一個」的 B。`requireNoRemapWaiting` 另外在 `initial_done != "1"`（重掃被要求）時也丟 `RemapPendingException`，該輪回傳 Deferred，下一輪先重掃再投影。已確認：重掃經 `SyncPromoter.categoryKeyFor` 對未綁定的本機分類配發新 UUID，不會重用舊的。測試：`aRecordIsMatchedByNameOnlyToACategoryWhoseBindingWasNotLost`（單元，採用／禁止兩個方向）、`aDroppedRemapForbidsAdoptionUntilTheRescanBindsTheCategoryAgain`（丟棄後集合寫入、重掃後新 UUID 且集合清空）、`aCycleThatSeesTheLibraryScheduledForAScanDefersInsteadOfProjecting`（週期中途被排入重掃：回傳 Deferred、未投影、下一輪先掃再投影）。
- **重掃只補缺的髒標記（項目 2，P1）**：HEAD 的 `markEverythingDirty` 使用 `INSERT OR REPLACE`（`markDirty`），重掃會把既有的 clock／op／墓碑覆蓋成新值，讓尚未送出的舊編輯被「新時間」蓋過其他裝置的較新值。現改用新增的 `markDirtyIfMissing`（`INSERT OR IGNORE`，主鍵 (kind, ref, field)），僅補沒有標記的欄位，已有的標記（含墓碑）原樣保留。測試：`aRescanKeepsTheMarksThatAreThere`。
- **欠送描述符持久化（項目 3，P1）**：原記憶體的重試集合改為 `sync3_meta` 的 `descriptors_owed`（排序的 CSV）。在 DNS 未決（`answer.undecided`）、拉取時發現缺描述符（ingest gap）時加入；成功送出後移除；`clearAll`（帳號切換）清空。`refreshDescriptors` 在指紋失效時處理所有作品，否則只處理欠送集合；`SyncV3Service` 的刷新條件為「指紋不同或欠送集合非空」。測試：`aDescriptorWhoseNameDidNotAnswerIsOwedUntilItIsSentAndStaysOwedAcrossRestarts`、`aTitleThatCameDownWithoutItsSourceIsOwedItsDescriptor`（審查的 A／B 情境）、`theOwedDescriptorsDoNotFollowADeviceToAnotherAccount`。
- **已安裝套件清單重試（項目 4，P1）**：`InstalledPackagesRelay.changed()` 先遞增世代，`cancelAndJoin` 舊的重試，再嘗試一次；失敗時重試以 collector 的 scope 啟動；`deliver` 前檢查世代，舊的重試即使讀取較晚完成也不會覆蓋新清單。測試：`aRetryThatIsInAReadWhenANewerListComesDoesNotOverwriteIt`（共 3 個）。
- **嚴格解碼不把 URL 的 `#` 當成移除分隔符（項目 5，P1）**：`RemapMarkRules.carriesRemoval(kind)` 只對帶本機數字 id 的種類（分類、作品、章節等）為真；REPOSITORY（`r:`）、SETTING（`s:`）、PACKAGE 的 `#` 是文字。驗證 `https://repo.example.org/#legacy` 搭配分類墓碑的條目可解碼、可套用，且編碼再解碼後每個字元（`| % # :` 與 Unicode）一致。測試：`aRepositoryUrlWithAFragmentAndACategoryRemovalAreOneEntryThatApplies`、`aRemovalRefStillNeedsItsKeyAndARefWithoutANumberIsStillDamage`。
- **PublicAddress 完整的非全球可達清單（項目 6，P1）**：IPv4 以 `NON_GLOBAL_IPV4` 表列出 IANA 區塊（0/8、10/8、100.64/10、127/8、169.254/16、172.16/12、192.0.0.0/24、192.0.2/24、192.31.196/24、192.52.193/24、192.88.99/24、192.168/16、192.175.48/24、198.18/15、198.51.100/24、203.0.113/24、224/4、240/4、255.255.255.255/32），內嵌 IPv4（IPv4-mapped、NAT64）走相同規則。192.0.0.9／192.0.0.10（PCP／TURN anycast，IANA 標為全球可達）選擇**拒絕**：整個 192.0.0.0/24 一併拒絕，因為這兩個位址是 anycast 服務，對「是否為使用者自己的儲存庫主機」沒有合理用途，保守地擋下比逐一放行安全。IPv6 保留 2000::/3 白名單，並排除 2001::/23、2001:db8::/32、2002::/16、2001:20::/28（ORCHIDv2）、2620:4f:8000::/48、3fff::/20 等特殊區塊。`core-network` 未動。測試：`SyncV3Round22Test` 的 IPv4 逐區塊（邊界前後一個位址）表測試、內嵌位址測試、IPv6 測試。
- **偏離設計之處**：(a) 192.0.0.9／.10 拒絕而非放行（見上）；(b) 禁止採用集合只在「隔離丟棄」寫入，重掃綁定時才清除，因此若重掃始終未發生，該分類的同名舊紀錄會持續另成分類（多一個重複分類，而非資料錯綁）；(c) 欠送描述符在帳號資料庫刪除（`clearAll`）時才清除，沒有逾時；(d) `2001:20::/27` 的拒絕範圍以 groups[1] 在 0x20..0x3f 實作，涵蓋 IANA 的 ORCHIDv2（2001:20::/28）與相鄰的 2001:30::/28 區塊。
- 測試：`SyncV3Round22Test`（12 個）、`InstalledPackagesRelayTest`（+1）、`SyncV3Round14Test`（公開位址清單更新）。

### 9.28 第二十二輪審查（2026-12-07）

- **補掃改為「依快照合併」（項目 1，P1）**：§9.27 的 `INSERT OR IGNORE` 會讓「t1 加入、t2 取消收藏（標記刪除）、t3 重新加入（標記沒寫出來，例如補掃進行中觀察者不標記）」的重新加入遺失：補掃看到 t2 的刪除標記就整筆略過，帳號上最終是刪除。現在 `SeedMerge.write` 對每個 seed 項目依既有標記決定：沒有標記就插入；標記帶獨立紀錄 key（HISTORY／PROGRESS 的 `tombKey`）一律保留；既有標記是刪除（`~deleted` 為 `true`）而快照仍有該實體，就以 seed 的 upsert 取代，時鐘為 `max(既有時鐘 + 1, seed 時鐘)`（`SyncClockKeeper.beating`），保證勝過既有刪除；其他標記僅在 seed 時鐘較新（快照顯示同一實體有更晚的操作）時取代，否則保留時鐘、op 與墓碑。seed 沒有 `~deleted` 項目、但既有標記是該實體的刪除（例如章節）時，該暫存器改回 live，時鐘同樣是 `max(既有 + 1, seed)`。帶 `#` 的移除（`k:3#uuid`、`m:5#key`）是另一個 ref，與 seed 的 ref 不重疊，因此不會被碰。上一輪「保留未送編輯」的測試仍通過（分類名稱的 seed 時鐘為 0，不會取代較新的編輯）。HEAD 的 `markEverythingDirty` 仍是 `INSERT OR REPLACE`（§9.27 已述），本輪的合併取代了 §9.27 的整筆 IGNORE（`markDirtyIfMissing` 已移除）。
  - **逐 kind 的時間欄位對照**：

    | kind | 快照中可比較的時間欄位 | seed 時鐘 | 既有「刪除」的處理 |
    |---|---|---|---|
    | LIBRARY（`m:id`：`~deleted`／`addedAt`／`categoryIds`） | `Manga.favoriteModifiedAt`，沒有則 `dateAdded` | 該時間 | 快照仍收藏：取 `max(既有 + 1, seed)`，改成 live；`m:id#key` 形式另一個 ref，保留 |
    | UNIT（`c:id`：`read`／`bookmarked`／`lastPageIndex`） | `Chapter.lastModifiedAt` | 該時間 | 無 `~deleted` 的 seed；若有既有刪除且章節仍在：暫存器改 live，`max(既有 + 1, seed)` |
    | HISTORY（`lastReadAt`／`unitRemoteId`） | `History.lastRead`（每部作品最新一筆） | 該時間 | 帶 `tombKey` 的墓碑：保留 |
    | PROGRESS（`unitRemoteId`／`locator`／`progression`） | `History.lastRead` | 該時間 | 帶 `tombKey` 的墓碑：保留 |
    | CATEGORY（`name`／`order`／`flags`） | 無 | 0 | 既有編輯保留（seed 不會較新）；移除是 `k:id#uuid` 另一個 ref，保留 |
    | REPOSITORY | 無 | 0（走意圖路徑，`applyRepositoryMarks(seeding = true)`，不經 `SeedMerge`） | 由意圖決定（§9.27 的行為） |
    | SETTING（`value`） | 無 | 0 | 既有編輯保留；沒有刪除暫存器 |
    | PACKAGE | 無 | 不在 seed 內（`markPackages` 與儲存的紀錄比對） | 不適用 |
- **升級時舊版的本機刪除不再當成「從帳號移除」（項目 2，P1）**：4b9bc03c 到 45219790 期間（v1.0.1 已包含 4b9bc03c，因此是已發佈的格式）刪除儲存庫會留下 dirty REPOSITORY `~deleted`（`aux = "true"`）標記，它的意思是「本機刪除」，並非「從帳號移除」。`RepositoryIntentMigration` 不再讀這種標記：`deletedMark` 只取 `aux != "true"` 的標記，`wantOf` 沒有 Forget 分支；已提升到紀錄上的未送出刪除（dirty 的 `deleted`）同樣不讀。結果：本機已無則意圖為 None（帳號不動），本機仍有則為 Live；標記照舊在遷移結束時清除（`deleteDirty`），不上傳墓碑，帳號上的紀錄保留。已存在的明確 Forget 意圖（新格式的 `sync3_repo_intent`）不受影響。**升級後，使用者若要從帳號移除儲存庫，需要重新操作一次（在 App 中選「從帳號移除」）。**測試：`aRemovalMarkOfTheFormatBeforeTheIntentsIsNotTurnedIntoARemovalFromTheAccount`、`aRemovalMarkAndItsPromotedFormOfTheOldFormatLeaveTheAccountAndTheMarkAlone`（取代原 `aRemovalTheMigrationMovedIsNotReseededInTheSameStart`，其預期 Forget 的前提已不成立）。
- **descriptor 的拒絕分成可變與永久（項目 3，P1）**：`isPermanentlyRefused(url)`：非 https、主機字面為本機或私網（`isSyncableRepositoryUrl` 的判斷）、或字面位址不是公開位址，是永久拒絕，該 work 送出不帶 URL 的版本後移出欠送集合。其餘（DNS 解析為非公開網路、pin 缺失、沒有回應）是可變的拒絕：work 留在 `descriptors_owed`，推送 work 隨紀錄送出時（`assemblePush`）也依同一規則加入。Pin 狀態改變沒有獨立的通知路徑；沿用既有的「儲存庫清單或已安裝套件變動」路徑：`SyncV3Service.sourcesChanged()` 現在會把所有欠送項目的下次重查時間歸零（`makeOwedDue`）並 `signalDirty`。測試：`aNameThatResolvedToAPrivateNetworkGetsItsUrlOnceItIsPublicAndTheBackoffIsOver`、`aRepositoryThatCanNeverLeaveIsNotOwed`、`aRepositoryListThatChangesMakesTheOwedDescriptorsDueAtOnce`。
- **欠送集合的退避（項目 4，P2）**：`descriptors_owed` 每筆為 `hash:嘗試次數:下次時間:無URL版本已送出:加入時間`（舊格式的單純 hash 仍可讀，視為立即到期）。退避為 1 分、5 分、30 分、2 小時、6 小時，之後 24 小時。到期前不解析、不重送；到期後可送就送帶 URL 的版本並移出，否則延長退避。「無 URL 版本已送出」為真時，不再重送無 URL 版本（來源指紋改變、全部重送時該旗標重算）。集合上限 1000 筆，超過時淘汰最舊並記 log。測試：`aNameThatDoesNotResolveIsNotAskedAgainBeforeItsBackoffEndsAndTheDescriptorIsNotSentAgain`、`theBackoffStepsAreOneFiveThirtyMinutesTwoSixAndTwentyFourHours`、`theOwedSetIsBoundedAndGivesUpTheOldestAndAnEarlierFormatStillReads`；`SyncV3Round13Test`、`SyncV3Round22Test` 中依賴「下一輪立即補送」的測試改為先讓退避到期（`clockOffsetMillis`）。
- **PublicAddress 嚴格依 IANA 的 Globally Reachable 欄位（項目 5，P2）**：IPv4 移除 192.31.196.0/24（AS112-v4）、192.52.193.0/24（AMT）、192.175.48.0/24（AS112 直接委派），192.0.0.9／192.0.0.10（PCP／TURN anycast）放行；192.0.0.0/24 其餘仍拒絕（192.0.0.0/29 DS-Lite、.8 dummy、.170／.171 NAT64 探索皆為 False，其餘保留）。IPv6 在 2001::/23 內只放行表上為 True 的：2001:1::1／2001:1::2／2001:1::3（/128）、2001:3::/32（AMT）、2001:4:112::/48（AS112-v6）、2001:20::/28（ORCHIDv2）、2001:30::/28（DETs）；2001::/32（Teredo）、2001:2::/48（Benchmarking）、2001:10::/28（舊 ORCHID）與其餘部分、2001:db8::/32、3fff::/20、2002::/16 仍拒絕；2620:4f:8000::/48（AS112 直接委派）放行。`PublicAddress` 不再呼叫 core-network 的 `isBlockedNetworkAddress`（它把整個 192.0.0.0/24 與 AS112／AMT 區段都擋掉，而 core-network 未動）。測試表同步更新（`SyncV3Round14Test`、`SyncV3Round22Test`）。
- **偏離設計之處**：(a) pin 改變沒有獨立通知，沿用 `sourcesChanged()`（儲存庫清單與已安裝套件變動）把欠送項目歸零，沒有把來源指紋標成失效（那會讓全部 work 重送、重置旗標）；若 pin 變動不伴隨清單變動，則等退避到期；(b) 192.88.99.0/24（已棄用的 6to4 relay anycast）與組播空間依先前的保守選擇仍拒絕，不在表中標為 True；(c) 永久拒絕的 work 被移出集合後，若之後又有紀錄下來而其來源／儲存庫缺口被偵測到，會再加入並送一次無 URL 版本；(d) 已提升到紀錄上、尚未送出的舊格式刪除也不轉成 Forget（只有 `localRemoval`，即補丁版本留下的非 dirty 本機刪除紀錄，仍轉成 Forget 意圖，因為它的計畫只在帳號確實持有時才送墓碑）；(e) 補掃對 LIBRARY 的既有刪除一律取 `max(既有 + 1, seed)`，不先比較時間。
- 測試：`SyncV3Round23Test`（13 個）、`SyncV3RepositoryReviewTest`（改 1 個）、`SyncV3Round13Test`／`SyncV3Round14Test`／`SyncV3Round22Test`（表與退避更新）。

### 9.29 第二十三輪審查（2026-12-07）

- **中間版本的本機墓碑不再遷移成 Forget（項目 1，P1）**：`RepositoryIntentMigration` 移除了 `pendingRemoval`：舊紀錄上任何「本機刪除」都遷移成 None（本機仍有該儲存庫則為 Live），再沒有任何舊資料會產生 Forget。**舊格式裡沒有任何一種可以證明來自明確「從帳號移除」操作**：(a) 4b9bc03c 到 45219790 的 dirty `~deleted`（`aux = "true"`）標記由「刪除本機儲存庫」產生（§9.28）；(b) 它提升到紀錄上的未送出刪除是同一份資料；(c) 補丁版本留下的非 dirty 本機刪除紀錄（序號 0、無欄位）是「帳號從未持有」的本機刪除記錄，也不帶使用者意圖。新格式的 `sync3_repo_intent` 的 Forget 才是明確操作，不受影響。重建鏡像的流程（`needsRebuild`／`keepAccountCopy`／resync 標記）完全不動。情境：B 把儲存庫加到帳號，A（補丁版本）曾在本機刪除過同一儲存庫，升級後 A 不會再送墓碑，B 的儲存庫保留在帳號上。測試：`aLocalRemovalRecordOfAnInterimVersionDoesNotRemoveWhatAnotherDeviceAddedFromTheAccount`；`SyncV3RepositorySettingTest` 中原預期 Forget 的斷言改為「沒有意圖」。
- **補掃不再上傳本機已刪除的儲存庫（項目 2，P1）**：`markEverythingDirty` 整個放進同一個 `clocks.marking` 交易，並綁定它所讀的快照 revision：交易內先對照快照，把意圖仍為 Live、但已不在快照中的儲存庫改成 None（`RepositoryIntents.deletedHere`，與觀察者的 `markRepositoriesDeletedHere` 同一個函式），再做 seed 合併與儲存庫標記；結束時若 `currentSnapshot.revision` 與讀取時不同，就丟出內部例外讓整個交易回滾（`initial_done` 維持 0），下一輪重做。測試：`aRepositoryDeletedHereWhoseIntentWasNotWrittenIsNotUploadedByTheRescan`（本機刪除後重新寫回 Live 意圖，模擬意圖寫入失敗）、`aRescanWhoseSnapshotMovedOnIsGivenUpWholeAndMadeAgain`（以 `afterSeedRead` 在讀取與交易之間改變資料庫）。
- **復活時鐘由 HLC 配置（項目 3，P1）**：`SyncClockKeeper.beating` 改為在 `clockLock` 內對 `max(既有, seed)` 呼叫 HLC 的 `observe`：HLC 給出的時鐘在其後、在自己上一個時鐘之後、不低於牆上時間，且 HLC 停在配置的值；配置後立即 `persistClock()`。因此復活之後同一毫秒的刪除（`nextClock()`）一定在它之後。HLC 的溢位處理（計數器到上限進到下一毫秒）沿用 `HybridLogicalClock.nextAt`。與設計稿的「`max(nextClock(), max(既有 + 1, seed))`」相比，`observe` 的結果是「嚴格大於 max(既有, seed)」，多推進一步，效果相同。測試：`aDeletionMadeRightAfterARevivalInTheSameMillisecondWins`（牆鐘固定在 5000 毫秒、既有刪除 `5000:3`）。
- **欠送集合溢出不留永久缺口（項目 4，P1）**：`saveOwed` 回傳是否淘汰過。(a) 送描述符的刷新發生淘汰：不記錄來源指紋（`descriptors`），改記 `descriptors_scan` = 該指紋，下一輪以「接續」模式進行；(b) 拉取或推送路徑的加入發生淘汰：直接把 `descriptors` 設為 null，下一輪重新做完整描述。接續模式只處理「有儲存庫網址、且沒有欠送項目」的作品與「已到期」的欠送項目，未到期的項目等自己的時間，沒有儲存庫網址的作品（完整描述的第一輪已送過）不重送，所以不會每輪整批重送；完整描述沒有淘汰地結束時，才記錄指紋並清除 `descriptors_scan`。測試：`anOwedSetThatGivesUpEntriesNoLongerSaysTheDescriptorsAreAllDone`、`everyWorkGetsItsRepositoryEvenWhenMoreThanTheBoundWereOwedAtOnce`（1001 個作品、DNS 失敗後恢復，全部補到 URL；接續一輪送出的作品少於 100）。
- **IPv4-mapped 位址整段拒絕（項目 5，P1）**：`::ffff:0:0/96` 依 IANA 標為 False，整段拒絕（不再看內嵌的 IPv4）；`64:ff9b::/96` 保留內嵌 IPv4 檢查。各平台解析器：JVM 桌面與 Android 的 `DnsResolver` 都是 `InetAddress`，JDK 在建立位址時會把 IPv4-mapped 轉成 `Inet4Address`，A 紀錄回傳的是點分十進位，AAAA 內容為 mapped 者也以 IPv4 點分形式出現（由 IPv4 規則判斷）；iOS 的 `getaddrinfo` 以 `AF_UNSPEC` 且不帶 `AI_V4MAPPED`，A 紀錄是 `AF_INET`，`getnameinfo` 回傳點分 IPv4，DNS64 網路合成的是 `64:ff9b::/96`（由內嵌規則判斷）。因此解析器層不需要轉換，我沒有改任何平台解析器；iOS 的行為依 `getaddrinfo` 的規格推論，沒有在真機上驗證。測試：`anIpv4MappedAddressIsRefusedWholeAndANat64OneIsJudgedByTheAddressInIt`、`theJvmAnswersARecordWithItsDottedIpv4NotAMappedForm`；`SyncV3Round14Test`／`SyncV3Round22Test` 的位址表更新。
- **偏離設計之處**：(a) 復活時鐘比設計稿多推進一步（見上）；(b) 接續模式對「有網址且沒有欠送項目」的作品會再判斷一次，其中可送出的作品會再送一次帶 URL 的描述符（直到完整描述結束）；只有在超過 1000 筆長期解析失敗、又有大量可送出的作品時才會每輪發生；(c) 持久化的補掃游標沒有採用（接續模式足夠）；(d) 項目 5 的 iOS 部分沒有真機驗證。
- 測試：`SyncV3Round24Test`（9 個）。

### 9.30 第二十四輪審查（2026-12-07）

- **補掃不會抹掉剛提交、尚未發布的新增意圖（項目 1，P1）**：observer 在 `beforeCommit` 的標記交易裡把意圖寫成 Live，快照要到交易之後才發布；這段空窗裡補掃讀到的是舊快照，會把「Live 但不在快照中」的新儲存庫改成 None。**選擇的做法是在 `sync3_meta` 記錄 `in_flight_rev`（而不是把這一步移進 repository 的 commit 鎖）**，理由：不必改 data-repository 的介面與鎖順序，也不新增並行邊界（讀寫都在既有的標記鎖與同一個資料庫交易內）。observer 在寫入標記或意圖的同一個交易裡寫 `in_flight_rev = next.revision`；補掃的每個交易一開始就在標記鎖內讀目前已發布的快照，若 `in_flight_rev` 大於其 revision，表示有已寫標記、尚未發布的提交，這個交易什麼都不做並要求再來一輪。條件寫成「大於已發布 revision」，所以已發布的提交不需要清除（和建議的 afterCommit 清除相比少一次寫入），沒有發布的提交（例如標記之後的失敗）在下一次提交到同一個 revision 時自然失效；`installObserver` 另外把它清掉（observer 未安裝時不會有提交在空窗中）。測試用 `onMarksStored`（即 `afterMarksStored`）掛鉤在標記已存、快照未發布時執行補掃：`aRepositoryAddedWhileTheRescanRunsBetweenItsMarksAndItsPublicationStaysLive`。
- **補掃改為可續跑的短批次（項目 2，P1）**：`LibraryRescan` 取代單一大交易。流程：(1) 第一個短交易處理儲存庫（「Live 但不在快照中」改 None；沒有意圖者建立意圖），條件同項目 1；(2) 依序處理三組批次，每批最多 200 個實體、各自一個短交易：收藏（LIBRARY）、已標記的章節（UNIT）、有歷史的作品（HISTORY／PROGRESS）；每批在標記鎖內讀「當時」的快照，以 `SeedMerge` 合併，並在同一個交易寫 `seed_cursor`（階段與最後一個 id）；(3) 分類與設定一批；(4) 最後一個交易補套件標記、清除游標、設 `initial_done = 1`。批次遇到 in-flight 就停止並 `signalDirty`，下一輪自游標續跑；任何會要求重掃的路徑（`requestRescan`：日誌損壞、重播隔離、追蹤失敗）一併清除游標。因為不再綁定單一 revision，進度更新不會讓補掃回滾；「交易一開始就檢查 revision」改為檢查 in-flight。要被標記的 id 來自補掃開始時的快照，之後新增的實體由 observer 標記，已被移除的實體在該批自己讀到的快照中找不到，沒有東西可標。
  - **合併對所有 kind 都不蓋掉較新的標記**：每批讀的快照與所有已存的標記一致（沒有 in-flight）。seed 只在「沒有標記」或「seed 時鐘較新」時寫入；observer 的標記時鐘取自 HLC，不低於編輯當時的牆上時間，而快照的時間欄位（`favoriteModifiedAt`／`dateAdded`、`Chapter.lastModifiedAt`、`History.lastRead`）是編輯當時寫入的牆上時間，且 seed 時鐘上限為現在、計數器 0，所以同一毫秒時最多相等，相等不取代。LIBRARY／UNIT／HISTORY／PROGRESS 皆如此。CATEGORY 與 SETTING 的 seed 時鐘是 0，不比任何真實時鐘新，只在沒有標記時插入。REPOSITORY 不走 `SeedMerge`（走意圖，只在沒有意圖或為 None 時建立）；PACKAGE 不在 seed 內。既有的刪除標記只有在快照仍有該實體時才被復活，而每批的快照都已確認沒有 in-flight 提交。測試：`theRescanFinishesInBatchesOfBoundedSizeWhileTheLibraryIsEditedBetweenThem`（450 個收藏、每批之間插入一次編輯、共 4 批、最大批量不超過 200）、`aTitleRemovedBetweenBatchesIsNotBroughtBackByTheBatchesAfterIt`、`aRescanThatCouldNotGoOnResumesFromItsCursorAndMarksTheRest`、`aRequestForANewRescanDropsTheCursorOfTheOneThatWasInterrupted`。
- **欠送溢出後切回舊指紋不再漏送（項目 3，P1）**：溢出分支在同一個交易內把 `descriptors` 設為 null 並把 `descriptors_scan` 設為這次的指紋（`addOwedDescriptors` 的溢出路徑也在交易內）。A（已完成）→ B（溢出）→ A：回到 A 時 `descriptors` 不是 A，重新做完整描述。測試：`comingBackToTheSourcesThatWereDoneBeforeAnOverflowDescribesEveryWorkAgain`（1001 個作品）。
- **桌面 JDK 把 mapped AAAA 轉成 `Inet4Address`（項目 4）：不修，列為已接受限制。** 理由：(a) mapped AAAA 內嵌私網或非全球位址時，轉成 IPv4 後仍被 IPv4 規則擋下；(b) 只有內嵌公開 IPv4 時才放行，它實際連線的目的地本來就是公開位址，不違反「本機或私網不上傳」的本意；(c) 與 IANA 字面分類（`::ffff:0:0/96` 為 False）有差異，僅限於這種「mapped AAAA 內嵌公開 IPv4」的名稱。**Android**：`DnsResolver` 依 A／AAAA 分開查詢，查詢類型是保留的；`InetAddress.getByAddress` 對 16 位元組的 mapped 位址同樣回傳 `Inet4Address`，所以在 AAAA 查詢的答案裡出現 `Inet4Address` 就一定是 mapped，`PlatformSyncHostResolver.android.kt` 把它還原成 `::ffff:a.b.c.d`，由位址規則整段拒絕。這一段只通過編譯，沒有在裝置上驗證（`DnsResolver` 的實際回傳型別依實作推論）。iOS 的 `getaddrinfo` 與桌面 JDK 一致：沒有保留類型，同列為限制（iOS 的 `getnameinfo` 對 mapped AAAA 回傳的文字形式未在真機驗證）。
- **偏離設計之處**：(a) `in_flight_rev` 不在 `afterCommit` 清除（見項目 1）；(b) 補掃遇到 in-flight 時整個停止並要求再來一輪，而不只是跳過「Live 但不在快照中」這一步（批次本身也會讀到落後的快照）；(c) 每批要找出自己的實體，是在標記鎖內對快照清單做一次線性過濾（沒有索引），鎖內的寫入量有上限，讀取是 O(快照大小)；(d) 補掃開始之後新增、且 observer 的標記遺失的實體，要等下一次完整補掃才會被找到；(e) Android 的 AAAA 還原沒有裝置驗證。
- 測試：`SyncV3Round25Test`（8 個）、`SyncV3Round24Test`（移除 1 個，由批次測試取代）。

### 9.31 第二十五輪審查（2026-12-07）

補掃經過三輪修補越來越複雜（游標、批次層級 in-flight 停止、再來一輪的旗標）。這一輪回到 HEAD `markEverythingDirty` 的形狀：分批寫入、批次不綁定 revision、種子值以種子時間寫入、結束時設 `initial_done=1`，只加最少的防護。

1. **補掃要求再次補掃時，舊的補掃要停**：`sync3_meta.rescan_gen` 是持久的世代號。`requestRescan()` 在同一個交易內把 `initial_done` 設為 0 並把世代加一；補掃開始時記下世代，每個批次交易和結束交易都先檢查世代，不符就整批不做（不寫入、不設 `initial_done`），補掃回報「停止」，下一輪從頭開始。沒有游標：重啟、世代改變一律從第一批重來（SeedMerge 是冪等的，重掃只是多讀一遍）。
   - 標記失敗時（observer 的 `beforeCommit` 丟例外）要求補掃的時機移到 `afterCommit`：先設旗標，快照發佈後才呼叫 `requestRescan()`，因此補掃讀到的一定是含該次編輯的快照。其他呼叫者（journal 損毀、replay 隔離）沒有這個問題，維持原樣。
2. **補掃停止的那一輪，不能用舊快照消耗新標記**：`SyncPromoter.promoteAll` 每個 chunk 交易的第一件事，檢查 `in_flight_rev > 已發佈的 revision`（以發佈中的當下快照為準，而不是週期開始時抓的快照，避免永遠趕不上）；成立就什麼都不消耗，丟 `RemapPendingException`，這一輪以 Deferred 結束（屏障重試）。`cycleBody` 在補掃回報停止時同樣丟出，不進入 promote。
3. **啟動順序**：`activateSession` 先 `installObserver()`（內含清理上一個行程留下的 journal 與 `in_flight_rev`），再 `ensureSeeded()`。補掃期間使用者的編輯因此由 observer 標記；補掃是對標記做合併，不覆蓋它們。
4. **進度保證**：favorites、章節、歷史、分類、設定各批次完全不看 in-flight（每筆各自合併，見 5）。只有「Live 意圖但不在快照中 → None」這一步（`reconcile()`）在 in-flight 時略過，並設 `repo_reconcile_pending`；後續沒有 in-flight 的週期（`ensureSeeded` 偵測到旗標）才補做。旗標存在期間 `pushRepositories` 直接回傳 0：還沒對帳的 Live 意圖不會被上傳，所以「已刪除但意圖仍是 Live」的倉庫不會在這個空檔外洩。
5. **SeedMerge 的規則**：沒有標記 → 以種子（含種子時間）寫入，與 HEAD 相同；既有的刪除標記但實體仍在快照 → 以 HLC 配出的時鐘復活（第二十三輪方式）；其餘既有標記一律保留（不再因為種子較新而取代）。**取捨**：保留既有 Live 標記時，標記的時鐘可能比實際編輯時間早，跨裝置衝突時可能輸給別的裝置；HEAD 的 REPLACE 加種子時間則相反，會把時鐘抬到補掃當下，可能壓過別的裝置較晚的真實編輯。這一輪選擇不抬高時鐘：補掃不是使用者的編輯，不該讓它在衝突中取得優勢。第二十二輪 t1/t2/t3 復活測試仍通過。

- **刪除的機制**：`seed_cursor` 及其查詢／清除函式與計畫的過濾；批次層級的 in-flight 停止和對應的「再來一輪」重試；SeedMerge「種子較新就取代」的分支（連同測試 `aSeedWithALaterTimeReplaces…`，改為 `aMarkThatIsThereStaysWhateverTheTimeOfTheSeed`）。
- **偏離設計之處**：(a) 重啟一律從頭補掃，不續掃；(b) `repo_reconcile_pending` 期間整個倉庫推送暫停（不只是該意圖），因為無法在不讀快照的情況下分辨哪些 Live 意圖是過期的；(c) 批次本身的 `largestBatch ≤ 200` 保證仍保留。
- 測試：`SyncV3Round25Test` 重寫（11 個）、`SyncV3Round23Test` 一個測試改為保留既有標記。

### 9.32 第二十六輪審查（2026-12-07）

> 第 2 點的「補掃時刷新 Live 意圖」已由 §9.33 取代（已刪除 `RepositoryIntents.refreshed`）；第 1 點中「補掃遇到 in-flight 就停止、下一輪從頭」改為 §9.33 的等待發布。

1. **補掃請求改成「發布前持久化」（與 HEAD 一致）**：observer 在 `beforeCommit` 內標記失敗時（且不是 journal 保留的情形，那種仍然拒絕發布），用另一個交易 `clocks.marking { store.requestRescan(next.revision); setMeta(META_ERROR) }` 一次寫入三樣：`initial_done=0`、`rescan_gen+1`、`in_flight_rev=next.revision`。這個交易失敗就讓例外往外丟，編輯不發布（HEAD 寫 `initial_done` 失敗時也是讓 mutation 失敗）。刪掉 `rescanAfterCommit` 記憶體旗標，以及 `afterCommit` 裡的 `requestRescan`（§9.31 第 1 點的做法：發布後才寫入，寫入失敗就遺失請求）。
   - 補掃讀快照的每個交易（含第一個交易、每個批次、`rest`、結束交易）在標記鎖內先檢查 `editInFlight`（`in_flight_rev` 大於已發布 revision）：成立就整個交易不做、不讀快照，補掃回報停止（已做的批次保留，只加不減），這一輪以 Deferred 結束，下一輪從頭開始。`in_flight_rev` 在編輯發布的當下自然失效（已發布 revision 追上它），所以不會長時間擋住進度；持續編輯下每次編輯只在「標記完到發布」這一小段時間擋住補掃。
   - 因此上一輪的 `repo_reconcile_pending` 旗標與 `pushRepositories` 的旗標檢查不再需要，已刪除：倉庫步驟就是第一個交易，要嘛在沒有 in-flight 的快照上完整做完，要嘛整個不做。
   - 重啟：`initial_done=0` 已經持久化，從頭補掃；`in_flight_rev` 由 `installObserver` 清除。若快照沒落盤，重啟後讀到的是舊快照，補掃結果仍然正確（它只依據當時讀到的快照）。
2. **補掃讓既有 Live 意圖的欄位跟上快照**：上傳讀的是意圖裡的欄位值（`RepoIntent.fields()`），不是快照，所以選擇「補掃時刷新意圖」而不是「上傳時從快照讀」（後者會繞過 `Forget`／`None` 的語意，且每次推送都要讀快照）。`intentAfterMarks` 在 seeding 且既有意圖為 `Live` 時呼叫 `RepositoryIntents.refreshed`：名稱或 `trustedPublishers` 與快照不同的欄位，改成快照的值並用 `clocks.nextClock()`（HLC）給該欄位新的時鐘；值相同的欄位、`wantClock`、`urlClock` 都不動；有欄位變動才清除拒絕狀態。既有的 `Forget` 與 `None` 一律不改。這一步在補掃的第一個交易內，快照一定含所有已標記的編輯。
- **偏離設計之處**：(a) 標記失敗的補掃請求寫入與 `META_ERROR` 同一個交易（失敗訊息也屬於「這次編輯失敗」的一部分）；(b) 補掃的批次現在會因 in-flight 而停止（§9.31 第 4 點的「批次完全不看 in-flight」被取代，依本輪要求），代價是持續編輯下補掃可能要多輪；上限仍是每批 200；(c) 刷新時鐘用 HLC 的下一個時鐘，不是編輯當時的時間（補掃不知道改名的真實時間），跨裝置衝突時這個欄位會以補掃當下的時間參與比較。
- 測試：`SyncV3Round25Test`（標記失敗請求寫入成功、請求也寫入失敗不發布、in-flight 時補掃不讀快照、套件庫改名與發布者變更、None／Forget 不動）。

### 9.33 第二十七輪審查（2026-12-07）

> 第 2、3 點中的 `repo_replay`（標記失敗時保存意圖變更、補掃套用）已由 §9.34 取代並刪除；第 1 點（in-flight 時等發布）仍有效。

1. **in-flight 時等發布，不從頭重來**：補掃的每個交易把「世代變更」和「in-flight」分開處理。
   - 世代變更：停止，這一輪結束，下一輪從頭開始（不變）。
   - in-flight（`in_flight_rev` 大於已發布 revision）：交易回滾、標記鎖釋放（等待時什麼都沒持有），用 `repository.snapshot` 對 `revision >= in_flight_rev` 做 suspend 等待，上限 `publishTimeoutMillis`（預設 5 秒），然後重試同一個步驟：記憶體中的掃描計畫（ID 清單和批次位置）保留，重試時重新讀取快照。逾時（只會在發布本身卡住時發生）才讓本輪 Deferred，下一輪從頭。
   - 因此每一批都伴隨一次編輯時，補掃在同一輪內完成，沒有任何批次做兩次。`LibraryRescan.run`、`SyncDirtyTracker.ensureSeeded` 改為 suspend。
2. **刪除「補掃時依快照刷新 Live 意圖」**（§9.32 第 2 點）：快照裡的舊名稱可能是遠端改名尚未套用到本機套件庫的結果，把它當成本機編輯會把舊名以新時鐘送回。`RepositoryIntents.refreshed` 與 `intentAfterMarks` 的對應分支已刪除；補掃的 seeding 對既有意圖不再動任何欄位（Forget、None、Live 一律保留）。
3. **標記失敗時改為保存這次編輯本來要寫的意圖變更（`repo_replay`）**：`beforeCommit` 的備援交易（`clocks.marking`）除了 `requestRescan(next.revision)`，還把依 prev→next 算出的 repoMarks（時鐘為空）、受影響的套件庫與已不在的 URL，以 `RemapJournal` 的編碼存進 meta `repo_replay`；多次失敗依序追加。計算本身失敗（例如 diff 丟例外）就讓例外往外丟、不發布，與寫入失敗的處理一致。補掃的第一個交易（沒有 in-flight 時）先套用 `repo_replay` 再清除，套用方式與 journal 的 `applyEntries` 相同（共用 `applyRepositoryPart`）：marks 以 HLC 時鐘蓋章，重新加入會把 Forget 改成 Live 並清除 scope，刪除會把 Live 改成 None。套用時的套件庫以補掃讀到的當下快照為準：之後已不在的倉庫找不到對象，不會被套用；欄位值取當下快照的值，因此後來的改名不會被前一次的失敗編輯蓋過。
   - 這也解決審查第 3 項（P3，HEAD 既有）：重新加入時標記失敗，Forget 不再被保留，而是由 replay 改為 Live，不會送出 tombstone。
   - 補掃以外的路徑沒有改動。
- **偏離設計之處**：(a) replay 套用時使用當下快照的套件庫（不是失敗當時的 next），原因如上，是為了避免兩次失敗編輯互相覆蓋；(b) 若失敗發生在標記交易已提交之後（例如 `afterMarksStored` 之後），意圖已被寫過一次，replay 會再套用一次（結果相同，欄位時鐘較新）；(c) replay 的 `RemapJournal` 解碼若有損毀的區塊，該區塊被略過（與 journal 一致），這時那次編輯的意圖變更要等使用者下一次編輯；(d) 等待上限是 5 秒，只用於「發布卡住」，不影響正常進度。
- 測試：`SyncV3Round25Test`（每批伴隨編輯同一輪完成、發布不來時本輪結束且下一輪從頭、套件庫改名與發布者變更、遠端改名不被送回、重新加入保留 Live 且無 tombstone、多次失敗依序套用）。

### 9.34 第二十八輪審查（2026-12-07）

`repo_replay` 的五項問題（Forget 被蓋回、刪除錯誤套用、舊 replay 蓋掉較新的時鐘、備援交易要跑 SyncDiff 與作品查詢而可能自己失敗、帳號無紀錄的改名送不出去）都來自同一個機制本身，整個移除，回到 HEAD 的做法。

- **備援交易**：`beforeCommit` 標記失敗時只寫 `requestRescan(next.revision)`（`initial_done=0`、`rescan_gen+1`、`in_flight_rev`）和 `META_ERROR`，不再跑 `SyncDiff` 或任何作品查詢，因此備援本身不會因為查詢失敗而讓本機編輯無法發布（與 HEAD 一致：編輯照常發布）。已刪除：`repo_replay` 的編碼、套用、清除、`META_REPO_REPLAY`，以及相關測試。`applyRepositoryPart` 保留，因為 journal 的 `applyEntries` 仍用它。
- **補掃處理套件庫意圖**（HEAD：低時鐘種子標記，promoter 從快照讀值，帳號已有較新欄位時鐘就不覆蓋）：
  - 快照有、意圖為 None 或沒有意圖：建立 Live（不變）。
  - 意圖為 Live 且帳號鏡像沒有該 URL 的紀錄（從未上傳成功）：`RepositoryIntents.unuploaded` 從快照刷新名稱與 `trustedPublishers`，欄位時鐘取「既有時鐘」與「種子低時鐘」較大者，不抬高；帳號沒有紀錄就不會有時鐘衝突，快照的值會被送出。
  - 意圖為 Live 且帳號鏡像已有紀錄：不動（遠端改名尚未套用到本機時，不會把舊名當本機編輯送回）。
  - 意圖為 Forget：不動。
  - 「Live 但不在快照 → None」不變。
- **HEAD 既有的已接受限制**：從帳號移除（Forget）後重新加入，若這次編輯的標記失敗，Forget 會被保留（要等使用者下一次操作，或補掃之後該倉庫仍在快照但意圖為 Forget，補掃不改 Forget）。這是 HEAD 既有行為，上一輪審查已判定為 HEAD 既有，不在這個重做中處理。
- **偏離設計之處**：(a) 判斷「帳號鏡像沒有紀錄」用 `loadRecord(REPOSITORY, url)`，鏡像尚未完整下載時也會成立，此時刷新的值同樣由後續的欄位時鐘比較決定，不會覆蓋較新的欄位；(b) 欄位時鐘取較大者而不是抬高，因此帳號稍後出現同一 URL 的紀錄時，時鐘較高的一方勝出，與 HEAD 相同。
- 測試：`SyncV3Round25Test`（未上傳的改名標記失敗後送出新名、帳號已有紀錄時遠端改名不被送回、Forget 不動、備援交易在作品與標記寫入都失敗時本機編輯仍發布並要求補掃；in-flight 等待相關測試保留）。

### 9.35 第三十輪審查（2026-12-07）

- **問題**：`SyncV3Service.create` 與建構子的 `repositoriesSyncable`（「這些套件庫是否已固定發行者」）有預設值 `{ it }`，也就是全部放行。任何沒傳這個參數的呼叫端，都會讓未簽章、未固定發行者的 https 公網套件庫進入上傳。
- **修正**：兩處都移除預設值，改成必填參數（不選「預設全拒」，因為必填能讓漏傳在編譯時就被發現）。唯一的正式呼叫端 `ShinsouComposition` 本來就傳 `plugins::syncableRepositories`；測試用的 `TestDevice` 一律明確傳入（未指定時由 `repositorySyncable` 推出，預設 `{ true }`，原測試意圖不變）。
- **其他路徑**：`SyncV3Service` 只有一個建構子與 `create` 一個工廠；`RepositoriesLeaving` 的同名參數本來就是必填；沒有其他帶「預設已固定」的建構路徑。
- **測試**：新增 `SyncV3Round25Test.anHttpsPublicRepositoryWhosePublisherIsNotPinnedIsNotUploaded`（`repositoriesSyncable = { emptySet() }`，兩輪週期後帳號沒有任何套件庫紀錄）。`SyncV3RepositorySettingTest` 中 `repositorySyncable = { false }` 的測試只涵蓋「較早版本上傳的紀錄不被刪」，不等價。

### 9.36 與 ADR-0015 盲化模式合併後的墓碑（2026-12-08）

盲化帳號的 REPOSITORY 墓碑**保留** `ident`，不帶其他欄位，即使網址已不再通過閘門。

- **理由**：墓碑只在帳號鏡像顯示帳號持有存活紀錄時送出（I5），所以伺服器早就以同一把帳號金鑰保存這個網址的密文，重新封裝不會讓新的資訊離開裝置。
- **為什麼不能拿掉**：沒有 `ident` 的盲化墓碑，只有曾鏡像過該紀錄的裝置能反推。加密模式轉換時，沒鏡像過的裝置會依 D7 省略它，另一台離線裝置較舊的加入意圖就能讓已移除的套件庫復活（合併審查第五輪）。
- **不變**：明文網址永遠不會出現在 body；未加密與標準模式仍是只有 `deleted=true` 的墓碑。
