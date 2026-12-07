package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.plugin.storage.InMemoryPluginKeyValueStore
import dev.shinsou.kmp.sync.v3.KeyValueSyncSecretStore
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SyncInstallationIds
import dev.shinsou.kmp.sync.v3.SyncInstallationStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** ADR-0015 §11.15.3 on the desktop: one record; the two-key format of the previous round is moved into it. */
class DesktopSyncInstallationIdStoreTest {
    private val directory = Files.createTempDirectory("installation-id")
    private val keyValues = InMemoryPluginKeyValueStore()
    private val secrets = KeyValueSyncSecretStore(keyValues)

    private fun store() = SyncInstallationStore(secrets, DesktopLegacyInstallationSource(secrets, directory))

    @Test
    fun theRecordIsCreatedOnceAndKept() = runBlocking<Unit> {
        val installation = store().loadOrCreate()

        assertTrue(SyncInstallationIds.valid(installation.id), installation.id)
        assertEquals(43, installation.secret.length)
        assertIs<SecureRead.Present>(secrets.read(SyncInstallationStore.RECORD))
        val again = store().loadOrCreate()
        assertEquals(installation.id, again.id, "another start of the app finds the same one")
        assertEquals(installation.secret, again.secret)
    }

    @Test
    fun theTwoKeysOfThePreviousRoundAreMovedIntoOneRecordAndRemoved() = runBlocking<Unit> {
        val id = SyncInstallationIds.generate()
        val secret = SyncInstallationIds.generateSecret()
        Files.writeString(directory.resolve(DesktopLegacyInstallationSource.FILE_NAME), id + "\n")
        keyValues.putString(DesktopLegacyInstallationSource.SECRET_KEY, secret)

        val installation = store().loadOrCreate()

        assertEquals(id, installation.id)
        assertEquals(secret, installation.secret)
        assertTrue(Files.notExists(directory.resolve(DesktopLegacyInstallationSource.FILE_NAME)))
        assertEquals(null, keyValues.getString(DesktopLegacyInstallationSource.SECRET_KEY))
    }

    @Test
    fun aLegacyIdWithoutASecretGivesAFreshRecord() = runBlocking<Unit> {
        val id = SyncInstallationIds.generate()
        Files.writeString(directory.resolve(DesktopLegacyInstallationSource.FILE_NAME), id)

        val installation = store().loadOrCreate()

        assertNotEquals(id, installation.id)
    }
}
