package dev.shinsou.kmp.content.acquisition

/**
 * Synthetic texts in every encoding the large-text reader handles, made from tables of byte
 * sequences so that they build the same on every platform (the iOS simulator tests run them too).
 * Nothing here is real text: the characters are the most common Han characters, strung together.
 */
internal object LargeTextCorpus {
    const val HAN: String =
        "的一是不了人我在有他这中大来上国个到说们为子和你地出道也时年得就那要下以生会自着去之过家学对可她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手十用主行方又如前所本见经头面公同三已老从动两长知民样现分将外但身些与高意进把法此实回二理美点月明其种声全工己话儿者向情部正名定女问力机给等几很业最间新什打便位因重被走电四第门相次东政海口使教西再平真听世气信北少关并内加化由却代军产入先山五太水万市"

    /** A GB2312 level-1 character: lead 0xB0..0xD6, trail 0xA1..0xFE, always a mapped character. */
    fun gbChar(index: Int): ByteArray {
        val lead = 0xb0 + (index / 94) % 39
        val trail = 0xa1 + index % 94
        return byteArrayOf(lead.toByte(), trail.toByte())
    }

    /** A Big5 level-1 character: lead 0xA4..0xC5, trail 0x40..0x7E or 0xA1..0xFE, always a mapped character. */
    fun big5Char(index: Int): ByteArray {
        val lead = 0xa4 + (index / 157) % 34
        val slot = index % 157
        val trail = if (slot < 63) 0x40 + slot else 0xa1 + (slot - 63)
        return byteArrayOf(lead.toByte(), trail.toByte())
    }

    /** A supplementary-plane character (code point 0x10000 + [index]) as GB18030 four bytes. */
    fun gbSupplementary(index: Int): ByteArray {
        var rest = index
        val fourth = 0x30 + rest % 10
        rest /= 10
        val third = 0x81 + rest % 126
        rest /= 126
        val second = 0x30 + rest % 10
        rest /= 10
        return byteArrayOf((0x90 + rest).toByte(), second.toByte(), third.toByte(), fourth.toByte())
    }

    private class Random(var state: Long) {
        fun next(bound: Int): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33) % bound).toInt()
        }
    }

    /** Line terminators a file mixes: LF, CRLF and a lone CR. */
    private val terminators = listOf("\n", "\r\n", "\r")

    /**
     * Text of [lines] lines with ASCII words, Han characters from [han] and now and then [rare]
     * (a character of more than two bytes), ending lines with a mix of terminators.
     */
    fun encodedLines(
        lines: Int,
        seed: Long,
        han: (Int) -> ByteArray,
        rare: (Int) -> ByteArray? = { null },
    ): ByteArray {
        val random = Random(seed)
        val out = ArrayList<Byte>()
        repeat(lines) {
            if (random.next(3) == 0) "word${random.next(100)} ".forEach { out += it.code.toByte() }
            repeat(4 + random.next(24)) { out += han(random.next(2000)).toList() }
            if (random.next(5) == 0) rare(random.next(500))?.let { out += it.toList() }
            terminators[random.next(terminators.size)].forEach { out += it.code.toByte() }
        }
        return out.toByteArray()
    }

    fun gb18030Lines(lines: Int, seed: Long = 1): ByteArray =
        encodedLines(lines, seed, ::gbChar) { gbSupplementary(it) }

    fun big5Lines(lines: Int, seed: Long = 2): ByteArray = encodedLines(lines, seed, ::big5Char)

    /** Han text as the string a UTF-8 or UTF-16 file holds, with mixed line terminators. */
    fun hanText(lines: Int, seed: Long = 3, withSupplementary: Boolean = true): String {
        val random = Random(seed)
        val out = StringBuilder()
        repeat(lines) {
            if (random.next(3) == 0) out.append("word").append(random.next(100)).append(' ')
            repeat(4 + random.next(24)) { out.append(HAN[random.next(HAN.length)]) }
            if (withSupplementary && random.next(5) == 0) out.appendCodePointOf(0x20000 + random.next(500))
            out.append(terminators[random.next(terminators.size)])
        }
        return out.toString()
    }

    private fun StringBuilder.appendCodePointOf(codePoint: Int) {
        val value = codePoint - 0x10000
        append((0xd800 + (value shr 10)).toChar()).append((0xdc00 + (value and 0x3ff)).toChar())
    }

    fun utf16(text: String, littleEndian: Boolean, withByteOrderMark: Boolean): ByteArray {
        val out = ArrayList<Byte>()
        fun unit(code: Int) {
            if (littleEndian) {
                out += code.toByte()
                out += (code shr 8).toByte()
            } else {
                out += (code shr 8).toByte()
                out += code.toByte()
            }
        }
        if (withByteOrderMark) unit(0xfeff)
        text.forEach { unit(it.code) }
        return out.toByteArray()
    }

    fun withUtf8Bom(bytes: ByteArray): ByteArray = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + bytes

    fun ascii(text: String): ByteArray = text.encodeToByteArray()

    /** GBK 小说 and the like: valid GB18030 that is also valid UTF-8, in another script. */
    val gbkAlsoUtf8: ByteArray = byteArrayOf(0xd0.toByte(), 0xa1.toByte(), 0xcb.toByte(), 0xb5.toByte(), 0x0a)
}
