package dev.shinsou.kmp.ui.sync.e2ee

import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffAbort
import dev.shinsou.kmp.sync.v3.e2ee.E2eeHandoffStatus
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.sync.v3.SyncUiState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeMode
import dev.shinsou.kmp.sync.v3.e2ee.E2eePolicy
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReason
import dev.shinsou.kmp.sync.v3.e2ee.E2eeRejectionReport
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionInfo
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionPhase
import dev.shinsou.kmp.sync.v3.e2ee.E2eeTransitionProgress
import dev.shinsou.kmp.sync.v3.e2ee.E2eeState
import dev.shinsou.kmp.sync.v3.e2ee.E2eeUnlockMethod
import dev.shinsou.kmp.sync.v3.e2ee.E2eeWrapInfo
import dev.shinsou.kmp.sync.v3.e2ee.ReauthRequiredException
import kotlin.random.Random

// 端對端加密 UI 的狀態對應：不含任何 Compose，方便單元測試（ADR-0015 §5.6、§6.6）。

/** 「端對端加密」卡片目前該顯示的內容，由引擎狀態與實例政策推得。 */
internal sealed interface E2eeCardModel {
    /** 沒有加密。[canEnable] 為 false 代表實例政策關閉了 E2EE（只說明，不給按鈕）。 */
    data class Off(val canEnable: Boolean, val modes: E2eeEnableOptions) : E2eeCardModel

    /** 實例要求加密但帳號尚未設定：同步暫停。 */
    data class SetupRequired(val modes: E2eeEnableOptions) : E2eeCardModel

    data class Locked(val epoch: Long, val mode: E2eeMode, val unlocks: LockedUnlocks) : E2eeCardModel

    data class Unlocked(
        val epoch: Long,
        val mode: E2eeMode,
        /** 實例要求加密時不能關閉。 */
        val canDisable: Boolean,
        /** 政策允許、且和目前不同的加密等級；空代表不能切換。 */
        val switchTargets: List<E2eeMode>,
    ) : E2eeCardModel

    /** 還沒向伺服器確認過（或讀不到、不認得）帳號的加密狀態：同步暫停。 */
    data object Unknown : E2eeCardModel

    data class Unsupported(val reason: String) : E2eeCardModel

    /** 伺服器回報的加密比這台裝置確認過的弱：同步暫停，接受要二次確認。[seen] 是使用者看到、要確認的那個狀態。 */
    data class DowngradeSuspected(val seen: E2eeState.DowngradeSuspected) : E2eeCardModel
}

/** 鎖定時可以給使用者的解鎖選項。 */
internal data class LockedUnlocks(val passphrase: Boolean, val passkey: Boolean)

/** 啟用精靈的加密等級選項。 */
internal data class E2eeEnableOptions(
    val modes: List<E2eeMode>,
    val default: E2eeMode?,
) {
    /** 政策只留一種時，不讓使用者選，只告知。 */
    val forced: Boolean get() = modes.size == 1
}

/** [policy] 為 null（尚未讀到）時視為預設政策：兩種等級都可選。 */
internal fun enableOptions(policy: E2eePolicy?, exclude: E2eeMode? = null): E2eeEnableOptions {
    val allowed = (policy ?: E2eePolicy()).allowedModes
    val modes = E2eeMode.entries.filter { it in allowed && it != exclude }
    // 預設且建議盲化：它保護作品身分。
    val default = if (E2eeMode.Blinded in modes) E2eeMode.Blinded else modes.firstOrNull()
    return E2eeEnableOptions(modes, default)
}

/** 「直接啟用加密」的選項：只有 [allowed]（管理器已濾掉政策不允許與比沿用等級低的）。 */
internal fun encryptedStartOptions(allowed: Set<E2eeMode>): E2eeEnableOptions =
    enableOptions(null).let { all ->
        val modes = all.modes.filter { it in allowed }
        E2eeEnableOptions(modes, all.default?.takeIf { it in modes } ?: modes.firstOrNull())
    }

/** [passkeyAvailable]：App 提供了 Passkey 解鎖（K2 的 hook）。 */
internal fun cardModel(state: E2eeState, policy: E2eePolicy?, passkeyAvailable: Boolean): E2eeCardModel = when (state) {
    E2eeState.Off -> E2eeCardModel.Off(
        canEnable = policy?.mode != E2eePolicy.PolicyMode.Disabled,
        modes = enableOptions(policy),
    )
    E2eeState.SetupRequired -> E2eeCardModel.SetupRequired(enableOptions(policy))
    is E2eeState.Locked -> E2eeCardModel.Locked(
        epoch = state.epoch,
        mode = state.mode,
        unlocks = LockedUnlocks(
            passphrase = E2eeUnlockMethod.Passphrase in state.availableUnlocks,
            // 沒有 PRF wrap、或這個版本還不能用 Passkey 時，不顯示按鈕。
            passkey = passkeyAvailable && E2eeUnlockMethod.Prf in state.availableUnlocks,
        ),
    )
    is E2eeState.Unlocked -> E2eeCardModel.Unlocked(
        epoch = state.epoch,
        mode = state.mode,
        canDisable = policy?.mode != E2eePolicy.PolicyMode.Required,
        switchTargets = enableOptions(policy, exclude = state.mode).modes,
    )
    E2eeState.Unknown -> E2eeCardModel.Unknown
    is E2eeState.Unsupported -> E2eeCardModel.Unsupported(state.reason)
    is E2eeState.DowngradeSuspected -> E2eeCardModel.DowngradeSuspected(state)
}

// ---- 轉換（暫存提交，ADR-0015 §11） ----

/** 卡片上方的轉換提示：這台裝置的轉換在跑或停住、另一台裝置發起的、或這台上次沒做完的。 */
internal sealed interface TransitionBanner {
    /** 另一台裝置正在切換加密：同步照常，任何裝置都能中止它（D8）。 */
    data class Foreign(val info: E2eeTransitionInfo) : TransitionBanner

    /** 這台裝置的轉換有階段可以畫（進度、需要決定、暫停、結果）。 */
    data object Own : TransitionBanner

    /** 這台裝置發起的轉換沒做完，但這個行程還沒有接手（重新啟動之後）：可以繼續或放棄。[canResume] 為 false 代表本機沒有它的金鑰了。 */
    data class Unattended(val info: E2eeTransitionInfo?, val canResume: Boolean) : TransitionBanner
}

internal fun transitionBanner(phase: E2eeTransitionPhase, active: E2eeTransitionInfo?, hasPending: Boolean): TransitionBanner? = when {
    phase != E2eeTransitionPhase.Idle -> TransitionBanner.Own
    hasPending || active?.own == true -> TransitionBanner.Unattended(active, canResume = hasPending)
    active != null -> TransitionBanner.Foreign(active)
    else -> null
}

/** 進度條的比例（0 到 1）；還沒有伺服器回報的數字或沒有來源紀錄時為 null（不確定的進度）。 */
internal fun progressFraction(progress: E2eeTransitionProgress?): Float? {
    if (progress == null || progress.sourceRecords <= 0) return null
    return progress.done.toFloat() / progress.sourceRecords
}

/** NeedsDecision 對話框每個原因的筆數：整筆省略的紀錄與只省略欄位的紀錄都算一項。 */
internal data class RejectionCounts(val records: Int, val fields: Int, val undecryptable: Int, val tooLarge: Int, val other: Int)

internal fun rejectionCounts(report: E2eeRejectionReport): RejectionCounts = RejectionCounts(
    records = report.records,
    fields = report.fields,
    undecryptable = report.count(E2eeRejectionReason.Undecryptable),
    tooLarge = report.count(E2eeRejectionReason.TooLarge),
    other = report.count(E2eeRejectionReason.Rejected),
)

/** 精靈要做的事：三者都是「換到新 epoch」，差別在於能選什麼、要警告什麼。 */
internal enum class WizardPurpose { Enable, Rotate, SwitchMode }

internal enum class WizardStep { Configure, Recovery, Drill, Transition, Done }

/** 這個狀態下同步是暫停的（Locked、SetupRequired、Unsupported、Unknown、DowngradeSuspected 都不會送出或套用資料）。 */
internal fun isSyncPaused(state: E2eeState): Boolean =
    state is E2eeState.Locked || state == E2eeState.SetupRequired || state is E2eeState.Unsupported || state == E2eeState.Unknown ||
        state is E2eeState.DowngradeSuspected

/**
 * 盲化帳號在 `social=disabled` 的實例上不能分享或評論（ADR §5.7）：UI 據此隱藏。
 * 狀態或政策還不明時不隱藏，真正的拒絕由伺服器與引擎的 `e2ee_social_disabled` 負責。
 */
internal fun socialDisabled(state: E2eeState, policy: E2eePolicy?): Boolean {
    val blinded = when (state) {
        is E2eeState.Unlocked -> state.mode == E2eeMode.Blinded
        is E2eeState.Locked -> state.mode == E2eeMode.Blinded
        is E2eeState.DowngradeSuspected -> state.recorded == E2eeMode.Blinded
        else -> false
    }
    return blinded && policy?.social == E2eePolicy.SocialPolicy.Disabled
}

/** 同步狀態裡要警告的解不開的資料；兩者皆為 0 時為 null。 */
internal data class UndecryptableWarning(val fields: Int, val records: Int)

internal fun undecryptableWarning(state: SyncUiState): UndecryptableWarning? =
    if (state.undecryptableFieldCount > 0 || state.undecryptableRecordCount > 0) {
        UndecryptableWarning(state.undecryptableFieldCount, state.undecryptableRecordCount)
    } else {
        null
    }

// ---- 復原金鑰 ------------------------------------------------------------------------------------

/** `XXXXX-XXXXX-…` 切成一組一組的字串。 */
internal fun recoveryKeyGroups(key: String): List<String> = key.split('-').filter { it.isNotEmpty() }

/** 抽驗要使用者重新輸入的組別（不重複、由小到大）；組數不足兩組時全部都驗。 */
internal fun drillIndexes(groupCount: Int, random: Random = Random.Default): List<Int> =
    (0 until groupCount).shuffled(random).take(DRILL_GROUPS).sorted()

/** 與復原金鑰解析相同的寬容寫法：不分大小寫、忽略空白與連字號，O 視為 0，I、L 視為 1。 */
internal fun normalizeGroup(text: String): String = buildString {
    for (c in text) {
        if (c.isWhitespace() || c == '-') continue
        append(
            when (val upper = c.uppercaseChar()) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> upper
            },
        )
    }
}

/** [answers] 依 [indexes] 的順序，逐組與 [groups] 比對。 */
internal fun drillPasses(groups: List<String>, indexes: List<Int>, answers: List<String>): Boolean =
    indexes.size == answers.size &&
        indexes.indices.all { i -> groups.getOrNull(indexes[i])?.let(::normalizeGroup) == normalizeGroup(answers[i]) }

private const val DRILL_GROUPS = 2

// ---- 密語 ----------------------------------------------------------------------------------------

internal enum class PassphraseStrength { Weak, Fair, Strong }

internal const val PASSPHRASE_MIN_LENGTH = 8

/** 只是提示，不是門檻（門檻是 [PASSPHRASE_MIN_LENGTH]）：長度與字元種類的粗略估計。 */
internal fun passphraseStrength(passphrase: String): PassphraseStrength {
    val classes = listOf<(Char) -> Boolean>(
        { it.isLowerCase() },
        { it.isUpperCase() },
        { it.isDigit() },
        { !it.isLetterOrDigit() },
    ).count { test -> passphrase.any(test) }
    return when {
        passphrase.length < PASSPHRASE_MIN_LENGTH -> PassphraseStrength.Weak
        passphrase.length >= STRONG_LENGTH || (passphrase.length >= GOOD_LENGTH && classes >= 3) -> PassphraseStrength.Strong
        classes >= 2 -> PassphraseStrength.Fair
        else -> PassphraseStrength.Weak
    }
}

private const val GOOD_LENGTH = 12
private const val STRONG_LENGTH = 16

internal enum class PassphraseIssue { TooShort, Mismatch }

/** 選填：空字串代表不設密語。有填時要夠長、兩次輸入要一致。 */
internal fun passphraseIssue(passphrase: String, confirm: String): PassphraseIssue? = when {
    passphrase.isEmpty() -> null
    passphrase.length < PASSPHRASE_MIN_LENGTH -> PassphraseIssue.TooShort
    passphrase != confirm -> PassphraseIssue.Mismatch
    else -> null
}

// ---- keyring 的 wrap -----------------------------------------------------------------------------

internal enum class WrapKind { Recovery, Passphrase, Passkey, Other }

internal fun wrapKind(info: E2eeWrapInfo): WrapKind = when (info.type) {
    "recovery" -> WrapKind.Recovery
    "passphrase" -> WrapKind.Passphrase
    "prf" -> WrapKind.Passkey
    else -> WrapKind.Other
}

/** 依解鎖方式排序：復原金鑰、密語、Passkey。 */
internal fun sortedWraps(wraps: List<E2eeWrapInfo>): List<E2eeWrapInfo> = wraps.sortedBy { wrapKind(it).ordinal }

internal fun hasWrap(wraps: List<E2eeWrapInfo>, kind: WrapKind): Boolean = wraps.any { wrapKind(it) == kind }

/** 兩台裝置要比對的 6 位數，中間留空格好念：`123 456`。 */
internal fun formatSas(sas: String): String = sas.chunked(SAS_GROUP).joinToString(" ")

private const val SAS_GROUP = 3

// ---- 近期驗證 ------------------------------------------------------------------------------------

/**
 * 執行 [operation]；伺服器要求近期驗證（`reauth_required`）時，呼叫 [reauthenticate] 取得驗證後重試一次。
 * [reauthenticate] 回傳 false（使用者取消，或驗證失敗）就把原本的例外丟出去。
 */
internal suspend fun <T> retryAfterReauth(reauthenticate: suspend () -> Boolean, operation: suspend () -> T): T = try {
    operation()
} catch (required: ReauthRequiredException) {
    if (reauthenticate()) operation() else throw required
}

/** 裝置轉移是否已經結束（之後不再輪詢）。 */
internal fun E2eeHandoffStatus.ended(): Boolean =
    this !is E2eeHandoffStatus.Waiting && this !is E2eeHandoffStatus.Compare && this !is E2eeHandoffStatus.Confirmed

/** 結束畫面的說明；還沒結束時為 null。解鎖成功時對話框會直接關掉。 */
internal fun handoffEndText(status: E2eeHandoffStatus): StringKey? = when (status) {
    E2eeHandoffStatus.Delivered -> StringKey.E2EE_APPROVED
    E2eeHandoffStatus.Expired -> StringKey.E2EE_HANDOFF_EXPIRED
    E2eeHandoffStatus.Cancelled -> StringKey.E2EE_HANDOFF_CANCELLED
    is E2eeHandoffStatus.Aborted -> when (status.reason) {
        E2eeHandoffAbort.Mismatch -> StringKey.E2EE_HANDOFF_ABORTED
        E2eeHandoffAbort.AccountChanged -> StringKey.E2EE_HANDOFF_ACCOUNT_CHANGED
    }
    E2eeHandoffStatus.Waiting, is E2eeHandoffStatus.Compare, is E2eeHandoffStatus.Confirmed, E2eeHandoffStatus.Unlocked -> null
}
