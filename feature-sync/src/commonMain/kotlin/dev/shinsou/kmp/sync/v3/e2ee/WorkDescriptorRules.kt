package dev.shinsou.kmp.sync.v3.e2ee

import dev.shinsou.kmp.sync.v3.WireWork
import dev.shinsou.kmp.sync.v3.WorkKey

/**
 * The server's rules for a work descriptor (`validateWork` and `validURL` of the sync service): a staging upload with one descriptor
 * the server refuses is refused as a whole (422), so the records that need it are held back before anything is sent.
 */
internal object WorkDescriptorRules {
    private const val MAX_TITLE = 512
    private const val MAX_AUTHOR = 512
    private const val MAX_LANGUAGE = 35
    private const val MAX_SOURCE_NAME = 128
    private const val MAX_URL_BYTES = 2048

    fun valid(work: WireWork): Boolean {
        val key = runCatching { WorkKey(work.keyVersion, work.packageId, work.sourceId, work.remoteId) }.getOrNull()
        return key != null && key.hash == work.hash && titleOk(work.title) && work.contentKind in setOf("manga", "novel") &&
            textOk(work.author, MAX_AUTHOR) && textOk(work.language, MAX_LANGUAGE) && textOk(work.sourceName, MAX_SOURCE_NAME) &&
            work.coverUrl?.let { urlOk(it, httpsOnly = true) } != false && work.repositoryUrl?.let { urlOk(it, httpsOnly = false) } != false
    }

    private fun titleOk(title: String): Boolean = title.codePointCount() in 1..MAX_TITLE && title.isNotBlank() && '\u0000' !in title

    private fun textOk(value: String?, max: Int): Boolean = value == null || (value.codePointCount() <= max && '\u0000' !in value)

    private fun String.codePointCount(): Int = count { !it.isLowSurrogate() }

    private fun urlOk(value: String, httpsOnly: Boolean): Boolean {
        if (value.encodeToByteArray().size > MAX_URL_BYTES || '\u0000' in value) return false
        val scheme = value.substringBefore("://", "").lowercase()
        val host = value.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        return host.isNotEmpty() && (scheme == "https" || (!httpsOnly && scheme == "http"))
    }
}
