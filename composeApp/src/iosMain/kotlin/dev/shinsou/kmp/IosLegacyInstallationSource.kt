package dev.shinsou.kmp

import dev.shinsou.kmp.sync.v3.LegacyInstallationSource
import dev.shinsou.kmp.sync.v3.SecureRead

/**
 * The two Keychain items of the previous round (ADR-0015 §11.15.3): service `dev.shinsou.sync.installation`, accounts `installation-id` and
 * `installation-secret`. Only read, to be moved into the single record of [dev.shinsou.kmp.sync.v3.SyncInstallationStore].
 */
internal class IosLegacyInstallationSource(
    private val keychain: IosSyncKeychainApi = SecurityFrameworkIosSyncKeychainApi(service = SERVICE),
) : LegacyInstallationSource {
    override suspend fun readId(): SecureRead = read(ID_ACCOUNT)

    override suspend fun readSecret(): SecureRead = read(SECRET_ACCOUNT)

    override suspend fun clear() {
        keychain.delete(ID_ACCOUNT)
        keychain.delete(SECRET_ACCOUNT)
    }

    private fun read(account: String): SecureRead = when (val result = keychain.read(account)) {
        is IosSyncKeychainReadResult.Value -> strictUtf8(result.bytes)
        IosSyncKeychainReadResult.Missing -> SecureRead.Missing
        is IosSyncKeychainReadResult.Corrupt -> SecureRead.Corrupt("Keychain status ${result.status}")
        // The same decision as everywhere else: without a Keychain here (unsigned simulator) there is no older value, and the new record goes to the plain file.
        is IosSyncKeychainReadResult.Unavailable ->
            if (iosKeychainFallsBack(result.status)) SecureRead.Missing else SecureRead.Unavailable("Keychain status ${result.status}")
    }

    internal companion object {
        const val SERVICE = "dev.shinsou.sync.installation"
        const val ID_ACCOUNT = "installation-id"
        const val SECRET_ACCOUNT = "installation-secret"
    }
}
