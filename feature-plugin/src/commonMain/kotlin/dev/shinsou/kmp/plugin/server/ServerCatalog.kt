package dev.shinsou.kmp.plugin.server

import dev.shinsou.kmp.domain.content.ImageProgression

/*
 * ADR-0014: the protocol-neutral surface each server client implements (OPDS, Komga, Kavita,
 * Suwayomi). [ServerExtensionSourceV2] maps it onto the extension v2 contract, so Browse, the
 * library, the reader and downloads treat a server exactly like an extension source.
 *
 * Every value here is server data and therefore untrusted: the adapter bounds it and the v2
 * contract validates it again. Pages are zero-based, matching the v2 contract.
 *
 * Identifiers and URLs the app keeps have every known secret replaced by
 * [ServerUrlCredentials.PLACEHOLDER], so ids passed back into a catalogue may carry it; requests
 * made through [ServerHttpClient] put the key back on the wire.
 */

/** A browse section: a Komga library, a Kavita reading list, an OPDS navigation link... */
public data class ServerSection(val id: String, val title: String)

public data class ServerPublication(
    val id: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    /** One of ongoing, completed, hiatus, cancelled or null when the server does not say. */
    val status: String? = null,
    /** Web page of the title on the server, for "open in browser"; never carries credentials. */
    val webUrl: String? = null,
)

public data class ServerUnit(val id: String, val title: String, val webUrl: String? = null)

public data class ServerPage<T>(val items: List<T>, val hasNextPage: Boolean)

public data class ServerPageImage(
    /** Stable within the unit (for example the zero-based page index). */
    val id: String,
    /** Same-origin or public HTTPS URL; credentials are added by [ServerHttpClient], never embedded. */
    val url: String,
)

/** What one unit is made of, in the order the protocol client prefers (ADR-0014 §6). */
public sealed interface ServerUnitContent {
    /** Page images fetched one by one (REST page endpoints, OPDS-PSE, DiViNa). */
    public data class Pages(
        val pages: List<ServerPageImage>,
        val progression: ImageProgression = ImageProgression.LEFT_TO_RIGHT,
    ) : ServerUnitContent

    /** A whole EPUB file. */
    public data class Epub(val url: String, val byteSize: Long? = null) : ServerUnitContent

    /** A whole CBZ file, unpacked by the host (ADR-0014 §6.4). */
    public data class ComicArchive(val url: String, val byteSize: Long? = null) : ServerUnitContent

    /** A plain-text file. */
    public data class PlainText(val url: String) : ServerUnitContent

    /** A format the app cannot read (PDF without server-side rendering, CBR, CB7...). */
    public data class Unsupported(val format: String) : ServerUnitContent
}

/** One server's catalogue, implemented per protocol. */
public interface ServerCatalog {
    public val supportsLatest: Boolean
    public val supportsSearch: Boolean

    /** Browse sections; the first one is what Browse opens with. May be empty. */
    public suspend fun sections(): List<ServerSection>

    public suspend fun browse(sectionId: String?, page: Int): ServerPage<ServerPublication>

    public suspend fun latest(page: Int): ServerPage<ServerPublication>

    public suspend fun search(query: String, page: Int): ServerPage<ServerPublication>

    public suspend fun details(publicationId: String): ServerPublication

    public suspend fun units(publicationId: String, page: Int): ServerPage<ServerUnit>

    public suspend fun content(publicationId: String, unitId: String): ServerUnitContent
}

/** A unit whose format the app cannot read; shown as "unsupported format", never retried. */
public class ServerUnsupportedContentException(public val format: String) :
    IllegalStateException("Unsupported format on the server: $format")
