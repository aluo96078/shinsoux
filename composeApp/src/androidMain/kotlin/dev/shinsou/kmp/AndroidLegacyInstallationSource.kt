package dev.shinsou.kmp

import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.sync.v3.LegacyInstallationSource
import dev.shinsou.kmp.sync.v3.SecureRead
import dev.shinsou.kmp.sync.v3.SyncSecretStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

/**
 * The two-key installation of the previous round on Android (ADR-0015 §11.15.3): the id in `sync-installation-id` of the app's `noBackupFilesDir`, the secret
 * under `sync.v3.installation.secret` of the encrypted store. Only read, to be moved into the single record of [dev.shinsou.kmp.sync.v3.SyncInstallationStore].
 */
internal class AndroidLegacyInstallationSource(
    private val secrets: SyncSecretStore,
    private val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LegacyInstallationSource {
    private val file get() = File(directory, FILE_NAME)

    override suspend fun readId(): SecureRead = withContext(ioDispatcher) {
        try {
            SecureRead.Present(file.readText())
        } catch (failure: FileNotFoundException) {
            // Only a file that is really not there is missing; a refusal (permission) that also says "FileNotFound" is not.
            if (!file.exists()) SecureRead.Missing else SecureRead.Unavailable("The installation id file could not be read", failure)
        } catch (failure: java.io.IOException) {
            SecureRead.Unavailable("The installation id file could not be read", failure)
        }
    }

    override suspend fun readSecret(): SecureRead = secrets.read(SECRET_KEY)

    override suspend fun clear() {
        withContext(ioDispatcher) { runCatching { file.delete() } }
        runCatchingCancellable { secrets.remove(SECRET_KEY) }
    }

    internal companion object {
        const val FILE_NAME = "sync-installation-id"
        const val SECRET_KEY = "sync.v3.installation.secret"
    }
}
