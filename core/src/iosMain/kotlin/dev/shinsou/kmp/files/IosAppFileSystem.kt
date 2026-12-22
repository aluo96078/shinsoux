package dev.shinsou.kmp.files

import platform.Foundation.longLongValue
import platform.Foundation.NSNumber
import platform.Foundation.NSFileSize
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.BufferedSink
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeRegular
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import kotlinx.cinterop.ByteVar

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ExperimentalUuidApi::class)
public class IosAppFileSystem constructor(private val root: String) : AppFileSystem {
    public constructor() : this(defaultContentRoot())

    private val manager = NSFileManager.defaultManager

    private companion object {
        fun defaultContentRoot(): String {
            val support = NSSearchPathForDirectoriesInDomains(
                NSApplicationSupportDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String ?: error("Application Support directory is unavailable")
            return "$support/Shinsou/Content"
        }
    }

    override suspend fun write(relativePath: String, bytes: ByteArray): Unit = withContext(Dispatchers.Default) {
        val destination = path(relativePath)
        val parent = destination.substringBeforeLast('/')
        manager.createDirectoryAtPath(parent, withIntermediateDirectories = true, attributes = null, error = null)
        val written = bytes.toNSData().writeToFile(destination, atomically = true)
        check(written) { "Unable to atomically write application file: $relativePath" }
    }

    /** NSData's atomic write already performs a same-volume temporary-file replace. */
    override suspend fun writeAtomically(relativePath: String, bytes: ByteArray): Unit = write(relativePath, bytes)

    /** Streams into a temporary file beside the destination, then renames it into place. */
    override suspend fun writeAtomically(relativePath: String, writer: (BufferedSink) -> Unit): Long =
        withContext(Dispatchers.Default) {
            val destination = path(relativePath).toPath()
            val files = FileSystem.SYSTEM
            destination.parent?.let(files::createDirectories)
            val temporary = "${destination}.${Uuid.random()}.tmp".toPath()
            try {
                files.write(temporary, mustCreate = true, writerAction = writer)
                val size = requireNotNull(files.metadata(temporary).size) { "Written file has no size" }
                files.atomicMove(temporary, destination)
                size
            } finally {
                files.delete(temporary, mustExist = false)
            }
        }

    override suspend fun read(relativePath: String): ByteArray? = withContext(Dispatchers.Default) {
        NSData.dataWithContentsOfFile(path(relativePath))?.toByteArray()
    }

    override suspend fun size(relativePath: String): Long? = withContext(Dispatchers.Default) {
        val attributes = manager.attributesOfItemAtPath(path(relativePath), error = null)
        if (attributes?.get(NSFileType) != NSFileTypeRegular) null else (attributes?.get(NSFileSize) as? NSNumber)?.longLongValue
    }

    override suspend fun exists(relativePath: String): Boolean = withContext(Dispatchers.Default) {
        manager.fileExistsAtPath(path(relativePath))
    }

    override suspend fun delete(relativePath: String): Boolean = withContext(Dispatchers.Default) {
        val target = path(relativePath)
        if (!manager.fileExistsAtPath(target)) false else manager.removeItemAtPath(target, error = null)
    }

    override suspend fun deleteTree(relativeDirectory: String): Boolean = delete(relativeDirectory)

    override suspend fun list(relativeDirectory: String): List<String> = withContext(Dispatchers.Default) {
        val directory = path(relativeDirectory)
        val enumerator = manager.enumeratorAtPath(directory) ?: return@withContext emptyList()
        buildList {
            while (true) {
                val next = enumerator.nextObject() as? String ?: break
                val absolute = "$directory/$next"
                if (manager.attributesOfItemAtPath(absolute, error = null)?.get(NSFileType) == NSFileTypeRegular) {
                    add("${validatedRelativePath(relativeDirectory)}/$next")
                }
            }
        }
    }

    override suspend fun list(relativeDirectory: String, maximumEntries: Int): List<String> =
        withContext(Dispatchers.Default) {
            require(maximumEntries >= 0) { "Maximum directory entry count cannot be negative" }
            val directory = path(relativeDirectory)
            val enumerator = manager.enumeratorAtPath(directory) ?: return@withContext emptyList()
            buildList {
                while (true) {
                    val next = enumerator.nextObject() as? String ?: break
                    val absolute = "$directory/$next"
                    if (manager.attributesOfItemAtPath(absolute, error = null)?.get(NSFileType) ==
                        NSFileTypeRegular
                    ) {
                        require(size < maximumEntries) { "Directory contains too many files" }
                        add("${validatedRelativePath(relativeDirectory)}/$next")
                    }
                }
            }
        }

    override fun uri(relativePath: String): String = NSURL.fileURLWithPath(path(relativePath)).absoluteString ?: ""

    override fun absolutePath(relativePath: String): String = path(relativePath)

    private fun path(relativePath: String): String = "$root/${validatedRelativePath(relativePath)}"
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun ByteArray.toNSData(): NSData = if (isEmpty()) {
    NSData()
} else {
    usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun NSData.toByteArray(): ByteArray = memScoped {
    val size = length.toInt()
    if (size <= 0) ByteArray(0)
    else bytes?.reinterpret<ByteVar>()?.readBytes(size) ?: ByteArray(0)
}
