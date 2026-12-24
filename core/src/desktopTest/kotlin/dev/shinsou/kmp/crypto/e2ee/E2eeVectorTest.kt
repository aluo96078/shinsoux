package dev.shinsou.kmp.crypto.e2ee

import dev.shinsou.kmp.crypto.SodiumPrimitives
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Go 參考實作產生的共用向量（docs/spec/e2ee.md）。資源檔缺席時略過（只在向量尚未同步時）。
 */
class E2eeVectorTest {
    private val root: JsonObject? = javaClass.classLoader.getResourceAsStream("e2ee/e2ee.json")
        ?.use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }

    private fun JsonObject.str(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.lng(name: String) = getValue(name).jsonPrimitive.long
    private fun JsonObject.hexBytes(name: String) = hex(str(name))
    private fun JsonObject.arr(name: String): JsonArray = getValue(name).jsonArray
    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun b64(text: String) = requireNotNull(Base64Url.decode(text)) { "bad base64url in vector: $text" }

    private inline fun withVectors(block: (JsonObject) -> Unit) {
        val vectors = root ?: return // 向量檔尚未同步
        block(vectors)
    }

    @Test
    fun derivedKeysSubkeysAndBlindKeys() = runTest {
        SodiumPrimitives.initialize()
        withVectors { v ->
            val inputs = v.getValue("inputs").jsonObject
            val amk = inputs.hexBytes("amkHex")
            val derived = v.getValue("derived").jsonObject
            assertContentEquals(derived.hexBytes("kFieldHex"), E2ee.fieldKey(amk))
            assertContentEquals(derived.hexBytes("kIndexHex"), E2ee.indexKey(amk))
            assertContentEquals(derived.hexBytes("kCheckHex"), E2ee.checkKey(amk))
            assertContentEquals(derived.hexBytes("kRecHex"), E2ee.recoveryWrapKey(inputs.hexBytes("recoveryKeyHex")))
            for (case in v.arr("subkeys").map { it.jsonObject }) {
                assertEquals(case.str("outHex"), E2ee.hex(E2ee.subkey(case.hexBytes("keyHex"), case.str("ctx"), case.lng("id"))), case.str("name"))
            }
            for (case in v.arr("blindKeys").map { it.jsonObject }) {
                assertEquals(case.str("key"), E2ee.blindKey(derived.hexBytes("kIndexHex"), case.str("kind"), case.str("standardKey")), case.str("name"))
            }
        }
    }

    @Test
    fun envelopesMatchByteForByteAndOpen() = runTest {
        SodiumPrimitives.initialize()
        withVectors { v ->
            val inputs = v.getValue("inputs").jsonObject
            val userId = inputs.str("userId")
            val kField = v.getValue("derived").jsonObject.hexBytes("kFieldHex")
            for (case in v.arr("envelopes").map { it.jsonObject }) {
                val name = case.str("name")
                val sealed = E2ee.sealField(
                    kField, case.lng("epoch"), FieldAd(userId, case.str("kind"), case.str("key"), case.str("field"), case.str("clock")),
                    case.str("plaintext"), case.hexBytes("nonceHex"),
                )
                assertEquals(case.str("envelope"), sealed, name)
                assertEquals(
                    case.str("plaintext"),
                    E2ee.openField(kField, case.lng("epoch"), FieldAd(userId, case.str("kind"), case.str("key"), case.str("field"), case.str("clock")), case.str("envelope")),
                    name,
                )
            }
        }
    }

    @Test
    fun checkWrapsRecoveryAndPrf() = runTest {
        SodiumPrimitives.initialize()
        withVectors { v ->
            val inputs = v.getValue("inputs").jsonObject
            val amk = inputs.hexBytes("amkHex")
            val check = v.getValue("check").jsonObject
            assertEquals(check.str("check"), E2ee.check(amk, check.str("userId"), check.lng("epoch")))

            for (case in v.arr("wraps").map { it.jsonObject }) {
                val name = case.str("name")
                val type = case.str("type")
                val key = case.hexBytes("wrapKeyHex")
                if (type == E2ee.WRAP_TYPE_PASSPHRASE) {
                    val kdfJson = case.getValue("kdf").jsonObject
                    val kdf = KeyringKdf(kdfJson.str("alg"), kdfJson.lng("t"), kdfJson.lng("m"), kdfJson.lng("p").toInt(), kdfJson.str("salt"))
                    assertContentEquals(key, E2ee.passphraseKey(case.str("passphrase"), kdf), name)
                    assertContentEquals(key, E2ee.passphraseKey(inputs.str("passphraseNFC"), kdf), name)
                }
                val nonce = b64(case.str("nonce"))
                val blob = E2ee.wrap(key, amk, WrapAd(check.str("userId"), case.lng("epoch"), type, case.str("id")), nonce)
                assertEquals(case.str("ct"), Base64Url.encode(blob.ciphertext), name)
                assertContentEquals(
                    amk,
                    E2ee.unwrap(key, nonce, b64(case.str("ct")), WrapAd(check.str("userId"), case.lng("epoch"), type, case.str("id"))),
                    name,
                )
            }

            val recovery = v.getValue("recovery").jsonObject
            assertEquals(recovery.str("display"), RecoveryKey.encode(inputs.hexBytes("recoveryKeyHex")))
            for (case in recovery.arr("parse").map { it.jsonObject }) {
                val parsed = RecoveryKey.parse(case.str("input"))
                if (case.getValue("valid").jsonPrimitive.boolean) {
                    assertContentEquals(inputs.hexBytes("recoveryKeyHex"), parsed, case.str("name"))
                } else {
                    assertNull(parsed, case.str("name"))
                }
            }

            val prf = v.getValue("prf").jsonObject
            assertContentEquals(prf.hexBytes("saltHex"), E2ee.prfSalt(prf.hexBytes("userHandleHex")))
            assertContentEquals(prf.hexBytes("kPrfHex"), E2ee.prfKey(prf.hexBytes("prfOutputHex")))
            val credentialId = b64(prf.str("credentialId"))
            assertContentEquals(inputs.hexBytes("credentialIdHex"), credentialId)
            assertContentEquals(
                prf.hexBytes("kPrfHex"),
                E2ee.openSealedPrf(
                    prf.str("sealedPrf"), inputs.hexBytes("recipientPublicKeyHex"),
                    inputs.hexBytes("recipientSecretKeyHex"), credentialId,
                ),
            )
            // 以其他收件者私鑰或其他 credentialId 必須失敗。
            assertNull(
                E2ee.openSealedPrf(
                    prf.str("sealedPrf"), inputs.hexBytes("newDevicePublicKeyHex"),
                    inputs.hexBytes("newDeviceSecretKeyHex"), credentialId,
                ),
            )
            assertNull(
                E2ee.openSealedPrf(
                    prf.str("sealedPrf"), inputs.hexBytes("recipientPublicKeyHex"),
                    inputs.hexBytes("recipientSecretKeyHex"), ByteArray(credentialId.size),
                ),
            )
        }
    }

    @Test
    fun handoffMatchesByteForByteAndRejectsEveryNegativeCase() = runTest {
        SodiumPrimitives.initialize()
        withVectors { v ->
            val amk = v.getValue("inputs").jsonObject.hexBytes("amkHex")
            val handoff = v.getValue("handoff").jsonObject
            val userId = handoff.str("userId")
            val epoch = handoff.lng("epoch")
            val npk = b64(handoff.str("npk"))
            val rn = b64(handoff.str("rn"))
            val opk = b64(handoff.str("opk"))
            val ro = b64(handoff.str("ro"))
            val nsk = handoff.hexBytes("nskHex")
            val commitment = handoff.str("commitment")
            assertEquals(commitment, E2ee.handoffCommitment(userId, npk, rn))
            val transcript = requireNotNull(
                E2ee.handoffTranscript(HandoffTranscript(handoff.str("handoffId"), userId, epoch, commitment, npk, rn, opk, ro)),
            )
            assertEquals(handoff.str("transcript"), Base64Url.encode(transcript))
            assertEquals(handoff.str("sas"), E2ee.handoffSas(transcript))
            val sealed = E2ee.sealHandoff(userId, epoch, transcript, amk, npk, handoff.hexBytes("oskHex"), handoff.hexBytes("nonceHex"))
            assertEquals(handoff.str("sealed"), sealed)
            assertContentEquals(amk, E2ee.openHandoff(sealed, userId, epoch, transcript, opk, nsk, E2ee.check(amk, userId, epoch)))
            assertNull(E2ee.openHandoff(sealed, userId, epoch, transcript, opk, nsk, "AAAAAAAAAAAAAAAAAAAAAA"))

            val commitmentFail = handoff.arr("commitmentFail").map { it.jsonObject }
            assertEquals(5, commitmentFail.size)
            for (case in commitmentFail) {
                val input = HandoffTranscript(
                    handoff.str("handoffId"), case.str("userId"), epoch, case.str("commitment"),
                    b64(case.str("npk")), b64(case.str("rn")), opk, ro,
                )
                assertNull(E2ee.handoffTranscript(input), case.str("name"))
            }
            val openFail = handoff.arr("openFail").map { it.jsonObject }
            assertEquals(12, openFail.size)
            for (case in openFail) {
                val opened = E2ee.openHandoff(
                    case.str("sealed"), case.str("userId"), case.lng("epoch"), b64(case.str("transcript")),
                    b64(case.str("opk")), nsk, null,
                )
                assertNull(opened, case.str("name"))
            }
        }
    }

    @Test
    fun negativeVectorsAreRejected() = runTest {
        SodiumPrimitives.initialize()
        withVectors { v ->
            val negative = v.getValue("negative").jsonObject
            val kField = v.getValue("derived").jsonObject.hexBytes("kFieldHex")
            val kRec = v.getValue("derived").jsonObject.hexBytes("kRecHex")
            for (case in negative.arr("openFieldFail").map { it.jsonObject }) {
                assertNull(
                    E2ee.openField(
                        kField, case.lng("epoch"),
                        FieldAd(case.str("userId"), case.str("kind"), case.str("key"), case.str("field"), case.str("clock")),
                        case.str("envelope"),
                    ),
                    case.str("name"),
                )
            }
            for (raw in negative.arr("malformedEnvelopes")) {
                assertNull(E2ee.parseEnvelope(raw.jsonPrimitive.content), raw.jsonPrimitive.content)
            }
            for (case in negative.arr("unwrapFail").map { it.jsonObject }) {
                assertNull(
                    E2ee.unwrap(kRec, b64(case.str("nonce")), b64(case.str("ct")), WrapAd(case.str("userId"), case.lng("epoch"), case.str("type"), case.str("id"))),
                    case.str("name"),
                )
            }
            assertNotNull(root)
        }
    }
}
