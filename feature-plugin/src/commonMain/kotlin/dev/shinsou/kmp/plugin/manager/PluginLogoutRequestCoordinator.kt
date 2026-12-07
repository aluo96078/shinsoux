package dev.shinsou.kmp.plugin.manager

import dev.shinsou.kmp.domain.model.ExactPluginSourceTarget
import dev.shinsou.kmp.domain.model.PluginArtifactIdentity
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

public data class PluginLogoutConfirmation(
    val eventId: String,
    val target: ExactPluginSourceTarget,
    val sourceName: String,
    val message: String?,
)

internal object ExactPluginSessionOwnership {
    fun targetKey(target: ExactPluginSourceTarget): String {
        val artifact = target.artifactIdentity
        val source = target.sourceKey
        return listOf(
            artifact.packageId,
            artifact.version,
            artifact.versionCode.toString(),
            artifact.sha256,
            source.canonicalId,
        ).joinToString("|") { "${it.length}:$it" }
    }

    /** Owner records are keyed by the complete immutable artifact/source identity. */
    fun ownerKey(target: ExactPluginSourceTarget): String =
        "plugin.events.sessionOwner.v2.${targetKey(target)}"

    /** The owner record a sign-in writes: the target, and an ID of this sign-in alone. */
    fun ownerValue(target: ExactPluginSourceTarget): String =
        targetKey(target) + SIGN_IN_SEPARATOR + Random.nextBytes(SIGN_IN_ID_BYTES).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    fun authorizesCleanup(storedOwner: String?, target: ExactPluginSourceTarget): Boolean =
        storedOwner != null && targetKey(target).let { key ->
            // A record from before sign-in IDs is the target alone.
            storedOwner == key || storedOwner.startsWith(key + SIGN_IN_SEPARATOR) &&
                storedOwner.length == key.length + 1 + SIGN_IN_ID_BYTES * 2 &&
                storedOwner.substring(key.length + 1).all { it in '0'..'9' || it in 'a'..'f' }
        }

    private const val SIGN_IN_SEPARATOR = '#'
    private const val SIGN_IN_ID_BYTES = 16
}

/** Bounded exact-event confirmation queue. Expired requests can never execute later. */
internal class PluginLogoutRequestCoordinator(
    private val scope: CoroutineScope,
    private val timeoutMillis: Long = 30_000,
    private val capacity: Int = 4,
) {
    private val mutableRequests = MutableStateFlow<List<PluginLogoutConfirmation>>(emptyList())
    public val requests: StateFlow<List<PluginLogoutConfirmation>> = mutableRequests.asStateFlow()

    init {
        require(timeoutMillis > 0)
        require(capacity > 0)
    }

    public fun request(value: PluginLogoutConfirmation): Boolean {
        var accepted = false
        mutableRequests.update { current ->
            if (current.any { it.eventId == value.eventId || it.target == value.target } || current.size >= capacity) current
            else (current + value).also { accepted = true }
        }
        if (accepted) scope.launch {
            delay(timeoutMillis)
            dismiss(value.eventId)
        }
        return accepted
    }

    /** Atomically consumes one exact event, preventing confirm/dismiss races and replay. */
    public fun take(eventId: String): PluginLogoutConfirmation? {
        var selected: PluginLogoutConfirmation? = null
        mutableRequests.update { current ->
            selected = current.singleOrNull { it.eventId == eventId }
            if (selected == null) current else current.filterNot { it.eventId == eventId }
        }
        return selected
    }

    public fun dismiss(eventId: String) {
        mutableRequests.update { it.filterNot { request -> request.eventId == eventId } }
    }

    public fun clearSource(target: ExactPluginSourceTarget) {
        mutableRequests.update { requests -> requests.filterNot { it.target == target } }
    }

    public fun clearArtifact(identity: PluginArtifactIdentity) {
        mutableRequests.update { requests ->
            requests.filterNot { it.target.artifactIdentity == identity }
        }
    }

    public fun clear() {
        mutableRequests.value = emptyList()
    }

    public fun hasTarget(target: ExactPluginSourceTarget): Boolean =
        requests.value.any { it.target == target }
}
