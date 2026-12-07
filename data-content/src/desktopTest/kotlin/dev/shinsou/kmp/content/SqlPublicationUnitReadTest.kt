package dev.shinsou.kmp.content

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shinsou.kmp.content.transaction.ContentSyncMode
import dev.shinsou.kmp.domain.model.PublicationKey
import dev.shinsou.kmp.domain.model.UnitKey
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract of [PublicationStore.findUnit] on the SQL store (see the in-memory test of the same name). */
class SqlPublicationUnitReadTest {
    private fun runtime(directory: java.nio.file.Path, blobs: String): Pair<ContentFoundationRuntime, JdbcSqliteDriver> {
        val driver = JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("content.sqlite")}")
        return ContentFoundationRuntime(
            driver,
            contentBlobDirectoryPath = directory.resolve(blobs).toString(),
            syncModeProvider = { ContentSyncMode.INACTIVE },
        ) to driver
    }

    @Test
    fun oneUnitComesWithItsManifestsAndTheBodyFreeOutlineAndSurvivesARestart() {
        val directory = Files.createTempDirectory("content-unit-read")
        try {
            val (first, firstDriver) = runtime(directory, "blobs")
            val result = PublicationUnitReadFixture.acquire(first.blobStore)
            first.transactions.commit(PublicationUnitReadFixture.batch(result))
            firstDriver.close()

            val (reopened, driver) = runtime(directory, "blobs")
            val wanted = result.units[2]
            val read = assertNotNull(reopened.publications.findUnit(wanted.key))
            assertEquals(wanted, read.unit)
            assertEquals(result.manifests[2], read.unit.latestManifest)
            assertEquals(result.acquisition.id, read.acquisition.id)
            assertEquals(result.acquisition.splitPlanJson, read.acquisition.splitPlanJson)
            assertEquals(result.units.map { it.key }, read.outline.units.map { it.key })
            assertTrue(read.outline.units.all { it.manifestRevisions.isEmpty() })
            // The whole publication reads the same unit.
            assertEquals(wanted, assertNotNull(reopened.publications.find(result.publicationDraft.key)).units[2])
            driver.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun anUnknownUnitOrPublicationIsNull() {
        val directory = Files.createTempDirectory("content-unit-read-missing")
        try {
            val (runtime, driver) = runtime(directory, "blobs")
            val result = PublicationUnitReadFixture.acquire(runtime.blobStore)
            runtime.transactions.commit(PublicationUnitReadFixture.batch(result))
            val key = result.publicationDraft.key

            assertNull(runtime.publications.findUnit(UnitKey(key, "99999999-9999-4999-8999-999999999999")))
            assertNull(runtime.publications.findUnit(UnitKey(PublicationKey("44444444-4444-4444-8444-444444444444"), result.units[0].key.value)))
            driver.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun readingOneUnitDoesNotDecodeTheOthers() {
        val directory = Files.createTempDirectory("content-unit-read-lazy")
        try {
            val (runtime, driver) = runtime(directory, "blobs")
            val result = PublicationUnitReadFixture.acquire(runtime.blobStore)
            runtime.transactions.commit(PublicationUnitReadFixture.batch(result))
            val broken = result.units[0].key.value
            driver.execute(
                identifier = null,
                sql = "UPDATE content_units SET unit_json = ? WHERE unit_id = ?",
                parameters = 2,
            ) {
                bindString(0, "not-json")
                bindString(1, broken)
            }.value

            // Another chapter reads; the whole publication, which decodes every unit, does not.
            assertEquals(result.units[1], assertNotNull(runtime.publications.findUnit(result.units[1].key)).unit)
            assertFails { runtime.publications.find(result.publicationDraft.key) }
            assertFails { runtime.publications.findUnit(result.units[0].key) }
            driver.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
