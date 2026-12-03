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
| I2 | 不可同步的網址（非 https、未固定、固定讀取失敗）若出現在 body，只能是「只有 `deleted=true`、沒有任何欄位」的墓碑，而且組裝當下帳號鏡像顯示帳號持有**存活**紀錄。 |
| I3 | 固定狀態永遠不寫進同步資料表，也不會刪除或改寫使用者意圖。解除固定只影響「這一次送不送」。 |
| I4 | 送出存活紀錄時一定是**整筆**：`deleted=false` 加上 `url`、`name`、`trustedPublishers` 三個欄位與各自的時鐘。不會只送單一欄位。 |
| I5 | 移除只在帳號鏡像為存活時送出。鏡像是墓碑或不存在時，什麼都不送。判定「帳號是否持有」不需要額外的完整下載。 |
| I6 | 使用者意圖（加入、改名、換指紋、從帳號移除）只會被更新的使用者意圖，或帳號上時鐘更新的值（LWW）取代。不會因為網路失敗、resync 或固定變動而被丟棄。 |
| I7 | 「待同步數量」與發送用的是同一個純函式。依定義永遠送不出的項目（例如 http 的存活意圖）不計入。 |
| I8 | 帳號鏡像至少完成過一次完整下載之前，不送任何 REPOSITORY 紀錄。 |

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
- **`mirrorComplete`**：新增 meta `repo_mirror_complete=1`，由任何一次成功的完整下載設定（首次登入、resync、遷移後的重建），登出時清除。在它成立前不送 REPOSITORY（I8）。
- **410 resync**：重建鏡像，刪掉沒看到的 REPOSITORY 列（不論 kind 是否啟用，因為鏡像只是帳號副本）。意圖不動。`removed_floor` 早在 ingest 時就記下了，鏡像被刪掉後仍然阻擋過時的存活意圖。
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
- `reseedingRevives…`：`SEEDED_KINDS` 升版時，對本機套件庫重寫 `want_clock` 為新時鐘（明確的復活政策）。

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
4. 刪除 meta `repair_pull`，並清除 `repo_mirror_complete`。下一次下載改成完整下載，用來重建鏡像（一次性；重建前依 I8 不送）。
5. 設 `repo_intent_version=1`。

舊版（HEAD）裝置的資料只會有步驟 1、3 的形狀。步驟 2、4 只影響跑過工作區版本的開發機與測試 DB，成本很低，所以一併處理。

### 6.3 時鐘重設

`SyncClockKeeper.rebaseClockIfAhead` 要把意圖列中高於目標的時鐘（`want_clock`、三個欄位時鐘）一併重設為新時鐘。鏡像時鐘一定 ≤ floor ≤ 目標，所以重設後的比較結果不變。

---

## 7. 實作分階段

### 階段 0：處置工作區（建議：部分回退到 HEAD 再重做，不在修補之上重構）

理由：sync 端的修補都是在建立第 1.2 節所說的中間持久判定。新模型的第一步就是把它們全部移除，在上面重構等於先拆後蓋，而且容易留下半套的舊機制。外掛端與組合端的修改是獨立的信任修正，應保留。

- **保留**：`feature-plugin/**`（含新測試檔）、`ShinsouComposition.kt`、`PluginSubsystem.isRepositorySyncable`、`isSyncableRepositoryUrl` 與大寫 scheme、`SyncStatePublisher` 的 https 過濾、`SyncV3Service` 建構子的 `repositorySyncable` 參數、`FakeSyncServer` 的新 hook、`TestFileSqliteDriver`、`SyncTestSupport` 的參數、`SyncV3RepositorySettingTest` 的情境（當成規格，見下方分類）。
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
- 外掛端：`isRepositorySyncable` 維持只取 publisher store 的短鎖。可選擇新增批次版 `syncableRepositories(urls)`。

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
- **一次性完整下載重建**：遷移後的第一輪會多一次完整下載（全部 kind）。成本可接受。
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
