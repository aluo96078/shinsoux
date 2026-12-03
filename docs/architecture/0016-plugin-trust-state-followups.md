# 0016 套件信任狀態：已知殘留與後續設計

狀態：提議（2026-11-29）

## 背景

套件庫改為發佈者固定（publisher-pinned）後，信任狀態分散在多個本機紀錄：

- 發佈者紀錄、金鑰歸屬對應、輪替日誌（`PendingPublisherRotation`）
- 撤回存檔（`StoredPublisherRevocations`，basis + provisional）
- 各 scope 的文件 watermark 與其清單
- artifact 防降級 watermark、事件授權、執行層級重評帳本

經過八、九輪審查，每一輪的修正都會新增中間狀態，又帶出新的交錯情境。以下列出目前刻意保留的殘留問題，並提出收斂方向。

## 已知殘留

1. **舊版遷移不拒絕過時的章節快照**（第九輪 #5）
   - `ShinsouRepository.replaceMangaWithChapters` 只驗證「要移除的」與「要保留的」章節都屬於該作品，且兩者不重疊。它不要求作品目前的章節集合等於計畫裡的集合；`rebindLibraryTitle` 則會要求。
   - 同一個 `RepositoryPluginCoordinator` 內，`mutationMutex` 已擋住併發的 `refreshManga`。只有在旁路直接寫入 `ShinsouRepository`（例如備份或同步）時，才可能留下一筆舊來源的孤兒章節。
   - 現有 `ShinsouRepositoryRebindTest` 刻意保留未列入參數的既有章節。若要改成嚴格模式，需要同步調整這支測試。
2. **v2 遷移的最後一段時間窗**（第八輪 #7）
   - 從鎖內最後一次核對 `requireSameTargetRuntime`，到 `rebindLibraryTitle` 寫入之間，背景信任同步仍可能重新載入 runtime。
   - 背景重新載入不經過 `operationMutex`，原因是它在 publisherLock 內執行。若改成經過 `operationMutex`，會與預先安裝的 `operationMutex → publisherLock` 順序形成死結。
   - 要補上這個時間窗，需要在 runtime 替換時遞增一個世代計數，並在寫入的同一個交易內核對它。
3. **輪替可能永久未決**
   - 輪替日誌寫入後，只有原本的輪替文件或新金鑰簽的文件能補完。
   - 如果發佈者撤下了原輪替文件，又不提供新金鑰簽的輪替文件，這個發佈者的索引、安裝與撤回就會一直停在未決。這是失敗即關閉（fail-closed）的取捨。
4. **`canonicalBaseUrl` 不把 host 轉成小寫**
   - `https://Repo.Example` 和 `https://repo.example` 是兩個不同的信任鍵。
   - 改變規範形式會影響已存的對應鍵，需要搭配遷移一起處理。
5. **watermark 清單有上限**
   - 每個 scope 最多 4096 筆、1 MiB。超過上限的 watermark 照常寫入，只是不列入清單，所以移除再加回套件庫時，無法清理這些項目裡無法解碼的部分。

6. **上傳前重新判定之後，仍有極小的時間窗**
   - 每輪同步在開始時判定一次「能不能同步」，上傳時每一批送出前再判定一次，只送出兩次都允許的套件庫。
   - 如果發佈者固定剛好在某一批的判定和送出請求之間被解除，這一批仍會送出。要完全消除，需要讓信任變更和上傳共用同一把鎖或版本號（見「後續方向」）。

先前列為第 6 到 8 項的殘留（大寫 scheme 的建議比對、上傳批次先取 500 筆再篩、首次下載前的「從帳號移除」）已在 2026-12-03 修正，各有對應測試。

## 後續方向

把信任狀態改成**單一交易的存檔**：每個發佈者一筆紀錄，把金鑰、日誌、撤回與文件 watermark 一次讀出、一次寫入。

- 這樣可以消除「日誌已寫、對應未寫」「清單已寫、watermark 未寫」這一類部分寫入的狀態。
- 第 2 項的世代計數也可以放進同一個交易。

在這個設計完成之前，不再為上述殘留逐項加入新的中間狀態。
