package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.SynchronousLock
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.concurrent.withLock
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 帳號的加密狀態還沒確定（[E2eeState.Unknown]：轉換結果待確認、讀不懂的回應），或剛讀取失敗（[E2eeManager.needsRecheck]）時，
 * 同步是暫停的，而沒有任何事件會再叫醒它（沒有編輯、沒有前景切換）。這裡在**同一個登入**之內以指數退避
 * （5 秒起、上限 5 分鐘）重新讀取，直到狀態確定、登入換了、登出或被 [stop]。可取消；等待用 [wait]（測試可換成虛擬時間）。
 */
internal class E2eeRecheck(
    private val scope: CoroutineScope,
    private val e2ee: E2eeManager,
    private val tokens: SyncSessionTokens,
    private val signedIn: () -> Boolean,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private val lock = SynchronousLock()
    private var watcher: Job? = null
    private var retry: Job? = null

    /** 狀態變成 Unknown 就開始重試；只啟動一次。 */
    fun watch(): Unit = lock.withLock {
        if (watcher?.isActive != true) watcher = scope.launch { e2ee.state.collect { if (it == E2eeState.Unknown) schedule() } }
    }

    /** 安排重試（已在重試就什麼都不做）。 */
    fun schedule(): Unit = lock.withLock {
        if (retry?.isActive == true || !signedIn()) return@withLock
        val generation = tokens.currentGeneration
        retry = scope.launch {
            var next = FIRST_MILLIS
            while (signedIn() && tokens.currentGeneration == generation && e2ee.needsRecheck) {
                wait(next)
                if (tokens.currentGeneration != generation) break
                runCatchingCancellable { e2ee.refresh() }
                next = (next * 2).coerceAtMost(MAX_MILLIS)
            }
        }
    }

    fun stop(): Unit = lock.withLock {
        watcher?.cancel()
        retry?.cancel()
    }

    private companion object {
        const val FIRST_MILLIS = 5_000L
        const val MAX_MILLIS = 5 * 60_000L
    }
}
