package dev.shinsou.kmp.files

import android.os.StatFs

internal actual fun platformAvailableBytes(existingPath: String): Long? =
    try {
        StatFs(existingPath).availableBytes.takeIf { it >= 0 }
    } catch (_: IllegalArgumentException) {
        null // StatFs refuses a path it cannot stat
    }
