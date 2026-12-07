package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.crypto.SodiumKeyPair
import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.crypto.e2ee.E2ee
import dev.shinsou.kmp.logging.Log
import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeStateException
import dev.shinsou.kmp.sync.v3.passkey.AppAuthClient
import dev.shinsou.kmp.sync.v3.passkey.PasskeyAuthenticator
import dev.shinsou.kmp.sync.v3.passkey.PrfKey
import dev.shinsou.kmp.sync.v3.passkey.PasskeyDevice
import dev.shinsou.kmp.sync.v3.passkey.PasskeyEnrollment
import dev.shinsou.kmp.sync.v3.passkey.PasskeyException
import dev.shinsou.kmp.sync.v3.passkey.PasskeyFailure
import dev.shinsou.kmp.sync.v3.passkey.PasskeyIntent
import dev.shinsou.kmp.sync.v3.passkey.SyncPasskeyServices
import dev.shinsou.kmp.sync.v3.passkey.passkeyFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** 一次瀏覽器交接要用到的東西：登入類 intent 不帶權杖，其他的用現有的工作階段。 */
internal class SyncPasskeyDeps(
    val context: SyncV3Context,
    val tokens: SyncSessionTokens,
    val e2ee: E2eeManager,
    /** The service's own scope: work that has to outlive the screen that started it runs here. */
    val scope: CoroutineScope,
    val device: suspend () -> PasskeyDevice,
    /** 登入提交（[SyncSessionTokens.replaceSession]）之後在週期鎖內取得的身分：PRF 的寫入帶它（§11.14.1）。 */
    val completeSignIn: suspend (SyncServerAddress, WireSession, installationId: String?) -> SyncBinding,
)

/**
 * Passkey 的瀏覽器交接與 PRF（ADR-0015 §6.5、§6.6）：登入、註冊、新增 Passkey、PRF 解鎖與近期驗證，
 * 以及 Passkey 清單和密碼。[SyncV3Service] 只轉呼叫，不持有狀態。
 */
public class SyncPasskeyClient internal constructor(
    authenticator: PasskeyAuthenticator?,
    private val deps: SyncPasskeyDeps,
) : SyncPasskeyServices {
    private val auth: AppAuthClient? = authenticator?.let(::AppAuthClient)
    private val api get() = deps.context.api
    private val e2ee get() = deps.e2ee

    override val passkeySupported: Boolean get() = auth?.supported == true

    // ---- 登入與註冊 ---------------------------------------------------------------------

    override suspend fun signInWithPasskey(address: SyncServerAddress): Result<Unit> =
        runCatchingCancellable { signIn(address, PasskeyIntent.Login) }

    override suspend fun registerWithPasskey(address: SyncServerAddress): Result<Unit> =
        runCatchingCancellable { signIn(address, PasskeyIntent.Register) }

    /** Test hook: runs right after the slot is reserved (before the crypto library and the key pair), to make that step fail or wait. */
    @kotlin.concurrent.Volatile internal var beforeKeysForTest: (suspend () -> Unit)? = null

    private suspend fun signIn(address: SyncServerAddress, intent: PasskeyIntent) {
        val client = requireClient()
        // The slot for the new tokens is held before anything is asked of the server (also the instance document) and until the commit is over (§11.20 item 3).
        val reservation = deps.tokens.reserveSlot()
        // Everything after the reservation is inside the try: a failure or a cancellation before the work is handed over (also while the crypto library starts
        // or the key pair is made) releases the slot and clears whatever key exists (§11.22).
        var keys: SodiumKeyPair? = null
        var handedOver: Deferred<Unit>? = null
        try {
            beforeKeysForTest?.invoke()
            SodiumPrimitives.initialize()
            val pair = E2ee.newDeviceKeyPair().also { keys = it }
            val instance = api.instance(address.baseUrl)
            val allowed = instance.offersPasskeys && (intent != PasskeyIntent.Register || instance.features.passwordless)
            if (!allowed) throw SyncApiException(403, "feature_disabled", "This server does not offer passkey sign-in")
            // The installation this very request sends is the one the sign-in is bound to: it travels with the result, no shared state is read afterwards.
            val device = deps.device()
            val handoff = AppAuthClient.Handoff(address.baseUrl, instance.appAuth ?: WireAppAuth(), intent, device, pair.publicKey)
            client.run(handoff) { request, path ->
                // From the moment the code is sent the service's own work holds the slot and the key, exchanges, and commits (§11.21 item 7): a caller that is
                // cancelled while the answer is on its way cannot lose the tokens the server has already made.
                val exchanged = CompletableDeferred<WireAppTokenResponse>()
                handedOver = deps.scope.async(start = CoroutineStart.ATOMIC) {
                    exchangeAndCommit(address, intent, SignInWork(request, path, device.installationId, reservation, pair), exchanged)
                }
                exchanged.await()
            }
            checkNotNull(handedOver).await()
        } finally {
            if (handedOver == null) {
                keys?.let { SodiumPrimitives.destroy(it.privateKey) }
                deps.tokens.release(reservation)
            }
        }
    }

    /** What the work that exchanges the code and commits the sign-in is given: the request, the installation, the reserved slot and the key pair that opens the PRF. */
    private class SignInWork(
        val request: WireAppTokenRequest,
        val path: String,
        val installationId: String?,
        val reservation: SyncSessionTokens.SlotReservation,
        val keys: SodiumKeyPair,
    )

    /**
     * 登入提交加上登入那次帶回的 PRF 解鎖，整個放在 service 自己的 scope 執行，而且在登入狀態發布之前就已經確立所有權：
     * 登入成功會立刻換畫面，綁在畫面 coroutine 的工作可能被取消，甚至根本沒啟動。從送出兌換請求起就是這個工作（呼叫端被取消不會中斷它）；
     * 保留的槽、一次性私鑰與 K_prf 一定由它自己清掉。解鎖失敗只是停在 Locked（ADR §6.5）。
     */
    private suspend fun exchangeAndCommit(address: SyncServerAddress, intent: PasskeyIntent, work: SignInWork, exchanged: CompletableDeferred<WireAppTokenResponse>) {
        var prf: PrfKey? = null
        try {
            val response = runCatchingCancellable {
                api.appAuthToken(address.baseUrl, null, work.path, work.request).also {
                    if (it.intent != intent.wire) passkeyFailure(PasskeyFailure.Protocol, "The server answered another intent")
                }
            }.onFailure { exchanged.completeExceptionally(it) }.getOrThrow()
            exchanged.complete(response)
            val session = response.session() ?: passkeyFailure(PasskeyFailure.Protocol, "The server sent no session")
            prf = AppAuthClient.openPrf(response, work.keys)
            val binding = deps.completeSignIn(address, session, work.installationId)
            prf?.let { key ->
                // 帶登入提交時的身分：換帳號之後的延遲解鎖在鎖內核對失敗，不會解開別人的帳號。
                runCatchingCancellable { e2ee.unlockWithPrf(binding, key.credentialId, key.kPrf) }
                    .onFailure { Log.warn("Sync", it) { "The passkey could not unlock the account; it stays locked" } }
            }
        } finally {
            prf?.let { SodiumPrimitives.destroy(it.kPrf) }
            SodiumPrimitives.destroy(work.keys.privateKey)
            deps.tokens.release(work.reservation)
        }
    }

    // ---- 已登入的交接 -------------------------------------------------------------------

    override suspend fun enrollPasskey(): Result<PasskeyEnrollment> = runCatchingCancellable { enroll() }

    override suspend fun enrollPrfUnlock(credentialId: String?): Result<PasskeyEnrollment> =
        runCatchingCancellable { enrollPrf(credentialId) }

    override suspend fun unlockWithPasskey(): Result<Unit> = runCatchingCancellable { unlock() }

    override suspend fun reauthWithPasskey(): Result<Unit> = runCatchingCancellable { reauth() }

    private suspend fun enroll(): PasskeyEnrollment {
        val unlocked = e2ee.state.value is E2eeState.Unlocked
        return withKeys { keys ->
            val (binding, response) = signedIn(PasskeyIntent.Enroll, keys.takeIf { unlocked })
            val credentialId = response.credentialId ?: passkeyFailure(PasskeyFailure.Protocol, "The server named no passkey")
            // 新增 Passkey 本身已成功；PRF wrap 失敗只代表之後不能用它解鎖，不讓整個動作失敗。
            val wrapped = unlocked && runCatchingCancellable { addWrap(binding, response, keys) }
                .onFailure { Log.warn("Sync", it) { "Adding the passkey's unlock key failed" } }
                .isSuccess
            PasskeyEnrollment(credentialId, wrapped)
        }
    }

    private suspend fun enrollPrf(expectedCredentialId: String?): PasskeyEnrollment {
        requireState<E2eeState.Unlocked>("Adding a passkey unlock needs an unlocked account")
        return withKeys { keys ->
            val (binding, response) = signedIn(PasskeyIntent.Prf, keys)
            val credentialId = response.credentialId ?: passkeyFailure(PasskeyFailure.PrfUnavailable, "No passkey was used")
            if (expectedCredentialId != null && expectedCredentialId != credentialId) {
                passkeyFailure(PasskeyFailure.Protocol, "The browser used another passkey")
            }
            addWrap(binding, response, keys)
            PasskeyEnrollment(credentialId, prfWrapped = true)
        }
    }

    private suspend fun unlock() {
        requireState<E2eeState.Locked>("The account is not locked")
        withKeys { keys ->
            val (binding, response) = signedIn(PasskeyIntent.Prf, keys)
            val prf = AppAuthClient.openPrf(response, keys) ?: passkeyFailure(PasskeyFailure.PrfUnavailable, "This passkey cannot unlock encryption")
            try {
                e2ee.unlockWithPrf(binding, prf.credentialId, prf.kPrf)
            } finally {
                SodiumPrimitives.destroy(prf.kPrf)
            }
        }
    }

    private suspend fun reauth() {
        val (_, response) = signedIn(PasskeyIntent.Reauth, null)
        if (response.ok != true) passkeyFailure(PasskeyFailure.Protocol, "The server did not confirm the passkey")
    }

    /** 開啟 sealedPrf，把 K_prf 加進 keyring（標籤用清單裡同一把 Passkey 的名稱）。 */
    private suspend fun addWrap(binding: SyncBinding, response: WireAppTokenResponse, keys: SodiumKeyPair) {
        val prf = AppAuthClient.openPrf(response, keys) ?: passkeyFailure(PasskeyFailure.PrfUnavailable, "This passkey cannot unlock encryption")
        try {
            val label = runCatchingCancellable { passkeys() }.getOrNull()
                ?.firstOrNull { it.credentialId == response.credentialId }?.name
            e2ee.addPrfWrap(binding, prf.credentialId, prf.kPrf, label)
        } finally {
            SodiumPrimitives.destroy(prf.kPrf)
        }
    }

    /**
     * 已登入的交接。整個交接綁開始時的登入（[SyncBinding]，**在週期鎖內**取得：[E2eeManager.captureBinding]）：瀏覽器那一步可能花上幾分鐘，期間換了帳號時，
     * 兌換不會把新帳號的權杖送到舊伺服器、也不會把舊帳號的 Passkey 結果用在新帳號上（登入身分換了就以 401 失敗，什麼都沒寫）。
     * 回傳身分與回應：之後的 PRF 寫入也帶這個身分，在鎖內核對。
     */
    private suspend fun signedIn(intent: PasskeyIntent, keys: SodiumKeyPair?): Pair<SyncBinding, WireAppTokenResponse> {
        val client = requireClient()
        val binding = e2ee.captureBinding()
        val url = binding.serverUrl
        val appAuth = api.instance(url).appAuth ?: WireAppAuth()
        val handoff = AppAuthClient.Handoff(url, appAuth, intent, deps.device(), keys?.publicKey)
        // 網址與權杖取自同一個已提交的登入，且與 binding 相符，否則 401。
        val response = client.run(handoff) { request, path ->
            deps.tokens.withSession(binding) { sessionUrl, token -> api.appAuthToken(sessionUrl, token, path, request) }
        }
        return binding to response
    }

    // ---- 清單與密碼 ---------------------------------------------------------------------

    override suspend fun account(): Result<WireUser> = runCatchingCancellable { authed { url, token -> api.me(url, token) } }

    override suspend fun listPasskeys(): Result<List<WirePasskey>> = runCatchingCancellable { passkeys() }

    private suspend fun passkeys(): List<WirePasskey> = authed { url, token -> api.listPasskeys(url, token) }

    override suspend fun renamePasskey(id: String, name: String): Result<WirePasskey> =
        runCatchingCancellable { authed { url, token -> api.renamePasskey(url, token, id, name.trim()) } }

    override suspend fun deletePasskey(id: String): Result<Unit> = runCatchingCancellable {
        authed { url, token -> api.deletePasskey(url, token, id) }
        // 伺服器在同一個交易內移除了對應的 PRF wrap：重讀 keyring，清單才不會留著它。
        runCatchingCancellable { e2ee.refresh() }.onFailure { Log.warn("Sync", it) { "Reading the keyring after deleting a passkey failed" } }
        Unit
    }

    override suspend fun setPassword(newPassword: String, currentPassword: String?): Result<Unit> =
        runCatchingCancellable { authed { url, token -> api.setPassword(url, token, currentPassword, newPassword) } }

    override suspend fun removePassword(): Result<Unit> = runCatchingCancellable { authed { url, token -> api.removePassword(url, token) } }

    override suspend fun reauthWithPassword(password: String): Result<Unit> = runCatchingCancellable { e2ee.reauthWithPassword(password) }

    private suspend fun <T> authed(block: suspend (String, String) -> T): T = deps.tokens.withSession { url, token -> block(url, token) }

    // ---- 共用 ---------------------------------------------------------------------------

    private fun requireClient(): AppAuthClient =
        auth?.takeIf { it.supported } ?: passkeyFailure(PasskeyFailure.Unavailable, "Passkey sign-in is not available on this device")

    private inline fun <reified S : E2eeState> requireState(message: String) {
        val current = e2ee.state.value
        if (current !is S) throw E2eeStateException(current, message)
    }

    /** 一次性 X25519 金鑰對：用完（含失敗）就清掉私鑰。 */
    private suspend fun <T> withKeys(block: suspend (SodiumKeyPair) -> T): T {
        SodiumPrimitives.initialize()
        val keys = E2ee.newDeviceKeyPair()
        try {
            return block(keys)
        } finally {
            SodiumPrimitives.destroy(keys.privateKey)
        }
    }
}


internal fun WireDeviceInfo.asPasskeyDevice(): PasskeyDevice = PasskeyDevice(name, platform, appVersion, installationId, installationSecret)
