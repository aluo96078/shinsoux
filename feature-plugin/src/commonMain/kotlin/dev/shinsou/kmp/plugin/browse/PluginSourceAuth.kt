package dev.shinsou.kmp.plugin.browse

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.contract.SourceCredential as BrowseSourceCredential
import dev.shinsou.kmp.contract.SourceLoginFailureStage
import dev.shinsou.kmp.contract.SourceLoginRequest
import dev.shinsou.kmp.contract.SourceLoginResult
import dev.shinsou.kmp.contract.SourceSecrets
import dev.shinsou.kmp.contract.SourceSecretsResult
import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import dev.shinsou.kmp.plugin.contracts.LoginSource
import dev.shinsou.kmp.plugin.contracts.Source
import dev.shinsou.kmp.plugin.contracts.SourceAuth
import dev.shinsou.kmp.plugin.manager.ExactPluginSessionOwnership
import dev.shinsou.kmp.plugin.manager.PluginLogoutConfirmation
import dev.shinsou.kmp.plugin.network.PluginNetworkLimits
import dev.shinsou.kmp.plugin.storage.PluginCredential
import dev.shinsou.kmp.plugin.storage.PluginSignInSession
import dev.shinsou.kmp.plugin.storage.PluginStorage
import dev.shinsou.kmp.plugin.trust.PluginVerifier
import dev.shinsou.kmp.plugin.v2.ExtensionCapability
import dev.shinsou.kmp.plugin.v2.LoginCredentialsV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
/** Cooperative bound layered over the desktop protected-store caller timeout. */
private const val SOURCE_SECRET_ACCESS_TIMEOUT_MILLIS: Long = 12_000L
private const val V2_USERNAME_REFERENCE_PREFIX: String = "shinsou-v2-username-"
private const val V2_PASSWORD_REFERENCE_PREFIX: String = "shinsou-v2-password-"

/** [SourceAuth] of [PluginBrowseAdapter]: source sign-in, stored credentials and logout. */
internal class PluginSourceAuth(
    private val shared: PluginBrowseState,
    deps: PluginBrowseDependencies,
    private val core: PluginBrowseCore,
) : SourceAuth {
    private val manager = deps.manager
    private val keyValueStore = deps.keyValueStore
    private val loginRequestCoordinator = deps.loginRequestCoordinator
    private val logoutRequestCoordinator = deps.logoutRequestCoordinator
    private val exactSourceRefreshInvalidations = deps.exactSourceRefreshInvalidations
    private val defaultDispatcher = deps.defaultDispatcher

    override val logoutConfirmations: StateFlow<List<PluginLogoutConfirmation>> =
        logoutRequestCoordinator?.requests
            ?: kotlinx.coroutines.flow.MutableStateFlow(emptyList())

    override fun dismissPluginLogout(eventId: String) {
        logoutRequestCoordinator?.dismiss(eventId)
    }

    override fun dismissAllPluginLogouts() {
        logoutRequestCoordinator?.clear()
    }

    override suspend fun setPluginUiAvailable(available: Boolean) {
        manager.setPluginUiAvailable(available)
        if (!available) {
            loginRequestCoordinator.retainPresentedRequest()
            logoutRequestCoordinator?.clear()
        }
    }

    // Serialized with sign-ins and Browse rebuilds: a sign-in of this instance never runs between the
    // session read and the owner check below, nor a rebuild of another step after this one's.
    override suspend fun confirmPluginLogout(eventId: String): Boolean = withContext(defaultDispatcher) {
        shared.operationMutex.withLock { confirmPluginLogoutLocked(eventId) }
    }

    private suspend fun confirmPluginLogoutLocked(eventId: String): Boolean = run {
        val request = logoutRequestCoordinator?.take(eventId) ?: return false
        val sourceKey = request.target.sourceKey
        val storageId = exactSessionStorageId(request) ?: return false
        val exact = manager.exactExtensionSource(request.target)
        val legacy = manager.exactLegacySource(request.target) as? LoginSource
        if (exact == null && legacy == null) return false
        // Credentials and cookies are the complete host-owned session namespace for this exact
        // execution/storage scope. Preferences remain source configuration, not session state.
        // Checked before the source is asked: a scope this request may not clean is never logged out.
        val storageSourceId = request.target.sourceKey.legacyLongId ?: storageId
        val storage = core.storageForSourceUi(storageSourceId)
        // The session read before the owner: a sign-in that lands after this read moves it on, and
        // the renewal below (only from this session) then refuses, so its account is never cleared.
        val authorized = storage.cookieSession(storageId)
        val ownerKey = ExactPluginSessionOwnership.ownerKey(request.target)
        val owner = keyValueStore.getString(ownerKey)
        if (!ExactPluginSessionOwnership.authorizesCleanup(owner, request.target)) {
            return false
        }
        // A new session before the source's own logout runs, and everything after it only in that
        // session: the logout's requests and cookie changes, and the clears below. A sign-in
        // (another instance's) that begins meanwhile keeps its credential and cookies, and this
        // sign-out reports it did not finish. Only from the session checked with the owner.
        val session = storage.renewCookieSessionIf(storageId, authorized) ?: return false
        // Remote logout is bounded. Host policy is fail-closed: timeout/failure preserves the
        // local session namespace so the user can retry and no unrelated credentials are erased.
        val remoteSucceeded = withTimeoutOrNull(PluginNetworkLimits.LOGOUT_WAIT_MILLIS) {
            runCatchingCancellable {
                // A v2 facade without the login contract has no logout of its own: the legacy source's runs instead.
                val v2Logout = exact?.takeIf { ExtensionCapability.LOGIN in it.descriptor.capabilities }
                withContext(PluginSignInSession(session)) { if (v2Logout != null) v2Logout.logout() else legacy?.logout() }
            }.isSuccess
        } == true
        if (!remoteSucceeded) return false
        if (!storage.setCredentialInCookieSession(storageId, session, null)) return false
        // Clearing the jar starts the session after it: the mark is withdrawn while that one is current.
        val cleared = storage.clearCookiesInSession(storageId, session) ?: return false
        runCatchingCancellable { reconcileAfterSignOut(storageSourceId, storageId, cleared) }
        // Browse shows the source signed out now, not at its next refresh.
        runCatchingCancellable { core.rebuildSnapshot(errorMessage = null) }
        // Only the sign-in this sign-out was asked about: a newer one's record (its own ID) stays.
        removeIfUnchanged(ownerKey, owner)
        true
    }

    private suspend fun removeIfUnchanged(key: String, expected: String?) {
        suspend fun remove() {
            if (keyValueStore.getString(key) == expected) keyValueStore.remove(key)
        }
        val transactional = keyValueStore as? TransactionalKeyValueStore
        if (transactional != null) transactional.exclusive { remove() } else remove()
    }

    override suspend fun saveSourceEventCredentials(
        eventId: String,
        sourceId: Long,
        username: String,
        password: String,
    ): Boolean = saveSourceEventCredentialsResult(eventId, sourceId, username, password).succeeded

    override suspend fun saveSourceEventCredentialsResult(
        eventId: String,
        sourceId: Long,
        username: String,
        password: String,
    ): SourceLoginResult = try {
        val request = loginRequestCoordinator.event(eventId) ?: return SourceLoginResult(false)
        val target = request.exactTarget ?: return SourceLoginResult(false)
        if (request.sourceId != sourceId) return SourceLoginResult(false)
        // The ownership is recorded inside the sign-in, before its final new session. Browse is told
        // to reload, and the event dismissed, only once that session has begun: a reload started
        // earlier would be refused by it, and a renewal that fails keeps the event to try again.
        return saveSourceCredentialsInternal(
            sourceId,
            username,
            password,
            dismissLegacy = false,
            signedIn = {
                keyValueStore.putString(
                    ExactPluginSessionOwnership.ownerKey(target),
                    ExactPluginSessionOwnership.ownerValue(target),
                )
            },
            renewed = {
                exactSourceRefreshInvalidations.invalidate(target)
                loginRequestCoordinator.dismissEvent(eventId)
            },
        )
    } catch (failure: SourceLoginStageException) {
        SourceLoginResult(false, failureStage = failure.stage)
    }

    private suspend fun exactSessionStorageId(request: PluginLogoutConfirmation): Long? {
        val target = request.target
        val sourceKey = target.sourceKey
        val artifact = target.artifactIdentity
        val installed = manager.installedPlugins().singleOrNull { stored ->
            stored.manifest.id == artifact.packageId &&
                stored.manifest.version == artifact.version &&
                (stored.manifest.versionCode ?: PluginVerifier.versionInt(stored.manifest.version)) == artifact.versionCode &&
                stored.metadata.installedSha256 == artifact.sha256 &&
                stored.manifest.sources.orEmpty().any { it.id == sourceKey.legacyLongId }
        }
        if (installed != null && manager.extensionSourceV2(sourceKey) != null) {
            return sourceKey.legacyLongId
        }
        return null
    }

    override val loginRequests: StateFlow<List<SourceLoginRequest>> = loginRequestCoordinator.loginRequests

    override fun dismissSourceLoginRequest(sourceId: Long) {
        loginRequestCoordinator.dismiss(sourceId)
    }

    override fun dismissSourceLoginEvent(eventId: String) {
        loginRequestCoordinator.dismissEvent(eventId)
    }

    override suspend fun saveSourceCredentials(
        sourceId: Long,
        username: String,
        password: String,
    ): Boolean = saveSourceCredentialsResult(sourceId, username, password).succeeded

    override suspend fun loadSourceSecrets(sourceId: Long): SourceSecretsResult = try {
        val v2Scope = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
            shared.requireV2SourceScope(sourceId)
        }
        val storageId = v2Scope?.second ?: sourceId
        val supportsLogin = if (v2Scope != null) {
            val source = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
                requireNotNull(manager.extensionSourceV2(v2Scope.first)) {
                    "Unknown extension v2 source: ${v2Scope.first.canonicalId}"
                }
            }
            ExtensionCapability.LOGIN in source.descriptor.capabilities
        } else {
            val source = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
                manager.source(sourceId) ?: throw IllegalArgumentException("Unknown source: $sourceId")
            }
            (source as? LoginSource)?.supportsLogin == true
        }
        val credential = if (supportsLogin) {
            secureStorageStage(SourceLoginFailureStage.READ_CREDENTIALS) {
                // The credential last verified: a sign-in still under way (another instance's) is not shown, nor marked.
                core.storageForSourceUi(sourceId).getVerifiedCredential(storageId)
            }
        } else {
            null
        }
        val cookies = secureStorageStage(SourceLoginFailureStage.READ_CREDENTIALS) {
            core.storageForSourceUi(sourceId).getCookies(storageId)
        }
        // An account saved before sign-ins were marked: note it now that the secrets are open anyway.
        if (credential != null && keyValueStore.getString(core.sourceSignedInKey(storageId)) == null) {
            runCatchingCancellable { core.markSourceSignedIn(storageId, true) }
        }
        SourceSecretsResult(
            secrets = SourceSecrets(
                credential = credential?.let { BrowseSourceCredential(it.username, it.password) },
                cookies = cookies.map(::toBrowseCookie),
            ),
        )
    } catch (failure: SourceLoginStageException) {
        SourceSecretsResult(failureStage = failure.stage)
    }

    override suspend fun saveSourceCredentialsResult(
        sourceId: Long,
        username: String,
        password: String,
    ): SourceLoginResult = try {
        saveSourceCredentialsInternal(sourceId, username, password, dismissLegacy = true)
    } catch (failure: SourceLoginStageException) {
        SourceLoginResult(false, failureStage = failure.stage)
    }

    /**
     * A sign-in (perhaps as another account, without signing out first) begins: a new cookie
     * session, the jar kept, so a request begun before it never sends the cookies it stores, nor
     * changes them with its response. A failed sign-in keeps the cookies too; only requests begun
     * before it are refused. The host-owned storage always has a jar: when it cannot be renewed,
     * the sign-in does not start.
     */
    private suspend fun renewCookieSession(sourceId: Long, storageId: Long): String =
        loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
            core.storageForSourceUi(sourceId).renewCookieSession(storageId)
        }

    // Every failure after the sign-in is caught only to renew the session first, then rethrown unchanged;
    // the two hooks are what an event sign-in records before and after the final new session.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation", "LongParameterList")
    private suspend fun saveSourceCredentialsInternal(
        sourceId: Long,
        username: String,
        password: String,
        dismissLegacy: Boolean,
        signedIn: suspend () -> Unit = {},
        renewed: suspend () -> Unit = {},
    ): SourceLoginResult = shared.operationMutex.withLock {
        require(username.isNotBlank()) { "Username cannot be blank" }
        val v2Scope = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
            shared.requireV2SourceScope(sourceId)
        }
        // Before any credential is written (a failure here leaves nothing to put back) and before the source is asked.
        // The session this attempt owns: its closing renewal moves on only that one, never a newer
        // sign-in's (another instance's) that began meanwhile.
        val owned = renewCookieSession(sourceId, v2Scope?.second ?: sourceId)
        // However the attempt ends (accepted, refused, failed, cancelled, the interaction's own
        // clean-up failing), it ends with a new session: no request begun while it ran outlives it
        // with what it stored, an account's cookie or a half-finished sign-in's.
        val result = try {
            // The session goes with the login: what the source stores of the credential lands only while it is current.
            withContext(PluginSignInSession(owned)) { signInWithSource(sourceId, v2Scope, username, password, owned) }
        } catch (failure: Throwable) {
            renewAfterSignIn(sourceId, v2Scope?.second ?: sourceId, owned, failure)
            throw failure
        }
        val storageId = v2Scope?.second ?: sourceId
        // Whatever ends the steps after it (a store or Browse failure, a cancellation), the attempt
        // gets its final new session before that is reported.
        val unfinished = try {
            if (result.succeeded) {
                // v2 login needs the credential in storage before the call; v1 stores it only after
                // success. Both paths converge here so the settings projection stays consistent.
                // Only while this attempt still owns the session, in the same step: a newer sign-in's
                // credential stays, and an attempt it superseded (v2 staged its own earlier) is no success.
                val credential = PluginCredential(username, password)
                storeVerifiedCredential(sourceId, storageId, owned, credential, staged = v2Scope != null)
                markSignedIn(sourceId, storageId, owned, credential)
                // Only once it is marked: a sign-in that turned out superseded leaves the prompt up.
                if (dismissLegacy) loginRequestCoordinator.dismiss(sourceId)
            }
            loginStage(SourceLoginFailureStage.REFRESH_SOURCE_STATE) {
                core.rebuildSnapshot(errorMessage = null)
            }
            // After everything that can still fail: a caller told the sign-in failed keeps what it
            // needs to try again (its login event). Not for an attempt a newer sign-in superseded.
            if (result.succeeded) {
                loginStage(SourceLoginFailureStage.REFRESH_SOURCE_STATE) {
                    check(core.storageForSourceUi(sourceId).cookieSession(storageId) == owned) { SUPERSEDED }
                }
                signedIn()
            }
            null
        } catch (failure: Throwable) {
            failure
        }
        val closed = renewAfterSignIn(sourceId, storageId, owned, unfinished)
        unfinished?.let { throw it }
        // Superseded at the very end (its closing renewal found a newer session): no success either.
        if (result.succeeded && !closed) {
            throw SourceLoginStageException(SourceLoginFailureStage.REFRESH_SOURCE_STATE, IllegalStateException(SUPERSEDED))
        }
        // The final session has begun: what is told of the sign-in now starts nothing it refuses.
        if (result.succeeded) renewed()
        result
    }

    /**
     * [credential] stored as verified, only while [owned] is the session. A [staged] one (v2) that
     * cannot be (a newer session, a cookie-only change's included) is taken back: the credential last
     * verified returns, never this attempt's unverified one left for an ordinary read.
     */
    // A cancellation is caught only to take the staged credential back, then rethrown unchanged.
    @Suppress("SuspendFunSwallowedCancellation")
    private suspend fun storeVerifiedCredential(
        sourceId: Long,
        storageId: Long,
        owned: String,
        credential: PluginCredential,
        staged: Boolean,
    ) {
        try {
            secureStorageStage(SourceLoginFailureStage.WRITE_CREDENTIALS) {
                check(core.storageForSourceUi(sourceId).setCredentialInCookieSession(storageId, owned, credential)) {
                    "A newer sign-in began before this one stored its credential"
                }
            }
        } catch (failure: SourceLoginStageException) {
            // Committed before it failed (its time ran out in the cleanup after the record): stored, so no failure.
            if (committedVerified(sourceId, storageId, owned, credential)) return
            if (staged) restoreCredential(storageId, owned, failure)
            throw failure
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            // Cancelled (the dialog closed) while the write waited: taken back all the same, not cancellable.
            if (staged) restoreAfterAbort(storageId, owned, failure)
            throw failure
        }
    }

    /**
     * Whether [credential] is the one stored as verified while [owned] is still the session: a write
     * reported failed after its record was committed. Not cancellable; a read that fails is a no.
     */
    private suspend fun committedVerified(sourceId: Long, storageId: Long, owned: String, credential: PluginCredential): Boolean =
        withContext(NonCancellable) {
            runCatchingCancellable {
                val storage = core.storageForSourceUi(sourceId)
                storage.cookieSession(storageId) == owned && storage.getVerifiedCredential(storageId) == credential
            }.getOrDefault(false)
        }

    /**
     * The signed-in mark, then the credential and session read back: a sign-out (another
     * instance's) clears the credential before it removes the mark, so either this read sees the
     * clear and takes the mark back, or that removal comes after this mark. A sign-in superseded
     * meanwhile is no success.
     */
    private suspend fun markSignedIn(sourceId: Long, storageId: Long, owned: String, credential: PluginCredential) {
        // A mark that could not be written is no finished sign-in: the prompt stays up.
        loginStage(SourceLoginFailureStage.REFRESH_SOURCE_STATE) { core.markSourceSignedIn(storageId, true) }
        val storage = core.storageForSourceUi(sourceId)
        val (session, current) = secureStorageStage(SourceLoginFailureStage.WRITE_CREDENTIALS) {
            storage.cookieSession(storageId) to storage.getCredential(storageId)
        }
        if (session != owned || current != credential) {
            // Signed out since (no credential): this mark may have landed after the sign-out removed
            // it, so it goes. A newer sign-in's credential keeps its own mark.
            if (current == null) runCatchingCancellable { reconcileSignedInMark(sourceId, storageId) }
            throw SourceLoginStageException(SourceLoginFailureStage.REFRESH_SOURCE_STATE, IllegalStateException(SUPERSEDED))
        }
    }

    /**
     * The signed-in mark set from the credential stored now, then the credential read again and the
     * mark set once more when that changed it: a sign-in or sign-out that changed the credential
     * after the first read either marks after this, or is seen by the second read. Every step that
     * changes the credential (a sign-out, a refused sign-in's restore) ends with this. A restore
     * passes [mayWithdraw] false: it shows a credential put back signed in, and with none leaves the
     * mark as it is (a browser sign-in, cookies alone, stays signed in). The mark is a separate,
     * non-transactional store: this converges, it is not one step with the credential.
     */
    /**
     * [reconcileSignedInMark] after a sign-out made in [session]: the mark is withdrawn only while that
     * session is still current, so a newer one (a browser sign-in's, cookies alone) keeps its mark.
     */
    private suspend fun reconcileAfterSignOut(sourceId: Long, storageId: Long, session: String) {
        val current = core.storageForSourceUi(sourceId).cookieSession(storageId) == session
        reconcileSignedInMark(sourceId, storageId, mayWithdraw = current)
    }

    private suspend fun reconcileSignedInMark(sourceId: Long, storageId: Long, mayWithdraw: Boolean = true) {
        val storage = core.storageForSourceUi(sourceId)
        // The credential last verified: an attempt still staged (another instance's) is no sign-in yet.
        val stored = storage.getVerifiedCredential(storageId) != null
        // A credential put back is shown signed in; with none, a browser sign-in (cookies alone) keeps its mark.
        if (!stored && !mayWithdraw) return
        core.markSourceSignedIn(storageId, stored)
        val now = storage.getVerifiedCredential(storageId) != null
        if (now != stored && (now || mayWithdraw)) core.markSourceSignedIn(storageId, now)
    }

    /** Asks the source to sign in, inside its user interaction. */
    // A cancellation is caught only to put the verified credential back, then rethrown unchanged.
    @Suppress("SuspendFunSwallowedCancellation")
    private suspend fun signInWithSource(
        sourceId: Long,
        v2Scope: Pair<SourceKey, Long>?,
        username: String,
        password: String,
        owned: String,
    ): SourceLoginResult = if (v2Scope != null) {
            val (sourceKey, storageId) = v2Scope
            val source = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
                requireNotNull(manager.extensionSourceV2(sourceKey)) {
                    "Unknown extension v2 source: ${sourceKey.canonicalId}"
                }
            }
            loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
                check(ExtensionCapability.LOGIN in source.descriptor.capabilities) {
                    "Source does not implement the login contract: ${sourceKey.canonicalId}"
                }
            }
            // Staged, and taken back below, only while this attempt owns the cookie session: once a newer
            // sign-in (another instance's) began, the credential it stored is never overwritten. The
            // store keeps the credential last verified with it, never another attempt's staged one.
            val loginResult = try {
                secureStorageStage(SourceLoginFailureStage.WRITE_CREDENTIALS) {
                    check(core.storageForSourceUi(sourceId).stageCredentialInCookieSession(storageId, owned, PluginCredential(username, password))) {
                        "A newer sign-in began before this one stored its credential"
                    }
                }
                loginStage(SourceLoginFailureStage.AUTHENTICATE) {
                    manager.withUserInteractionContext(sourceKey) {
                        source.login(v2LoginCredentials(storageId))
                    }
                }
            } catch (failure: SourceLoginStageException) {
                restoreCredential(storageId, owned, failure)
                throw failure
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                // Cancelled (the dialog closed) or failed otherwise while staged: the verified
                // credential goes back, whatever ends the attempt.
                restoreAfterAbort(storageId, owned, failure)
                throw failure
            }
            if (!loginResult.loggedIn) {
                restoreCredential(storageId, owned)
            }
            SourceLoginResult(loginResult.loggedIn, loginResult.errorMessage)
        } else {
            val loginSource = loginStage(SourceLoginFailureStage.PREPARE_SOURCE) {
                val source = manager.source(sourceId)
                    ?: throw IllegalArgumentException("Unknown source: $sourceId")
                (source as? LoginSource)?.takeIf { it.supportsLogin }
                    ?: error("Source does not implement the login contract: $sourceId")
            }
            val loginResult = loginStage(SourceLoginFailureStage.AUTHENTICATE) {
                manager.withUserInteractionContext(sourceId) {
                    loginSource.loginResult(username, password)
                }
            }
            SourceLoginResult(loginResult.loggedIn, loginResult.errorMessage?.boundedLoginError())
        }

    /**
     * The attempt is over (signed in or not) and done with every step that may wait: another new
     * session, the last thing before it returns, so no request begun while it ran (one could still
     * send the earlier account's cookies, or what a refused attempt stored) is sent or changes the
     * jar afterwards. Run even when [earlier] ended those steps, which stays the failure reported;
     * a failure here is then added to it. Only while the session is still [owned]: a newer sign-in
     * (another instance's) or a sign-out that came meanwhile already moved it on, and its requests
     * are never refused by this older attempt ending. A source that cleared its own cookies while
     * signing in moved it on too; what it started after that is left to (r) of ADR-0014 §12.
     */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // under NonCancellable; every failure is reported
    private suspend fun renewAfterSignIn(sourceId: Long, storageId: Long, owned: String, earlier: Throwable?): Boolean {
        // Whether this attempt still owned its session and moved it on: false once a newer one began.
        var moved = false
        val failure = try {
            moved = withContext(NonCancellable) { core.storageForSourceUi(sourceId).renewCookieSessionIf(storageId, owned) } != null
            null
        } catch (error: Throwable) {
            error
        } ?: return moved
        if (earlier != null) earlier.addSuppressed(failure) else throw SourceLoginStageException(SourceLoginFailureStage.REFRESH_SOURCE_STATE, failure)
        return false
    }

    /**
     * The credential last verified, put back over the staged one while the attempt still owns the
     * cookie session [owned]; once a newer sign-in began, its credential stays and nothing is put back.
     */
    @Suppress("SuspendFunSwallowedCancellation") // runs under NonCancellable; caught failures are rethrown or attached to the reported one
    private suspend fun restoreCredential(
        storageId: Long,
        owned: String,
        originalFailure: SourceLoginStageException? = null,
    ) {
        try {
            // Not cancellable: a dialog closed while this waits for storage never leaves the refused credential staged.
            withContext(NonCancellable) {
                val restored = secureStorageStage(SourceLoginFailureStage.RESTORE_CREDENTIALS) {
                    core.storageForSourceUi(storageId).unstageCredentialInCookieSession(storageId, owned)
                }
                // Nothing put back (a newer attempt's credential is there): the mark is that attempt's to set.
                if (restored) runCatchingCancellable { reconcileSignedInMark(storageId, storageId, mayWithdraw = false) }
            }
        } catch (@Suppress("TooGenericExceptionCaught") restoreFailure: Throwable) {
            // The failure that ended the attempt stays the one reported; the rollback's (a cancellation
            // storage raised under NonCancellable included) is added to it.
            if (originalFailure == null) throw restoreFailure
            originalFailure.addSuppressed(restoreFailure)
        }
    }

    /** [restoreCredential] for an attempt cancelled or failed outside its stages: not cancellable, any failure added to [failure]. */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun restoreAfterAbort(storageId: Long, owned: String, failure: Throwable) {
        try {
            withContext(NonCancellable) {
                val restored = core.storageForSourceUi(storageId).unstageCredentialInCookieSession(storageId, owned)
                if (restored) runCatchingCancellable { reconcileSignedInMark(storageId, storageId, mayWithdraw = false) }
            }
        } catch (restoreFailure: Throwable) {
            failure.addSuppressed(restoreFailure)
        }
    }

    private suspend inline fun <T> loginStage(
        stage: SourceLoginFailureStage,
        crossinline block: suspend () -> T,
    ): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SourceLoginStageException) {
        throw failure
    } catch (failure: Throwable) {
        throw SourceLoginStageException(stage, failure)
    }

    private suspend inline fun <T> secureStorageStage(
        stage: SourceLoginFailureStage,
        crossinline block: suspend () -> T,
    ): T = try {
        withTimeout(SOURCE_SECRET_ACCESS_TIMEOUT_MILLIS) { block() }
    } catch (timeout: TimeoutCancellationException) {
        throw SourceLoginStageException(stage, timeout)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SourceLoginStageException) {
        throw failure
    } catch (failure: Throwable) {
        throw SourceLoginStageException(stage, failure)
    }

    private fun String.boundedLoginError(): String? =
        filterNot(Char::isISOControl).trim().take(512).takeIf(String::isNotBlank)

    override suspend fun logoutSource(sourceId: Long): Unit = shared.operationMutex.withLock {
        val v2Scope = shared.requireV2SourceScope(sourceId)
        val storageId = v2Scope?.second ?: sourceId
        val storage = core.storageForSourceUi(sourceId)
        // A new cookie session first: a sign-in in progress (another instance's) that began before
        // never stores its credential, nor a signed-in mark, after this sign-out. The clears below are
        // made only in it, so a sign-in that begins after it (another instance's) keeps what it stores.
        val session = storage.renewCookieSession(storageId)
        // A failure of the source's own sign-out stays the one reported: every later failure is added to it.
        var caught: Throwable? = null
        val cleared = try {
            caught = runCatchingCancellable {
                withContext(PluginSignInSession(session)) { logoutWithSource(sourceId, v2Scope) }
            }.exceptionOrNull()
            storage.setCredentialInCookieSession(storageId, session, null)
        } catch (failure: Throwable) {
            // Cancelled (the dialog closed) or failed: the session is ended all the same.
            val reported = reportedSignOutFailure(caught, failure)
            closeSignOutSession(storage, storageId, session, reported)
            throw reported
        }
        val hookFailure = caught
        // Ended with a new session, only from its own: a request begun in the sign-out's session (another
        // instance's) never stores the old account's cookies once it is over.
        val after = closeSignOutSession(storage, storageId, session, hookFailure)
        // From what is stored now: a sign-in (another instance's) that began after this session keeps its mark.
        val followUp = runCatchingCancellable {
            reconcileAfterSignOut(sourceId, storageId, after ?: session)
            core.rebuildSnapshot(errorMessage = null)
        }.exceptionOrNull()
        (hookFailure ?: followUp)?.let { throw reportedSignOutFailure(hookFailure, followUp) }
        // A newer sign-in kept its credential, or began before the session was ended: not signed out,
        // and the caller reloads what is stored.
        check(cleared && after != null) { "A newer sign-in began during this sign-out" }
    }

    /**
     * The failure a sign-out reports: the source's own ([hook]) when it failed, with [later] added to
     * it; a cancellation stays a cancellation.
     */
    private fun reportedSignOutFailure(hook: Throwable?, later: Throwable?): Throwable = when {
        hook == null -> checkNotNull(later)
        later == null || later === hook -> hook
        later is CancellationException -> later.also { it.addSuppressed(hook) }
        else -> hook.also { it.addSuppressed(later) }
    }

    /**
     * The sign-out's [session] moved on, only while it is still current, not cancellable: the new
     * session, or null once a newer one began. A failure of its own is added to [earlier] when the
     * sign-out already failed, else thrown.
     */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation") // under NonCancellable; every failure is reported
    private suspend fun closeSignOutSession(storage: PluginStorage, storageId: Long, session: String, earlier: Throwable?): String? =
        withContext(NonCancellable) {
            try {
                storage.renewCookieSessionIf(storageId, session)
            } catch (failure: Throwable) {
                if (earlier == null) throw failure
                earlier.addSuppressed(failure)
                null
            }
        }

    private suspend fun logoutWithSource(sourceId: Long, v2Scope: Pair<SourceKey, Long>?) {
            if (v2Scope != null) {
                val source = requireNotNull(manager.extensionSourceV2(v2Scope.first)) {
                    "Unknown extension v2 source: ${v2Scope.first.canonicalId}"
                }
                if (ExtensionCapability.LOGIN in source.descriptor.capabilities) source.logout()
            } else {
                val source = manager.source(sourceId) ?: throw IllegalArgumentException("Unknown source: $sourceId")
                (source as? LoginSource)?.takeIf { it.supportsLogin }?.logout()
            }
    }

    private fun v2LoginCredentials(scopeId: Long): LoginCredentialsV2 = LoginCredentialsV2(
        usernameReference = "$V2_USERNAME_REFERENCE_PREFIX$scopeId",
        passwordReference = "$V2_PASSWORD_REFERENCE_PREFIX$scopeId",
    )
}

private const val SUPERSEDED = "A newer sign-in began before this one ended"
