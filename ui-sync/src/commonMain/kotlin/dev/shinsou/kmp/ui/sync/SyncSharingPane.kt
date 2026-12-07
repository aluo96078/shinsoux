package dev.shinsou.kmp.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.sync.v3.SyncRelation
import dev.shinsou.kmp.sync.v3.SyncSharing
import dev.shinsou.kmp.sync.v3.WireShare
import dev.shinsou.kmp.sync.v3.WireUserSummary
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import dev.shinsou.kmp.ui.sync.e2ee.DisclosureDialog
import dev.shinsou.kmp.ui.sync.e2ee.rememberDisclosureGate
import dev.shinsou.kmp.ui.sync.e2ee.rememberSocialDisabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SharingTab { Received, Sent, People }

private const val SHARE_MESSAGE_MAX = 500
private const val USERNAME_QUERY_MAX = 33
private const val SEARCH_DEBOUNCE_MILLIS = 350L

/** More → Sync → Sharing: received and sent shares, and the people this account follows or blocks. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharingSection(sync: SyncSharing, copyText: (label: String, text: String) -> Boolean) {
    val strings = LocalShinsouStrings.current
    var tab by remember { mutableStateOf(SharingTab.Received) }
    var pending by remember { mutableIntStateOf(0) }
    var pendingTick by remember { mutableIntStateOf(0) }
    val socialDisabled = rememberSocialDisabled(sync)

    LaunchedEffect(pendingTick, socialDisabled) { if (!socialDisabled) sync.pendingShares().onSuccess { pending = it } }

    if (socialDisabled) {
        // 盲化加密帳號在 social=disabled 的實例上不能用分享（ADR-0015 §5.7）。
        SyncCard {
            Text(strings.text(StringKey.SHARING), style = MaterialTheme.typography.titleMedium)
            Text(
                strings.text(StringKey.E2EE_SOCIAL_DISABLED_NOTICE),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    SyncCard {
        Text(strings.text(StringKey.SHARING), style = MaterialTheme.typography.titleMedium)
        Text(
            strings.text(StringKey.RECOMMEND_A_TITLE_FROM_YOUR_LIBRARY_TO),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = tab == SharingTab.Received,
                onClick = { tab = SharingTab.Received },
                label = { Text(if (pending > 0) strings.text(StringKey.RECEIVED_X, pending) else strings.text(StringKey.RECEIVED)) },
            )
            FilterChip(selected = tab == SharingTab.Sent, onClick = { tab = SharingTab.Sent }, label = { Text(strings.text(StringKey.SENT)) })
            FilterChip(selected = tab == SharingTab.People, onClick = { tab = SharingTab.People }, label = { Text(strings.text(StringKey.PEOPLE)) })
        }
        when (tab) {
            SharingTab.Received -> ShareBox(sync, sent = false, copyText = copyText, onChanged = { pendingTick++ })
            SharingTab.Sent -> ShareBox(sync, sent = true, copyText = copyText, onChanged = { pendingTick++ })
            SharingTab.People -> PeoplePanel(sync, onChanged = { pendingTick++ })
        }
    }
}

// ---- shares -------------------------------------------------------------------------------------

@Composable
private fun ShareBox(sync: SyncSharing, sent: Boolean, copyText: (String, String) -> Boolean, onChanged: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    var shares by remember(sent) { mutableStateOf<List<WireShare>?>(null) }
    var total by remember(sent) { mutableIntStateOf(0) }
    var error by remember(sent) { mutableStateOf<String?>(null) }
    var notice by remember(sent) { mutableStateOf<String?>(null) }
    var busy by remember(sent) { mutableStateOf(false) }
    var reloadTick by remember(sent) { mutableIntStateOf(0) }
    var deleting by remember(sent) { mutableStateOf<WireShare?>(null) }

    LaunchedEffect(sent, reloadTick) {
        // Reload as many rows as were on screen, so an answer does not collapse the list.
        val want = (shares?.size ?: 0).coerceIn(SyncSharePageSize, SyncShareReloadMax)
        sync.listShares(sent, offset = 0, limit = want).fold(
            onSuccess = { shares = it.shares; total = it.total; error = null },
            onFailure = { error = it.userMessage(strings) },
        )
    }

    fun run(done: (WireShare?) -> String, action: suspend () -> Result<WireShare?>) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            action().fold(
                onSuccess = { notice = done(it); reloadTick++; onChanged() },
                onFailure = { error = it.userMessage(strings) },
            )
            busy = false
        }
    }

    ErrorText(error)
    notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
    val rows = shares
    when {
        rows == null && error == null -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        rows != null && rows.isEmpty() -> Text(
            if (sent) {
                strings.text(StringKey.YOU_HAVE_NOT_SHARED_ANYTHING_YET_OPEN)
            } else {
                strings.text(StringKey.NOTHING_HAS_BEEN_SHARED_WITH_YOU_YET)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        rows != null -> {
            rows.forEachIndexed { index, share ->
                if (index > 0) HorizontalDivider()
                ShareRow(
                    share = share,
                    sent = sent,
                    busy = busy,
                    copyText = copyText,
                    onAccept = {
                        run({ accepted -> acceptedNotice(strings, accepted ?: share) }) { sync.acceptShare(share.id) }
                    },
                    onDismiss = { run({ strings.text(StringKey.SHARE_DISMISSED) }) { sync.dismissShare(share.id) } },
                    onDelete = { deleting = share },
                )
            }
            if (rows.size < total) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            sync.listShares(sent, offset = rows.size).fold(
                                onSuccess = { page ->
                                    val known = rows.mapTo(HashSet()) { it.id }
                                    shares = rows + page.shares.filterNot { it.id in known }
                                    total = page.total
                                },
                                onFailure = { error = it.userMessage(strings) },
                            )
                            busy = false
                        }
                    },
                ) { Text(strings.text(StringKey.LOAD_MORE)) }
            }
        }
    }

    deleting?.let { share ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (sent) strings.text(StringKey.WITHDRAW_THIS_SHARE) else strings.text(StringKey.DELETE_THIS_SHARE)) },
            text = {
                Text(
                    if (sent) {
                        strings.text(StringKey.THE_RECIPIENT_WILL_NO_LONGER_SEE_IT)
                    } else {
                        strings.text(StringKey.IT_IS_REMOVED_FROM_YOUR_INBOX_YOUR)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = null
                        run({ if (sent) strings.text(StringKey.SHARE_WITHDRAWN) else strings.text(StringKey.SHARE_DELETED) }) {
                            sync.deleteShare(share.id).map { null }
                        }
                    },
                ) { Text(if (sent) strings.text(StringKey.WITHDRAW) else strings.delete) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(strings.cancel) } },
        )
    }
}

private fun acceptedNotice(strings: ShinsouStrings, share: WireShare): String {
    val source = share.work.sourceName?.takeIf { it.isNotBlank() }
    return if (source != null) {
        strings.text(StringKey.ADDED_X_TO_YOUR_LIBRARY_IT_APPEARS_2, share.work.title, source)
    } else {
        strings.text(StringKey.ADDED_X_TO_YOUR_LIBRARY_IT_APPEARS, share.work.title)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareRow(
    share: WireShare,
    sent: Boolean,
    busy: Boolean,
    copyText: (String, String) -> Boolean,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    val strings = LocalShinsouStrings.current
    var copied by remember(share.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(share.work.title, style = MaterialTheme.typography.bodyLarge)
        share.work.author?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val who = if (sent) strings.text(StringKey.TO_X, share.recipient.username) else strings.text(StringKey.FROM_X, share.sender.username)
        val status = when (share.status) {
            "accepted" -> strings.text(StringKey.ACCEPTED)
            "dismissed" -> strings.text(StringKey.DISMISSED)
            else -> strings.text(StringKey.WAITING_FOR_AN_ANSWER)
        }
        Text(
            listOfNotNull(who, formatTime(share.createdAt), status, strings.text(StringKey.IN_YOUR_LIBRARY).takeIf { share.inLibrary })
                .joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (share.message.isNotBlank()) Text("“" + share.message + "”", style = MaterialTheme.typography.bodyMedium)
        Text(
            strings.text(StringKey.SOURCE_X, share.work.sourceName?.takeIf { it.isNotBlank() } ?: strings.text(StringKey.UNKNOWN)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // The address comes from another account: it is shown and can be copied, never added for the user.
        val repository = share.work.repositoryUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        if (!sent && repository != null) {
            Text(
                strings.text(StringKey.REPOSITORY_NAMED_BY_THE_SENDER_ADD_IT, repository),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sent && share.status == "pending") {
                Button(enabled = !busy, onClick = onAccept) { Text(strings.text(StringKey.ADD_TO_LIBRARY)) }
                OutlinedButton(enabled = !busy, onClick = onDismiss) { Text(strings.text(StringKey.DISMISS)) }
            } else if (!sent && retryableAdd(share)) {
                // Dismissed, or accepted on the server while this device never wrote it (a lost answer, a closed screen): retryable.
                OutlinedButton(enabled = !busy, onClick = onAccept) { Text(strings.text(StringKey.ADD_TO_LIBRARY)) }
            }
            if (!sent && repository != null) {
                TextButton(onClick = { copied = copyText(strings.text(StringKey.REPOSITORY_ADDRESS), repository) }) {
                    Text(if (copied) strings.text(StringKey.COPIED) else strings.text(StringKey.COPY_REPOSITORY_ADDRESS))
                }
            }
            TextButton(enabled = !busy, onClick = onDelete) {
                Text(
                    if (sent) strings.text(StringKey.WITHDRAW) else strings.delete,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/** Dismissed, or accepted on the server while this device never wrote it (a lost answer, a closed screen): adding is retryable. */
private fun retryableAdd(share: WireShare): Boolean = share.status == "dismissed" || (share.status == "accepted" && !share.inLibrary)

// ---- people -------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeoplePanel(sync: SyncSharing, onChanged: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    var receiveFrom by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<WireUserSummary>?>(null) }
    var searched by remember { mutableStateOf("") }
    var relation by remember { mutableStateOf(SyncRelation.Following) }
    var list by remember { mutableStateOf<List<WireUserSummary>?>(null) }
    var listTotal by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var blocking by remember { mutableStateOf<WireUserSummary?>(null) }

    LaunchedEffect(Unit) {
        sync.receiveSharesFrom().fold(onSuccess = { receiveFrom = it }, onFailure = { error = it.userMessage(strings) })
    }
    LaunchedEffect(relation, reloadTick) {
        val want = (list?.size ?: 0).coerceIn(SyncSharePageSize, SyncShareReloadMax)
        sync.listRelation(relation, offset = 0, limit = want).fold(
            onSuccess = { list = it.users; listTotal = it.total },
            onFailure = { error = it.userMessage(strings) },
        )
    }

    suspend fun search(text: String) {
        val q = text.trim().removePrefix("@")
        if (q.isEmpty()) {
            results = null
            searched = ""
            return
        }
        sync.searchUsers(q).fold(
            onSuccess = { results = it; searched = q },
            onFailure = { error = it.userMessage(strings) },
        )
    }

    fun act(done: String, refreshPending: Boolean = false, action: suspend () -> Result<Unit>) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            action().fold(
                onSuccess = {
                    notice = done
                    reloadTick++
                    if (searched.isNotEmpty()) search(searched)
                    if (refreshPending) onChanged()
                },
                onFailure = { error = it.userMessage(strings) },
            )
            busy = false
        }
    }

    val userActions = UserActions(
        follow = { u -> act(strings.text(StringKey.YOU_NOW_FOLLOW_X, u.username)) { sync.setFollowing(u.id, true) } },
        unfollow = { u -> act(strings.text(StringKey.YOU_NO_LONGER_FOLLOW_X, u.username)) { sync.setFollowing(u.id, false) } },
        block = { u -> blocking = u },
        unblock = { u -> act(strings.text(StringKey.X_IS_NO_LONGER_BLOCKED, u.username)) { sync.setBlocked(u.id, false) } },
    )

    Text(strings.text(StringKey.WHO_CAN_SHARE_WITH_YOU), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            "everyone" to strings.text(StringKey.EVERYONE),
            "following" to strings.text(StringKey.PEOPLE_I_FOLLOW),
            "nobody" to strings.text(StringKey.NOBODY),
        ).forEach { (value, label) ->
            FilterChip(
                selected = receiveFrom == value,
                enabled = receiveFrom != null && !busy,
                onClick = {
                    if (receiveFrom != value) {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            sync.setReceiveSharesFrom(value).fold(
                                onSuccess = { receiveFrom = it; notice = strings.text(StringKey.SAVED) },
                                onFailure = { error = it.userMessage(strings) },
                            )
                            busy = false
                        }
                    }
                },
                label = { Text(label) },
            )
        }
    }
    ErrorText(error)
    notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }

    Text(strings.text(StringKey.FIND_PEOPLE), style = MaterialTheme.typography.titleSmall)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it.take(USERNAME_QUERY_MAX) },
            label = { Text(strings.text(StringKey.USERNAME_STARTS_WITH)) },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Button(
            enabled = !busy && query.isNotBlank(),
            onClick = {
                busy = true
                error = null
                scope.launch {
                    search(query)
                    busy = false
                }
            },
        ) { Text(strings.search) }
    }
    results?.let { found ->
        if (found.isEmpty()) {
            Text(
                strings.text(StringKey.NO_ACCOUNT_STARTS_WITH_X, searched),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        found.forEach { user -> UserRow(user, busy, userActions) }
    }

    HorizontalDivider()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            SyncRelation.Following to strings.text(StringKey.FOLLOWING),
            SyncRelation.Followers to strings.text(StringKey.FOLLOWERS),
            SyncRelation.Blocks to strings.text(StringKey.BLOCKED),
        ).forEach { (value, label) ->
            FilterChip(
                selected = relation == value,
                onClick = {
                    if (relation != value) {
                        list = null
                        relation = value
                    }
                },
                label = { Text(label) },
            )
        }
    }
    val rows = list
    when {
        rows == null -> if (error == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        rows.isEmpty() -> Text(
            when (relation) {
                SyncRelation.Following -> strings.text(StringKey.YOU_ARE_NOT_FOLLOWING_ANYONE)
                SyncRelation.Followers -> strings.text(StringKey.NOBODY_FOLLOWS_YOU_YET)
                SyncRelation.Blocks -> strings.text(StringKey.YOU_HAVE_NOT_BLOCKED_ANYONE)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        else -> {
            rows.forEach { user ->
                // The block list only says who is blocked; the other lists come with live flags.
                UserRow(if (relation == SyncRelation.Blocks) user.copy(blocked = true) else user, busy, userActions)
            }
            if (rows.size < listTotal) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        val requested = relation
                        scope.launch {
                            sync.listRelation(requested, offset = rows.size).fold(
                                onSuccess = { page ->
                                    // The tab may have changed while this page was loading.
                                    if (relation != requested || list !== rows) return@fold
                                    val known = rows.mapTo(HashSet()) { it.id }
                                    list = rows + page.users.filterNot { it.id in known }
                                    listTotal = page.total
                                },
                                onFailure = { error = it.userMessage(strings) },
                            )
                            busy = false
                        }
                    },
                ) { Text(strings.text(StringKey.LOAD_MORE)) }
            }
        }
    }

    blocking?.let { user ->
        AlertDialog(
            onDismissRequest = { blocking = null },
            title = { Text(strings.text(StringKey.BLOCK_X, user.username)) },
            text = {
                Text(strings.text(StringKey.THEY_CAN_NO_LONGER_SHARE_WITH_YOU))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        blocking = null
                        act(strings.text(StringKey.X_IS_BLOCKED, user.username), refreshPending = true) { sync.setBlocked(user.id, true) }
                    },
                ) { Text(strings.text(StringKey.BLOCK)) }
            },
            dismissButton = { TextButton(onClick = { blocking = null }) { Text(strings.cancel) } },
        )
    }
}

private class UserActions(
    val follow: (WireUserSummary) -> Unit,
    val unfollow: (WireUserSummary) -> Unit,
    val block: (WireUserSummary) -> Unit,
    val unblock: (WireUserSummary) -> Unit,
)

private fun userBadges(strings: ShinsouStrings, user: WireUserSummary): String = listOfNotNull(
    strings.text(StringKey.BLOCKED).takeIf { user.blocked },
    strings.text(StringKey.YOU_FOLLOW).takeIf { user.following },
    strings.text(StringKey.FOLLOWS_YOU).takeIf { user.followsYou },
    strings.text(StringKey.NOT_ACCEPTING_YOUR_SHARES).takeIf { !user.blocked && !user.canShare },
).joinToString(" · ")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserRow(user: WireUserSummary, busy: Boolean, actions: UserActions) {
    val strings = LocalShinsouStrings.current
    Column(Modifier.fillMaxWidth()) {
        Text("@" + user.username, style = MaterialTheme.typography.bodyLarge)
        val badges = userBadges(strings, user)
        if (badges.isNotEmpty()) {
            Text(badges, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (user.blocked) {
                TextButton(enabled = !busy, onClick = { actions.unblock(user) }) { Text(strings.text(StringKey.UNBLOCK)) }
            } else {
                if (user.following) {
                    TextButton(enabled = !busy, onClick = { actions.unfollow(user) }) { Text(strings.text(StringKey.UNFOLLOW)) }
                } else {
                    TextButton(enabled = !busy, onClick = { actions.follow(user) }) { Text(strings.text(StringKey.FOLLOW)) }
                }
                TextButton(enabled = !busy, onClick = { actions.block(user) }) {
                    Text(strings.text(StringKey.BLOCK), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

// ---- share a title ------------------------------------------------------------------------------

/** The recipients to choose from: a progress spinner while loading, an empty-state line, or radio rows. */
@Composable
private fun ShareCandidateList(
    shown: List<WireUserSummary>?,
    rows: List<WireUserSummary>,
    picked: WireUserSummary?,
    suggested: Boolean,
    query: String,
    busy: Boolean,
    onPick: (WireUserSummary) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
        when {
            shown == null -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            rows.isEmpty() -> Text(
                if (suggested) {
                    strings.text(StringKey.YOU_ARE_NOT_FOLLOWING_ANYONE_SEARCH_FOR)
                } else {
                    strings.text(StringKey.NO_ACCOUNT_STARTS_WITH_X, query.trim().removePrefix("@"))
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> rows.forEach { user ->
                val selectable = user.canShare && !user.blocked
                Row(
                    Modifier.fillMaxWidth().selectable(
                        selected = picked?.id == user.id,
                        enabled = selectable && !busy,
                        role = Role.RadioButton,
                        onClick = { onPick(user) },
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = picked?.id == user.id, onClick = null, enabled = selectable)
                    Column(Modifier.weight(1f)) {
                        Text("@" + user.username, style = MaterialTheme.typography.bodyLarge)
                        val badges = userBadges(strings, user)
                        if (badges.isNotEmpty()) {
                            Text(badges, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/** Picks a recipient for [workHash] among the accounts the user follows, or by username search. */
@Composable
public fun ShareWithUserDialog(sync: SyncSharing, workHash: String, title: String, onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var candidates by remember { mutableStateOf<List<WireUserSummary>?>(null) }
    var suggested by remember { mutableStateOf(true) }
    var picked by remember { mutableStateOf<WireUserSummary?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sentTo by remember { mutableStateOf<String?>(null) }
    val gate = rememberDisclosureGate(sync)
    val socialDisabled = rememberSocialDisabled(sync)

    // Searching is rate limited per account, so wait for a pause in typing.
    LaunchedEffect(query) {
        val q = query.trim().removePrefix("@")
        if (q.isNotEmpty()) delay(SEARCH_DEBOUNCE_MILLIS)
        val found = if (q.isEmpty()) {
            sync.listRelation(SyncRelation.Following, offset = 0, limit = SyncShareReloadMax).map { it.users }
        } else {
            sync.searchUsers(q)
        }
        found.fold(
            onSuccess = { candidates = it; suggested = q.isEmpty(); error = null },
            onFailure = { candidates = emptyList(); error = it.userMessage(strings) },
        )
    }

    if (socialDisabled) return SocialDisabledDialog(onDismiss)
    sentTo?.let { username ->
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(strings.text(StringKey.SHARE_WITH_A_USER)) },
            text = { Text(strings.text(StringKey.SHARED_X_WITH_X, title, username)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(strings.text(StringKey.SHARE_WITH_A_USER)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.text(StringKey.RECOMMEND_X_TO_ANOTHER_ACCOUNT_ON_YOUR, title), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(USERNAME_QUERY_MAX) },
                    label = { Text(strings.text(StringKey.USERNAME_STARTS_WITH)) },
                    supportingText = { Text(strings.text(StringKey.LEAVE_EMPTY_TO_CHOOSE_AMONG_THE_PEOPLE)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val shown = candidates
                val rows = when {
                    shown == null -> emptyList()
                    picked != null && shown.none { it.id == picked?.id } -> listOfNotNull(picked) + shown
                    else -> shown
                }
                ShareCandidateList(
                    shown = shown,
                    rows = rows,
                    picked = picked,
                    suggested = suggested,
                    query = query,
                    busy = busy,
                    onPick = { picked = it },
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it.take(SHARE_MESSAGE_MAX) },
                    label = { Text(strings.text(StringKey.MESSAGE_OPTIONAL)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                ErrorText(error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && picked != null,
                onClick = {
                    val to = picked ?: return@TextButton
                    busy = true
                    error = null
                    scope.launch {
                        gate.run(title) { confirm, stamp -> sync.shareWork(workHash, to.id, message, confirm, stamp) }.fold(
                            onSuccess = { sentTo = to.username },
                            onFailure = { error = it.userMessage(strings) },
                        )
                        busy = false
                    }
                },
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(strings.text(StringKey.SEND))
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
    DisclosureDialog(gate)
}

/** 盲化加密帳號在 `social=disabled` 的實例上不能分享（ADR-0015 §5.7）。 */
@Composable
private fun SocialDisabledDialog(onDismiss: () -> Unit) {
    val strings = LocalShinsouStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.text(StringKey.SHARE_WITH_A_USER)) },
        text = { Text(strings.text(StringKey.E2EE_SOCIAL_DISABLED_NOTICE)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
}

private const val SyncSharePageSize = 20
private const val SyncShareReloadMax = 100
