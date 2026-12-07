package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.files.DesktopAppDirectories
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.LegacyInstallationSource
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * The two-key installation of the previous round on the desktop (ADR-0015 §11.15.3): the id in the file `sync-installation-id` of the data directory and
 * the secret under `sync.v3.installation.secret` of the credential store. Only read, to be moved into the single `sync.v3.installation.credential` record.
 */
internal class DesktopLegacyInstallationSource(
    private val secrets: SyncSecretStore,
    private val directory: Path = DesktopAppDirectories.dataRoot,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LegacyInstallationSource {
    private val file get() = directory.resolve(FILE_NAME)

    override suspend fun readId(): SecureRead = withContext(ioDispatcher) {
        try {
            SecureRead.Present(Files.readString(file))
        } catch (_: NoSuchFileException) {
            SecureRead.Missing
        } catch (failure: java.io.IOException) {
            SecureRead.Unavailable("The installation id file could not be read", failure)
        }
    }

    override suspend fun readSecret(): SecureRead = secrets.read(SECRET_KEY)

    override suspend fun clear() {
        withContext(ioDispatcher) { runCatching { Files.deleteIfExists(file) } }
        runCatchingCancellable { secrets.remove(SECRET_KEY) }
    }

    internal companion object {
        const val FILE_NAME = "sync-installation-id"
        const val SECRET_KEY = "sync.v3.installation.secret"
    }
}
