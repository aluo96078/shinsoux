package dev.shinsou.kmp.crypto

/** SHA-256 in plain Kotlin, for callers that cannot suspend to wait for libsodium. */
public object Sha256 {
    private val constants = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    public fun hex(input: ByteArray): String = digest(input).joinToString("") { byte ->
        byte.toUByte().toString(16).padStart(2, '0')
    }

    public fun digest(input: ByteArray): ByteArray = Incremental().also { it.update(input) }.finish()

    /**
     * SHA-256 over input given in pieces, so a large input never has to be held (or copied and
     * padded) whole. [update] any number of times, then [finish] once. Computed by the platform's own
     * implementation ([PlatformSha256]: `MessageDigest` on the JVM, CommonCrypto on iOS), which is several
     * times faster than [Portable] and uses the CPU's SHA instructions where there are any.
     */
    public class Incremental {
        private val digest = PlatformSha256()
        private var finished = false

        public fun update(input: ByteArray, offset: Int = 0, length: Int = input.size - offset) {
            check(!finished) { "SHA-256 is finished" }
            require(offset >= 0 && length >= 0 && offset + length <= input.size) { "SHA-256 range is invalid" }
            digest.update(input, offset, length)
        }

        public fun finish(): ByteArray {
            check(!finished) { "SHA-256 is finished" }
            finished = true
            return digest.finish()
        }
    }

    /**
     * SHA-256 in plain Kotlin, over input given in pieces: what runs where a platform has nothing better, and
     * what the platform implementations are checked against.
     */
    internal class Portable {
        private val hash = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        private val words = IntArray(64)
        private val block = ByteArray(64)
        private var blockFill = 0
        private var totalBytes = 0L
        private var finished = false

        fun update(input: ByteArray, offset: Int = 0, length: Int = input.size - offset) {
            check(!finished) { "SHA-256 is finished" }
            require(offset >= 0 && length >= 0 && offset + length <= input.size) { "SHA-256 range is invalid" }
            totalBytes += length
            var at = offset
            var remaining = length
            if (blockFill > 0) {
                val take = minOf(remaining, 64 - blockFill)
                input.copyInto(block, blockFill, at, at + take)
                blockFill += take
                at += take
                remaining -= take
                if (blockFill < 64) return
                compress(block, 0)
                blockFill = 0
            }
            while (remaining >= 64) {
                compress(input, at)
                at += 64
                remaining -= 64
            }
            if (remaining > 0) {
                input.copyInto(block, 0, at, at + remaining)
                blockFill = remaining
            }
        }

        fun finish(): ByteArray {
            check(!finished) { "SHA-256 is finished" }
            val bitLength = totalBytes * 8L
            val tail = ByteArray(if (blockFill < 56) 64 else 128)
            block.copyInto(tail, 0, 0, blockFill)
            tail[blockFill] = 0x80.toByte()
            for (i in 0 until 8) {
                tail[tail.lastIndex - i] = (bitLength ushr (8 * i)).toByte()
            }
            compress(tail, 0)
            if (tail.size == 128) compress(tail, 64)
            finished = true
            return ByteArray(32).also { output ->
                hash.forEachIndexed { index, value ->
                    output[index * 4] = (value ushr 24).toByte()
                    output[index * 4 + 1] = (value ushr 16).toByte()
                    output[index * 4 + 2] = (value ushr 8).toByte()
                    output[index * 4 + 3] = value.toByte()
                }
            }
        }

        private fun compress(padded: ByteArray, offset: Int) {
            for (i in 0 until 16) {
                val at = offset + i * 4
                words[i] = ((padded[at].toInt() and 0xff) shl 24) or
                    ((padded[at + 1].toInt() and 0xff) shl 16) or
                    ((padded[at + 2].toInt() and 0xff) shl 8) or
                    (padded[at + 3].toInt() and 0xff)
            }
            for (i in 16 until 64) {
                val s0 = rotateRight(words[i - 15], 7) xor rotateRight(words[i - 15], 18) xor
                    (words[i - 15] ushr 3)
                val s1 = rotateRight(words[i - 2], 17) xor rotateRight(words[i - 2], 19) xor
                    (words[i - 2] ushr 10)
                words[i] = words[i - 16] + s0 + words[i - 7] + s1
            }

            var a = hash[0]
            var b = hash[1]
            var c = hash[2]
            var d = hash[3]
            var e = hash[4]
            var f = hash[5]
            var g = hash[6]
            var h = hash[7]
            for (i in 0 until 64) {
                val sum1 = rotateRight(e, 6) xor rotateRight(e, 11) xor rotateRight(e, 25)
                val choice = (e and f) xor (e.inv() and g)
                val temp1 = h + sum1 + choice + constants[i] + words[i]
                val sum0 = rotateRight(a, 2) xor rotateRight(a, 13) xor rotateRight(a, 22)
                val majority = (a and b) xor (a and c) xor (b and c)
                val temp2 = sum0 + majority
                h = g
                g = f
                f = e
                e = d + temp1
                d = c
                c = b
                b = a
                a = temp1 + temp2
            }
            hash[0] += a
            hash[1] += b
            hash[2] += c
            hash[3] += d
            hash[4] += e
            hash[5] += f
            hash[6] += g
            hash[7] += h
        }
    }

    private fun rotateRight(value: Int, bits: Int): Int =
        (value ushr bits) or (value shl (32 - bits))
}
