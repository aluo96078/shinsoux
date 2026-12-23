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
    private var retry: Retry? = null

    /** 一個登入（[generation]）的重試；[retry] 是它時還在進行，之後的 [schedule] 由它負責。 */
    private class Retry(val generation: Long) {
        var job: Job? = null
    }

    /**
     * 狀態變成 Unknown 就開始重試；只啟動一次。現在就需要的直接安排，不等通知：之後的登入再呼叫時狀態可能一直是 Unknown（沒有變化就不會通知），
     * 啟動時狀態也可能在開始觀察之前就還原成已知、但仍要重讀的。
     */
    fun watch() {
        lock.withLock {
            if (watcher?.isActive != true) watcher = scope.launch { e2ee.state.collect { if (it == E2eeState.Unknown) schedule() } }
        }
        if (e2ee.needsRecheck) schedule()
    }

    /** 安排重試（這個登入已在重試就什麼都不做；先前登入留下的由這次的取代）。 */
    fun schedule(): Unit = lock.withLock {
        val generation = tokens.currentGeneration
        if (!signedIn() || retry?.takeIf { it.job?.isActive == true }?.generation == generation) return@withLock
        retry?.job?.cancel()
        val next = Retry(generation)
        retry = next
        next.job = scope.launch { run(next) }
    }

    private suspend fun run(own: Retry) {
        var next = FIRST_MILLIS
        while (goesOn(own)) {
            wait(next)
            // Another read (the one a sign-in makes, a sync) may have decided it during the wait.
            if (!goesOn(own)) break
            runCatchingCancellable { e2ee.refresh() }
            next = (next * 2).coerceAtMost(MAX_MILLIS)
        }
    }

    /**
     * 還需要重試嗎。「不需要」和 [schedule] 在同一個鎖內決定：在這之前要求的，這裡看得到新的狀態而繼續；在這之後的，[retry] 已清空而另起一個。
     */
    private fun goesOn(own: Retry): Boolean = lock.withLock {
        val needed = retry === own && signedIn() && tokens.currentGeneration == own.generation && e2ee.needsRecheck
        if (!needed && retry === own) retry = null
        needed
    }

    fun stop(): Unit = lock.withLock {
        watcher?.cancel()
        retry?.job?.cancel()
        retry = null
    }

    private companion object {
        const val FIRST_MILLIS = 5_000L
        const val MAX_MILLIS = 5 * 60_000L
    }
}
