package dev.shinsou.kmp.crypto.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class E2eeTest {
    private val userId = "0b7c1c2e-0000-4000-8000-000000000001"
    private val amk = ByteArray(32) { it.toByte() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // ---- 已知答案（由 Python hashlib.blake2b 獨立計算）----

    @Test
    fun subkeyBlindKeyCheckSasKnownAnswers() = runTest {
        SodiumPrimitives.initialize()
        assertEquals(
            "dc53302a15734cbb42a5f34ca34fb9f7168874b3b4bdc83ef84e1b3e5b641ed3",
            E2ee.hex(E2ee.fieldKey(amk)),
        )
        assertEquals(
            "bf2fe57cd53e97c29ba1713046c394c607d3c693241385bb3ce3e571192920991",
            E2ee.blindKey(E2ee.indexKey(amk), "library", "some-key"),
        )
        assertEquals("LtIT_x3_VUFklpap1q5qOA", E2ee.check(amk, userId, 3))
        val bytes = ByteArray(32) { it.toByte() }
        assertEquals("BMCCyXic1vjPJyJl3-Un_IC5GBAki6LeDMTaJbiD4rs", E2ee.handoffCommitment("u", bytes, bytes))
        assertEquals("192632", E2ee.handoffSas(bytes))
    }

    @Test
    fun recoveryKeyKnownAnswerAndParsing() = runTest {
        SodiumPrimitives.initialize()
        val rk = ByteArray(32) { it.toByte() }
        val display = "000G4-0R40M-30E20-9185G-R38E1-W8124-GK2GA-HC5RR-34D1P-70X3R-FRCNR"
        assertEquals(display, RecoveryKey.encode(rk))
        assertContentEquals(rk, RecoveryKey.parse(display))
        assertContentEquals(rk, RecoveryKey.parse(display.lowercase().replace("-", " ")))
        // O -> 0、I/L -> 1
        assertContentEquals(rk, RecoveryKey.parse(display.replace('0', 'O')))
        assertNull(RecoveryKey.parse("1" + display.substring(1)))
        assertNull(RecoveryKey.parse(display.replace("-", "").dropLast(1)))
    }

    @Test
    fun recoveryKeyRejectsNonZeroPaddingBitsAndStillParsesCanonical() = runTest {
        SodiumPrimitives.initialize()
        val rk = ByteArray(32) { it.toByte() }
        val display = RecoveryKey.encode(rk)
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        // 55 字元 = 275 位元、資料 272 位元：最後一個字元的低 3 位元是補位，正確編碼必為 0。
        val last = alphabet.indexOf(display.last())
        assertEquals(0, last and 7)
        for (dirty in 1..7) {
            val tampered = display.dropLast(1) + alphabet[last or dirty]
            assertNull(RecoveryKey.parse(tampered), "補位 $dirty 必須被拒絕")
        }
        assertContentEquals(rk, RecoveryKey.parse(display))
    }

    @Test
    fun recoveryKeyRejectsNonAsciiEvenWhenCaseMappingMakesItAscii() = runTest {
        SodiumPrimitives.initialize()
        val rk = ByteArray(32) { it.toByte() }
        val display = RecoveryKey.encode(rk)
        // 全形字、U+3000 空白、土耳其 İ／ı、Kelvin sign（轉小寫變 k）、長 s（ſ，轉大寫變 S）、零寬字元。
        val bad = listOf("\uFF10", "\u3000", "\u0130", "\u0131", "\u212A", "\u017F", "\u200B", "\u00A0")
        for (c in bad) {
            assertNull(RecoveryKey.parse(display.replaceFirst("-", c)), "分隔位置的 U+${c[0].code.toString(16)}")
            assertNull(RecoveryKey.parse(c + display), "開頭的 U+${c[0].code.toString(16)}")
        }
        // 取代原本的 K／S／I：即使轉換後剛好是合法字元也不能收（用能命中這些字母的金鑰逐一確認）。
        val withK = display.replace('K', '\u212A')
        if (withK != display) assertNull(RecoveryKey.parse(withK))
        val withS = display.replace('S', '\u017F')
        if (withS != display) assertNull(RecoveryKey.parse(withS))
        // 合法的 ASCII 輸入仍然可以（含 tab、換行、前後空白）。
        assertContentEquals(rk, RecoveryKey.parse("  " + display.replace("-", "\n") + "\t"))
    }

    // ---- KDF 參數上限（spec §5.2） ----

    private val goodSalt = Base64Url.encode(ByteArray(16) { it.toByte() })

    @Test
    fun kdfRangeAcceptsLightDefaultAndBoundaries() {
        for ((t, m) in listOf(2L to 65_536L, 3L to 262_144L, 10L to 1_048_576L)) {
            assertTrue(KeyringKdf(t = t, m = m, salt = goodSalt).isValid(), "t=$t m=$m")
        }
    }

    @Test
    fun kdfRangeRejectsEverythingOutsideTheSpec() {
        val bad = listOf(
            KeyringKdf(t = 1, m = 65_536, salt = goodSalt),
            KeyringKdf(t = 11, m = 65_536, salt = goodSalt),
            KeyringKdf(t = 3, m = 65_535, salt = goodSalt),
            KeyringKdf(t = 3, m = 1_048_577, salt = goodSalt),
            KeyringKdf(t = 3, m = Long.MAX_VALUE, salt = goodSalt),
            KeyringKdf(t = Long.MAX_VALUE, m = 65_536, salt = goodSalt),
            KeyringKdf(t = 3, m = 65_536, p = 2, salt = goodSalt),
            KeyringKdf(alg = "argon2i13", t = 3, m = 65_536, salt = goodSalt),
            KeyringKdf(t = 3, m = 65_536, salt = Base64Url.encode(ByteArray(15))),
            KeyringKdf(t = 3, m = 65_536, salt = Base64Url.encode(ByteArray(17))),
            KeyringKdf(t = 3, m = 65_536, salt = "not base64!"),
        )
        for (kdf in bad) {
            assertFalse(kdf.isValid(), kdf.toString())
            assertFailsWith<IllegalArgumentException>(kdf.toString()) { E2ee.passphraseKey("x", kdf) }
            assertNull(runCatching { E2ee.passphraseKey("x", kdf) }.getOrNull())
        }
    }

    @Test
    fun keyringParsingDropsOnlyThePassphraseWrapsWithBadKdf() {
        fun wrap(type: String, id: String, kdf: String) =
            """{"type":"$type","id":"$id","nonce":"n","ct":"c","createdAt":"2026-01-01T00:00:00Z"$kdf}"""
        val good = ""","kdf":{"alg":"argon2id13","t":3,"m":262144,"p":1,"salt":"$goodSalt"}"""
        val huge = ""","kdf":{"alg":"argon2id13","t":3,"m":4294967296,"p":1,"salt":"$goodSalt"}"""
        val json = """{"v":1,"epoch":2,"mode":"e2ee","check":"c","wraps":[
            ${wrap("recovery", "r", "")},
            ${wrap("passphrase", "good", good)},
            ${wrap("passphrase", "huge", huge)},
            ${wrap("passphrase", "nokdf", "")}]}"""
        val keyring = Keyring.fromJson(json)
        assertEquals(listOf("r", "good"), keyring.wraps.map { it.id })
    }

    // ---- 往返 ----

    @Test
    fun base64UrlRoundTripAndStrictDecode() {
        for (size in 0..40) {
            val data = ByteArray(size) { (it * 7 + size).toByte() }
            val text = Base64Url.encode(data)
            assertFalse(text.contains('='))
            assertContentEquals(data, Base64Url.decode(text))
        }
        assertNull(Base64Url.decode("AA=="))
        assertNull(Base64Url.decode("A+AA"))
        assertNull(Base64Url.decode("AAAAA")) // 長度 mod 4 == 1
        assertNull(Base64Url.decode("AB")) // 尾端位元非零
        assertNotNull(Base64Url.decode(""))
    }

    @Test
    fun fieldRoundTripAndRejections() = runTest {
        SodiumPrimitives.initialize()
        val k = E2ee.fieldKey(amk)
        val value = E2ee.sealField(k, 3, FieldAd(userId, "library", "key1", "title", "clock-1"), "\"神藏 ✨\"")
        assertTrue(Regex("^e1\\.3\\.[A-Za-z0-9_-]{55,}$").matches(value))
        assertEquals("\"神藏 ✨\"", E2ee.openField(k, 3, FieldAd(userId, "library", "key1", "title", "clock-1"), value))
        assertNull(E2ee.openField(k, 4, FieldAd(userId, "library", "key1", "title", "clock-1"), value))
        assertNull(E2ee.openField(k, 3, FieldAd(userId, "library", "key1", "title", "clock-2"), value))
        assertNull(E2ee.openField(k, 3, FieldAd(userId, "library", "key2", "title", "clock-1"), value))
        assertNull(E2ee.openField(k, 3, FieldAd(userId, "library", "key1", "title", "clock-1"), value.dropLast(2) + "AA"))
        assertNull(E2ee.parseEnvelope("e1.3.short"))
    }

    @Test
    fun recoveryKeyWorkingBuffersAreWipedWithoutTouchingResults() = runTest {
        SodiumPrimitives.initialize()
        val rk = ByteArray(32) { (it * 7 + 1).toByte() }
        val original = rk.copyOf()
        val display = RecoveryKey.encode(rk)
        assertContentEquals(original, rk, "encode 不得清掉呼叫端傳入的金鑰")
        // 重複呼叫結果一致，且回傳值之間互不污染。
        assertEquals(display, RecoveryKey.encode(rk))
        val first = RecoveryKey.parse(display)
        val second = RecoveryKey.parse(display)
        assertNotNull(first)
        assertNotNull(second)
        assertContentEquals(original, first)
        first.fill(0)
        assertContentEquals(original, second, "清掉一個結果不影響另一個")
        assertContentEquals(original, RecoveryKey.parse(display))
        // 錯誤輸入路徑（檢查碼不符、長度不對、非法字元）不丟例外、回 null，之後仍可正常使用。
        assertNull(RecoveryKey.parse("1" + display.substring(1)))
        assertNull(RecoveryKey.parse(display.dropLast(2)))
        assertNull(RecoveryKey.parse("全形"))
        assertFailsWith<IllegalArgumentException> { RecoveryKey.encode(ByteArray(31)) }
        assertEquals(display, RecoveryKey.encode(rk))
    }

    @Test
    fun wrapUnlockRoundTripWithRecoveryKey() = runTest {
        SodiumPrimitives.initialize()
        val rk = RecoveryKey.generate()
        val kRec = E2ee.recoveryWrapKey(rk)
        val id = Base64Url.encode(SodiumPrimitives.randomBytes(8))
        val blob = E2ee.wrap(kRec, amk, WrapAd(userId, 3, E2ee.WRAP_TYPE_RECOVERY, id))
        assertEquals(48, blob.ciphertext.size)
        val keyring = Keyring(
            epoch = 3,
            mode = "e2ee",
            check = E2ee.check(amk, userId, 3),
            wraps = listOf(
                KeyringWrap(
                    type = E2ee.WRAP_TYPE_RECOVERY,
                    id = id,
                    nonce = Base64Url.encode(blob.nonce),
                    ct = Base64Url.encode(blob.ciphertext),
                    createdAt = "2026-01-01T00:00:00Z",
                ),
            ),
        )
        val restored = Keyring.fromJson(keyring.toJson())
        assertEquals(keyring, restored)
        assertFalse(keyring.toJson().contains("kdf"))
        assertContentEquals(amk, E2ee.unlock(kRec, restored.wraps.single(), userId, restored))
        assertNull(E2ee.unlock(E2ee.recoveryWrapKey(RecoveryKey.generate()), restored.wraps.single(), userId, restored))
        assertNull(E2ee.unlock(kRec, restored.wraps.single(), userId, restored.copy(check = E2ee.check(amk, userId, 4))))
    }

    @Test
    fun passphraseKeyIsNfcNormalisedAndDeterministic() = runTest {
        SodiumPrimitives.initialize()
        val kdf = KeyringKdf(t = 2, m = 65536, salt = Base64Url.encode(ByteArray(16) { it.toByte() }))
        val nfd = "cafe\u0301 密語"
        val nfc = "caf\u00e9 密語"
        val a = E2ee.passphraseKey(nfd, kdf)
        assertContentEquals(a, E2ee.passphraseKey(nfc, kdf))
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(E2ee.passphraseKey("other", kdf)))
    }

    @Test
    fun passphraseKeyMatchesGoVectorOnEveryPlatform() = runTest {
        // 與 api/vectors/e2ee.json 的 passphrase wrap 相同；commonTest 讀不到資源檔，所以直接內嵌。
        // 目的是在 iOS／Android 上也驗證非 ASCII 密語的位元組長度（ionspin pwhash 的已知陷阱）。
        SodiumPrimitives.initialize()
        val kdf = KeyringKdf(t = 2, m = 65536, salt = "EBESExQVFhcYGRobHB0eHw")
        assertEquals(
            "31129ca7260207b00014ccaf9b46868c2b1218f274424b56748d6385fea9779a",
            E2ee.hex(E2ee.passphraseKey("cafe\u0301 密語", kdf)),
        )
    }

    @Test
    fun prfSealAndHandoffRoundTrip() = runTest {
        SodiumPrimitives.initialize()
        val credentialId = ByteArray(20) { (it + 1).toByte() }
        val kPrf = E2ee.prfKey(ByteArray(32) { 5 })
        val epk = SodiumPrimitives.x25519KeyPair()
        val sealedPrf = E2ee.sealPrf(credentialId, kPrf, epk.publicKey)
        assertContentEquals(kPrf, E2ee.openSealedPrf(sealedPrf, epk.publicKey, epk.privateKey, credentialId))
        assertNull(E2ee.openSealedPrf(sealedPrf, epk.publicKey, epk.privateKey, ByteArray(20)))
        val other = SodiumPrimitives.x25519KeyPair()
        assertNull(E2ee.openSealedPrf(sealedPrf, other.publicKey, other.privateKey, credentialId))

        val device = E2ee.newDeviceKeyPair()
        val old = E2ee.newDeviceKeyPair()
        val rn = ByteArray(32) { 1 }
        val ro = ByteArray(32) { 2 }
        val commitment = E2ee.handoffCommitment(userId, device.publicKey, rn)
        fun transcript(c: String = commitment, epoch: Long = 3) = E2ee.handoffTranscript(
            HandoffTranscript("id", userId, epoch, c, device.publicKey, rn, old.publicKey, ro),
        )
        assertNull(transcript(c = E2ee.handoffCommitment(userId, old.publicKey, rn)), "no SAS without the commitment")
        val t = requireNotNull(transcript())
        assertEquals(6, E2ee.handoffSas(t).length)
        val sealed = E2ee.sealHandoff(userId, 3, t, amk, device.publicKey, old.privateKey)
        val check = E2ee.check(amk, userId, 3)
        fun open(user: String = userId, epoch: Long = 3, bound: ByteArray = t, sender: ByteArray = old.publicKey, expected: String? = check) =
            E2ee.openHandoff(sealed, user, epoch, bound, sender, device.privateKey, expected)
        assertContentEquals(amk, open())
        assertNull(open(epoch = 4))
        assertNull(open(user = "other"))
        assertNull(open(bound = requireNotNull(transcript(epoch = 4))))
        assertNull(open(sender = device.publicKey))
        assertNull(open(expected = "AAAAAAAAAAAAAAAAAAAAAA"))
    }

    @Test
    fun sodiumPrimitivesAeadAndBoxFailuresReturnNull() = runTest {
        SodiumPrimitives.initialize()
        val key = SodiumPrimitives.randomBytes(32)
        val nonce = SodiumPrimitives.randomBytes(24)
        val ct = SodiumPrimitives.aeadXChaChaEncrypt(key, nonce, "x".encodeToByteArray(), "ad".encodeToByteArray())
        assertEquals(17, ct.size)
        assertNull(SodiumPrimitives.aeadXChaChaDecrypt(key, nonce, ct, "AD".encodeToByteArray()))
        assertNull(SodiumPrimitives.aeadXChaChaDecrypt(key, nonce, ByteArray(3), ByteArray(0)))
        val pair = SodiumPrimitives.x25519KeyPair()
        val sealed = SodiumPrimitives.boxSeal("hi".encodeToByteArray(), pair.publicKey)
        assertEquals(50, sealed.size)
        assertNull(SodiumPrimitives.boxSealOpen(sealed.copyOf(10), pair.publicKey, pair.privateKey))
        assertEquals(32, SodiumPrimitives.genericHash(null, ByteArray(0)).size)
    }
}
