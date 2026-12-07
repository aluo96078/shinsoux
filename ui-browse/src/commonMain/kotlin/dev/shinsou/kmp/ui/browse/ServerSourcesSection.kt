package dev.shinsou.kmp.ui.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.concurrent.runCatchingCancellable
import dev.shinsou.kmp.plugin.contracts.NewServerSource
import dev.shinsou.kmp.plugin.contracts.ServerSourceSummary
import dev.shinsou.kmp.plugin.contracts.ServerSources
import dev.shinsou.kmp.plugin.server.ServerAuthMode
import dev.shinsou.kmp.plugin.server.ServerCertificate
import dev.shinsou.kmp.plugin.server.ServerHttpException
import dev.shinsou.kmp.plugin.server.ServerKind
import dev.shinsou.kmp.plugin.server.ServerProbeRequest
import dev.shinsou.kmp.plugin.server.ServerProbeResult
import dev.shinsou.kmp.plugin.server.ServerSecret
import dev.shinsou.kmp.plugin.server.ServerSignInCertificateException
import dev.shinsou.kmp.plugin.server.ServerSignInStaleException
import dev.shinsou.kmp.plugin.server.ServerSignInUnverifiableException
import dev.shinsou.kmp.plugin.server.ServerSourceStore
import dev.shinsou.kmp.plugin.server.ServerUrlCredentials
import dev.shinsou.kmp.plugin.server.signInModes
import dev.shinsou.kmp.ui.core.dismissKeyboardOnMobileBlankTap
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * ADR-0014 §9: the self-hosted servers above the repositories. A server is added by testing the
 * connection first; only a successful test (with any untrusted certificate confirmed by its
 * fingerprint) can be saved.
 */
@Composable
internal fun ServerSourcesSection(servers: ServerSources, enabled: Boolean) {
    val strings = LocalShinsouStrings.current
    val list by servers.serverSources.collectAsState()
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf<ServerSourceSummary?>(null) }
    var moving by remember { mutableStateOf<ServerSourceSummary?>(null) }
    // Each opening its own: an action confirmed in one never closes another, the same row's included.
    var removing by remember { mutableStateOf<Opened?>(null) }
    var trusting by remember { mutableStateOf<Opened?>(null) }
    // The server whose last setting change failed: the row shows the stored setting again, with why.
    var settingFailed by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(strings.text(StringKey.SERVERS), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(enabled = enabled, onClick = { adding = true }) {
                Icon(Icons.Outlined.Add, strings.text(StringKey.ADD_SERVER))
            }
        }
        UnreadableServers(servers, enabled, scope)
        list.forEach { server ->
            ServerRow(
                server = server,
                enabled = enabled,
                onSignIn = { signingIn = server },
                onChangeAddress = { moving = server },
                onTrust = { trusting = Opened(server) },
                onRemove = { removing = Opened(server) },
                // Only the setting changed: another one changed just before is never written back.
                onUpdate = { isEnabled, groupSeries ->
                    settingFailed = null
                    scope.launch {
                        runCatchingCancellable { servers.updateServer(server.instanceId, enabled = isEnabled, groupSeries = groupSeries) }
                            .onFailure { settingFailed = server.instanceId }
                    }
                },
            )
            ActionFailedNote(settingFailed == server.instanceId, strings.text(StringKey.THE_SERVER_SETTING_WAS_NOT_CHANGED))
        }
    }
    if (adding) {
        AddServerDialog(servers = servers, onDismiss = { adding = false })
    }
    moving?.let { server ->
        // One dialog per server opened: another row's never shows this one's fields.
        key(server.instanceId) {
            AddServerDialog(servers = servers, editing = server, onDismiss = { moving = null })
        }
    }
    signingIn?.let { server ->
        SignInServerDialog(
            server = server,
            onDismiss = { signingIn = null },
            // Closed only once the server confirmed the new credentials; a failure keeps it open.
            // The host checks the server it stores is still the one shown, with the consent given for it.
            onSave = { secret, allowCleartext ->
                runCatchingCancellable { servers.signInServer(server, secret, allowCleartext) }
                    .onSuccess { signingIn = null }
                    .exceptionOrNull()
                    ?.let(::signInFailure)
            },
        )
    }
    trusting?.let { opened ->
        val server = opened.server
        // The certificate the user was shown when they chose to trust it.
        val certificate = server.rejectedCertificate ?: return@let
        key(opened) {
            ServerActionDialog(
                title = strings.text(StringKey.UNTRUSTED_CERTIFICATE),
                confirm = strings.text(StringKey.TRUST_THIS_CERTIFICATE),
                failedMessage = strings.text(StringKey.FAILED),
                cancel = strings.cancel,
                scope = scope,
                action = { servers.trustServerCertificate(server, certificate.sha256) },
                isCurrent = { trusting === opened },
                onClose = { trusting = null },
            ) {
                Text(strings.text(StringKey.CHECK_THIS_FINGERPRINT_ON_THE_SERVER), style = MaterialTheme.typography.bodySmall)
                CertificateDetails(certificate, strings)
            }
        }
    }
    removing?.let { opened ->
        val server = opened.server
        key(opened) {
            ServerActionDialog(
                title = strings.text(StringKey.REMOVE_SERVER_X, server.displayName),
                confirm = strings.text(StringKey.REMOVE),
                failedMessage = strings.text(StringKey.THE_SERVER_COULD_NOT_BE_REMOVED),
                cancel = strings.cancel,
                scope = scope,
                action = { servers.removeServer(server.instanceId) },
                isCurrent = { removing === opened },
                onClose = { removing = null },
            ) {
                Text(strings.text(StringKey.REMOVING_A_SERVER_DELETES_ITS_CREDENTIALS))
            }
        }
    }
}

/**
 * A confirmation that runs [action] on the section's [scope] (closing the dialog never cancels a
 * change half made): closed once it succeeds, kept open with [failedMessage] when it fails. Its
 * outcome belongs to this dialog only ([isCurrent]): one opened meanwhile is left as it is, and
 * it is not confirmed twice while it runs.
 */
@Suppress("LongParameterList") // the dialog's texts, its action and where its outcome goes
@Composable
private fun ServerActionDialog(
    title: String,
    confirm: String,
    failedMessage: String,
    cancel: String,
    scope: CoroutineScope,
    action: suspend () -> Unit,
    isCurrent: () -> Boolean,
    onClose: () -> Unit,
    body: @Composable () -> Unit,
) {
    var failed by remember { mutableStateOf(false) }
    var acting by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                body()
                ActionFailedNote(failed, failedMessage)
            }
        },
        confirmButton = {
            TextButton(enabled = !acting, onClick = {
                // Checked here too: a second click can arrive before the button is drawn disabled.
                if (acting) return@TextButton
                acting = true
                scope.launch {
                    val didFail = runCatchingCancellable { action() }.isFailure
                    if (isCurrent()) {
                        if (didFail) failed = true else onClose()
                        acting = false
                    }
                }
            }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(cancel) } },
    )
}

/**
 * Saved servers this device cannot read: they stay hidden and kept until the user confirms their
 * removal; readable servers are left as they are.
 */
@Composable
private fun UnreadableServers(servers: ServerSources, enabled: Boolean, scope: CoroutineScope) {
    val strings = LocalShinsouStrings.current
    val unreadable by servers.unreadableServers.collectAsState()
    // The unreadable servers the dialog shows: only those are removed once confirmed.
    var clearingUnreadable by remember { mutableStateOf<Shown?>(null) }
    clearingUnreadable?.let { opened ->
        key(opened) {
            ServerActionDialog(
                title = strings.text(StringKey.REMOVE_UNREADABLE_SERVERS),
                confirm = strings.text(StringKey.REMOVE),
                failedMessage = strings.text(StringKey.UNREADABLE_SERVERS_COULD_NOT_BE_REMOVED),
                cancel = strings.cancel,
                scope = scope,
                action = { servers.clearUnreadableServers(opened.unreadable) },
                isCurrent = { clearingUnreadable === opened },
                onClose = { clearingUnreadable = null },
            ) {
                Text(strings.text(StringKey.REMOVING_UNREADABLE_SERVERS_DELETES_THEM))
            }
        }
    }
    if (unreadable.isEmpty()) return
    val onClear = { clearingUnreadable = Shown(unreadable) }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp)) {
            Text(
                strings.text(StringKey.SAVED_SERVERS_CANNOT_BE_READ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(enabled = enabled, onClick = onClear) { Text(strings.text(StringKey.REMOVE_UNREADABLE_SERVERS)) }
        }
    }
}

/** One opening of the unreadable-servers dialog, with what it shows: compared by identity. */
private class Shown(val unreadable: List<ServerSourceStore.UnreadableServer>)

/** One opening of a dialog for [server]: compared by identity, never equal to another opening. */
private class Opened(val server: ServerSourceSummary)

/** A server action that failed (storage refused it), shown in its dialog until the next try. */
@Composable
private fun ActionFailedNote(visible: Boolean, message: String) {
    if (visible) Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ServerRow(
    server: ServerSourceSummary,
    enabled: Boolean,
    onSignIn: () -> Unit,
    onChangeAddress: () -> Unit,
    onTrust: () -> Unit,
    onRemove: () -> Unit,
    onUpdate: (enabled: Boolean?, groupSeries: Boolean?) -> Unit,
) {
    val strings = LocalShinsouStrings.current
    var menu by remember(server.instanceId) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(server.displayName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${kindLabel(server.kind)} · ${server.baseUrl}${server.catalogPath.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val notice = when {
                    server.rejectedCertificate != null -> strings.text(StringKey.THE_SERVER_CERTIFICATE_CHANGED)
                    server.needsSignIn -> strings.text(StringKey.THE_SERVER_NEEDS_YOU_TO_SIGN_IN)
                    server.enabled && !server.active -> strings.text(StringKey.READING_FROM_THIS_SERVER_ARRIVES_LATER)
                    server.insecure -> strings.text(StringKey.THIS_CONNECTION_IS_NOT_ENCRYPTED)
                    else -> null
                }
                notice?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }
            }
            Checkbox(checked = server.enabled, enabled = enabled, onCheckedChange = { onUpdate(it, null) })
            Box {
                IconButton(enabled = enabled, onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, null) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (server.rejectedCertificate != null) {
                        DropdownMenuItem(text = { Text(strings.text(StringKey.TRUST_THIS_CERTIFICATE)) }, onClick = { menu = false; onTrust() })
                    }
                    // Every enabled server: one added while it was public may ask for a sign-in later.
                    // A disabled one makes no connection, so nothing it would refuse could be confirmed.
                    if (server.enabled) {
                        val label = if (server.authMode != ServerAuthMode.NONE) StringKey.SIGN_IN_AGAIN else StringKey.SIGN_IN
                        DropdownMenuItem(text = { Text(strings.text(label)) }, onClick = { menu = false; onSignIn() })
                    }
                    // The same server (its titles stay in the library) at another address: an IP or HTTPS one, say.
                    DropdownMenuItem(text = { Text(strings.text(StringKey.CHANGE_SERVER_ADDRESS)) }, onClick = { menu = false; onChangeAddress() })
                    if (server.kind == ServerKind.OPDS) {
                        DropdownMenuItem(
                            text = { Text(strings.text(StringKey.MERGE_THE_BOOKS_OF_A_SERIES)) },
                            leadingIcon = { Checkbox(checked = server.groupSeries, onCheckedChange = null) },
                            onClick = { menu = false; onUpdate(null, !server.groupSeries) },
                        )
                    }
                    DropdownMenuItem(text = { Text(strings.text(StringKey.REMOVE)) }, onClick = { menu = false; onRemove() })
                }
            }
        }
    }
}

private enum class AuthChoice(val key: StringKey) {
    NONE(StringKey.NO_SIGN_IN),
    BASIC(StringKey.USER_NAME_AND_PASSWORD),
    API_KEY(StringKey.API_KEY),
}

/**
 * Consent to send a password in clear text (ADR-0014 §5.1). It holds for the fields as they were
 * when it was given: any edit to the address or the credentials withdraws it, even one that puts
 * the old value back, so the user always agrees to what is about to be sent.
 */
internal class CleartextConsent {
    var given: Boolean by mutableStateOf(false)
        private set

    fun set(checked: Boolean) {
        given = checked
    }

    fun edited() {
        given = false
    }
}

/** The credential fields; returns the secret the fields describe, or null for no sign-in. [onEdit] hears every change. */
private class CredentialFields(private val onEdit: () -> Unit = {}) {
    private var chosen by mutableStateOf(AuthChoice.NONE)
    private var name by mutableStateOf("")
    private var pass by mutableStateOf("")
    private var key by mutableStateOf("")

    var choice: AuthChoice
        get() = chosen
        set(value) = edit(chosen != value) { chosen = value }
    var username: String
        get() = name
        set(value) = edit(name != value) { name = value }
    var password: String
        get() = pass
        set(value) = edit(pass != value) { pass = value }
    var apiKey: String
        get() = key
        set(value) = edit(key != value) { key = value }

    private fun edit(changed: Boolean, apply: () -> Unit) {
        apply()
        if (changed) onEdit()
    }

    fun secret(): ServerSecret? = when (choice) {
        AuthChoice.NONE -> null
        AuthChoice.BASIC -> ServerSecret.Basic(username.trim(), password)
            .takeIf { username.isNotBlank() && password.isNotEmpty() && it.usernameFitsBasic }
        AuthChoice.API_KEY -> ServerSecret.ApiKey(apiKey.trim()).takeIf { apiKey.isNotBlank() }
    }

    val complete: Boolean get() = choice == AuthChoice.NONE || secret() != null
}

@Composable
private fun CredentialEditor(fields: CredentialFields, choices: List<AuthChoice> = AuthChoice.entries) {
    val strings = LocalShinsouStrings.current
    Picker(
        label = strings.text(StringKey.SIGN_IN_WITH),
        selected = strings.text(fields.choice.key),
        options = choices.map { strings.text(it.key) to { fields.choice = it } },
    )
    when (fields.choice) {
        AuthChoice.NONE -> Unit
        AuthChoice.BASIC -> {
            OutlinedTextField(fields.username, { fields.username = it }, label = { Text(strings.text(StringKey.USERNAME)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            // HTTP Basic ends the username at the first colon: such a name cannot sign in.
            ActionFailedNote(':' in fields.username, strings.text(StringKey.A_USERNAME_CANNOT_CONTAIN_A_COLON))
            OutlinedTextField(
                fields.password,
                { fields.password = it },
                label = { Text(strings.text(StringKey.PASSWORD)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        AuthChoice.API_KEY -> OutlinedTextField(
            fields.apiKey,
            { fields.apiKey = it },
            label = { Text(strings.text(StringKey.API_KEY)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Suppress("LongMethod", "CyclomaticComplexMethod") // one dialog: its fields, the connection test and the save, each kept with the state it reads
@Composable
private fun AddServerDialog(servers: ServerSources, onDismiss: () -> Unit, editing: ServerSourceSummary? = null) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    // Moving a saved server keeps its kind: it is tested as that kind at the new address.
    var kind by remember { mutableStateOf(editing?.kind) }
    var address by remember { mutableStateOf(editing?.let { it.baseUrl + it.catalogPath.orEmpty() }.orEmpty()) }
    var name by remember { mutableStateOf(editing?.displayName.orEmpty()) }
    // Consent to a clear-text password is for the address and credentials it was given for;
    // editing either one asks again (ADR-0014 §5.1).
    val cleartextConsent = remember { CleartextConsent() }
    val credentials = remember { CredentialFields(onEdit = cleartextConsent::edited) }
    var pinned by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    // The result belongs to the exact request that produced it; editing any field makes it stale.
    var tested by remember { mutableStateOf<Pair<ServerProbeRequest, ServerProbeResult>?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val allowCleartext = cleartextConsent.given
    // The fields as they are now, read where it is called (a click handler), not as last drawn.
    fun currentRequest() = ServerProbeRequest(
        probedAddress(address, credentials.secret(), editing != null),
        kind,
        credentials.secret(),
        pinned,
        allowCleartextPassword = cleartextConsent.given,
    )
    val request = currentRequest()
    val result = tested?.takeIf { it.first == request }?.second

    // Started from a click handler: the request is the fields as they are now, checked again for
    // the consent a password over plain HTTP needs, and never a second test while one runs.
    fun test(probe: ServerProbeRequest) {
        val consentMissing = probe.sendsPasswordInClearText && !probe.allowCleartextPassword
        if (testing || !credentials.complete || consentMissing) return
        testing = true
        tested = null
        scope.launch {
            val outcome = runCatchingCancellable { servers.probeServer(probe) }
                .getOrElse { ServerProbeResult.Failed(ServerProbeResult.Failed.Reason.UNREACHABLE, it.message.orEmpty()) }
            tested = probe to outcome
            testing = false
        }
    }

    AlertDialog(
        modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
        onDismissRequest = onDismiss,
        title = { Text(strings.text(if (editing != null) StringKey.CHANGE_SERVER_ADDRESS else StringKey.ADD_SERVER)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editing == null) {
                    Picker(
                        label = strings.text(StringKey.SERVER_TYPE),
                        selected = kind?.let(::kindLabel) ?: strings.text(StringKey.DETECT_AUTOMATICALLY),
                        options = listOf(strings.text(StringKey.DETECT_AUTOMATICALLY) to { kind = null }) +
                            ServerKind.entries.map { option -> kindLabel(option) to { kind = option } },
                    )
                } else {
                    Text("${strings.text(StringKey.SERVER_TYPE)}: ${kindLabel(editing.kind)}", style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        if (it != address) cleartextConsent.edited()
                        address = it
                        pinned = null
                    },
                    label = { Text(strings.text(StringKey.SERVER_ADDRESS)) },
                    supportingText = { Text(strings.text(StringKey.SERVER_ADDRESS_HINT)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                CredentialEditor(credentials)
                // Warned before the password is sent, not after (ADR-0014 §5.1).
                if (request.sendsPasswordInClearText) {
                    Text(strings.text(StringKey.YOUR_PASSWORD_IS_SENT_IN_CLEAR_TEXT), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = allowCleartext,
                            onCheckedChange = cleartextConsent::set,
                        )
                        Text(strings.text(StringKey.SEND_MY_PASSWORD_ANYWAY), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (request.sendsKeyInClearText) {
                    Text(strings.text(StringKey.YOUR_API_KEY_IS_SENT_UNENCRYPTED), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(strings.text(StringKey.DISPLAY_NAME)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        enabled = !testing && address.isNotBlank() && credentials.complete && (!request.sendsPasswordInClearText || allowCleartext),
                        onClick = { test(currentRequest()) },
                    ) {
                        Text(strings.text(StringKey.TEST_CONNECTION))
                    }
                    if (testing) {
                        Spacer(Modifier.width(8.dp))
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(strings.text(StringKey.TESTING_THE_CONNECTION), style = MaterialTheme.typography.labelMedium)
                    }
                }
                result?.let { outcome ->
                    ProbeOutcome(outcome, strings, onTrust = { fingerprint ->
                        // Only for the refusal shown for the fields as they are now.
                        val now = currentRequest()
                        val shown = tested?.takeIf { it.first == now }?.second as? ServerProbeResult.UntrustedCertificate
                        if (shown?.certificate?.sha256 == fingerprint) {
                            pinned = fingerprint
                            test(now.copy(pinnedCertSha256 = fingerprint))
                        }
                    })
                }
                SaveFailedNote(saveFailed, strings)
            }
        },
        confirmButton = {
            val ready = result as? ServerProbeResult.Ready
            TextButton(
                enabled = ready != null && !saving,
                onClick = {
                    // Read now: a second click before the next draw, or a result for other fields, saves nothing.
                    if (saving || !credentials.complete) return@TextButton
                    val (probed, outcome) = tested ?: return@TextButton
                    val probe = (outcome as? ServerProbeResult.Ready)?.takeIf { probed == currentRequest() } ?: return@TextButton
                    val probedSecret = probed.secret // exactly the credential the successful test used
                    saving = true
                    scope.launch {
                        saveFailed = runCatchingCancellable {
                            val server = NewServerSource(name.ifBlank { kindLabel(probe.kind) }, probe, probedSecret)
                            if (editing != null) servers.changeServerAddress(editing, server) else servers.addServer(server)
                        }.onSuccess { onDismiss() }.isFailure
                        saving = false
                    }
                },
            ) { Text(strings.save) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/**
 * The address a test asks: when a saved OPDS server is moved, its start feed still holds the key's
 * placeholder, filled with the key entered again so the test (and the saved feed) carries it.
 */
internal fun probedAddress(address: String, secret: ServerSecret?, moving: Boolean): String {
    val key = (secret as? ServerSecret.ApiKey)?.key
    // Only the start feed (path and query): a host name is never rewritten.
    val authorityStart = address.indexOf("://").let { if (it < 0) 0 else it + "://".length }
    val pathStart = address.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).let { if (it < 0) address.length else it }
    val feed = address.substring(pathStart)
    val fills = moving && key != null && ServerUrlCredentials.containsPlaceholder(feed) && ServerUrlCredentials.isUrlSafeKey(key)
    return if (fills && key != null) address.substring(0, pathStart) + ServerUrlCredentials.fill(feed, key) else address
}

/** A save that failed (the list is full, storage refused it), shown until the next try; the fields stay. */
@Composable
private fun SaveFailedNote(visible: Boolean, strings: ShinsouStrings) {
    if (visible) {
        Text(strings.text(StringKey.THE_SERVER_COULD_NOT_BE_SAVED), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ReadyOutcome(outcome: ServerProbeResult.Ready, strings: ShinsouStrings) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            strings.text(StringKey.CONNECTED_X_Y, kindLabel(outcome.kind), outcome.serverVersion.orEmpty()).trim(),
            color = MaterialTheme.colorScheme.primary,
        )
        if (outcome.insecure) Text(strings.text(StringKey.THIS_CONNECTION_IS_NOT_ENCRYPTED), color = MaterialTheme.colorScheme.tertiary)
        if (outcome.cleartextPassword) Text(strings.text(StringKey.YOUR_PASSWORD_IS_SENT_IN_CLEAR_TEXT), color = MaterialTheme.colorScheme.error)
        if (outcome.opensWithoutSignIn) {
            Text(strings.text(StringKey.THIS_CATALOGUE_OPENS_WITHOUT_SIGNING_IN_SO_IT_IS_ADDED_WITHOUT_A_PASSWORD), color = MaterialTheme.colorScheme.tertiary)
        }
    }
}

@Composable
private fun ProbeOutcome(outcome: ServerProbeResult, strings: ShinsouStrings, onTrust: (String) -> Unit) {
    when (outcome) {
        is ServerProbeResult.Ready -> ReadyOutcome(outcome, strings)
        is ServerProbeResult.NeedsCredentials -> Text(
            "${kindLabel(outcome.kind)}: ${strings.text(StringKey.THE_SERVER_NEEDS_YOU_TO_SIGN_IN)}",
            color = MaterialTheme.colorScheme.tertiary,
        )
        is ServerProbeResult.UntrustedCertificate -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(strings.text(StringKey.UNTRUSTED_CERTIFICATE), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            Text(strings.text(StringKey.CHECK_THIS_FINGERPRINT_ON_THE_SERVER), style = MaterialTheme.typography.bodySmall)
            CertificateDetails(outcome.certificate, strings)
            OutlinedButton(onClick = { onTrust(outcome.certificate.sha256) }) { Text(strings.text(StringKey.TRUST_THIS_CERTIFICATE)) }
        }
        is ServerProbeResult.Failed -> Text(failureText(outcome, strings), color = MaterialTheme.colorScheme.error)
    }
}

/** What a certificate confirmation shows (ADR-0014 §5.4): subject, issuer, validity when known, and the fingerprint. */
@Composable
private fun CertificateDetails(certificate: ServerCertificate, strings: ShinsouStrings) {
    if (certificate.subject.isNotBlank()) Text(certificate.subject, style = MaterialTheme.typography.bodySmall)
    if (certificate.issuer.isNotBlank()) {
        Text(strings.text(StringKey.CERTIFICATE_ISSUED_BY_X, certificate.issuer), style = MaterialTheme.typography.bodySmall)
    }
    certificateValidity(certificate)?.let { (from, to) ->
        Text(strings.text(StringKey.CERTIFICATE_VALID_FROM_X_TO_X, from, to), style = MaterialTheme.typography.bodySmall)
    }
    Text(formatFingerprint(certificate.sha256), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
}

/** The validity dates (UTC, `YYYY-MM-DD`) a certificate states; null when it states neither, `?` for one it leaves out. */
internal fun certificateValidity(certificate: ServerCertificate): Pair<String, String>? {
    val from = certificate.notBeforeEpochMillis
    val to = certificate.notAfterEpochMillis
    return if (from == null && to == null) null else (from?.let(::utcDate) ?: "?") to (to?.let(::utcDate) ?: "?")
}

/** [epochMillis] as its UTC calendar date, `YYYY-MM-DD` (proleptic Gregorian, days from the civil calendar). */
internal fun utcDate(epochMillis: Long): String {
    val days = epochMillis.floorDiv(MILLIS_PER_DAY) + DAYS_TO_ERA_0
    val era = days.floorDiv(DAYS_PER_ERA)
    val dayOfEra = days - era * DAYS_PER_ERA
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthIndex = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
    val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
    val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
    return "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}

private const val MILLIS_PER_DAY = 86_400_000L
private const val DAYS_TO_ERA_0 = 719_468L
private const val DAYS_PER_ERA = 146_097L

/** [failed] in the user's language: its reason and rule, never the English diagnostic it carries. */
private fun failureText(failed: ServerProbeResult.Failed, strings: ShinsouStrings): String =
    // The version line is the server's own version and the minimum, no diagnostic.
    if (failed.reason == ServerProbeResult.Failed.Reason.UNSUPPORTED_VERSION) {
        strings.text(StringKey.SERVER_VERSION_X_IS_OLDER_THAN_X, failed.serverVersion ?: "?", failed.minimumVersion ?: "?")
    } else {
        strings.text(failureKey(failed.reason, failed.policy))
    }

/** The sentence a failed test shows for [reason] (and, for a refusal by rule, [policy]). */
internal fun failureKey(reason: ServerProbeResult.Failed.Reason, policy: ServerProbeResult.Failed.Policy?): StringKey = when (reason) {
    ServerProbeResult.Failed.Reason.INVALID_ADDRESS -> StringKey.THIS_SERVER_ADDRESS_IS_NOT_VALID
    ServerProbeResult.Failed.Reason.INSECURE_PUBLIC_HOST -> StringKey.PLAIN_HTTP_IS_ONLY_ALLOWED_FOR_SERVERS
    ServerProbeResult.Failed.Reason.PLAIN_HTTP_BLOCKED_ON_DEVICE -> StringKey.THIS_DEVICE_ALLOWS_PLAIN_HTTP_ONLY_TO
    ServerProbeResult.Failed.Reason.CLEARTEXT_PASSWORD -> StringKey.YOUR_PASSWORD_IS_SENT_IN_CLEAR_TEXT
    ServerProbeResult.Failed.Reason.NOT_A_SUPPORTED_SERVER -> StringKey.NO_SUPPORTED_SERVER_ANSWERED
    ServerProbeResult.Failed.Reason.UNSUPPORTED_VERSION -> StringKey.SERVER_VERSION_X_IS_OLDER_THAN_X
    ServerProbeResult.Failed.Reason.UNREACHABLE -> StringKey.THE_SERVER_COULD_NOT_BE_REACHED
    ServerProbeResult.Failed.Reason.POLICY -> when (policy) {
        ServerProbeResult.Failed.Policy.USERNAME_COLON -> StringKey.A_USERNAME_CANNOT_CONTAIN_A_COLON
        ServerProbeResult.Failed.Policy.KEY_NOT_CHECKED -> StringKey.THIS_CATALOGUE_DOES_NOT_CHECK_THE_KEY
        ServerProbeResult.Failed.Policy.SIGN_IN_UNVERIFIABLE -> StringKey.THIS_SERVER_CANNOT_CONFIRM_A_SIGN_IN
        ServerProbeResult.Failed.Policy.CONNECTION_REFUSED, null -> StringKey.THE_CONNECTION_WAS_REFUSED_BY_THE_NETWORK
    }
}

@Suppress("CyclomaticComplexMethod") // one dialog: the schemes offered, the consent and the save, read together as it is confirmed
@Composable
private fun SignInServerDialog(
    server: ServerSourceSummary,
    onDismiss: () -> Unit,
    /** Null once the server confirmed them; why not otherwise. */
    onSave: suspend (secret: ServerSecret, allowCleartext: Boolean) -> SignInFailure?,
) {
    val strings = LocalShinsouStrings.current
    val scope = rememberCoroutineScope()
    // Only the schemes this kind signs in with (an OPDS catalogue keeps the one it was added with).
    val modes = server.kind.signInModes(server.authMode)
    val choices = listOfNotNull(
        AuthChoice.BASIC.takeIf { ServerAuthMode.BASIC in modes },
        AuthChoice.API_KEY.takeIf { ServerAuthMode.API_KEY in modes },
    )
    var saving by remember(server.instanceId) { mutableStateOf(false) }
    var failed by remember(server.instanceId) { mutableStateOf<SignInFailure?>(null) }
    // Bound to the credentials it was given for: editing them asks again.
    val cleartextConsent = remember(server.instanceId) { CleartextConsent() }
    val credentials = remember(server.instanceId) {
        CredentialFields(onEdit = cleartextConsent::edited).apply {
            choice = if ((server.authMode == ServerAuthMode.BASIC && AuthChoice.BASIC in choices) || AuthChoice.API_KEY !in choices) {
                AuthChoice.BASIC
            } else {
                AuthChoice.API_KEY
            }
            username = server.username.orEmpty()
        }
    }
    val allowCleartext = cleartextConsent.given
    val cleartext = server.insecure && credentials.choice == AuthChoice.BASIC
    AlertDialog(
        modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
        onDismissRequest = onDismiss,
        title = { Text("${strings.text(StringKey.SIGN_IN_AGAIN)} · ${server.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CredentialEditor(credentials, choices = choices)
                failed?.let { failure ->
                    Text(strings.text(failure.message), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (cleartext) {
                    Text(strings.text(StringKey.YOUR_PASSWORD_IS_SENT_IN_CLEAR_TEXT), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = allowCleartext, onCheckedChange = cleartextConsent::set)
                        Text(strings.text(StringKey.SEND_MY_PASSWORD_ANYWAY), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (server.insecure && credentials.choice == AuthChoice.API_KEY) {
                    Text(strings.text(StringKey.YOUR_API_KEY_IS_SENT_UNENCRYPTED), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && credentials.secret() != null && (!cleartext || allowCleartext),
                onClick = {
                    // Read now, together: the credentials and the consent given for exactly these
                    // (an edit since the last draw withdrew it), never a value from that draw.
                    if (saving) return@TextButton
                    val secret = credentials.secret() ?: return@TextButton
                    val sendsPassword = server.insecure && secret is ServerSecret.Basic
                    val consented = cleartextConsent.given
                    if (sendsPassword && !consented) return@TextButton
                    saving = true
                    failed = null
                    scope.launch {
                        failed = onSave(secret, sendsPassword && consented)
                        saving = false
                    }
                },
            ) { Text(strings.save) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancel) } },
    )
}

/** Why a sign-in again was not stored. */
internal enum class SignInFailure(val message: StringKey) {
    REJECTED(StringKey.THE_SERVER_DID_NOT_ACCEPT_THESE_CREDENTIALS),
    UNVERIFIABLE(StringKey.THIS_CATALOGUE_OPENS_WITHOUT_SIGNING_IN),
    STALE(StringKey.THIS_SERVER_CHANGED_SINCE_THIS_WINDOW_OPENED),
    CERTIFICATE(StringKey.THE_SERVER_CERTIFICATE_CHANGED_CONFIRM_IT),
    UNREACHABLE(StringKey.THE_SERVER_COULD_NOT_BE_REACHED_TRY_AGAIN),
    NOT_SAVED(StringKey.THE_SIGN_IN_COULD_NOT_BE_SAVED),
}

/** What the dialog tells of a sign-in that failed with [error]. */
internal fun signInFailure(error: Throwable): SignInFailure = when (error) {
    // Seen to open without signing in, or only not asking for it: the latter is said no more than that.
    is ServerSignInUnverifiableException -> if (error.opensWithoutSignIn) SignInFailure.UNVERIFIABLE else SignInFailure.NOT_SAVED
    is ServerSignInStaleException -> SignInFailure.STALE
    is ServerSignInCertificateException -> SignInFailure.CERTIFICATE
    // An outage is not a refusal: the server was never asked, or failed to answer. Nor is a rule
    // checked here (an address outside the network, a redirect elsewhere): nothing was refused.
    is ServerHttpException -> when {
        error.isOutage() -> SignInFailure.UNREACHABLE
        error.kind == ServerHttpException.Kind.POLICY || error.outsideServer -> SignInFailure.NOT_SAVED
        else -> SignInFailure.REJECTED
    }
    // Not the server's answer (a check made here, a store that refused the write): no refusal of the credentials.
    else -> SignInFailure.NOT_SAVED
}

/** A failure that says nothing about the credentials: no answer, or the server's own error (5xx). */
private fun ServerHttpException.isOutage(): Boolean =
    kind == ServerHttpException.Kind.TRANSPORT || (status ?: 0) in 500..599

@Composable
private fun Picker(label: String, selected: String, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label: $selected", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ArrowDropDown, null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (text, choose) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; choose() })
            }
        }
    }
}

/** Product names are not translated. */
private fun kindLabel(kind: ServerKind): String = when (kind) {
    ServerKind.OPDS -> "OPDS"
    ServerKind.KOMGA -> "Komga"
    ServerKind.KAVITA -> "Kavita"
    ServerKind.SUWAYOMI -> "Suwayomi"
}

/** `AB12 CD34 …`, eight groups to a line, so the user can compare it with the server's. */
internal fun formatFingerprint(sha256: String): String =
    sha256.uppercase().chunked(4).chunked(8).joinToString("\n") { it.joinToString(" ") }
