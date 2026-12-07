package dev.shinsou.kmp.ui.sync.e2ee

import dev.shinsou.kmp.sync.v3.e2ee.E2eeManager
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 近期驗證的提示：有密碼的帳號可輸入密碼或改用 Passkey，只用 Passkey 的帳號只能用 Passkey。 */
class ReauthPrompterTest {
    private class Hooks(val password: Boolean = true, val reauth: Result<Unit> = Result.success(Unit)) : E2eePasskeyHooks {
        var reauthCalls = 0
        override val supported = true
        override suspend fun reauthenticate(): Result<Unit> = reauth.also { reauthCalls++ }
        override suspend fun unlock(manager: E2eeManager): Result<Unit> = Result.success(Unit)
        override suspend fun addUnlock(manager: E2eeManager): Result<Unit> = Result.success(Unit)
        override suspend fun hasPassword(): Boolean = password
    }

    /** An operation the server refuses until a reauth happened. */
    private class Guarded {
        var reauthed = false
        var calls = 0
        suspend fun run(): String {
            calls++
            if (!reauthed) throw ReauthRequiredException("reauth")
            return "done"
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.pendingOf(prompter: ReauthPrompter): CompletableDeferred<ReauthAnswer?> {
        while (prompter.pending == null) yield()
        return assertNotNull(prompter.pending)
    }

    @Test
    fun aPasskeyOnlyAccountIsOnlyAskedForAPasskeyAndTheOperationIsRetried() = runTest {
        val hooks = Hooks(password = false)
        val op = Guarded()
        val prompter = ReauthPrompter({ error("no password for this account") }, hooks)
        val result = async(start = CoroutineStart.UNDISPATCHED) { prompter.guarded { op.run() } }
        // The sensitive operation's first try is refused; the prompter asks.
        val pending = pendingOf(prompter)
        assertFalse(prompter.passwordAllowed)
        pending.complete(ReauthAnswer.Passkey)
        op.reauthed = true
        assertEquals("done", result.await())
        assertEquals(1, hooks.reauthCalls)
        assertEquals(2, op.calls)
        assertNull(prompter.pending)
    }

    @Test
    fun anAccountWithAPasswordMayTypeItAndTheFirstAnswerWins() = runTest {
        val typed = mutableListOf<String>()
        val op = Guarded()
        val prompter = ReauthPrompter({ typed += it; op.reauthed = true }, Hooks(password = true))
        val result = async(start = CoroutineStart.UNDISPATCHED) { prompter.guarded { op.run() } }
        val pending = pendingOf(prompter)
        assertTrue(prompter.passwordAllowed)
        pending.complete(ReauthAnswer.Password("secret-pass"))
        assertEquals("done", result.await())
        assertEquals(listOf("secret-pass"), typed)
    }

    @Test
    fun cancellingThePromptRethrowsTheOriginalRefusal() = runTest {
        val prompter = ReauthPrompter({ }, Hooks())
        val op = Guarded()
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { prompter.guarded { op.run() } } }
        pendingOf(prompter).complete(null)
        assertTrue(result.await().exceptionOrNull() is ReauthRequiredException)
        assertEquals(1, op.calls)
    }

    @Test
    fun aFailedPasskeyConfirmationSurfacesItsError() = runTest {
        val boom = IllegalStateException("passkey failed")
        val prompter = ReauthPrompter({ }, Hooks(reauth = Result.failure(boom)))
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { prompter.guarded { Guarded().run() } } }
        pendingOf(prompter).complete(ReauthAnswer.Passkey)
        assertEquals(boom, result.await().exceptionOrNull())
    }

    @Test
    fun withoutPasskeySupportThePasswordIsAlwaysAllowed() = runTest {
        val prompter = ReauthPrompter({ }, null)
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { prompter.guarded { Guarded().run() } } }
        pendingOf(prompter)
        assertTrue(prompter.passwordAllowed)
        assertFalse(prompter.passkeySupported)
        assertFailsWith<ReauthRequiredException> { prompter.pending!!.complete(null).also { result.await().getOrThrow() } }
    }
}
