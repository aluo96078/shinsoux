package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.backup.shuyue.KeyValueShuYueMigrationSecretStore
import dev.shinsou.kmp.backup.shuyue.ShuYueMigrationSecretStore
import dev.shinsou.kmp.files.DesktopAppDirectories

/**
 * ShuYue batches use AES-GCM with the master key held by macOS Keychain or current-user DPAPI.
 * Unsupported credential stores fail closed in [DesktopPluginKeyValueStore].
 */
internal class DesktopShuYueMigrationSecretStore(
    store: DesktopPluginKeyValueStore = DesktopPluginKeyValueStore.forDirectory(DesktopAppDirectories.dataRoot),
) : ShuYueMigrationSecretStore by KeyValueShuYueMigrationSecretStore(store)
