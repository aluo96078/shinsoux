package dev.shinsou.kmp.ui.browse

import dev.shinsou.kmp.plugin.server.ServerHttpException
import dev.shinsou.kmp.plugin.server.ServerSignInUnverifiableException
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerSignInFailureTest {
    @Test
    fun onlyTheServerAnswerRefusesTheCredentials() {
        fun failure(kind: ServerHttpException.Kind, status: Int? = null) = signInFailure(ServerHttpException(kind, "x", status))
        assertEquals(SignInFailure.REJECTED, failure(ServerHttpException.Kind.UNAUTHORIZED, 401))
        assertEquals(SignInFailure.REJECTED, failure(ServerHttpException.Kind.FORBIDDEN, 403))
        assertEquals(SignInFailure.UNREACHABLE, failure(ServerHttpException.Kind.TRANSPORT))
        assertEquals(SignInFailure.UNREACHABLE, failure(ServerHttpException.Kind.HTTP, 503))
        // A rule checked here (an address outside the network, a redirect elsewhere) refused nothing.
        assertEquals(SignInFailure.NOT_SAVED, failure(ServerHttpException.Kind.POLICY))
        // A sign-in sent outside the server (an identity provider's page) was refused here, not by the server.
        assertEquals(
            SignInFailure.NOT_SAVED,
            signInFailure(ServerHttpException(ServerHttpException.Kind.UNAUTHORIZED, "x", outsideServer = true)),
        )
        assertEquals(SignInFailure.NOT_SAVED, signInFailure(IllegalStateException("store refused")))
        // A catalogue seen open says so; one that only did not ask for a sign-in does not.
        assertEquals(SignInFailure.UNVERIFIABLE, signInFailure(ServerSignInUnverifiableException("x")))
        assertEquals(SignInFailure.NOT_SAVED, signInFailure(ServerSignInUnverifiableException("x", opensWithoutSignIn = false)))
    }
}
