package dev.shinsou.kmp.ui.sync.e2ee

import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffAbort
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.sync.v3.SyncApiException
import dev.shinsou.kmp.sync.v3.SyncUiState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy.BlindingPolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy.PolicyMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy.SocialPolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectedItem
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReport
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionInfo
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionProgress
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockMethod
import dev.shinsou.kmp.sync.v3.e2ee.E2eeWrapInfo
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class E2eeUiModelTest {
    private val key = "ABCDE-FGHJK-MNPQR-STVWX-YZ012-34567-89ABC-DEFGH-JKMNP-QRSTV-WXYZ0"

    // ---- 啟用選項（政策） ----

    @Test
    fun aSuspectedDowngradeIsItsOwnCardAndPausesSync() {
        val state = E2eeState.DowngradeSuspected(recorded = E2eeMode.Blinded, reported = null, epoch = 2, signIn = 1)
        assertEquals(E2eeCardModel.DowngradeSuspected(state), cardModel(state, E2eePolicy(), passkeyAvailable = true))
        assertTrue(isSyncPaused(state))
        assertTrue(socialDisabled(state, E2eePolicy(social = E2eePolicy.SocialPolicy.Disabled)))
    }

    @Test
    fun defaultPolicyOffersBothLevelsAndPreselectsBlinded() {
        val options = enableOptions(E2eePolicy())
        assertEquals(listOf(E2eeMode.Standard, E2eeMode.Blinded), options.modes)
        assertEquals(E2eeMode.Blinded, options.default)
        assertFalse(options.forced)
    }

    @Test
    fun blindingRequiredForcesBlinded() {
        val options = enableOptions(E2eePolicy(blinding = BlindingPolicy.Required))
        assertEquals(listOf(E2eeMode.Blinded), options.modes)
        assertTrue(options.forced)
    }

    @Test
    fun blindingDisabledHidesBlinded() {
        val options = enableOptions(E2eePolicy(blinding = BlindingPolicy.Disabled))
        assertEquals(listOf(E2eeMode.Standard), options.modes)
        assertEquals(E2eeMode.Standard, options.default)
    }

    @Test
    fun policyDisabledOffersNothing() {
        val options = enableOptions(E2eePolicy(mode = PolicyMode.Disabled))
        assertTrue(options.modes.isEmpty())
        assertNull(options.default)
    }

    @Test
    fun theDirectStartOffersOnlyWhatTheManagerAllowsAndNeverALowerDefault() {
        val blinded = encryptedStartOptions(setOf(E2eeMode.Blinded))
        assertEquals(listOf(E2eeMode.Blinded), blinded.modes)
        assertEquals(E2eeMode.Blinded, blinded.default)
        assertTrue(blinded.forced)
        assertEquals(listOf(E2eeMode.Standard), encryptedStartOptions(setOf(E2eeMode.Standard)).modes)
        assertEquals(null, encryptedStartOptions(emptySet()).default)
    }

    @Test
    fun unknownPolicyBehavesLikeTheDefault() {
        assertEquals(enableOptions(E2eePolicy()), enableOptions(null))
    }

    // ---- 卡片 ----

    @Test
    fun offHidesEnableWhenThePolicyDisablesEncryption() {
        val off = cardModel(E2eeState.Off, E2eePolicy(mode = PolicyMode.Disabled), passkeyAvailable = false)
        assertEquals(false, (off as E2eeCardModel.Off).canEnable)
        val allowed = cardModel(E2eeState.Off, E2eePolicy(), passkeyAvailable = false)
        assertEquals(true, (allowed as E2eeCardModel.Off).canEnable)
    }

    @Test
    fun lockedShowsOnlyTheUnlocksTheAccountHas() {
        val state = E2eeState.Locked(3, E2eeMode.Blinded, setOf(E2eeUnlockMethod.RecoveryKey, E2eeUnlockMethod.Passphrase))
        val locked = cardModel(state, E2eePolicy(), passkeyAvailable = true) as E2eeCardModel.Locked
        assertEquals(LockedUnlocks(passphrase = true, passkey = false), locked.unlocks)
    }

    @Test
    fun passkeyUnlockNeedsBothAPrfWrapAndAnImplementation() {
        val state = E2eeState.Locked(1, E2eeMode.Standard, setOf(E2eeUnlockMethod.RecoveryKey, E2eeUnlockMethod.Prf))
        assertTrue((cardModel(state, null, passkeyAvailable = true) as E2eeCardModel.Locked).unlocks.passkey)
        assertFalse((cardModel(state, null, passkeyAvailable = false) as E2eeCardModel.Locked).unlocks.passkey)
    }

    @Test
    fun unlockedCannotDisableWhenRequiredAndOnlyOffersTheOtherLevel() {
        val state = E2eeState.Unlocked(2, E2eeMode.Standard)
        val required = cardModel(state, E2eePolicy(mode = PolicyMode.Required), passkeyAvailable = false) as E2eeCardModel.Unlocked
        assertFalse(required.canDisable)
        assertEquals(listOf(E2eeMode.Blinded), required.switchTargets)

        val forcedBlinded = cardModel(state, E2eePolicy(blinding = BlindingPolicy.Required), passkeyAvailable = false) as E2eeCardModel.Unlocked
        assertTrue(forcedBlinded.canDisable)
        assertEquals(listOf(E2eeMode.Blinded), forcedBlinded.switchTargets)

        val blinded = cardModel(E2eeState.Unlocked(2, E2eeMode.Blinded), E2eePolicy(blinding = BlindingPolicy.Required), false) as E2eeCardModel.Unlocked
        assertTrue(blinded.switchTargets.isEmpty())
    }

    @Test
    fun unsupportedKeepsTheReasonAndPausesSync() {
        val state = E2eeState.Unsupported("no keychain")
        assertEquals(E2eeCardModel.Unsupported("no keychain"), cardModel(state, null, passkeyAvailable = true))
        assertTrue(isSyncPaused(state))
        assertTrue(isSyncPaused(E2eeState.SetupRequired))
        assertTrue(isSyncPaused(E2eeState.Locked(1, E2eeMode.Standard, emptySet())))
        assertTrue(isSyncPaused(E2eeState.Unknown), "not yet confirmed by the server: paused")
        assertFalse(isSyncPaused(E2eeState.Off))
        assertFalse(isSyncPaused(E2eeState.Unlocked(1, E2eeMode.Standard)))
    }

    // ---- 社群 ----

    @Test
    fun anUnconfirmedStateIsShownAsCheckingNeverAsOff() {
        assertEquals(E2eeCardModel.Unknown, cardModel(E2eeState.Unknown, E2eePolicy(), passkeyAvailable = false))
    }

    @Test
    fun socialIsOnlyDisabledForBlindedAccountsOnADisablingInstance() {
        val off = E2eePolicy(social = SocialPolicy.Disabled)
        assertTrue(socialDisabled(E2eeState.Unlocked(1, E2eeMode.Blinded), off))
        assertFalse(socialDisabled(E2eeState.Unlocked(1, E2eeMode.Standard), off))
        assertFalse(socialDisabled(E2eeState.Off, off))
        assertFalse(socialDisabled(E2eeState.Unlocked(1, E2eeMode.Blinded), E2eePolicy()))
        assertFalse(socialDisabled(E2eeState.Unlocked(1, E2eeMode.Blinded), null))
    }

    // ---- 同步狀態警告 ----

    @Test
    fun undecryptableWarningAppearsOnlyWhenSomethingWasSkipped() {
        assertNull(undecryptableWarning(SyncUiState()))
        assertEquals(UndecryptableWarning(2, 0), undecryptableWarning(SyncUiState(undecryptableFieldCount = 2)))
        assertEquals(UndecryptableWarning(0, 5), undecryptableWarning(SyncUiState(undecryptableRecordCount = 5)))
    }

    // ---- 復原金鑰抽驗 ----

    @Test
    fun recoveryKeySplitsIntoElevenGroups() {
        assertEquals(11, recoveryKeyGroups(key).size)
        assertEquals("ABCDE", recoveryKeyGroups(key).first())
    }

    @Test
    fun drillPicksTwoDistinctSortedGroups() {
        repeat(50) { seed ->
            val picked = drillIndexes(11, Random(seed))
            assertEquals(2, picked.size)
            assertEquals(picked.sorted(), picked)
            assertEquals(2, picked.toSet().size)
            assertTrue(picked.all { it in 0..10 })
        }
        assertEquals(listOf(0), drillIndexes(1))
        assertTrue(drillIndexes(0).isEmpty())
    }

    @Test
    fun drillAcceptsTheSameTolerantFormattingAsUnlock() {
        val groups = recoveryKeyGroups(key)
        assertTrue(drillPasses(groups, listOf(0, 3), listOf("abcde", " STVWX ")))
        // O 當成 0、I 與 L 當成 1：抄成相似字母也算對（和解鎖時的解析一致）。
        assertTrue(drillPasses(groups, listOf(4), listOf("YZO12")))
        assertTrue(drillPasses(listOf("1ABC1"), listOf(0), listOf("iabcl")))
        assertFalse(drillPasses(groups, listOf(0, 3), listOf("abcde", "STVWY")))
        assertFalse(drillPasses(groups, listOf(0, 3), listOf("abcde")))
        assertFalse(drillPasses(groups, listOf(99), listOf("abcde")))
    }

    // ---- 密語 ----

    @Test
    fun passphraseIssuesAreOnlyReportedForNonEmptyInput() {
        assertNull(passphraseIssue("", ""))
        assertEquals(PassphraseIssue.TooShort, passphraseIssue("short", "short"))
        assertEquals(PassphraseIssue.Mismatch, passphraseIssue("long enough pass", "long enough pasS"))
        assertNull(passphraseIssue("long enough pass", "long enough pass"))
    }

    @Test
    fun passphraseStrengthGrowsWithLengthAndVariety() {
        assertEquals(PassphraseStrength.Weak, passphraseStrength("abc"))
        assertEquals(PassphraseStrength.Weak, passphraseStrength("aaaaaaaaa"))
        assertEquals(PassphraseStrength.Fair, passphraseStrength("abcdefg1"))
        assertEquals(PassphraseStrength.Strong, passphraseStrength("Abcdefgh1234"))
        assertEquals(PassphraseStrength.Strong, passphraseStrength("correct horse battery"))
    }

    // ---- wrap ----

    @Test
    fun wrapsAreSortedByUnlockMethod() {
        val wraps = listOf(
            E2eeWrapInfo("prf", "abc", "Laptop", "2026-11-01T00:00:00Z"),
            E2eeWrapInfo("passphrase", "p", null, "2026-11-01T00:00:00Z"),
            E2eeWrapInfo("recovery", "r", null, "2026-11-01T00:00:00Z"),
        )
        assertEquals(listOf("recovery", "passphrase", "prf"), sortedWraps(wraps).map { it.type })
        assertTrue(hasWrap(wraps, WrapKind.Passphrase))
        assertFalse(hasWrap(wraps.filter { it.type != "passphrase" }, WrapKind.Passphrase))
    }

    @Test
    fun sasIsShownInTwoGroups() {
        assertEquals("123 456", formatSas("123456"))
    }

    // ---- 近期驗證重試 ----

    @Test
    fun reauthRetriesTheOperationOnceAfterASuccessfulReauth() = runTest {
        var calls = 0
        var reauths = 0
        val result = retryAfterReauth(reauthenticate = { reauths++; true }) {
            if (++calls == 1) throw ReauthRequiredException("recent sign-in needed")
            "done"
        }
        assertEquals("done", result)
        assertEquals(2, calls)
        assertEquals(1, reauths)
    }

    @Test
    fun reauthThatIsDeclinedRethrowsTheOriginalError() = runTest {
        var calls = 0
        val error = assertFailsWith<ReauthRequiredException> {
            retryAfterReauth(reauthenticate = { false }) { calls++; throw ReauthRequiredException("recent sign-in needed") }
        }
        assertNotNull(error.message)
        assertEquals(1, calls)
    }

    @Test
    fun reauthIsNotAskedForOtherErrorsAndNotRepeated() = runTest {
        var reauths = 0
        assertFailsWith<SyncApiException> {
            retryAfterReauth(reauthenticate = { reauths++; true }) { throw SyncApiException(500, "boom", "boom") }
        }
        assertEquals(0, reauths)
        // 重試後又被要求驗證：不再問第二次，直接丟出。
        assertFailsWith<ReauthRequiredException> {
            retryAfterReauth(reauthenticate = { reauths++; true }) { throw ReauthRequiredException("again") }
        }
        assertEquals(1, reauths)
    }

    // ---- 轉換（暫存提交） ----

    private val foreign = E2eeTransitionInfo("t1", "e2ee", 2, "Pixel", own = false, createdAtMillis = 1, expiresAtMillis = 2)
    private val own = foreign.copy(own = true)

    @Test
    fun anotherDevicesTransitionIsShownAsAForeignNoticeAndNothingElse() {
        assertEquals(TransitionBanner.Foreign(foreign), transitionBanner(E2eeTransitionPhase.Idle, foreign, hasPending = false))
        assertNull(transitionBanner(E2eeTransitionPhase.Idle, null, hasPending = false))
    }

    @Test
    fun thisDevicesRunningOrStoppedTransitionIsDrawnFromItsPhase() {
        val phases = listOf(
            E2eeTransitionPhase.Starting,
            E2eeTransitionPhase.Staging("e2ee", E2eeTransitionProgress(10, 4, 0, 0, 6)),
            E2eeTransitionPhase.Committing,
            E2eeTransitionPhase.Paused(dev.shinsou.kmp.sync.v3.e2ee.E2eePauseReason.Network),
        )
        phases.forEach { assertEquals(TransitionBanner.Own, transitionBanner(it, own, hasPending = true), "$it") }
    }

    @Test
    fun anUnfinishedTransitionOfAnEarlierRunOffersToResumeOnlyWithItsKey() {
        assertEquals(TransitionBanner.Unattended(own, canResume = true), transitionBanner(E2eeTransitionPhase.Idle, own, hasPending = true))
        // The server still lists it as this device's but the key is gone: it can only be cancelled.
        assertEquals(TransitionBanner.Unattended(own, canResume = false), transitionBanner(E2eeTransitionPhase.Idle, own, hasPending = false))
    }

    @Test
    fun progressIsTheShareOfSourceRecordsThatAreDone() {
        assertNull(progressFraction(null))
        assertNull(progressFraction(E2eeTransitionProgress(0, 0, 0, 0, 0)))
        assertEquals(0.4f, progressFraction(E2eeTransitionProgress(10, 4, 0, 0, 6)))
        assertEquals(1f, progressFraction(E2eeTransitionProgress(10, 8, 2, 0, 0)))
    }

    @Test
    fun theDecisionCountsSeparateWholeRecordsFromFieldsAndReasons() {
        val report = E2eeRejectionReport(
            listOf(
                E2eeRejectedItem("library", "a", E2eeRejectionReason.TooLarge),
                E2eeRejectedItem("unit", "b", E2eeRejectionReason.Undecryptable, fields = listOf("x", "y")),
                E2eeRejectedItem("unit", "c", E2eeRejectionReason.Undecryptable),
            ),
        )
        assertEquals(RejectionCounts(records = 2, fields = 2, undecryptable = 2, tooLarge = 1, other = 0), rejectionCounts(report))
        assertEquals("· unit b… (x, y)", itemLabel(report.items[1]))
    }

    @Test
    fun aHandoffIsPolledUntilItEndsAndEveryEndButUnlockingSaysWhatHappened() {
        val running = listOf(E2eeHandoffStatus.Waiting, E2eeHandoffStatus.Compare("123456"), E2eeHandoffStatus.Confirmed("123456"))
        running.forEach { assertTrue(!it.ended() && handoffEndText(it) == null, it.toString()) }
        val told = listOf(E2eeHandoffStatus.Delivered, E2eeHandoffStatus.Expired, E2eeHandoffStatus.Cancelled) +
            E2eeHandoffAbort.entries.map { E2eeHandoffStatus.Aborted(it) }
        told.forEach { assertTrue(it.ended() && handoffEndText(it) != null, it.toString()) }
        assertEquals(told.size, told.map(::handoffEndText).toSet().size)
        assertTrue(E2eeHandoffStatus.Unlocked.ended())
    }
}
