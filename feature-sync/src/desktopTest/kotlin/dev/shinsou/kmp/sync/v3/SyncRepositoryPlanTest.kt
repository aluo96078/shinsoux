package dev.shinsou.kmp.sync.v3

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [planRepository], the one place that decides what a repository sends (docs/architecture/0017
 * section 2.4): a table of cases by hand, then every combination of its inputs against an
 * independent statement of the rules, and the invariants I2, I4, I5 and I8 over all of them.
 */
class SyncRepositoryPlanTest {
    private val https = "https://plugins.example.org/repo"
    private val http = "http://192.168.1.5:8080/repo"
    private val upperHttps = "HTTPS://plugins.example.org/repo"

    private fun clock(n: Int) = "$n:0:dev"

    private val want = clock(WISH)

    /** The clocks of the three fields in an intent that wants the repository live. */
    private val urlClock = clock(10)
    private val nameClock = clock(11)
    private val fingerprintClock = clock(12)

    private fun intent(
        url: String = https,
        wanted: RepoWant = RepoWant.Live,
        floor: String? = null,
        wholeFields: Boolean = true,
    ) = RepoIntent(
        url = url,
        want = wanted,
        wantClock = want,
        name = JsonPrimitive("Example").takeIf { wholeFields },
        nameClock = nameClock.takeIf { wholeFields },
        fingerprints = JsonArray(listOf(JsonPrimitive("ab12"))).takeIf { wholeFields },
        fingerprintsClock = fingerprintClock.takeIf { wholeFields },
        urlClock = urlClock,
        removedFloor = floor,
    )

    /** The account's copy: [fields] are clocks of `url`, `name`, `trustedPublishers` (null: the account does not hold that field). */
    private fun live(url: String, register: String?, vararg fields: Pair<String, String?>): StoredRecord {
        val values: Map<String, JsonElement> = mapOf(
            "url" to JsonPrimitive(url),
            "name" to JsonPrimitive("Example"),
            "trustedPublishers" to JsonArray(emptyList()),
        )
        return StoredRecord(
            SyncKinds.REPOSITORY,
            url,
            seq = 4,
            state = LwwMerge.LocalState(
                fields = fields.mapNotNull { (name, at) -> at?.let { name to LwwMerge.LocalField(values.getValue(name), it, dirty = false) } }.toMap(),
                deleted = register?.let { LwwMerge.LocalDeleted(false, it, dirty = false) },
            ),
        )
    }

    private fun tomb(url: String, at: String) = StoredRecord(
        SyncKinds.REPOSITORY,
        url,
        seq = 5,
        state = LwwMerge.LocalState(emptyMap(), LwwMerge.LocalDeleted(true, at, dirty = false), at),
    )

    private fun fieldsAt(url: String, register: String?, at: String?) =
        live(url, register, "url" to at, "name" to at, "trustedPublishers" to at)

    private fun plan(
        intent: RepoIntent,
        mirror: StoredRecord? = null,
        gate: Boolean? = true,
        complete: Boolean = true,
        parked: Boolean = false,
    ): RepoSend? = planRepository(
        intent,
        mirror,
        gate = if (gate == null) emptyMap() else mapOf(intent.url to gate),
        mirrorComplete = complete,
        parked = { parked },
    )

    // ---- by hand ----------------------------------------------------------------------------------

    @Test
    fun aLiveWishOfAPinnedHttpsRepositoryTheAccountDoesNotHoldGoesUpWhole() {
        val send = assertNotNull(plan(intent()) as? RepoSend.Live)
        assertEquals(want, send.deletedClock)
        assertEquals(setOf("url", "name", "trustedPublishers"), send.fields.keys)
        assertEquals(mapOf("url" to urlClock, "name" to nameClock, "trustedPublishers" to fingerprintClock), send.clocks)
        assertEquals(JsonPrimitive(https), send.fields.getValue("url"))
    }

    @Test
    fun nothingGoesUpBeforeTheAccountWasDownloadedWhole() {
        assertNull(plan(intent(), complete = false))
        assertNull(plan(intent(wanted = RepoWant.Forget), mirror = fieldsAt(https, null, clock(1)), complete = false))
    }

    @Test
    fun aRepositoryThatMayNotLeaveTheDeviceNeverGoesUpLive() {
        assertNull(plan(intent(), gate = false), "not pinned")
        assertNull(plan(intent(), gate = null), "the pin could not be read")
        assertNull(plan(intent(url = http), gate = true, mirror = null), "http, whatever the pin says")
        assertNull(plan(intent(url = http), gate = true, mirror = tomb(http, clock(1))))
        assertNotNull(plan(intent(url = upperHttps).copy(urlClock = urlClock), gate = true), "the scheme in any case is https")
    }

    @Test
    fun aLiveWishFollowsWhatTheAccountHolds() {
        assertNull(plan(intent(), mirror = fieldsAt(https, clock(1), clock(20))), "the account has every field, newer")
        assertNull(plan(intent(), mirror = live(https, clock(1), "url" to urlClock, "name" to nameClock, "trustedPublishers" to fingerprintClock)), "and as new")
        assertNotNull(plan(intent(), mirror = fieldsAt(https, clock(1), clock(1))), "the account has older values")
        assertNotNull(plan(intent(), mirror = live(https, clock(1), "url" to clock(20), "name" to clock(20), "trustedPublishers" to null)), "the account lost a field: the whole record goes")
        assertNotNull(plan(intent(), mirror = live(https, clock(1), "url" to clock(20), "name" to clock(5), "trustedPublishers" to clock(20))), "one field of it is older")
    }

    @Test
    fun aRemovalOnTheAccountIsOnlyUndoneByAWishThatIsNewerThanIt() {
        assertNull(plan(intent(), mirror = tomb(https, clock(10))), "as old as the wish")
        assertNull(plan(intent(), mirror = tomb(https, clock(30))), "newer than the wish")
        assertNotNull(plan(intent(), mirror = tomb(https, clock(2))), "older than the wish: the repository was added back")
    }

    @Test
    fun aRemovalSeenOnTheAccountStopsAnOlderWishEvenAfterTheCopyIsGone() {
        assertNull(plan(intent(floor = clock(30)), mirror = null), "the account copy was pruned, the floor remembers")
        assertNull(plan(intent(floor = clock(10)), mirror = null))
        assertNotNull(plan(intent(floor = clock(3)), mirror = null), "the wish is newer than the removal")
        assertNotNull(plan(intent(floor = clock(30)), mirror = fieldsAt(https, clock(25), clock(1))), "revived since: this device's newer edits may still go")
        assertNull(plan(intent(floor = clock(30)), mirror = fieldsAt(https, clock(25), clock(20))), "revived, and nothing newer here")
    }

    @Test
    fun aWishWithAFieldItDoesNotKnowIsNotSentInPieces() {
        assertNull(plan(intent(wholeFields = false)))
    }

    @Test
    fun aRemovalIsSentOnlyForARecordTheAccountHoldsLive() {
        val forget = intent(wanted = RepoWant.Forget)
        val send = assertNotNull(plan(forget, mirror = fieldsAt(https, clock(1), clock(1))) as? RepoSend.Tombstone)
        assertEquals(want, send.clock)
        assertNull(plan(forget, mirror = null), "the account never held it, or lost it")
        assertNull(plan(forget, mirror = tomb(https, clock(3))), "it is gone from the account already")
        assertNull(plan(forget, mirror = fieldsAt(https, clock(15), clock(15))), "another device added it back after this removal")
        assertNotNull(plan(forget, mirror = fieldsAt(https, null, clock(1))), "a live record with no register")
    }

    @Test
    fun aRemovalIsNotAskedTheGateOrTheScheme() {
        val forget = { url: String -> intent(url = url, wanted = RepoWant.Forget) }
        assertNotNull(plan(forget(http), mirror = fieldsAt(http, clock(1), clock(1)), gate = null), "an http URL the account holds can be removed from it")
        assertNotNull(plan(forget(https), mirror = fieldsAt(https, clock(1), clock(1)), gate = false))
    }

    @Test
    fun aWishThatWantsNothingSendsNothing() {
        assertNull(plan(intent(wanted = RepoWant.None), mirror = fieldsAt(https, clock(1), clock(1))))
        assertNull(plan(intent(wanted = RepoWant.None), mirror = null))
    }

    @Test
    fun aRefusedWishWaitsForItsTime() {
        assertNull(plan(intent(), parked = true))
        assertNull(plan(intent(wanted = RepoWant.Forget), mirror = fieldsAt(https, clock(1), clock(1)), parked = true))
    }

    @Test
    fun thePushRecordsAreTheWholeRecordOrABareRemoval() {
        val live = assertNotNull(plan(intent())).toWire()
        assertEquals(false, live.deleted?.value)
        assertEquals(want, live.deleted?.clock)
        assertEquals(setOf("url", "name", "trustedPublishers"), live.fields?.keys)
        assertEquals(live.fields?.keys, live.clocks?.keys)
        val removal = assertNotNull(plan(intent(wanted = RepoWant.Forget), mirror = fieldsAt(https, clock(1), clock(1)))).toWire()
        assertEquals(true, removal.deleted?.value)
        assertNull(removal.fields)
        assertNull(removal.clocks)
    }

    // ---- every combination ------------------------------------------------------------------------

    private enum class Account { Absent, FieldsOlder, FieldsSame, FieldsNewer, MissingField, NoRegister, RevivedBeforeWish, RevivedAfterWish, TombBefore, TombAtWish, TombAfter }

    private fun accountCopy(url: String, kind: Account): StoredRecord? = when (kind) {
        Account.Absent -> null
        Account.FieldsOlder -> fieldsAt(url, clock(1), clock(1))
        Account.FieldsSame -> live(url, clock(1), "url" to urlClock, "name" to nameClock, "trustedPublishers" to fingerprintClock)
        Account.FieldsNewer -> fieldsAt(url, clock(1), clock(20))
        Account.MissingField -> live(url, clock(1), "url" to clock(20), "name" to clock(20), "trustedPublishers" to null)
        Account.NoRegister -> fieldsAt(url, null, clock(1))
        Account.RevivedBeforeWish -> fieldsAt(url, clock(5), clock(1))
        Account.RevivedAfterWish -> fieldsAt(url, clock(15), clock(1))
        Account.TombBefore -> tomb(url, clock(5))
        Account.TombAtWish -> tomb(url, clock(10))
        Account.TombAfter -> tomb(url, clock(15))
    }

    /** The removal floors, by the number of their clock: before, at and after the wish (10). */
    private val floors = listOf<Int?>(null, 5, 10, 15)
    private val gates = listOf(true, false, null)
    private val urls = listOf(https, upperHttps, http)

    private companion object {
        const val WISH = 10
    }

    /** The rules of the design, written the simple way round. */
    private fun expected(wanted: RepoWant, account: Account, gate: Boolean?, url: String, floor: Int?, complete: Boolean): String? {
        if (!complete) return null
        val accountLive = account in setOf(Account.FieldsOlder, Account.FieldsSame, Account.FieldsNewer, Account.MissingField, Account.NoRegister, Account.RevivedBeforeWish, Account.RevivedAfterWish)
        return when (wanted) {
            RepoWant.None -> null
            RepoWant.Forget -> if (accountLive && account != Account.RevivedAfterWish) "tombstone" else null
            RepoWant.Live -> when {
                gate != true || !url.startsWith("https://", ignoreCase = true) -> null
                floor != null && !accountLive && floor >= WISH -> null
                account in setOf(Account.TombAtWish, Account.TombAfter) -> null
                account in setOf(Account.FieldsSame, Account.FieldsNewer) -> null
                else -> "live"
            }
        }
    }

    @Test
    fun everyCombinationOfTheInputsIsDecidedAsTheRulesSay() {
        var cases = 0
        for (wanted in RepoWant.entries) for (account in Account.entries) for (gate in gates) for (url in urls) {
            for (floor in floors) for (complete in listOf(true, false)) {
                val result = plan(intent(url = url, wanted = wanted, floor = floor?.let(::clock)), accountCopy(url, account), gate, complete)
                val label = "$wanted account=$account gate=$gate url=$url floor=$floor complete=$complete"
                val shape = when (result) { is RepoSend.Live -> "live"; is RepoSend.Tombstone -> "tombstone"; null -> null }
                assertEquals(expected(wanted, account, gate, url, floor, complete), shape, label)
                cases++
            }
        }
        assertEquals(RepoWant.entries.size * Account.entries.size * gates.size * urls.size * floors.size * 2, cases)
    }

    @Test
    fun noCombinationBreaksAnInvariant() {
        for (wanted in RepoWant.entries) for (account in Account.entries) for (gate in gates) for (url in urls) {
            for (floor in floors) for (complete in listOf(true, false)) for (parked in listOf(true, false)) {
                val label = "$wanted account=$account gate=$gate url=$url floor=$floor complete=$complete parked=$parked"
                val mirror = accountCopy(url, account)
                val result = plan(intent(url = url, wanted = wanted, floor = floor?.let(::clock)), mirror, gate, complete, parked)
                val wire = result?.toWire()
                // I8, and a refusal that is still waiting.
                if (!complete || parked) assertNull(result, label)
                // A wish that wants nothing sends nothing.
                if (wanted == RepoWant.None) assertNull(result, label)
                when (result) {
                    is RepoSend.Live -> {
                        // I2: a live record is only of a repository that may leave the device. I4: and it is whole.
                        assertEquals(RepoWant.Live, wanted, label)
                        assertTrue(isSyncableRepositoryUrl(url) && gate == true, label)
                        assertEquals(setOf("url", "name", "trustedPublishers"), wire?.fields?.keys, label)
                        assertEquals(wire?.fields?.keys, wire?.clocks?.keys, label)
                        assertEquals(false, wire?.deleted?.value, label)
                    }
                    is RepoSend.Tombstone -> {
                        // I2: a bare removal. I5: of a record the account holds live.
                        assertEquals(RepoWant.Forget, wanted, label)
                        assertTrue(mirror != null && mirror.state.isLive, label)
                        assertNull(wire?.fields, label)
                        assertNull(wire?.clocks, label)
                        assertEquals(true, wire?.deleted?.value, label)
                    }
                    null -> Unit
                }
            }
        }
    }

    // ---- convergence against the real merge ---------------------------------------------------------------------

    /** The account's copy with a clear at [cleared]: what the server keeps is only what is newer than it. */
    private fun withClear(record: StoredRecord?, cleared: String?): StoredRecord? {
        if (record == null || cleared == null) return record
        val fields = record.state.fields.filterValues { LwwMerge.compare(it.clock, cleared) > 0 }
        return record.copy(state = record.state.copy(fields = fields, cleared = cleared))
    }

    /** What the account holds after it merged [send], as the server does it ([LwwMerge.merge]). */
    private fun afterTheAccountMerged(url: String, mirror: StoredRecord?, send: RepoSend): StoredRecord? {
        val wire = send.toWire()
        val push = PushInput(
            fields = wire.fields?.toMap().orEmpty(),
            clocks = wire.clocks.orEmpty(),
            deleted = wire.deleted?.let { DeletedRegister(it.value, it.clock) },
        )
        val merged = when (val outcome = LwwMerge.merge(mirror?.state?.toRecordState(), push, Long.MAX_VALUE / 2)) {
            is MergeOutcome.Applied -> outcome.state
            is MergeOutcome.Unchanged -> outcome.state
            is MergeOutcome.Rejected -> throw AssertionError("a plan the server refuses: ${outcome.code}")
        } ?: return null
        val local = LwwMerge.LocalState(
            merged.fields.mapValues { LwwMerge.LocalField(it.value.value, it.value.clock, dirty = false) },
            merged.deleted?.let { LwwMerge.LocalDeleted(it.value, it.clock, dirty = false) },
            merged.cleared,
        )
        return StoredRecord(SyncKinds.REPOSITORY, url, seq = 9, state = local)
    }

    @Test
    fun whateverThePlanSendsLeavesNothingToSendOnceTheAccountMergedIt() {
        val clears = listOf<String?>(null, clock(5), clock(11), clock(13), clock(30))
        var sent = 0
        for (wanted in RepoWant.entries) for (account in Account.entries) for (clear in clears) for (floor in floors) for (gate in listOf(true, false)) {
            val label = "$wanted account=$account clear=$clear floor=$floor gate=$gate"
            val intent = intent(wanted = wanted, floor = floor?.let(::clock))
            val mirror = withClear(accountCopy(https, account), clear)
            val first = plan(intent, mirror, gate) ?: continue
            sent++
            val merged = afterTheAccountMerged(https, mirror, first)
            // The same inputs, the account in the state the merge left it: a plan that changed nothing would be sent every round.
            assertNull(plan(intent, merged, gate), "$label: sent $first, and again")
        }
        assertTrue(sent > 0)
    }

    @Test
    fun aLiveRecordTheAccountKeepsIncompleteBecauseOfItsClearIsNotSent() {
        // A clear newer than every field of this wish: the account drops them, so sending changes nothing.
        val mirror = withClear(live(https, clock(1), "url" to null, "name" to clock(20), "trustedPublishers" to null), clock(15))
        assertNull(plan(intent(), mirror), "nothing this device holds is newer than the clear")
        // A field of the wish newer than the clear lands, and the record is then as complete as the account can make it.
        val edited = intent().copy(nameClock = clock(40))
        val send = assertNotNull(plan(edited, mirror) as? RepoSend.Live)
        assertEquals(clock(40), send.clocks.getValue("name"))
        assertNull(plan(edited, afterTheAccountMerged(https, mirror, send)))
    }

    @Test
    fun thePlanNeverReadsTheGateOfAURLItWasNotAskedAbout() {
        // A URL missing from the gate counts as refused: nothing for it, not even a failure.
        assertFalse(plan(intent(), gate = null) is RepoSend.Live)
    }
}
