package dev.shinsou.kmp.sync.v3

import dev.shinsou.kmp.crypto.SodiumPrimitives
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.Ident
import dev.shinsou.kmp.sync.v3.e2ee.OmissionScope
import dev.shinsou.kmp.sync.v3.e2ee.StagedBuild
import dev.shinsou.kmp.sync.v3.e2ee.StagedRecordBuilder
import dev.shinsou.kmp.sync.v3.e2ee.SyncCipher
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The repository gate of these cases: every address may leave (the gate itself is covered by the transition tests). */
private val ALL_MAY_LEAVE: (String) -> Boolean = { true }

/**
 * ADR-0015 §11.13.3 (H1): the builder works out every problem of a record at once and decides by the consent the user gave for exactly
 * that version. A consent for fields is never widened to the whole record, and a whole-record problem is asked once, as a whole.
 */
class StagedRecordBuilderTest {
    init {
        runBlocking { SodiumPrimitives.initialize() }
    }

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val store = SyncV3Store(driver)
    private val clocks = SyncClockKeeper(store) { 1_700_000_000_000 }.also { it.install("devA") }
    private val clock = "1700000000100:0:devA"
    private val user = "user-1"
    private val oldBlinded = SyncCipher(ByteArray(32) { 1 }, user, 1, E2eeMode.Blinded)
    private val newStandard = SyncCipher(ByteArray(32) { 2 }, user, 2, E2eeMode.Standard)
    private val oldStandard = SyncCipher(ByteArray(32) { 3 }, user, 1, E2eeMode.Standard)
    private val newBlinded = SyncCipher(ByteArray(32) { 4 }, user, 2, E2eeMode.Blinded)

    @AfterTest
    fun close() = driver.close()

    private fun tampered(value: JsonElement): JsonPrimitive {
        val text = value.jsonPrimitive.content
        val index = text.length - 3
        return JsonPrimitive(text.substring(0, index) + (if (text[index] == 'A') 'B' else 'A') + text.substring(index + 1))
    }

    /** A blinded library record whose work is [work]; its `addedAt` is unreadable when [corrupt]. */
    private fun blindedRecord(work: WireWork, corrupt: Boolean): WireRecord {
        val wireKey = oldBlinded.wireKey(SyncKinds.LIBRARY, work.hash)
        val sealed = oldBlinded.sealFields(SyncKinds.LIBRARY, wireKey, mapOf("addedAt" to JsonPrimitive(7)), mapOf("addedAt" to clock))
        val addedAt = sealed.getValue("addedAt").let { if (corrupt) tampered(it) else it }
        val ident = oldBlinded.sealIdent(SyncKinds.LIBRARY, wireKey, Ident(key = work.hash, work = work), clock)
        return WireRecord(
            kind = SyncKinds.LIBRARY, key = wireKey, seq = 3,
            fields = JsonObject(mapOf("addedAt" to addedAt, SyncCipher.IDENT_FIELD to JsonPrimitive(ident))),
            clocks = mapOf("addedAt" to clock, SyncCipher.IDENT_FIELD to clock),
            deleted = WireDeleted(false, clock),
        )
    }

    private val leavingBlinded = StagedRecordBuilder(store, clocks, E2eeMode.Blinded, E2eeMode.Standard, oldBlinded, newStandard)

    @Test
    fun aWholeRecordProblemAndAnUnreadableFieldAreOneQuestionAboutTheWholeRecord() {
        val record = blindedRecord(workOf("w1", "Bad cover", cover = "http://insecure.example/c.jpg"), corrupt = true)

        val asked = assertIs<StagedBuild.NeedsConsent>(leavingBlinded.build(record, null, ALL_MAY_LEAVE))

        assertEquals(OmissionScope.Whole, asked.required)
        assertTrue(asked.item.fields.isEmpty(), "the item is the whole record, not its field")
        assertEquals(E2eeRejectionReason.Rejected, asked.item.reason)
        assertEquals("invalid_work", asked.item.detail)
    }

    @Test
    fun aConsentForFieldsNeverBecomesAWholeOmission() {
        val record = blindedRecord(workOf("w1", "Bad cover", cover = "http://insecure.example/c.jpg"), corrupt = true)

        val fieldsConsent = leavingBlinded.build(record, OmissionScope.fields(listOf("addedAt")), ALL_MAY_LEAVE)

        val asked = assertIs<StagedBuild.NeedsConsent>(fieldsConsent, "what the user agreed to is not what is needed now: asked again")
        assertEquals(OmissionScope.Whole, asked.required)
    }

    @Test
    fun aWholeConsentIsHonouredAsTheUserSawIt() {
        val record = blindedRecord(workOf("w1", "Bad cover", cover = "http://insecure.example/c.jpg"), corrupt = true)

        val omitted = assertIs<StagedBuild.Omitted>(leavingBlinded.build(record, OmissionScope.Whole, ALL_MAY_LEAVE))

        assertTrue(omitted.record.omit == true)
        assertEquals(false, omitted.auto)
        assertEquals("w1".let { workOf(it, "x").hash }, omitted.localKey)
    }

    @Test
    fun onlyUnreadableFieldsAreAskedAsThoseFieldsAndTheExactConsentLeavesOnlyThem() {
        val record = blindedRecord(workOf("w2", "Fine"), corrupt = true)

        val asked = assertIs<StagedBuild.NeedsConsent>(leavingBlinded.build(record, null, ALL_MAY_LEAVE))
        assertEquals(OmissionScope.fields(listOf("addedAt")), asked.required)
        assertEquals(listOf("addedAt"), asked.item.fields)

        val ready = assertIs<StagedBuild.ReadyOmittingFields>(leavingBlinded.build(record, OmissionScope.fields(listOf("addedAt")), ALL_MAY_LEAVE))
        assertEquals(setOf("addedAt"), ready.fields)
        assertEquals(listOf("addedAt"), ready.record.omitFields)
        assertNull(ready.record.fields?.get("addedAt"), "the unreadable field is not staged")

        // Another set of fields than the one the user saw is not his consent.
        assertIs<StagedBuild.NeedsConsent>(leavingBlinded.build(record, OmissionScope.fields(listOf("somethingElse")), ALL_MAY_LEAVE))
        // He agreed to the whole record: that is what happens, no less and no more.
        assertIs<StagedBuild.Omitted>(leavingBlinded.build(record, OmissionScope.Whole, ALL_MAY_LEAVE))
    }

    @Test
    fun aRecordWithNothingWrongIsStagedWhateverConsentIsLyingAround() {
        val record = blindedRecord(workOf("w3", "Fine"), corrupt = false)

        assertIs<StagedBuild.Ready>(leavingBlinded.build(record, null, ALL_MAY_LEAVE))
        assertIs<StagedBuild.Ready>(leavingBlinded.build(record, OmissionScope.Whole, ALL_MAY_LEAVE))
    }

    @Test
    fun aBlindedTombstoneWithoutAnIdentIsLeftOutOnItsOwnAndAnythingElseUnidentifiedIsAskedAsAWhole() {
        val tombstone = WireRecord(
            kind = SyncKinds.LIBRARY, key = oldBlinded.wireKey(SyncKinds.LIBRARY, "unknown"), seq = 4,
            deleted = WireDeleted(true, clock), cleared = clock,
        )
        val auto = assertIs<StagedBuild.Omitted>(leavingBlinded.build(tombstone, null, ALL_MAY_LEAVE))
        assertTrue(auto.auto)

        val unreadable = blindedRecord(workOf("w4", "Fine"), corrupt = false).let {
            it.copy(fields = JsonObject(it.fields + (SyncCipher.IDENT_FIELD to tampered(it.fields.getValue(SyncCipher.IDENT_FIELD)))))
        }
        val asked = assertIs<StagedBuild.NeedsConsent>(leavingBlinded.build(unreadable, null, ALL_MAY_LEAVE))
        assertEquals(OmissionScope.Whole, asked.required)
        assertEquals(E2eeRejectionReason.Undecryptable, asked.item.reason)
    }

    @Test
    fun anUnreadableFieldOfAStandardRecordIsAskedAsThatFieldWhenGoingToBlinded() {
        val toBlinded = StagedRecordBuilder(store, clocks, E2eeMode.Standard, E2eeMode.Blinded, oldStandard, newBlinded)
        val key = workOf("w5", "Fine").hash
        val sealed = oldStandard.sealFields(SyncKinds.LIBRARY, key, mapOf("addedAt" to JsonPrimitive(1)), mapOf("addedAt" to clock))
        val record = WireRecord(
            kind = SyncKinds.LIBRARY, key = key, seq = 9, work = workOf("w5", "Fine"),
            fields = JsonObject(mapOf("addedAt" to tampered(sealed.getValue("addedAt")))), clocks = mapOf("addedAt" to clock),
            deleted = WireDeleted(false, clock),
        )

        val asked = assertIs<StagedBuild.NeedsConsent>(toBlinded.build(record, null, ALL_MAY_LEAVE))
        assertEquals(OmissionScope.fields(listOf("addedAt")), asked.required)
        assertIs<StagedBuild.ReadyOmittingFields>(toBlinded.build(record, asked.required, ALL_MAY_LEAVE))
    }
}
