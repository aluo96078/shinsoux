package dev.shinsou.kmp.plugin.server

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Removes server credentials from text before it reaches a log line, an error message or a
 * persisted URL (ADR-0014 §5.2-4). Covers the known secret values plus the shapes servers put
 * credentials in: `apiKey`/`api_key`/`token` query parameters, Kavita's `/api/opds/<key>` path and
 * `Authorization` header values. [ServerUrlCredentials.PLACEHOLDER] is not a secret and is kept.
 */
public class ServerSecretRedactor(secrets: Collection<String> = emptyList()) {
    /** Every value given, short ones included, so [plus] never drops one. */
    private val given: List<String> = secrets.filter(String::isNotEmpty).distinct()

    private val secrets: List<String> = secrets.filter { it.length >= MIN_SECRET_LENGTH }.distinct().sortedByDescending { it.length }

    /** Too short to look for inside other text (a 3-letter password would match half of it), but not to name a host label. */
    private val shortSecrets: List<String> = secrets.filter { it.isNotEmpty() && it.length < MIN_SECRET_LENGTH }.distinct()

    public fun redact(text: String): String {
        var out = text
        secrets.forEach { secret -> out = out.replace(secret, MASK) }
        out = SECRET_QUERY.replace(out) { match -> "${match.groupValues[1]}=$MASK" }
        out = KAVITA_OPDS_PATH.replace(out) { match -> "${match.groupValues[1]}$MASK" }
        out = AUTHORIZATION.replace(out) { match -> "${match.groupValues[1]}$MASK" }
        return out
    }

    /**
     * Whether [text] contains one of the known secret values, as written or percent-encoded (each
     * level of decoding a server or proxy might apply): `%61bc…` is the key `abc…` to a server.
     * Also as a form decoder reads it at any of those levels ([readings]), so a password `my pass`
     * written `my+pass`, or `my%2Bpa%2573s` (one level later `my+pa%73s`), is found too.
     */
    public fun containsSecret(text: String): Boolean = readings(text).any { form -> secrets.any { it in form } }

    /**
     * [containsSecret] for a URL about to leave the server or be kept, plus the secrets too short
     * to search for in text: one counts when it is a whole part of the URL (a path segment, a query
     * name or value, user info) at any decoding level, where a three-letter key would really travel.
     */
    internal fun urlContainsSecret(url: String): Boolean = containsSecret(url) ||
        (shortSecrets.isNotEmpty() && urlParts(url).any { part -> decodings(part).any(::isShortSecret) })

    /** Whether [text], at any decoding level, is exactly one of the secrets too short to look for inside text. */
    internal fun isWholeShortSecret(text: String): Boolean = shortSecrets.isNotEmpty() && decodings(text).let { forms ->
        // One that would still decode further than is read here is taken for one (fail-closed).
        forms.any(::isShortSecret) || PERCENT_ESCAPE.containsMatchIn(forms.last())
    }

    /** Whether [part] is a short secret, also as a form-encoded query value reads it (`+` for a space). */
    private fun isShortSecret(part: String): Boolean = part in shortSecrets || part.replace('+', ' ') in shortSecrets

    /**
     * The parts of [url] a short secret could be the whole of. Split first and decoded after, so an
     * escaped delimiter inside a value (`a%2Bb`, `a%3Ab`) stays in it: its path segments, its query
     * parameters, their names and values (a value runs to the next `&`, `=` included; each also
     * as a form decoder reads it), the fragment,
     * and every piece between delimiters. Also every piece of each decoded form, for a delimiter a
     * server or proxy only finds once it decodes.
     */
    private fun urlParts(url: String): Set<String> = buildSet {
        val beforeFragment = url.substringBefore('#')
        addAll(beforeFragment.substringBefore('?').split('/'))
        beforeFragment.substringAfter('?', "").split('&').forEach { parameter ->
            listOf(parameter, parameter.substringBefore('='), parameter.substringAfter('=', "")).forEach { piece ->
                add(piece)
                // As a form decoder reads it: a raw `+` is a space before any `%XX` is decoded, so `%2B` stays `+`.
                add(piece.replace('+', ' '))
            }
        }
        add(url.substringAfter('#', ""))
        decodings(url).forEach { form -> addAll(form.split(URL_PARTS)) }
    }

    /**
     * Whether the host name [host] holds a known secret: names are case-insensitive, so the match
     * is too. A secret too short to search for counts when it is a whole label of the name other
     * than its top-level one (a password `com` is no reason to refuse every `.com` link), unless
     * [shortLabels] is false (the configured host, which names nothing the configuration lacks).
     */
    internal fun hostContainsSecret(host: String, shortLabels: Boolean = true): Boolean =
        decodings(host).any { form ->
            secrets.any { form.contains(it, ignoreCase = true) } ||
                (shortLabels && hostLabels(form).any { label -> shortSecrets.any { label.equals(it, ignoreCase = true) } })
        }

    /**
     * [url] with every known secret value replaced by [ServerUrlCredentials.PLACEHOLDER]. A secret
     * still there in percent-encoded form cannot be replaced as written, so such a [url] is refused
     * (an [IllegalArgumentException]) rather than kept with the secret in it.
     */
    internal fun withPlaceholders(url: String): String {
        var out = url
        secrets.forEach { secret -> out = out.replace(secret, ServerUrlCredentials.PLACEHOLDER) }
        require(!containsSecret(out)) { "A server link carries an encoded credential" }
        return out
    }

    /**
     * Whether [text] (an identifier the app would keep) holds a credential by its shape, in any of
     * its decodings: an `apiKey`, `api_key`, `token` or `access_token` value (`%74oken=` too), a
     * Kavita `/api/opds/<key>` segment or an `Authorization` value. A bare `key` parameter is an
     * ordinary lookup key in an identifier (`/opds/book?key=book-17`) and is not counted;
     * [ServerUrlCredentials.PLACEHOLDER] is never a credential.
     */
    internal fun hasCredentialShape(text: String): Boolean = decodings(text).any { form ->
        ID_SECRET_QUERY.containsMatchIn(form) || SHAPE_KAVITA_OPDS_PATH.containsMatchIn(form) || SHAPE_AUTHORIZATION.containsMatchIn(form)
    }

    /** Whether every value of [values] is already one of this redactor's secrets. */
    internal fun knowsAll(values: Collection<String>): Boolean = values.all { it.isEmpty() || it in given }

    /** The labels of [host] a short secret is compared with: all but the top-level one of a dotted name. */
    private fun hostLabels(host: String): List<String> =
        host.trimEnd('.').split('.').let { labels -> if (labels.size > 1) labels.dropLast(1) else labels }

    public fun plus(more: Collection<String>): ServerSecretRedactor = ServerSecretRedactor(given + more)

    public companion object {
        public const val MASK: String = "***"
        /** Decoding levels checked; a secret encoded deeper than this is not one any server reads. */
        private const val MAX_DECODINGS = 3

        /** [text] and each percent-decoded form of it, until decoding changes nothing ([MAX_DECODINGS] at most). */
        internal fun decodings(text: String): List<String> = generateSequence(text) { form ->
            percentDecoded(form).takeIf { it != form }
        }.take(MAX_DECODINGS + 1).toList()

        /**
         * [text] as every chain of up to [MAX_DECODINGS] decodings reads it, each level either
         * percent-decoding or form-decoding (each `+` a space, then `%XX`): a proxy may decode once
         * and the server read what is left as a form.
         */
        internal fun readings(text: String): Set<String> {
            val seen = linkedSetOf(text)
            var level = setOf(text)
            repeat(MAX_DECODINGS) {
                level = level.flatMapTo(linkedSetOf()) { form -> listOf(percentDecoded(form), percentDecoded(form.replace('+', ' '))) }
                    .filterTo(linkedSetOf()) { form -> seen.add(form) }
                if (level.isEmpty()) return seen
            }
            // The last level read as a form as well: its `+` is a space to a server that decodes once more.
            level.mapTo(seen) { form -> form.replace('+', ' ') }
            return seen
        }

        /** Decodes every valid `%XX` (as UTF-8), leaving any other `%` and all other text as it is. */
        private fun percentDecoded(text: String): String {
            if ('%' !in text) return text
            val out = StringBuilder(text.length)
            val pending = ArrayList<Byte>()
            fun flush() {
                if (pending.isNotEmpty()) out.append(pending.toByteArray().decodeToString()).also { pending.clear() }
            }
            var index = 0
            while (index < text.length) {
                val high = text.takeIf { it[index] == '%' }?.getOrNull(index + 1)?.digitToIntOrNull(HEX)
                val low = high?.let { text.getOrNull(index + 2)?.digitToIntOrNull(HEX) }
                if (high != null && low != null) {
                    pending += (high * HEX + low).toByte()
                    index += ESCAPE_LENGTH
                } else {
                    flush()
                    out.append(text[index])
                    index += 1
                }
            }
            flush()
            return out.toString()
        }

        /** What a URL is split on to find its whole parts. */
        private val URL_PARTS = Regex("[/?&=#;:@,+]")
        private const val HEX = 16
        private const val ESCAPE_LENGTH = 3
        private const val MIN_SECRET_LENGTH = 4
        private const val KEPT = ServerUrlCredentials.PLACEHOLDER
        private val SECRET_QUERY = Regex("""(?i)\b(api_?key|apikey|token|access_token|key)=(?!$KEPT(?:[&#\s"'<>]|$))[^&#\s"'<>]+""")
        /**
         * A value already masked (`***`) is no credential either: the shape check runs after masking.
         * The three shape checks exempt the same two values, [KEPT] and this.
         */
        private const val MASKED = """\*\*\*"""
        private val ID_SECRET_QUERY = Regex("""(?i)\b(api_?key|apikey|token|access_token)=(?!(?:$KEPT|$MASKED)(?:[&#\s"'<>]|$))[^&#\s"'<>]+""")
        private val SHAPE_KAVITA_OPDS_PATH = Regex("""(?i)(/api/opds/)(?!(?:$KEPT|$MASKED)(?:[/?#\s"'<>]|$))[^/?#\s"'<>]+""")
        private val SHAPE_AUTHORIZATION = Regex("""(?i)(authorization:\s*(?:basic|bearer)\s+)(?!(?:$KEPT|$MASKED)(?:\s|$))\S+""")
        private val KAVITA_OPDS_PATH = Regex("""(?i)(/api/opds/)(?!$KEPT(?:[/?#\s"'<>]|$))[^/?#\s"'<>]+""")
        private val AUTHORIZATION = Regex("""(?i)(authorization:\s*(?:basic|bearer)\s+)\S+""")
    }
}

/**
 * The credential values the clients of one server have sent (header values, query values, the URL
 * key): a session token the server issued is a secret like a stored one. One history is shared by
 * every client built for the same server and configuration, so a token sent by the catalogue's
 * client is known to the one that keeps its links and fetches its images. Safe to use from any
 * thread; past [MAX_VALUES] only the newest are kept (a token rotating at each sign-in).
 */
@OptIn(ExperimentalAtomicApi::class)
public class ServerCredentialHistory {
    private val held = AtomicReference<List<String>>(emptyList())

    /** The values sent so far, oldest first; the same instance until one is added. */
    internal val values: List<String> get() = held.load()

    internal fun remember(sent: Collection<String>) {
        val fresh = sent.filter(String::isNotEmpty)
        while (true) {
            val now = held.load()
            if (now.containsAll(fresh)) return
            val next = (now - fresh.toSet() + fresh.distinct()).takeLast(MAX_VALUES)
            if (held.compareAndSet(now, next)) return
        }
    }

    private companion object {
        const val MAX_VALUES = 64
    }
}

/**
 * A key some OPDS servers put in their URLs instead of a header (Kavita: `/api/opds/<key>/...`).
 * Stored configuration and every URL the app keeps carry [PLACEHOLDER] in its place; the key is a
 * secret in encrypted storage, and [ServerHttpClient] puts it back only on the wire, only for the
 * configured origin.
 */
public object ServerUrlCredentials {
    public const val PLACEHOLDER: String = "_shinsou_key_"
    private val URL_SAFE_KEY = Regex("^[A-Za-z0-9._~-]{8,256}$")
    /** Kavita's `/api/opds/<key>`, also behind a reverse proxy's prefix (`/kavita/api/opds/<key>`). */
    private val KAVITA_OPDS = Regex("""(?i)/api/opds/([^/?#]+)""")
    /** Query names a key travels in; the same names [ServerSecretRedactor] masks. */
    private val KEY_PARAMETERS = setOf("apikey", "api_key", "token", "access_token", "key")

    /** A path and query with the key split out, or null when [pathAndQuery] carries none. */
    public data class Extracted(val pathAndQuery: String, val key: String) {
        override fun toString(): String = "Extracted(pathAndQuery=$pathAndQuery, key=***)"
    }

    public fun isUrlSafeKey(key: String): Boolean = URL_SAFE_KEY.matches(key) && key != PLACEHOLDER

    public fun containsPlaceholder(text: String): Boolean = PLACEHOLDER in text

    /** [text] with the placeholder replaced by [key]. */
    public fun fill(text: String, key: String): String {
        require(isUrlSafeKey(key)) { "A URL key must be URL-safe" }
        return text.replace(PLACEHOLDER, key)
    }

    /**
     * Splits the key out of an OPDS start feed: every `/api/opds/<key>` path segment (wherever the
     * proxy mounts it) and every `apiKey`, `api_key`, `token`, `access_token` or `key` query value.
     * The path is judged as [normalizedPathAndQuery], as the server receives it. Every place the
     * key appears becomes [PLACEHOLDER], so none is left to be stored in plain text.
     *
     * Refused (an [IllegalArgumentException]): a key that is not URL-safe, since it could not be put
     * back unchanged, and two different keys, since only one secret is stored per server.
     */
    public fun extract(pathAndQuery: String): Extracted? {
        val normalized = normalizedPathAndQuery(pathAndQuery)
        val hasQuery = '?' in normalized
        val path = normalized.substringBefore('?')
        val query = normalized.substringAfter('?', missingDelimiterValue = "")
        val keys = linkedSetOf<String>()
        KAVITA_OPDS.findAll(path).forEach { keys += it.groupValues[1] }
        // Kavita's route written with escapes (`/api/%6Fpds/<key>`) is the same route to a server
        // that decodes it, but its key cannot be found and replaced here: refused, never kept.
        require(!hasEncodedKavitaRoute(path)) { "The key in this address is not supported" }
        if (hasQuery) {
            query.split('&').filter { '=' in it }.forEach { parameter ->
                val value = parameter.substringAfter('=')
                if (isKeyParameter(parameter.substringBefore('=')) && value.isNotEmpty()) keys += value
            }
            // A key parameter that only a decoding of the whole query shows (an escaped `&` or `=`
            // that a proxy decodes before the server splits it) cannot be replaced here: refused.
            require(!hasEncodedKeyParameter(query)) { "The key in this address is not supported" }
        }
        keys -= PLACEHOLDER
        if (keys.isEmpty()) return null
        require(keys.size == 1) { "This address carries more than one key" }
        val key = keys.single()
        require(isUrlSafeKey(key)) { "The key in this address is not supported" }
        val kept = normalized.replace(key, PLACEHOLDER)
        // No other copy of the key, written with escapes, may stay in what is kept and shown.
        require(decodings(kept).none { key in it }) { "This address carries its key more than once" }
        return Extracted(kept, key)
    }

    /**
     * [pathAndQuery] with the dot segments of its path removed: the start feed as the server
     * receives it. The add-server flow probes, splits the key out of and saves this one form, so a
     * `..` that drops the key segment cannot leave the key in the path that is stored.
     */
    public fun normalizedPathAndQuery(pathAndQuery: String): String {
        val path = ServerHttpClient.removeDotSegments(pathAndQuery.substringBefore('?'))
        return if ('?' in pathAndQuery) "$path?${pathAndQuery.substringAfter('?')}" else path
    }

    /**
     * Whether [name] is a key parameter at any level a proxy and the server behind it may decode
     * (`%2561pikey` is `apiKey` to a server two decodings away), `+` read as a space too.
     */
    private fun isKeyParameter(name: String): Boolean =
        generateSequence(name) { level -> percentDecode(level).takeIf { it != level } }
            .take(NAME_DECODE_LEVELS + 1) // the name as written, then each decoding
            .any { level -> level.lowercase() in KEY_PARAMETERS || level.replace('+', ' ').trim().lowercase() in KEY_PARAMETERS }

    private const val NAME_DECODE_LEVELS = 4

    /** [text] decoded once, twice … up to [NAME_DECODE_LEVELS] times (stopping once nothing changes). */
    private fun decodings(text: String): Sequence<String> =
        generateSequence(text) { level -> percentDecode(level).takeIf { it != level } }.drop(1).take(NAME_DECODE_LEVELS)

    /** Key parameters with a value in [query], split as written. */
    private fun keyParameters(query: String): Int =
        query.split('&').count { '=' in it && isKeyParameter(it.substringBefore('=')) && it.substringAfter('=').isNotEmpty() }

    /** Whether a decoding of the whole [query] (up to [NAME_DECODE_LEVELS] of them) shows more key parameters than [query] as written. */
    private fun hasEncodedKeyParameter(query: String): Boolean {
        val written = keyParameters(query)
        return generateSequence(query) { level -> percentDecode(level).takeIf { it != level } }
            .drop(1)
            .take(NAME_DECODE_LEVELS)
            .any { level -> keyParameters(level) > written }
    }

    /** Whether a decoding of [path] (up to [NAME_DECODE_LEVELS] of them) shows a Kavita key route [path] itself does not. */
    private fun hasEncodedKavitaRoute(path: String): Boolean {
        val written = KAVITA_OPDS.findAll(path).count()
        return generateSequence(path) { level -> percentDecode(level).takeIf { it != level } }
            .drop(1)
            .take(NAME_DECODE_LEVELS)
            .any { level -> KAVITA_OPDS.findAll(level).count() > written }
    }

    /** `%XX` escapes decoded, for comparing parameter names only. */
    private fun percentDecode(text: String): String = buildString {
        var index = 0
        while (index < text.length) {
            val hex = if (text[index] == '%' && index + 3 <= text.length) text.substring(index + 1, index + 3).toIntOrNull(16) else null
            if (hex != null) {
                append(hex.toChar())
                index += 3
            } else {
                append(text[index])
                index++
            }
        }
    }

    /** Whether [pathAndQuery] still carries a key in plain text (configuration must never store one). */
    public fun carriesKey(pathAndQuery: String): Boolean = runCatching { extract(pathAndQuery) != null }.getOrDefault(true)
}

/** Image formats the reader accepts from a server, judged by their leading bytes. */
public enum class ServerImageType(public val mediaType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    GIF("image/gif"),
    WEBP("image/webp"),
    AVIF("image/avif"),
    BMP("image/bmp"),
    ;

    public companion object {
        /**
         * The image type of [bytes] from its magic number, or null when they are not an image.
         * Servers mislabel pages (Codex sends PNG bytes as `image/jpeg`; Ubooquity's PSE endpoint
         * returns catalogue XML), so neither the link type nor `Content-Type` is trusted (ADR-0014 §6.2.1).
         */
        public fun sniff(bytes: ByteArray): ServerImageType? = when {
            bytes.startsWith(0xFF, 0xD8, 0xFF) -> JPEG
            bytes.startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> PNG
            bytes.startsWith(0x47, 0x49, 0x46, 0x38) -> GIF
            bytes.size >= 12 && bytes.startsWith(0x52, 0x49, 0x46, 0x46) && bytes.matchesAt(8, 0x57, 0x45, 0x42, 0x50) -> WEBP
            bytes.size >= 12 && bytes.matchesAt(4, 0x66, 0x74, 0x79, 0x70) &&
                (bytes.matchesAt(8, 0x61, 0x76, 0x69, 0x66) || bytes.matchesAt(8, 0x61, 0x76, 0x69, 0x73)) -> AVIF
            bytes.startsWith(0x42, 0x4D) && bytes.size >= 26 -> BMP
            else -> null
        }

        private fun ByteArray.startsWith(vararg prefix: Int): Boolean = matchesAt(0, *prefix)

        private fun ByteArray.matchesAt(offset: Int, vararg expected: Int): Boolean =
            size >= offset + expected.size && expected.indices.all { (this[offset + it].toInt() and 0xFF) == expected[it] }
    }
}

/**
 * Whether [host] (as name resolution gets it, lower case) holds one of [secrets], any case: a
 * whole label for a short one, anywhere for the rest. Checked before any request is made.
 */
internal fun hostNamesSecret(host: String, secrets: Collection<String>): Boolean {
    val name = host.lowercase()
    val labels = name.split('.')
    return secrets.filter(String::isNotEmpty).map(String::lowercase).any { secret ->
        if (secret.length < SHORT_HOST_SECRET) secret in labels else secret in name
    }
}

/** Under this length a secret is looked for only as a whole host label (as the redactor does). */
private const val SHORT_HOST_SECRET = 4

/** A `%XX` escape some decoder would still turn into another character. */
private val PERCENT_ESCAPE = Regex("%[0-9A-Fa-f]{2}")
