package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import dev.shinsou.kmp.domain.model.ReadingLocator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The ninth review (ADR-0015 §11.14 round 9 fixes, third batch): disclosure, accepts, renames and the prune obligations. */
class SyncV3TenthRoundTest {
    private suspend fun TestDevice.seedTenthTitles() {
        repeat(4) { t ->
            val manga = repository.upsertManga(fixtures.manga("t$t", "Title $t", favorite = false))
            repository.upsertChapters(fixtures.chapters(manga.id, "t$t", (1..3).map { "u$it" }))
        }
    }

    @Test
    fun aDisclosureStartedUnderOneAccountIsNeverSentForTheNextOne() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            a.seedTenthTitles()
            a.signIn(register = true)
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Blinded, null)
            assertTrue(a.sync())
            val manga = a.repository.currentSnapshot.mangas.first { it.favorite }
            val hash = assertNotNull(a.service.shareableWork(manga))

            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.beforeDisclosures = { server.beforeDisclosures = null; reached.complete(Unit); runBlocking { release.await() } }
            val sharing = launch(Dispatchers.Default) { a.service.shareWork(hash, "someone", "hi", confirmDisclosure = true) }
            reached.await()
            // The pre-query is still on its way when another account takes this device over.
            a.service.logout()
            a.signIn(register = true, user = "bob")
            val before = server.requests.size
            release.complete(Unit)
            sharing.join()

            assertTrue(server.disclosedHashes("alice").isEmpty(), "nothing was disclosed for alice's old run")
            assertTrue(server.disclosedHashes("bob").isEmpty(), "bob received no disclosure")
            assertTrue(
                server.requests.drop(before).none { it.contains("/disclose") || it.contains("/shares") },
                "neither a disclosure nor a share was sent after the switch: ${server.requests.drop(before)}",
            )
        } finally {
            a.close()
        }
    }

    // ---- 2. a migrated commit with a lost ledger that the account moved past -----------------------------------------------------------

    @Test
    fun aMigratedCommitWithALostLedgerStillProtectsTheLibraryWhenAnotherDeviceMovedTheAccountOn() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            assertTrue(b.sync())
            // Another device takes the account to epoch 1 and then 2 (the old build's commit of epoch 1 was lost on its way to A).
            b.service.e2ee.enable(E2eeMode.Standard)
            val recovery = b.service.e2ee.rotate()
            assertEquals(2L, server.epoch("alice"))
            val favourites = a.favorites()
            assertEquals(2, favourites.size)
            // The commit of the old build left out what only A still has: the server no longer holds those records.
            server.accountRecords("alice").keys.filter { it.first == SyncKinds.LIBRARY }.forEach { server.purgeRecord("alice", it.first, it.second) }

            // What an older build wrote when it was stopped inside its commit (format 2): the transition in meta, with a ledger of no use.
            val old = """{"id":"old-commit","serverUrl":"${a.url()}","userId":"${a.userId()}","from":"none","to":"e2ee","fromEpoch":0,"toEpoch":1,
                |"phase":"committing","createdAtMillis":1}""".trimMargin()
            a.store.setMeta("e2ee.transition", old)
            TransitionJournalMigration.apply(a.driver)
            a.restart()
            assertEquals("committing", a.journalRows()["old-commit"])

            // The upgraded app meets the account at epoch 2: the row is ended, and the library is still here after the full pull.
            a.service.e2ee.refresh()
            unlockWith(a, recovery)
            assertTrue(a.sync())
            assertTrue(a.sync())

            assertEquals("done", a.journalRows()["old-commit"])
            assertEquals(favourites, a.favorites(), "the library was not pruned by the reconciliation that covered the lost commit")
            assertEquals(null, a.reconciliationDue(), "the obligation was completed")
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 8. a category kept for a new link goes out again -----------------------------------------------------------------------------

    @Test
    fun aCategoryKeptBecauseOfANewLinkIsSentAgainAndASecondDeviceRestoresTheAssociation() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = syncedAccount(server)
        val b = plainDevice(server, "B", register = false)
        try {
            val category = a.repository.createCategory("Late")
            val first = a.repository.currentSnapshot.mangas.first { it.favorite }.id
            val second = a.repository.currentSnapshot.mangas.last { it.favorite }.id
            a.repository.setMangaCategories(first, listOf(category.id))
            assertTrue(a.sync())
            val categoryKey = checkNotNull(a.store.categoryUuid(category.id))
            server.purgeRecord("alice", SyncKinds.CATEGORY, categoryKey)
            a.oweReconciliation(ReconcileReason.None)
            a.service.pullerForTest.pruneFault = { point ->
                if (point == PrunePoint.AfterMark) {
                    a.service.pullerForTest.pruneFault = null
                    runBlocking { a.repository.setMangaCategories(second, listOf(category.id)) }
                }
            }

            a.sync()
            assertTrue(a.sync())

            assertTrue(
                server.accountRecords("alice").containsKey(SyncKinds.CATEGORY to categoryKey),
                "the next push sent the category again",
            )
            assertTrue(b.sync())
            val restored = b.repository.currentSnapshot
            val categoryOnB = restored.categories.firstOrNull { it.name == "Late" }
            assertNotNull(categoryOnB, "the second device has the category")
            val titleOfSecond = a.repository.currentSnapshot.mangas.first { it.id == second }.title
            val secondOnB = restored.mangas.first { it.title == titleOfSecond }
            assertTrue(restored.mangaCategories.any { it.mangaId == secondOnB.id && it.categoryId == categoryOnB.id })
        } finally {
            a.close()
            b.close()
        }
    }

    // ---- 11. a history that only lost its reading time is not written again -------------------------------------------------------------

    @Test
    fun aHistoryWhoseReadingTimeIsAlreadyZeroIsNotRewrittenByTheNextPruneAndKeepsItsLocator() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = TestDevice(server, "A")
        try {
            val manga = a.repository.upsertManga(a.fixtures.manga("remote-9", "Nine", favorite = true))
            val chapter = a.repository.upsertChapters(a.fixtures.chapters(manga.id, "remote-9", listOf("u1"))).single()
            val scope = checkNotNull(a.identity.scopeFor(chapter))
            val locator = ReadingLocator.Text(schemaVersion = 1, scope = scope, resourceId = "body", blockId = "b-1", offset = 3, progression = 0.25)
            a.repository.markChapterProgress(chapter.id, lastPageRead = 0, read = false, readAt = 1_700_000_500_000, lastLocator = locator)
            a.signIn(register = true)
            assertTrue(a.sync())
            val hash = WorkKey(1, TestSourceKey.packageId, TestSourceKey.sourceId, "remote-9").hash
            server.purgeRecord("alice", SyncKinds.HISTORY, hash)

            a.oweReconciliation(ReconcileReason.None)
            assertTrue(a.sync())
            val first = a.repository.currentSnapshot.histories.single { it.chapterId == chapter.id }
            assertEquals(0L, first.lastRead, "the reading time went with the history record")
            assertNotNull(first.lastLocator, "the position belongs to the progress record, which is still live")

            val before = a.repository.currentSnapshot
            a.oweReconciliation(ReconcileReason.None)
            assertTrue(a.sync())
            val after = a.repository.currentSnapshot
            assertTrue(before === after, "nothing changed, so the library was not written again")
            assertNotNull(after.histories.single { it.chapterId == chapter.id }.lastLocator)
        } finally {
            a.close()
        }
    }

    // ---- 9. accepting a share and renaming the device across a sign-in ---------------------------------------------------------------

    @Test
    fun anAcceptThatWaitsForTheServerSurvivesTheSameAccountSigningInAgain() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        // A fixed installation: signing in again claims the same device row, so the old session's tokens die.
        val a = plainDevice(server, installationIds = InMemorySyncInstallationIdStore())
        try {
            a.repository.toggleMangaFavorite(a.repository.currentSnapshot.mangas.first().id)
            assertTrue(a.sync())
            a.service.e2ee.enable(E2eeMode.Standard)
            val work = workOf("t3", "Title 3")
            server.addShare("alice", "share-10", work)
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.onAccept = { server.onAccept = null; reached.complete(Unit); runBlocking { release.await() } }
            val accept = launch(Dispatchers.Default) { a.service.acceptShare("share-10") }
            reached.await()
            // The same account signs in again over its own session (a new login, so the answer is not for the old session).
            a.signIn(register = false)
            release.complete(Unit)
            accept.join()
            a.service.e2ee.refresh()
            assertTrue(a.sync())

            assertTrue(a.store.loadRecord(SyncKinds.LIBRARY, work.hash)?.state?.isLive == true, "the accepted work is in the library")
            assertNull(a.store.meta("pending_accepts"), "the obligation is finished")
            assertTrue(server.requests.count { it.contains("/shares/share-10/accept") } >= 2, "the held request was refused (401) and the obligation sent it again")
        } finally {
            a.close()
        }
    }

    @Test
    fun aRenameAnsweredAfterAnotherAccountSignedInDoesNotRenameTheNewDevice() = runBlocking<Unit> {
        SodiumPrimitives.initialize()
        val server = FakeSyncServer()
        val a = plainDevice(server)
        try {
            val own = a.service.listDevices().getOrThrow().single { it.current }
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.beforeRename = { server.beforeRename = null; reached.complete(Unit); runBlocking { release.await() } }
            val renaming = launch(Dispatchers.Default) { a.service.renameDevice(own.id, "Renamed by alice") }
            reached.await()
            a.service.logout()
            a.signIn(register = true, user = "bob")
            release.complete(Unit)
            renaming.join()

            assertTrue(a.store.meta(SyncV3Service.META_DEVICE_NAME) != "Renamed by alice", "bob's device keeps its own name")
        } finally {
            a.close()
        }
    }
}
