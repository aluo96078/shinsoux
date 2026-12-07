package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.content.acquisition.SyncedLocalSource
import dev.shinsou.kmp.content.acquisition.TextSplitPlan
import dev.shinsou.kmp.domain.model.AcquisitionOrigin
import dev.shinsou.kmp.domain.model.Publication
import dev.shinsou.kmp.domain.model.PublicationKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/*
 * How a local TXT was made, carried by its `local:` library record in the field `source` (docs/architecture/0011 section 8.7). The server keeps
 * the value as it is (it checks names and sizes only: the fields of a record, as the server encodes them, are at most 16 KiB: [SyncFieldsBudget]); a device that does not know the field leaves it
 * alone, and one that does not know its version ignores it, so an older app can neither read nor damage it.
 *
 *   { "v": 1, "unsplit": true }                                   a text kept as one unit
 *   { "v": 1, "digest": "<sha256>", "hint": "<title>", "plan": "<canonical plan JSON>" }
 *
 * `digest` is the digest of the plan's chapters ([TextSplitPlan.digest]: what the publication key is made of), `hint` the title its chapters
 * were found under, `plan` the whole plan when it is small enough to travel (otherwise the receiver finds the plan again from the text and the
 * hint, and uses it only when its digest is the one sent).
 */
internal object SyncLocalSource {
    const val FIELD = "source"
    const val VERSION = 1

    /**
     * The plan travels in the record only while its encoded size (the bytes of its JSON string as the server counts them, not its length in characters:
     * a plan of Chinese titles is about three bytes a character) leaves room for the other fields (a record's fields are at most 16 KiB). A record that
     * still does not fit when it is pushed has the plan taken out of it then ([withoutPlan], [SyncPusher]).
     */
    private const val MAX_PLAN_BYTES = 6_000

    /** The `source` value of the local text [publication], or null when it is not a local text (an EPUB, a comic) or its plan cannot be read. */
    fun of(publication: Publication?): JsonObject? {
        val acquisition = publication?.acquisitions?.singleOrNull()?.takeIf { it.origin == AcquisitionOrigin.LocalText }
        val json = acquisition?.splitPlanJson
        return when {
            acquisition == null -> null
            json == null -> JsonObject(mapOf("v" to JsonPrimitive(VERSION), "unsplit" to JsonPrimitive(true)))
            else -> runCatching { TextSplitPlan.fromCanonicalJson(json) }.getOrNull()?.let { planSource(it, json) }
        }
    }

    private fun planSource(plan: TextSplitPlan, json: String): JsonObject {
        val fields = LinkedHashMap<String, JsonElement>()
        fields["v"] = JsonPrimitive(VERSION)
        fields["digest"] = JsonPrimitive(plan.digest())
        plan.titleHint?.let { fields["hint"] = JsonPrimitive(it) }
        JsonPrimitive(json).takeIf { SyncFieldsBudget.encodedSize(it) <= MAX_PLAN_BYTES }?.let { fields["plan"] = it }
        return JsonObject(fields)
    }

    /** [value] without its full plan (the digest and the hint stay); null when it has none to leave out. */
    fun withoutPlan(value: JsonElement): JsonObject? {
        val source = value as? JsonObject ?: return null
        return if ("plan" in source) JsonObject(source.filterKeys { it != "plan" }) else null
    }

    /** What the record [key] / [value] says, or null for a value of another version or one that does not read. */
    fun parse(key: String, value: JsonElement?): SyncedLocalSource? {
        val source = (value as? JsonObject)?.takeIf { (it["v"] as? JsonPrimitive)?.intOrNull == VERSION }
        val publicationKey = runCatching { PublicationKey(key.removePrefix("local:")) }.getOrNull()
        val unsplit = (source?.get("unsplit") as? JsonPrimitive)?.booleanOrNull == true
        val digest = (source?.get("digest") as? JsonPrimitive)?.contentOrNull
        val readable = source != null && publicationKey != null && (unsplit || digest != null)
        return if (!readable || source == null || publicationKey == null) {
            null
        } else {
            SyncedLocalSource(
                publicationKey = publicationKey,
                titleHint = (source["hint"] as? JsonPrimitive)?.contentOrNull,
                planJson = (source["plan"] as? JsonPrimitive)?.contentOrNull,
                planDigest = if (unsplit) null else digest,
            )
        }
    }
}

/**
 * The size the server counts for the fields of a record (`internal/lww/lww.go`: `json.Marshal` of the map of its fields, at most 16 KiB; it counts the
 * fields the record would have after the push, not only the ones pushed). Computed here the way Go writes them: UTF-8 bytes, `"` `\\` and control characters
 * escaped, and `<` `>` `&` and U+2028/9 written as six-byte escapes.
 */
internal object SyncFieldsBudget {
    /** What the server accepts. */
    const val SERVER_MAX_BYTES = 16 * 1024

    /** What a push is held to: a little under what the server accepts. */
    const val PUSH_MAX_BYTES = SERVER_MAX_BYTES - 256

    /** The bytes of the JSON the server encodes [fields] as; 0 for none. */
    fun encodedSize(fields: Map<String, JsonElement>): Int =
        if (fields.isEmpty()) 0 else 2 + fields.entries.sumOf { (name, value) -> stringSize(name) + 1 + encodedSize(value) } + (fields.size - 1)

    /** The bytes of [value] as the server encodes it. */
    fun encodedSize(value: JsonElement): Int = when (value) {
        is JsonNull -> NULL_BYTES
        is JsonPrimitive -> if (value.isString) stringSize(value.content) else value.content.length
        is JsonArray -> 2 + value.sumOf(::encodedSize) + maxOf(value.size - 1, 0)
        is JsonObject -> 2 + value.entries.sumOf { (name, item) -> stringSize(name) + 1 + encodedSize(item) } + maxOf(value.size - 1, 0)
    }

    private fun stringSize(text: String): Int {
        var bytes = 2 // the quotes
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val pair = char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
            bytes += if (pair) SURROGATE_PAIR_BYTES else charBytes(char)
            index += if (pair) 2 else 1
        }
        return bytes
    }

    /** The bytes one character of a string takes, as Go writes it (a lone surrogate is written as U+FFFD: three). */
    private fun charBytes(char: Char): Int = when {
        char == '"' || char == '\\' || char == '\n' || char == '\r' || char == '\t' -> 2
        char < ' ' || char in HTML_ESCAPED -> ESCAPE_BYTES
        char.code < ASCII_LIMIT -> 1
        char.code < TWO_BYTE_LIMIT -> 2
        else -> 3
    }

    private const val SURROGATE_PAIR_BYTES = 4

    /** What Go writes as a six-byte escape besides the control characters (`json.Marshal` escapes HTML, and the two line separators). */
    private const val HTML_ESCAPED = "<>&\u2028\u2029"
    private const val NULL_BYTES = 4
    private const val ESCAPE_BYTES = 6
    private const val ASCII_LIMIT = 0x80
    private const val TWO_BYTE_LIMIT = 0x800
}
