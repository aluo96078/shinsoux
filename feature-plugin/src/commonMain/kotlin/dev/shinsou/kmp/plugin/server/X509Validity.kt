package dev.shinsou.kmp.plugin.server

/**
 * The validity period of a DER-encoded X.509 certificate (RFC 5280 §4.1.2.5), read without a
 * platform API: iOS has none before iOS 18, and an anchor's dates are not always enforced by
 * `SecTrustEvaluateWithError`, so a pinned leaf's period is checked explicitly (ADR-0014 §5.4-2).
 */
internal object X509Validity {
    /** `(notBefore, notAfter)` in epoch milliseconds, or null when [der] is not a certificate this can read. */
    fun parse(der: ByteArray): Pair<Long, Long>? = runCatching {
        val certificate = Reader(der).element(SEQUENCE)
        val tbs = Reader(der, certificate.start, certificate.end).element(SEQUENCE)
        val fields = Reader(der, tbs.start, tbs.end)
        fields.peekTag().let { if (it == EXPLICIT_VERSION) fields.element(EXPLICIT_VERSION) }
        fields.element(INTEGER) // serialNumber
        fields.element(SEQUENCE) // signature
        fields.element(SEQUENCE) // issuer
        val validity = fields.element(SEQUENCE)
        val times = Reader(der, validity.start, validity.end)
        time(der, times.element()) to time(der, times.element())
    }.getOrNull()

    /**
     * [der]'s issuer as the JVM writes it (RFC 2253: the last RDN first, `CN=Home CA,O=Home`), its
     * common attributes (CN, OU, O, C) in text form only; null when none can be read. For iOS, whose
     * Security framework does not name a certificate's issuer.
     */
    fun issuer(der: ByteArray): String? = runCatching {
        val certificate = Reader(der).element(SEQUENCE)
        val tbs = Reader(der, certificate.start, certificate.end).element(SEQUENCE)
        val fields = Reader(der, tbs.start, tbs.end)
        fields.peekTag().let { if (it == EXPLICIT_VERSION) fields.element(EXPLICIT_VERSION) }
        fields.element(INTEGER)
        fields.element(SEQUENCE)
        val name = fields.element(SEQUENCE)
        val rdns = Reader(der, name.start, name.end)
        // One relative name per SET, its attributes joined by `+` as RFC 2253 writes a multi-valued one.
        val relativeNames = mutableListOf<String>()
        while (rdns.peekTag() == SET) {
            val set = rdns.element(SET)
            val members = Reader(der, set.start, set.end)
            val attributes = mutableListOf<String>()
            while (members.peekTag() == SEQUENCE) attribute(der, members.element(SEQUENCE))?.let(attributes::add)
            if (attributes.isNotEmpty()) relativeNames += attributes.joinToString("+")
        }
        relativeNames.asReversed().joinToString(",").ifEmpty { null }
    }.getOrNull()

    private fun attribute(bytes: ByteArray, pair: Element): String? {
        val reader = Reader(bytes, pair.start, pair.end)
        val oid = reader.element(OBJECT_IDENTIFIER)
        val label = ATTRIBUTE_LABELS[bytes.copyOfRange(oid.start, oid.end).toList()] ?: return null
        val value = reader.element()
        val text = if (value.tag in TEXT_TAGS) bytes.copyOfRange(value.start, value.end).decodeToString() else null
        return text?.let { "$label=${escapeRfc2253(it)}" }
    }

    /** [value] as an RFC 2253 attribute value: `,+"\<>;` escaped, and a leading `#` or space and a trailing space. */
    private fun escapeRfc2253(value: String): String = buildString {
        value.forEachIndexed { index, char ->
            val edge = (index == 0 && (char == '#' || char == ' ')) || (index == value.lastIndex && char == ' ')
            if (char in RFC2253_SPECIALS || edge) append('\\')
            append(char)
        }
    }

    private const val RFC2253_SPECIALS = ",+\"\\<>;"

    /** Whether [der]'s validity period contains [nowEpochMillis]; false when it cannot be read. */
    fun isValidAt(der: ByteArray, nowEpochMillis: Long): Boolean =
        parse(der)?.let { (notBefore, notAfter) -> nowEpochMillis in notBefore..notAfter } ?: false

    private class Element(val tag: Int, val start: Int, val end: Int)

    private class Reader(private val bytes: ByteArray, private var position: Int = 0, private val limit: Int = bytes.size) {
        fun peekTag(): Int = if (position < limit) bytes[position].toInt() and 0xFF else -1

        fun element(expectedTag: Int? = null): Element {
            require(position + 2 <= limit) { "Truncated DER" }
            val tag = bytes[position++].toInt() and 0xFF
            require(expectedTag == null || tag == expectedTag) { "Unexpected DER tag" }
            var length = bytes[position++].toInt() and 0xFF
            if (length and 0x80 != 0) {
                val count = length and 0x7F
                require(count in 1..4 && position + count <= limit) { "Unsupported DER length" }
                length = 0
                repeat(count) { length = (length shl 8) or (bytes[position++].toInt() and 0xFF) }
            }
            require(length >= 0 && position + length <= limit) { "Truncated DER" }
            val element = Element(tag, position, position + length)
            position += length
            return element
        }
    }

    private fun time(bytes: ByteArray, element: Element): Long {
        val text = bytes.copyOfRange(element.start, element.end).decodeToString()
        require(text.endsWith("Z")) { "Certificate times are UTC" }
        val digits = text.dropLast(1)
        val (year, rest) = when (element.tag) {
            UTC_TIME -> {
                require(digits.length == 12) { "Invalid UTCTime" }
                // RFC 5280: YY >= 50 is 19YY, otherwise 20YY.
                val yy = digits.substring(0, 2).toInt()
                (if (yy >= 50) 1900 + yy else 2000 + yy) to digits.substring(2)
            }
            GENERALIZED_TIME -> {
                require(digits.length == 14) { "Invalid GeneralizedTime" }
                digits.substring(0, 4).toInt() to digits.substring(4)
            }
            else -> throw IllegalArgumentException("Unexpected time tag")
        }
        val month = rest.substring(0, 2).toInt()
        val day = rest.substring(2, 4).toInt()
        val hour = rest.substring(4, 6).toInt()
        val minute = rest.substring(6, 8).toInt()
        val second = rest.substring(8, 10).toInt()
        require(month in 1..12 && day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..60) { "Invalid certificate time" }
        val days = daysFromCivil(year, month, day)
        return ((days * 24 + hour) * 60 + minute) * 60_000L + second * 1_000L
    }

    /** Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yearOfEra = y - era * 400
        val monthIndex = (month + 9) % 12
        val dayOfYear = (153 * monthIndex + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    private const val SEQUENCE = 0x30
    private const val SET = 0x31
    private const val OBJECT_IDENTIFIER = 0x06
    /** UTF8String, PrintableString, IA5String. */
    private val TEXT_TAGS = setOf(0x0C, 0x13, 0x16)
    private val ATTRIBUTE_LABELS: Map<List<Byte>, String> = mapOf(
        listOf<Byte>(0x55, 0x04, 0x03) to "CN",
        listOf<Byte>(0x55, 0x04, 0x0B) to "OU",
        listOf<Byte>(0x55, 0x04, 0x0A) to "O",
        listOf<Byte>(0x55, 0x04, 0x06) to "C",
    )
    private const val INTEGER = 0x02
    private const val EXPLICIT_VERSION = 0xA0
    private const val UTC_TIME = 0x17
    private const val GENERALIZED_TIME = 0x18
}
