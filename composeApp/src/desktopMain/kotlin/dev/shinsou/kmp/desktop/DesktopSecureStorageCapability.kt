package dev.shinsou.kmp.desktop

import dev.shinsou.kmp.files.DesktopPlatform
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageCapability
import dev.shinsou.kmp.sync.v3.e2ee.SecureStorageStatus

/**
 * macOS（鑰匙圈）與 Windows（DPAPI）把憑證交給作業系統保護；Linux 與其他平台沒有實作
 * （[DesktopMasterKeyStoreFactory]），E2EE 金鑰不放在這裡（ADR-0015 §4.1）。
 */
internal class DesktopSecureStorageCapability(private val platform: DesktopPlatform) : SecureStorageCapability {
    override suspend fun status(): SecureStorageStatus = when (platform) {
        DesktopPlatform.MAC_OS, DesktopPlatform.WINDOWS -> SecureStorageStatus.Supported
        DesktopPlatform.LINUX, DesktopPlatform.OTHER ->
            SecureStorageStatus.Unsupported("This desktop platform has no secure credential store")
    }
}
