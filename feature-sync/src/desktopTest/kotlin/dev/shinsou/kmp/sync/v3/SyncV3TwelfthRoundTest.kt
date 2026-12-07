package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import dev.shinsou.kmp.sync.v3.e2ee.openRecords
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The eleventh review (ADR-0015 §11.15, "第十二輪"). */
class SyncV3TwelfthRoundTest {
    @Test
    fun aBlindedTombstoneWithoutAnIdentIsNamedByTheLocalRecordItBlindsAndIsNotSeen() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val work = workOf("t1", "Title 1")
            a.seedLibrary(work)
            val cipher = SyncCipher(ByteArray(32) { 7 }, a.userId(), 1, E2eeMode.Blinded)
            val wire = WireRecord(
                kind = SyncKinds.LIBRARY, key = cipher.wireKey(SyncKinds.LIBRARY, work.hash), seq = 5,
                fields = JsonObject(emptyMap()), clocks = emptyMap(), deleted = WireDeleted(true, "1700000000200:0:devB"),
            )

            val opened = openRecords(listOf(wire), cipher, a.store)

            assertEquals(work.hash, opened.records.single().key, "the tombstone is applied to the local record")
            assertEquals(0, opened.skippedRecords)
            assertTrue((SyncKinds.LIBRARY to work.hash) in opened.derivedKeys, "and is marked as derived, so it is not counted as seen")
        } finally {
            a.close()
        }
    }

    @Test
    fun anInterruptedFullPullKeepsItsPositionAndTheCursorMovesOnlyWhenItIsDone() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val cursorBefore = a.store.meta(SyncV3Service.META_CURSOR)
            a.store.setMeta(SyncV3Service.META_FULL_PULL, "1")
            a.oweReconciliation(ReconcileReason.KeepAll)
            assertTrue(a.sync())
            assertNull(a.store.meta(SyncV3Service.META_FULL_PULL), "the position is gone once the pull is done")
            assertNotNull(a.store.meta(SyncV3Service.META_CURSOR))
            assertTrue(cursorBefore != null)
        } finally {
            a.close()
        }
    }

    @Test
    fun noRefreshIsSentWhenTheInstallationSecretIsUnavailableAndTheErrorIsRetryable() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val ids = InMemorySyncInstallationIdStore()
        val a = syncedAccount(server, ids)
        try {
            val before = server.refreshAttempts.size
            a.restart().start()
            ids.failNext = true
            server.expireAccessTokens()

            val result = a.service.listDevices()

            assertTrue(result.isFailure)
            assertEquals(before, server.refreshAttempts.size, "nothing was sent without the secret")
            assertTrue((result.exceptionOrNull() as SyncApiException).isTransient)
        } finally {
            a.close()
        }
    }

    @Test
    fun aCommittedTransitionFinishesAndItsUnseenRecordsAreKeptWhileTheReconciliationIsDeferred() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            repeat(3) { t ->
                val manga = a.repository.upsertManga(a.fixtures.manga("t$t", "Title $t", favorite = false))
                a.repository.upsertChapters(a.fixtures.chapters(manga.id, "t$t", listOf("u1")))
            }
            a.signIn(register = true)
            a.favorite(0)
            a.favorite(1)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Blinded)
            assertTrue(a.sync())
            val key = server.accountRecords("alice").keys.first { it.first == SyncKinds.LIBRARY }
            server.tamperField("alice", key.first, key.second, SyncCipher.IDENT_FIELD)
            a.store.clearRemoteKeys()
            a.oweReconciliation(ReconcileReason.Commit)

            a.sync()

            assertNotNull(a.store.meta(META_DEFERRED))
            assertEquals(a.service.state.value.reconcileDeferred, a.store.meta(META_DEFERRED), "the screen is told why")
            // The next transition is not blocked by the record that can never be opened.
            a.service.e2ee.rotate()
            assertTrue(a.journalRows().values.none { it == "rebasing" })
        } finally {
            a.close()
        }
    }

    @Test
    fun aCorruptSecureSlotWithAnUndeterminedPlainCopyKeepsTheLogin() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val store = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also { a.secrets = it; a.restart() }
            store.script(SessionSlots.slotKey(active), SecureRead.Corrupt("bad"))
            store.script(SessionSlots.plainKey(active), SecureRead.Unavailable("locked"))
            a.restart().start()

            assertEquals("1", a.store.meta(SyncV3Service.META_SIGNED_IN))
            assertFalse(a.service.state.value.sessionExpired)
        } finally {
            a.close()
        }
    }

    @Test
    fun oneFailingOrphanCleanupDoesNotSkipTheOthers() = runBlocking<Unit> {
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        try {
            val active = checkNotNull(a.store.meta(SyncV3Service.META_SESSION_SLOT))
            val inactive = if (active == "a") "b" else "a"
            a.keyValues.putString(SessionSlots.slotKey(inactive), "garbage")
            a.keyValues.putString(SyncV3Service.KEY_REFRESH_TOKEN, "old")
            val store = ScriptedSyncSecretStore(KeyValueSyncSecretStore(a.keyValues)).also { a.secrets = it; a.restart() }
            store.failRemoves(SessionSlots.slotKey(inactive), 1)

            a.restart().start()

            assertNull(a.keyValues.getString(SyncV3Service.KEY_REFRESH_TOKEN), "the legacy key went although the slot's removal failed")
        } finally {
            a.close()
        }
    }
}
