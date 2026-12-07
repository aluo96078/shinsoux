package dev.shinsou.kmp.files

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal actual fun platformAvailableBytes(existingPath: String): Long? =
    try {
        Files.getFileStore(Path.of(existingPath)).usableSpace.takeIf { it >= 0 }
    } catch (_: IOException) {
        null
    }
