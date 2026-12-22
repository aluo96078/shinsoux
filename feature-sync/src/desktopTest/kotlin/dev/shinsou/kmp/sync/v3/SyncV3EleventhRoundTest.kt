package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The tenth review (ADR-0015 §11.14, "第十一輪"): drafts bound to their sign-in, blinded records the server still holds, the undecided range, credentials in memory. */
class SyncV3EleventhRoundTest {
    private suspend fun TestDevice.seedElevenTitles() {
        repeat(4) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", (1..3).map { "u$it" }))
        }
    }

    @Test
    fun aRecoveryKeyDraftOfOneAccountIsNeverCommittedUnderAnotherAtTheSameEpoch() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val draft = a.service.e2ee.prepareRecoveryKeyRegeneration()
            // Another account takes the device over and reaches the same epoch.
            a.service.logout()
            a.signIn(register = true, user = "bob")
            a.confirmDowngrade() // this device used an encrypted account on this server: a plaintext one is confirmed first
            a.service.e2ee.enable(E2eeMode.Standard)
            assertEquals(server.epoch("alice"), server.epoch("bob"))
            val bobsKeyring = server.keyring("bob")

            val failure = runCatching { a.service.e2ee.commitRecoveryKeyRegeneration(draft) }.exceptionOrNull()

            assertTrue(failure is SyncApiException && failure.status == 401, "refused: $failure")
            assertEquals(bobsKeyring, server.keyring("bob"), "nothing was written for bob")
            // The draft is dropped: even a retry after a fresh sign-in of the same account cannot revive it.
            assertTrue(runCatching { a.service.e2ee.commitRecoveryKeyRegeneration(draft) }.isFailure)
        } finally {
            a.close()
        }
    }

    @Test
    fun aLiveBlindedRecordThatCannotBeIdentifiedDefersThePruneAndKeepsTheObligation() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.seedElevenTitles()
            a.signIn(register = true)
            a.favorite(0)
            a.favorite(1)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val favourites = a.favorites()
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            // The ident of a live record no longer opens, and this device has forgotten its wire key: the server still holds it, but it cannot be named.
            server.tamperField("alice", key.first, key.second, SyncCipher.IDENT_FIELD)
            a.store.clearRemoteKeys()
            a.oweReconciliation(ReconcileReason.Commit)

            a.sync()

            assertEquals(favourites, a.favorites(), "nothing was removed on this evidence")
            assertNotNull(a.reconciliationDue(), "the obligation stays")
            assertNotNull(a.store.meta(META_DEFERRED), "and says why")
        } finally {
            a.close()
        }
    }

    @Test
    fun theProtectionOfAMigratedCommitSurvivesAKeepAllAndARestartUntilTheEvidenceComes() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            b.service.e2ee.enable(E2eeMode.Standard)
            val recovery = b.service.e2ee.rotate()
            val favourites = a.favorites()
            server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.forEach { server.loseRecord("alice", it.first, it.second) }
            val old = """{"id":"old-commit","serverUrl":"${a.url()}","userId":"${a.userId()}","from":"none","to":"e2ee","fromEpoch":0,"toEpoch":1,
                |"phase":"committing","createdAtMillis":1}""".trimMargin()
            a.store.setMeta("e2ee.transition", old)
            TransitionJournalMigration.apply(a.driver)
            a.restart()
            // No evidence about resets yet: the reconciliation completes as KeepAll and the range stays undecided.
            server.omitLastResetEpoch = true
            a.service.e2ee.refresh()
            unlockWith(a, recovery)
            assertTrue(a.sync())
            assertNotNull(a.store.unverified(), "undecided")
            assertEquals(favourites, a.favorites())

            a.restart().start()
            server.omitLastResetEpoch = false
            a.service.e2ee.refresh()
            assertTrue(a.sync())
            assertTrue(a.sync())

            assertEquals(favourites, a.favorites(), "the evidence came: the commit's protection was still there, nothing was pruned")
            assertNull(a.store.unverified())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun aSignInStampThatCrossedTheDialogIsRefusedForAnotherAccountAndNothingIsDisclosed() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.seedElevenTitles()
            a.signIn(register = true)
            a.favorite(0)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val hash = assertNotNull(a.service.shareableWork(a.repository.currentSnapshot.mangas.first { it.favorite }))
            val stamp = a.service.e2ee.signInStamp()
            // The question is open; meanwhile another account signs in and the user answers yes.
            a.service.logout()
            a.signIn(register = true, user = "bob")
            val before = server.requests.size

            val result = a.service.shareWork(hash, "someone", "hi", confirmDisclosure = true, signInStamp = stamp)

            assertTrue(result.isFailure)
            assertTrue(server.disclosedHashes("alice").isEmpty())
            assertTrue(server.disclosedHashes("bob").isEmpty())
            assertTrue(server.requests.drop(before).none { it.contains("/disclose") || it.contains("/shares") })
            assertFalse(runCatching { a.service.e2ee.setDisclosureAutoConfirm(true, stamp) }.isSuccess, "the preference is not written for another sign-in either")
        } finally {
            a.close()
        }
    }

    @Test
    fun tokensThatCouldNotBeWrittenAreReportedUntilAWriteSucceedsAndASyncDoesNotClearIt() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val store = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also { a.secrets = it; a.restart() }
            val slot = SessionSlots.slotKey(checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT)))
            store.failWrites(slot, 1000)
            server.expireAccessTokens()
            assertTrue(a.sync())
            assertTrue(a.service.state.value.credentialsUnsaved, "the newest tokens are only in memory")

            assertTrue(a.sync(), "a sync that succeeds does not clear the report")
            assertTrue(a.service.state.value.credentialsUnsaved)

            store.failWrites(slot, 0)
            a.service.sessionTokensForTest.flush()
            assertFalse(a.service.state.value.credentialsUnsaved)
        } finally {
            a.close()
        }
    }

    @Test
    fun aPlainCopyThatCannotBeReadDoesNotBlockTheHealthySlotInUse() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val other = if (active == "a") "b" else "a"
            val store = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also { a.secrets = it; a.restart() }
            store.script(SessionSlots.plainKey(other), SecureRead.Unavailable("locked"))
            a.restart().start()

            assertEquals("1", a.store.meta(SyncV3Service.META_SIGNED_IN))
            assertTrue(a.sync(), "the slot in use was adopted")
        } finally {
            a.close()
        }
    }
}
