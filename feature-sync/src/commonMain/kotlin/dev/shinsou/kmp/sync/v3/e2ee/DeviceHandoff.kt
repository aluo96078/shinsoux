package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.Base64Url
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.crypto.e2ee.HandoffTranscript
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncBinding
import dev.shinsou.kmp.sync.v3.SyncSessionTokens
import dev.shinsou.kmp.sync.v3.SyncV3Context
import dev.shinsou.kmp.sync.v3.WireHandoffRespond
import dev.shinsou.kmp.sync.v3.WireHandoffReveal
import dev.shinsou.kmp.sync.v3.WireHandoffState
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 轉移中止的原因：對方（或伺服器）的資料和先前看到的不符。 */
public enum class E2eeHandoffAbort {
    /** 內容和第一次看到的不同、承諾不符、步驟重複或亂序，或解不開、驗證不過送來的金鑰。 */
    Mismatch,

    /** 帳號的 epoch（或解鎖狀態）在轉移期間改變了。 */
    AccountChanged,
}

/** 轉移目前的狀況；除了 [Waiting]、[Compare]、[Confirmed] 以外都是結束，金鑰已清除。 */
public sealed interface E2eeHandoffStatus {
    /** 等對方的下一步。 */
    public data object Waiting : E2eeHandoffStatus

    /** 顯示 [sas]，請使用者按「數字一致」或「不一致」。 */
    public data class Compare(val sas: String) : E2eeHandoffStatus

    /** 新裝置：使用者已在這裡確認，等舊裝置確認後送出金鑰。 */
    public data class Confirmed(val sas: String) : E2eeHandoffStatus

    /** 新裝置：收到並驗證了 AMK，已解鎖。 */
    public data object Unlocked : E2eeHandoffStatus

    /** 舊裝置：已把金鑰送出。 */
    public data object Delivered : E2eeHandoffStatus
    public data object Expired : E2eeHandoffStatus

    /** 任一方取消，或這次登入已經結束。 */
    public data object Cancelled : E2eeHandoffStatus
    public data class Aborted(val reason: E2eeHandoffAbort) : E2eeHandoffStatus
}

/** 舊裝置看到、還沒有裝置回應的請求。 */
public data class E2eeHandoffOffer(
    val id: String,
    val deviceName: String,
    /** 新裝置的承諾；回應時固定下來，之後伺服器給別的值就中止。 */
    internal val commitment: String,
    val createdAt: String?,
    val expiresAt: String?,
)

/**
 * 一次裝置轉移在這一端的狀態（ADR-0015 §5.4）。私鑰、亂數與看過的值只在記憶體；結束（成功、失敗、取消、到期、
 * 畫面關閉、登出或換帳號）就清掉。
 */
@Suppress("LongParameterList") // What one end holds of a transfer, fixed when it begins.
public class E2eeHandoffSession internal constructor(
    public val id: String,
    internal val binding: SyncBinding,
    internal val keys: SodiumKeyPair,
    internal val nonce: ByteArray,
    /** 新裝置自己送出的承諾，或舊裝置回應時看到的那一個。 */
    internal val commitment: String,
    /** 舊裝置回應時的 epoch；null 代表這一端是新裝置。 */
    internal val respondedEpoch: Long?,
    internal val deadline: Long,
) {
    internal val isNewDevice: Boolean get() = respondedEpoch == null

    private val mutex = Mutex()

    @Volatile private var closed = false

    /** 由到期排程關閉（結果是 [E2eeHandoffStatus.Expired]，不是取消）。 */
    @Volatile private var expired = false

    /** 舊裝置：`/respond` 的結果不明（回應遺失），下一次查詢要核對伺服器登記的正是這一份。 */
    @Volatile internal var respondUnconfirmed = false

    /** 已結束時的結果。 */
    internal var end: E2eeHandoffStatus? = null

    /** 第一次看到的對方資料：`(publicKey, nonce, epoch)`。 */
    internal var responder: Triple<String, String, Long>? = null
    internal var reveal: Pair<String, String>? = null
    internal var sealed: String? = null
    internal var transcript: ByteArray? = null
    internal var revealAttempted = false
    internal var revealSent = false
    internal var confirmed = false

    /** 這一端送出過金鑰（回應可能遺失）。 */
    internal var deliverAttempted = false

    internal val sas: String? get() = transcript?.let(E2ee::handoffSas)

    /** 放棄這次轉移在本機的部分：清掉一次性金鑰。可重複呼叫；有步驟正在進行時，由它結束時清。 */
    public fun close() {
        closed = true
        wipeIfClosed()
    }

    /** 期限到了：同 [close]，之後的步驟回 [E2eeHandoffStatus.Expired]。 */
    internal fun expire() {
        expired = true
        close()
    }

    private fun wipeIfClosed() {
        if (!closed || !mutex.tryLock()) return
        try {
            wipe()
        } finally {
            mutex.unlock()
        }
    }

    private fun wipe() {
        SodiumPrimitives.destroy(keys.privateKey)
        SodiumPrimitives.destroy(nonce)
        transcript?.let(SodiumPrimitives::destroy)
        transcript = null
        sealed = null
    }

    /** 在這個 session 的鎖內做一步；已結束就回傳結果，金鑰不再被使用。 */
    internal suspend fun step(block: suspend () -> E2eeHandoffStatus): E2eeHandoffStatus = try {
        mutex.withLock {
            end ?: when {
                expired -> E2eeHandoffStatus.Expired
                closed -> E2eeHandoffStatus.Cancelled
                else -> block()
            }
        }
    } finally {
        wipeIfClosed()
    }

    internal val isClosed: Boolean get() = closed

    /** 記下結果並清掉金鑰（只在 [step] 之內）。 */
    internal fun finish(status: E2eeHandoffStatus): E2eeHandoffStatus {
        end = status
        closed = true
        return status
    }
}

/** 裝置轉移需要 [E2eeManager] 做的事；都在同步週期鎖內呼叫。 */
internal class HandoffLinks(
    val refresh: suspend () -> E2eeState,
    val adopt: suspend (amk: ByteArray) -> Unit,
)

/** 裝置轉移 v2（先承諾、後揭露，e2ee.md §8、§10.6）兩端的狀態機。伺服器只是轉送者，它給的任何值都不被信任。 */
internal class DeviceHandoffs(
    private val context: SyncV3Context,
    private val tokens: SyncSessionTokens,
    private val hooks: E2eeHooks,
    private val links: HandoffLinks,
    /** 到期排程的等待（測試換成虛擬時間）。 */
    private val wait: suspend (Long) -> Unit,
) {
    private val api = context.api
    private val runtime = context.e2ee

    /** 還可能握著金鑰的 session；只在同步週期鎖內改（登入、登出也在鎖內）。 */
    private var live: List<E2eeHandoffSession> = emptyList()

    /** 登出或換帳號：清掉所有 session。 */
    fun closeAll() {
        live.forEach(E2eeHandoffSession::close)
        live = emptyList()
    }

    /** 新裝置：建立請求，只送承諾。 */
    suspend fun request(): E2eeHandoffSession = handingOver { made ->
        SodiumPrimitives.initialize()
        val binding = hooks.withCycleLock { SyncBinding.capture(context, tokens) }
        val keys = E2ee.newDeviceKeyPair()
        val rn = SodiumPrimitives.randomBytes(E2ee.KEY_BYTES)
        var handedOver = false
        try {
            val commitment = E2ee.handoffCommitment(binding.userId, keys.publicKey, rn)
            val deadline = context.monotonicMillis() + LIFETIME_MILLIS
            val created = tokens.withSession(binding) { url, token -> api.createHandoff(url, token, commitment) }
            val session = E2eeHandoffSession(created.id, binding, keys, rn, commitment, null, deadline)
            made(session)
            handedOver = true
            register(session)
            session
        } finally {
            if (!handedOver) {
                SodiumPrimitives.destroy(keys.privateKey)
                SodiumPrimitives.destroy(rn)
            }
        }
    }

    /**
     * 建立 session 並交給呼叫端。沒交出去（協程取消、換了登入…）時，[block] 回報過的 session 立刻放棄：清掉金鑰、讓伺服器作廢請求。
     * 之後的到期由 [watch] 保證。
     */
    private suspend fun handingOver(block: suspend (made: (E2eeHandoffSession) -> Unit) -> E2eeHandoffSession): E2eeHandoffSession {
        var session: E2eeHandoffSession? = null
        var delivered = false
        try {
            return block { session = it }.also { delivered = true }
        } finally {
            if (!delivered) session?.let(::abandon)
        }
    }

    /** 期限一到就清掉金鑰，不靠任何人再呼叫 [check]。 */
    private fun watch(session: E2eeHandoffSession) = hooks.launchDetached {
        while (!session.isClosed) {
            val left = session.deadline - context.monotonicMillis()
            if (left <= 0) session.expire() else wait(left)
        }
    }

    /** 舊裝置：列出還沒有人回應的請求。 */
    suspend fun pending(): List<E2eeHandoffOffer> = tokens.withSession { url, token -> api.listHandoffs(url, token) }
        .filter { it.status == STATUS_PENDING }
        .map { E2eeHandoffOffer(it.id, it.deviceName, it.commitment, it.createdAt?.content, it.expiresAt?.content) }

    /** 舊裝置：使用者選了 [offer]，送出一次性公鑰與亂數。 */
    suspend fun respond(offer: E2eeHandoffOffer): E2eeHandoffSession = handingOver { made ->
        SodiumPrimitives.initialize()
        hooks.withCycleLock {
            val state = links.refresh()
            val unlocked = state as? E2eeState.Unlocked ?: throw E2eeStateException(state, "Handing the key over needs an unlocked account")
            val binding = SyncBinding.capture(context, tokens)
            val session = E2eeHandoffSession(
                offer.id, binding, E2ee.newDeviceKeyPair(), SodiumPrimitives.randomBytes(E2ee.KEY_BYTES),
                offer.commitment, unlocked.epoch, context.monotonicMillis() + remainingMillis(offer),
            )
            sendResponse(session, unlocked.epoch)
            made(session)
            live = live.filterNot { it.isClosed } + session
            watch(session)
            session
        }
    }

    /**
     * 送出回應。明確被拒（4xx）就清掉並往外丟；結果不明（網路、5xx、讀不懂的回應）時保留 session，下一次 [check] 核對伺服器登記的是不是這一份。
     * 途中被取消：清掉金鑰並讓伺服器作廢請求（它可能已經收到）。
     */
    private suspend fun sendResponse(session: E2eeHandoffSession, epoch: Long) {
        val response = WireHandoffRespond(Base64Url.encode(session.keys.publicKey), Base64Url.encode(session.nonce), epoch)
        var keep = false
        var refused = false
        try {
            tokens.withSession(session.binding) { url, token -> api.respondHandoff(url, token, session.id, response) }
            keep = true
        } catch (error: SyncApiException) {
            refused = error.status in HTTP_CLIENT_ERRORS && error.status != HTTP_REQUEST_TIMEOUT
            if (refused) throw error
            session.respondUnconfirmed = true
            keep = true
        } finally {
            if (!keep) {
                session.close()
                if (!refused) hooks.launchDetached { discard(session) }
            }
        }
    }

    /** 這個請求在伺服器上還剩多久；伺服器沒給、是負值或超過總時效（時鐘不準或不可信）時用總時效。 */
    private fun remainingMillis(offer: E2eeHandoffOffer): Long {
        val left = offer.expiresAt?.toLongOrNull()?.let { it - context.nowMillis() }
        return left?.takeIf { it in 1..LIFETIME_MILLIS } ?: LIFETIME_MILLIS
    }

    private suspend fun register(session: E2eeHandoffSession) {
        hooks.withCycleLock {
            // The sign-in can have changed while the request was on its way: that session holds nothing for this one.
            if (!session.binding.isCurrent(context, tokens)) {
                throw SyncApiException(HTTP_UNAUTHORIZED, "unauthorized", "The sign-in changed during the request")
            }
            live = live.filterNot { it.isClosed } + session
            watch(session)
        }
    }

    /** 問一次信箱並往前走一步。網路錯誤往外丟（session 保留，下次再問）。 */
    suspend fun check(session: E2eeHandoffSession): E2eeHandoffStatus = session.step { advance(session) }

    /** 使用者按了「數字一致」。還沒顯示過 SAS 時什麼都不做。 */
    suspend fun confirm(session: E2eeHandoffSession): E2eeHandoffStatus = session.step {
        // Digits that were not there before this call were never shown: they are returned to be compared, not confirmed.
        val shown = session.transcript != null
        val status = advance(session)
        if (!shown) return@step status
        if (status !is E2eeHandoffStatus.Compare && status !is E2eeHandoffStatus.Confirmed) return@step status
        session.confirmed = true
        if (session.isNewDevice) adoptIfDelivered(session) else deliver(session)
    }

    /** 使用者按了「不一致」或取消：清掉金鑰並讓伺服器作廢請求。 */
    suspend fun cancel(session: E2eeHandoffSession) {
        val ended = session.end
        session.close()
        if (ended == null) discard(session)
    }

    /**
     * 畫面關掉：清掉金鑰。已經（或可能已經）送出金鑰的舊裝置不刪請求，新裝置還要讀它。
     */
    fun abandon(session: E2eeHandoffSession) {
        val delete = session.end == null && !session.deliverAttempted
        session.close()
        if (delete) hooks.launchDetached { discard(session) }
    }

    /** `DELETE`，盡力而為：到期、已取消或登入已換都算完成。 */
    private suspend fun discard(session: E2eeHandoffSession) {
        runCatchingCancellable { tokens.withSession(session.binding) { url, token -> api.cancelHandoff(url, token, session.id) } }
    }

    @Suppress("ReturnCount") // An ended sign-in, the deadline and a missing mailbox each end the transfer first.
    private suspend fun advance(session: E2eeHandoffSession): E2eeHandoffStatus {
        if (!session.binding.isCurrent(context, tokens)) return session.finish(E2eeHandoffStatus.Cancelled)
        if (context.monotonicMillis() >= session.deadline) return session.finish(E2eeHandoffStatus.Expired)
        val state = try {
            tokens.withSession(session.binding) { url, token -> api.getHandoff(url, token, session.id) }
        } catch (error: SyncApiException) {
            if (error.status != HTTP_NOT_FOUND) throw error
            // A response whose outcome is unknown and that the server has no trace of: cancelled, so the new device does not keep waiting.
            return if (session.respondUnconfirmed) cancelUnconfirmed(session) else session.finish(E2eeHandoffStatus.Expired)
        }
        return when {
            state.status == "expired" -> session.finish(E2eeHandoffStatus.Expired)
            state.status == "cancelled" -> session.finish(E2eeHandoffStatus.Cancelled)
            state.commitment != session.commitment -> abort(session)
            session.isNewDevice -> advanceNew(session, state)
            else -> advanceOld(session, state)
        }
    }

    private suspend fun cancelUnconfirmed(session: E2eeHandoffSession): E2eeHandoffStatus {
        val status = session.finish(E2eeHandoffStatus.Cancelled)
        discard(session)
        return status
    }

    private suspend fun abort(session: E2eeHandoffSession, reason: E2eeHandoffAbort = E2eeHandoffAbort.Mismatch): E2eeHandoffStatus {
        val status = session.finish(E2eeHandoffStatus.Aborted(reason))
        discard(session)
        return status
    }

    /** 新裝置。 */
    @Suppress("ReturnCount") // Each value is checked in turn; the first that is not what was seen before ends the transfer.
    private suspend fun advanceNew(session: E2eeHandoffSession, state: WireHandoffState): E2eeHandoffStatus {
        if (state.responder == null) {
            val untouched = session.responder == null && state.status == STATUS_PENDING
            return if (untouched && state.reveal == null && state.sealed == null) E2eeHandoffStatus.Waiting else abort(session)
        }
        if (!fixResponder(session, state)) return abort(session)
        when (reveal(session, state)) {
            RevealStep.Refused -> return abort(session)
            RevealStep.NotYet -> return E2eeHandoffStatus.Waiting
            RevealStep.Done -> Unit
        }
        if (!fixTranscriptOfNew(session) || !fixSealed(session, state.sealed)) return abort(session)
        val sas = session.sas ?: return abort(session)
        return if (session.confirmed) adoptIfDelivered(session) else E2eeHandoffStatus.Compare(sas)
    }

    /** 記住第一次看到的回應；false：格式不對，或和記住的不同。 */
    private fun fixResponder(session: E2eeHandoffSession, state: WireHandoffState): Boolean {
        val responder = state.responder?.let { Triple(it.publicKey, it.nonce, it.epoch) }
        val valid = responder != null && responder.third > 0 && key(responder.first) != null && key(responder.second) != null
        if (!valid || state.status == STATUS_PENDING) return false
        if (session.responder == null) session.responder = responder
        return session.responder == responder
    }

    private enum class RevealStep { Done, NotYet, Refused }

    /** 揭露自己的公鑰與亂數，只送一次；之後信箱裡的揭露必須就是它，狀態也不能退回揭露之前。 */
    private suspend fun reveal(session: E2eeHandoffSession, state: WireHandoffState): RevealStep {
        val own = Base64Url.encode(session.keys.publicKey) to Base64Url.encode(session.nonce)
        val shown = state.reveal?.let { it.publicKey to it.nonce }
        val foreign = shown != null && (!session.revealAttempted || shown != own)
        val open = state.status == STATUS_RESPONDED
        return when {
            foreign -> RevealStep.Refused
            session.revealSent -> if (open) RevealStep.Refused else RevealStep.Done
            // An earlier reveal whose answer got lost did arrive.
            shown != null -> RevealStep.Done.also { session.revealSent = true }
            !open || state.sealed != null -> RevealStep.Refused
            else -> {
                session.revealAttempted = true
                session.revealSent = sendReveal(session, own)
                if (session.revealSent) RevealStep.Done else RevealStep.NotYet
            }
        }
    }

    /** 由記住的回應算出 `T`（只算一次）；false：算不出來。 */
    private fun fixTranscriptOfNew(session: E2eeHandoffSession): Boolean {
        val responder = session.responder
        val opk = responder?.first?.let(::key)
        val ro = responder?.second?.let(::key)
        if (session.transcript == null && opk != null && ro != null) {
            session.transcript = E2ee.handoffTranscript(
                HandoffTranscript(
                    session.id, session.binding.userId, responder.third, session.commitment,
                    session.keys.publicKey, session.nonce, opk, ro,
                ),
            )
        }
        return session.transcript != null
    }

    /** 只保存收到的 `sealed`（確認之前不解開）；false：和先前收到的不同。 */
    private fun fixSealed(session: E2eeHandoffSession, sealed: String?): Boolean {
        if (sealed != null && session.sealed == null) session.sealed = sealed
        return sealed == null || session.sealed == sealed
    }

    /** false：信箱已不在這一步（下次輪詢再判斷）。 */
    private suspend fun sendReveal(session: E2eeHandoffSession, own: Pair<String, String>): Boolean = try {
        tokens.withSession(session.binding) { url, token -> api.revealHandoff(url, token, session.id, WireHandoffReveal(own.first, own.second)) }
        true
    } catch (error: SyncApiException) {
        if (error.code != CODE_STATE && error.status != HTTP_NOT_FOUND) throw error
        false
    }

    /** 使用者確認過之後才解開 `sealed`。 */
    @Suppress("ReturnCount") // No digits, nothing delivered yet, or the key is taken.
    private suspend fun adoptIfDelivered(session: E2eeHandoffSession): E2eeHandoffStatus {
        val sas = session.sas ?: return abort(session)
        val sealed = session.sealed ?: return E2eeHandoffStatus.Confirmed(sas)
        val result = hooks.withCycleLock { adoptLocked(session, sealed) }
        discard(session)
        return session.finish(result)
    }

    @Suppress("ReturnCount") // Each check that fails is its own way out; the key is only touched after the last one.
    private suspend fun adoptLocked(session: E2eeHandoffSession, sealed: String): E2eeHandoffStatus {
        if (!session.binding.isCurrent(context, tokens) || session.isClosed) return E2eeHandoffStatus.Cancelled
        val state = links.refresh()
        // Unlocked another way in the meantime: nothing to take.
        if (state is E2eeState.Unlocked) return E2eeHandoffStatus.Unlocked
        val keyring = runtime.keyring
        val epoch = session.responder?.third
        if (state !is E2eeState.Locked || keyring == null || keyring.epoch != epoch) {
            return E2eeHandoffStatus.Aborted(E2eeHandoffAbort.AccountChanged)
        }
        val opk = session.responder?.first?.let(::key)
        val transcript = session.transcript
        if (opk == null || transcript == null || session.isClosed) return E2eeHandoffStatus.Cancelled
        val amk = E2ee.openHandoff(sealed, session.binding.userId, epoch, transcript, opk, session.keys.privateKey, keyring.check)
            ?: return E2eeHandoffStatus.Aborted(E2eeHandoffAbort.Mismatch)
        links.adopt(amk)
        return E2eeHandoffStatus.Unlocked
    }

    /** 舊裝置。 */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One check per value the server could have changed; the first that fails ends the transfer.
    private suspend fun advanceOld(session: E2eeHandoffSession, state: WireHandoffState): E2eeHandoffStatus {
        val own = Triple(Base64Url.encode(session.keys.publicKey), Base64Url.encode(session.nonce), session.respondedEpoch)
        val responder = state.responder?.let { Triple(it.publicKey, it.nonce, it.epoch) }
        // Never arrived: not a lie of the relay, the request is simply cancelled.
        if (session.respondUnconfirmed && responder == null && state.status == STATUS_PENDING) return cancelUnconfirmed(session)
        if (responder != own) return abort(session)
        session.respondUnconfirmed = false
        val reveal = state.reveal?.let { it.publicKey to it.nonce }
        if (reveal == null) {
            return if (session.reveal == null && state.status == STATUS_RESPONDED) E2eeHandoffStatus.Waiting else abort(session)
        }
        if (session.reveal == null) session.reveal = reveal
        if (session.reveal != reveal) return abort(session)
        if (session.transcript == null) {
            val npk = key(reveal.first) ?: return abort(session)
            val rn = key(reveal.second) ?: return abort(session)
            // Verifies the commitment remembered when this device answered; the server's own check is not relied on.
            session.transcript = E2ee.handoffTranscript(
                HandoffTranscript(
                    session.id, session.binding.userId, responder.third, session.commitment,
                    npk, rn, session.keys.publicKey, session.nonce,
                ),
            ) ?: return abort(session)
        }
        if (state.status == STATUS_DELIVERED) {
            return if (session.deliverAttempted) session.finish(E2eeHandoffStatus.Delivered) else abort(session)
        }
        if (state.status != STATUS_REVEALED) return abort(session)
        return E2eeHandoffStatus.Compare(session.sas ?: return abort(session))
    }

    /** 使用者確認過之後才送出 AMK；鎖內重驗 epoch 與登入。 */
    private suspend fun deliver(session: E2eeHandoffSession): E2eeHandoffStatus {
        val result = hooks.withCycleLock { deliverLocked(session) }
        if (result is E2eeHandoffStatus.Aborted) discard(session)
        return session.finish(result)
    }

    @Suppress("ReturnCount") // Each check that fails is its own way out; the key is only touched after the last one.
    private suspend fun deliverLocked(session: E2eeHandoffSession): E2eeHandoffStatus {
        if (!session.binding.isCurrent(context, tokens) || session.isClosed) return E2eeHandoffStatus.Cancelled
        val state = links.refresh()
        val cipher = runtime.cipher
        val epoch = session.respondedEpoch
        if (state !is E2eeState.Unlocked || state.epoch != epoch || cipher?.epoch != epoch) {
            return E2eeHandoffStatus.Aborted(E2eeHandoffAbort.AccountChanged)
        }
        val npk = session.reveal?.first?.let(::key)
        val transcript = session.transcript
        if (npk == null || transcript == null || session.isClosed) return E2eeHandoffStatus.Cancelled
        val amk = cipher.amkBytes()
        val sealed = try {
            E2ee.sealHandoff(session.binding.userId, epoch, transcript, amk, npk, session.keys.privateKey)
        } finally {
            SodiumPrimitives.destroy(amk)
        }
        session.deliverAttempted = true
        return try {
            tokens.withSession(session.binding) { url, token -> api.deliverHandoff(url, token, session.id, sealed) }
            E2eeHandoffStatus.Delivered
        } catch (error: SyncApiException) {
            when {
                error.status == HTTP_NOT_FOUND -> E2eeHandoffStatus.Expired
                error.code == CODE_STATE -> E2eeHandoffStatus.Cancelled
                else -> throw error
            }
        }
    }

    private fun key(text: String): ByteArray? = Base64Url.decode(text)?.takeIf { it.size == E2ee.KEY_BYTES }

    private companion object {
        /** 信箱的總時效（§10.6）；本機另外計時，伺服器不說到期也會清掉金鑰。 */
        const val LIFETIME_MILLIS = 600_000L
        const val STATUS_PENDING = "pending"
        const val STATUS_RESPONDED = "responded"
        const val STATUS_REVEALED = "revealed"
        const val STATUS_DELIVERED = "delivered"
        const val CODE_STATE = "handoff_state"
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_NOT_FOUND = 404
        const val HTTP_REQUEST_TIMEOUT = 408
        val HTTP_CLIENT_ERRORS = 400..499
    }
}
