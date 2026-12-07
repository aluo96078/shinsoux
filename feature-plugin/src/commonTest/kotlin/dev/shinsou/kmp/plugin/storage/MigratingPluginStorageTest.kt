package dev.shinsou.kmp.plugin.storage

import dev.shinsou.kmp.domain.model.SourceKey
import dev.shinsou.kmp.files.KeyValueStore
import dev.shinsou.kmp.files.TransactionalKeyValueStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.shinsou.kmp.plugin.network.ConfiguredPluginProxyResolver

class MigratingPluginStorageTest {
    @Test
    fun constructionAndCookieAccessDoNotReadCredentials() = runTest {
        val delegate = RecordingPluginStorage().apply {
            credentials[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = PluginCredential("member", "secret")
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("cf_clearance", "legacy"))
        }
        val storage = MigratingPluginStorage(delegate, InMemoryPluginKeyValueStore())

        assertEquals(listOf("cf_clearance"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name })
        assertEquals(emptyList(), delegate.credentialReads)

        assertEquals(PluginCredential("member", "secret"), storage.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertEquals(
            listOf(BILIMANGA_MANGA_SOURCE_ID, LEGACY_BILIMANGA_MANGA_STORAGE_ID, BILIMANGA_MANGA_SOURCE_ID),
            delegate.credentialReads,
        )
    }

    @Test
    fun aSessionGuardedStepWithAStaleSessionMigratesNothing() = runTest {
        val proxy = ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE
        val delegate = RecordingPluginStorage().apply {
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("session", "legacy"))
            preferences[LEGACY_BILIMANGA_MANGA_STORAGE_ID to proxy] = "on"
        }
        val markers = InMemoryPluginKeyValueStore()
        val storage = MigratingPluginStorage(delegate, markers)
        val stale = delegate.cookieSession(BILIMANGA_MANGA_SOURCE_ID)
        delegate.renewCookieSession(BILIMANGA_MANGA_SOURCE_ID)
        assertNull(storage.commitInCookieSession(BILIMANGA_MANGA_SOURCE_ID, stale, mapOf(proxy to "off"), null))
        assertNull(storage.clearCookiesInSession(BILIMANGA_MANGA_SOURCE_ID, stale))
        // Nothing came over from the legacy scope, and no marker hides it.
        assertNull(delegate.preferences[BILIMANGA_MANGA_SOURCE_ID to proxy])
        assertTrue(delegate.cookies[BILIMANGA_MANGA_SOURCE_ID].isNullOrEmpty())
        assertEquals("on", storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, proxy))
    }

    @Test
    fun existingTargetStateWinsAndLegacyValuesRemainUntouched() = runTest {
        val delegate = RecordingPluginStorage().apply {
            credentials[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = PluginCredential("old", "old-secret")
            credentials[BILIMANGA_MANGA_SOURCE_ID] = PluginCredential("new", "new-secret")
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("session", "old"))
            cookies[BILIMANGA_MANGA_SOURCE_ID] = mutableListOf(cookie("session", "new"))
            preferences[LEGACY_BILIMANGA_MANGA_STORAGE_ID to ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE] = "on"
            preferences[BILIMANGA_MANGA_SOURCE_ID to ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE] = "off"
        }
        val storage = MigratingPluginStorage(delegate, InMemoryPluginKeyValueStore())

        assertEquals(PluginCredential("new", "new-secret"), storage.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertEquals("new", storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).single().value)
        assertEquals(
            "off",
            storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE),
        )
        assertEquals(PluginCredential("old", "old-secret"), delegate.credentials[LEGACY_BILIMANGA_MANGA_STORAGE_ID])
    }

    @Test
    fun anInputTheStoreRefusesLeavesNoMigrationBehind() = runTest {
        val half = "\uD83D"
        val delegate = RecordingPluginStorage().apply {
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("session", "legacy"))
        }
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(delegate, object : KeyValueStore {
            override suspend fun getString(key: String): String? = markers[key]
            override suspend fun putString(key: String, value: String) {
                markers[key] = value
            }
            override suspend fun remove(key: String) {
                markers.remove(key)
            }
        })
        // A path not starting with `/` is normalized to `/`; half of a character in it is refused first.
        assertNull(normalizedPluginCookieOrNull(PluginCookie(name = "sid", value = "1", domain = "example.com", path = "a$half")))
        assertNull(normalizedPluginCookieOrNull(PluginCookie(name = "sid", value = "1", domain = "example.com$half")))
        assertFailsWith<IllegalArgumentException> {
            storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, PluginCookie(name = "sid", value = "1", domain = "example.com", path = "a$half"))
        }
        assertFailsWith<IllegalArgumentException> { storage.removePreference(BILIMANGA_MANGA_SOURCE_ID, "token$half") }
        assertFailsWith<IllegalArgumentException> { storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, "token$half") }
        assertFailsWith<IllegalArgumentException> { storage.deleteCookie(BILIMANGA_MANGA_SOURCE_ID, "sid", "example.com$half") }
        assertFailsWith<IllegalArgumentException> {
            storage.deleteCookieExact(BILIMANGA_MANGA_SOURCE_ID, "sid", "example.com", "/$half")
        }
        assertTrue(markers.isEmpty(), "no migration marker: $markers")
        assertTrue(delegate.cookies[BILIMANGA_MANGA_SOURCE_ID].isNullOrEmpty(), "the legacy jar was not copied")
    }

    @Test
    fun aSignInBeforeTheFirstReadStillBringsTheLegacyJar() = runTest {
        val delegate = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("cf_clearance", "legacy"))
        val storage = MigratingPluginStorage(delegate, mapStore(mutableMapOf()))
        // A renewed session is not a jar cleared on purpose: the legacy one still comes across.
        storage.renewCookieSession(BILIMANGA_MANGA_SOURCE_ID)
        assertEquals(listOf("legacy"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.value })
    }

    @Test
    fun aCookieTheJarHasNoRoomForLeavesNoMigrationBehind() = runTest {
        val delegate = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        repeat(MAX_COOKIES_PER_SOURCE) { delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("c$it", "legacy")) }
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(delegate, mapStore(markers))
        assertFailsWith<IllegalArgumentException> { storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("one-more", "new")) }
        assertTrue(markers.isEmpty(), "no migration marker: $markers")
        assertTrue(delegate.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "the legacy jar was not copied")
        // Replacing a legacy cookie keeps the jar at its limit: it migrates and is stored.
        storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("c0", "replaced"))
        val migrated = delegate.getCookies(BILIMANGA_MANGA_SOURCE_ID)
        assertEquals(MAX_COOKIES_PER_SOURCE, migrated.size)
        assertEquals("replaced", migrated.single { it.name == "c0" }.value)

        // A jar with no bytes left is refused the same way.
        val full = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val bulky = "v".repeat(MAX_COOKIE_BYTES - 16)
        var stored = 0
        while (runCatching { full.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("b$stored", bulky)) }.isSuccess) stored++
        assertTrue(stored in 1 until MAX_COOKIES_PER_SOURCE, "the byte quota, not the count, is what is reached")
        val fullMarkers = mutableMapOf<String, String>()
        val fullStorage = MigratingPluginStorage(full, mapStore(fullMarkers))
        assertFailsWith<IllegalArgumentException> { fullStorage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("n", bulky)) }
        assertTrue(fullMarkers.isEmpty(), "no migration marker: $fullMarkers")
        assertTrue(full.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "the legacy jar was not copied")
    }

    @Test
    fun aCopyThatFailsPartWayIsNeverTakenForAFinishedOne() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val targetKey = "source.$BILIMANGA_MANGA_SOURCE_ID.cookies"
        // Writes of the target jar from this one on fail, standing in for a full disk.
        var failFromWrite = 1
        var targetWrites = 0
        val failing = object : KeyValueStore {
            override suspend fun getString(key: String): String? = values.getString(key)
            override suspend fun putString(key: String, value: String) {
                if (key == targetKey) check(++targetWrites < failFromWrite) { "disk full" }
                values.putString(key, value)
            }
            override suspend fun remove(key: String) = values.remove(key)
        }
        val delegate = KeyValuePluginStorage(failing)
        listOf("a", "b", "c").forEach { delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie(it, "legacy-$it")) }
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(delegate, mapStore(markers))

        // A copy that cannot be written leaves nothing behind, and no marker.
        assertFailsWith<IllegalStateException> { storage.getCookies(BILIMANGA_MANGA_SOURCE_ID) }
        assertTrue(markers.isEmpty(), "no migration marker: $markers")
        assertTrue(delegate.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "no part of the jar was copied")

        // Only the first write can succeed: the whole jar goes in that one, never a part of it.
        targetWrites = 0
        failFromWrite = 2
        assertEquals(listOf("a", "b", "c"), runCatching { storage.getCookies(BILIMANGA_MANGA_SOURCE_ID) }.getOrNull()?.map { it.name }?.sorted())
        failFromWrite = Int.MAX_VALUE
        assertEquals(listOf("a", "b", "c"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name }.sorted())
        assertEquals(1, markers.size)
    }

    @Test
    fun aCookieATargetOfItsOwnHasNoRoomForLeavesNoMigrationBehind() = runTest {
        val delegate = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("legacy", "old"))
        repeat(MAX_COOKIES_PER_SOURCE) { delegate.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("own$it", "new")) }
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(delegate, mapStore(markers))
        assertFailsWith<IllegalArgumentException> { storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("one-more", "new")) }
        assertFailsWith<IllegalArgumentException> {
            storage.setCookieInSession(BILIMANGA_MANGA_SOURCE_ID, storage.cookieSession(BILIMANGA_MANGA_SOURCE_ID), cookie("one-more", "new"))
        }
        assertTrue(markers.isEmpty(), "no migration marker: $markers")
        // The target's own jar wins: the legacy cookie never joins it.
        assertTrue(storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).none { it.name == "legacy" })
        assertEquals(1, markers.size)
    }

    @Test
    fun aResponseAfterAClearWritesNothingThroughTheMigration() = runTest {
        val delegate = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("sid", "legacy"))
        val storage = MigratingPluginStorage(delegate, mapStore(mutableMapOf()))
        val sent = storage.cookieSession(BILIMANGA_MANGA_SOURCE_ID)
        storage.clearCookies(BILIMANGA_MANGA_SOURCE_ID)
        assertFalse(storage.setCookieInSession(BILIMANGA_MANGA_SOURCE_ID, sent, cookie("sid", "late")))
        assertFalse(storage.deleteCookieExactInSession(BILIMANGA_MANGA_SOURCE_ID, sent, "sid", "www.bilimanga.net", "/"))
        assertTrue(storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty())
    }

    @Test
    fun aDamagedLegacyJarNeverStandsInTheWayOfATargetWithItsOwn() = runTest {
        val values = InMemoryPluginKeyValueStore()
        values.putString("source.$LEGACY_BILIMANGA_MANGA_STORAGE_ID.cookies", "{not a jar")
        val delegate = KeyValuePluginStorage(values)
        delegate.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("own", "new"))
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(delegate, mapStore(markers))

        assertEquals(listOf("own"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name })
        storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("more", "new"))
        assertEquals(listOf("more", "own"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name }.sorted())
        assertEquals(1, markers.size)
    }

    @Test
    fun aClearThroughAnotherInstanceIsNeverUndoneByAMigrationUnderWay() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val legacyKey = "source.$LEGACY_BILIMANGA_MANGA_STORAGE_ID.cookies"
        var gate: CompletableDeferred<Unit>? = null
        val reached = CompletableDeferred<Unit>()
        // The legacy jar's read stops part way, until the other instance has asked for its clear.
        val shared = object : TransactionalKeyValueStore by values {
            override suspend fun getString(key: String): String? {
                if (key == legacyKey) gate?.let { reached.complete(Unit); it.await() }
                return values.getString(key)
            }
        }
        KeyValuePluginStorage(shared).setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("sid", "legacy"))
        val migrating = MigratingPluginStorage(KeyValuePluginStorage(shared), shared)
        val clearing = MigratingPluginStorage(KeyValuePluginStorage(shared), shared)
        gate = CompletableDeferred()

        val read = async { migrating.getCookies(BILIMANGA_MANGA_SOURCE_ID) }
        reached.await()
        val clear = async { clearing.clearCookies(BILIMANGA_MANGA_SOURCE_ID) }
        testScheduler.advanceUntilIdle()
        gate?.complete(Unit)
        read.await()
        clear.await()

        assertTrue(clearing.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "the clear is never undone")
        assertTrue(migrating.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "the clear is never undone")
    }

    @Test
    fun aTargetClearedWithoutTheWrapperStaysCleared() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val delegate = KeyValuePluginStorage(values)
        delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("sid", "legacy"))
        // Another instance on the same store clears the target before any migration ran.
        KeyValuePluginStorage(values).clearCookies(BILIMANGA_MANGA_SOURCE_ID)
        val storage = MigratingPluginStorage(delegate, values)
        assertTrue(storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).isEmpty(), "the clear is never undone")
        storage.setCookie(BILIMANGA_MANGA_SOURCE_ID, cookie("fresh", "new"))
        assertEquals(listOf("fresh"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name })
    }

    @Test
    fun aCredentialClearedWithoutTheWrapperStaysCleared() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val delegate = KeyValuePluginStorage(values)
        delegate.setCredential(LEGACY_BILIMANGA_MANGA_STORAGE_ID, PluginCredential("member", "legacy"))
        // Another instance on the same store signs the target out (a cleared record) before any migration ran.
        val other = KeyValuePluginStorage(values)
        assertTrue(other.setCredentialInCookieSession(BILIMANGA_MANGA_SOURCE_ID, other.cookieSession(BILIMANGA_MANGA_SOURCE_ID), null))
        val storage = MigratingPluginStorage(delegate, values)
        assertNull(storage.getCredential(BILIMANGA_MANGA_SOURCE_ID), "the clear is never undone")
        // A target with no record still takes the legacy credential.
        val fresh = InMemoryPluginKeyValueStore()
        KeyValuePluginStorage(fresh).setCredential(LEGACY_BILIMANGA_MANGA_STORAGE_ID, PluginCredential("member", "legacy"))
        assertEquals(
            PluginCredential("member", "legacy"),
            MigratingPluginStorage(KeyValuePluginStorage(fresh), fresh).getCredential(BILIMANGA_MANGA_SOURCE_ID),
        )
    }

    @Test
    fun aCredentialRecordThatCannotBeReadIsNeverReplacedByTheLegacyOne() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val unreadable = mutableSetOf<String>()
        var everyRecordUnreadable = false
        // As the desktop store answers a record it cannot decrypt: there, but no value.
        val store = object : TransactionalKeyValueStore by values {
            override suspend fun getString(key: String): String? =
                if (key in unreadable || everyRecordUnreadable && key.endsWith(".credential.record.v2")) null else values.getString(key)
        }
        val delegate = KeyValuePluginStorage(store)
        delegate.setCredential(LEGACY_BILIMANGA_MANGA_STORAGE_ID, PluginCredential("member", "legacy"))
        delegate.setCredential(BILIMANGA_MANGA_SOURCE_ID, PluginCredential("member", "current"))
        val key = "source.$BILIMANGA_MANGA_SOURCE_ID.credential.record.v2"
        val stored = values.getString(key)
        unreadable += key
        assertNull(MigratingPluginStorage(delegate, values).getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertEquals(stored, values.getString(key), "kept for recovery, not replaced")
        // Nor is it staged over: a refused sign-in could not put it back.
        val session = delegate.cookieSession(BILIMANGA_MANGA_SOURCE_ID)
        assertFailsWith<IllegalStateException> {
            delegate.stageCredentialInCookieSession(BILIMANGA_MANGA_SOURCE_ID, session, PluginCredential("typed", "?"))
        }
        assertEquals(stored, values.getString(key))
        // Nor do split fields an interrupted earlier write left behind take its place, read or staged.
        values.putString("source.$BILIMANGA_MANGA_SOURCE_ID.credential.username", "member")
        values.putString("source.$BILIMANGA_MANGA_SOURCE_ID.credential.password", "older")
        assertNull(delegate.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertFailsWith<IllegalStateException> {
            delegate.stageCredentialInCookieSession(BILIMANGA_MANGA_SOURCE_ID, session, PluginCredential("typed", "?"))
        }
        assertEquals(stored, values.getString(key))
        // The exact scope refuses it too.
        val exact = BoundPluginStorage(delegate, SourceKey.fromLegacy("package.cred", 77L), allowLegacyMigration = true)
        val exactSession = exact.renewCookieSession(77L)
        assertTrue(exact.setCredentialInCookieSession(77L, exactSession, PluginCredential("member", "exact")))
        everyRecordUnreadable = true
        assertFailsWith<IllegalStateException> {
            exact.stageCredentialInCookieSession(77L, exactSession, PluginCredential("typed", "?"))
        }
    }

    @Test
    fun anExactRecordThatCannotBeReadIsNeverReplacedByTheNumericLegacyOne() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val unreadable = mutableSetOf<String>()
        val written = mutableSetOf<String>()
        val store = object : TransactionalKeyValueStore by values {
            override suspend fun getString(key: String): String? = if (key in unreadable) null else values.getString(key)
            override suspend fun putString(key: String, value: String) {
                written += key
                values.putString(key, value)
            }
        }
        val delegate = KeyValuePluginStorage(store)
        delegate.setCredential(77L, PluginCredential("member", "older-account"))
        val exact = BoundPluginStorage(delegate, SourceKey.fromLegacy("package.cred", 77L), allowLegacyMigration = true)
        val session = exact.renewCookieSession(77L)
        assertTrue(exact.setCredentialInCookieSession(77L, session, PluginCredential("member", "exact")))
        val key = written.single { it.startsWith("source.v2.") && it.endsWith(".credential.record.v2") }
        val stored = values.getString(key)
        unreadable += key
        assertNull(exact.getCredential(77L), "reads as none")
        assertNull(exact.getVerifiedCredential(77L))
        assertEquals(stored, values.getString(key), "kept for recovery, never replaced by the older account")
        // Missing, not unreadable: the legacy credential is still taken.
        val fresh = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        fresh.setCredential(78L, PluginCredential("member", "legacy"))
        assertEquals(PluginCredential("member", "legacy"), BoundPluginStorage(fresh, SourceKey.fromLegacy("package.cred2", 78L), allowLegacyMigration = true).getCredential(78L))
    }

    @Test
    fun aLegacyCredentialIsReadAndMigratedInsideTheStoreTransaction() = runTest {
        val values = InMemoryPluginKeyValueStore()
        var inside = false
        val readOutside = mutableListOf<String>()
        val store = object : TransactionalKeyValueStore by values {
            override suspend fun <T> exclusive(block: suspend () -> T): T {
                val was = inside
                inside = true
                return try { values.exclusive(block) } finally { inside = was }
            }
            override suspend fun getString(key: String): String? {
                if (".credential." in key && !inside) readOutside += key
                return values.getString(key)
            }
        }
        values.putString("source.79.credential.username", "member")
        values.putString("source.79.credential.password", "split")
        val storage = KeyValuePluginStorage(store)
        assertEquals(PluginCredential("member", "split"), storage.getCredential(79L))
        assertEquals(PluginCredential("member", "split"), storage.getVerifiedCredential(79L))
        storage.clearCredential(79L)
        assertNull(storage.getCredential(79L))
        assertEquals(emptyList(), readOutside, "every credential read is inside the store's transaction")
    }

    @Test
    fun aUserAgentCopyRechecksTheMarkerInsideItsTransaction() = runTest {
        val real = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        real.setWebChallengeUserAgent(LEGACY_BILIMANGA_MANGA_STORAGE_ID, "Legacy Browser")
        // Another instance migrated (and cleared) after this one first looked: nothing is copied.
        var marked = false
        real.migrateUserAgent(BILIMANGA_MANGA_SOURCE_ID, LEGACY_BILIMANGA_MANGA_STORAGE_ID, migrated = { true }, markMigrated = { marked = true })
        assertNull(real.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID))
        assertFalse(marked)
        real.migrateUserAgent(BILIMANGA_MANGA_SOURCE_ID, LEGACY_BILIMANGA_MANGA_STORAGE_ID, migrated = { false }, markMigrated = { marked = true })
        assertEquals("Legacy Browser", real.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID))
        assertTrue(marked)
    }

    @Test
    fun aReadDuringAUserAgentClearNeverCopiesTheLegacyOneBack() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val real = KeyValuePluginStorage(values)
        real.setWebChallengeUserAgent(LEGACY_BILIMANGA_MANGA_STORAGE_ID, "Legacy Browser")
        lateinit var storage: MigratingPluginStorage
        // A read (another call of this instance) lands just after the delegate cleared the value.
        val delegate = object : PluginStorage by real, CookieJarCopyingPluginStorage by real {
            override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean =
                real.clearWebChallengeUserAgentInSession(sourceId, session).also { storage.getWebChallengeUserAgent(sourceId) }
        }
        storage = MigratingPluginStorage(delegate, values)
        val session = storage.cookieSession(BILIMANGA_MANGA_SOURCE_ID)
        assertTrue(storage.clearWebChallengeUserAgentInSession(BILIMANGA_MANGA_SOURCE_ID, session))
        assertNull(storage.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID), "the clear is never undone")
    }

    @Test
    fun aStagedCredentialKeepsTheLegacyOneToPutBack() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val delegate = KeyValuePluginStorage(values)
        delegate.setCredential(LEGACY_BILIMANGA_MANGA_STORAGE_ID, PluginCredential("member", "legacy"))
        val storage = MigratingPluginStorage(delegate, values)
        val session = storage.cookieSession(BILIMANGA_MANGA_SOURCE_ID)
        assertTrue(storage.stageCredentialInCookieSession(BILIMANGA_MANGA_SOURCE_ID, session, PluginCredential("typed", "unverified")))
        assertEquals(PluginCredential("typed", "unverified"), storage.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertTrue(storage.unstageCredentialInCookieSession(BILIMANGA_MANGA_SOURCE_ID, session))
        assertEquals(PluginCredential("member", "legacy"), storage.getCredential(BILIMANGA_MANGA_SOURCE_ID))
    }

    @Test
    fun aRawPreferenceNamedLikeTheMarkerNeverStopsTheFirstMigration() = runTest {
        val values = InMemoryPluginKeyValueStore()
        val delegate = KeyValuePluginStorage(values)
        delegate.setCookie(LEGACY_BILIMANGA_MANGA_STORAGE_ID, cookie("sid", "legacy"))
        // An older build kept a plugin's preferences as raw `source.<id>.<name>` keys.
        values.putString("source.$BILIMANGA_MANGA_SOURCE_ID.cookies.session", "kept-by-an-older-build")
        val storage = MigratingPluginStorage(delegate, values)
        assertEquals(listOf("sid"), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID).map { it.name })
    }

    @Test
    fun expiredCookiesAreDroppedThroughTheWrapper() = runTest {
        val delegate = KeyValuePluginStorage(InMemoryPluginKeyValueStore())
        val storage = MigratingPluginStorage(delegate, mapStore(mutableMapOf()))
        storage.setCookie(42L, cookie("old", "1").copy(expiresAtEpochMillis = 100L))
        storage.setCookie(42L, cookie("live", "1"))
        storage.deleteExpiredCookies(42L, nowEpochMillis = 200L)
        assertEquals(listOf("live"), delegate.getCookies(42L).map { it.name })
        storage.setCookie(42L, cookie("old", "1").copy(expiresAtEpochMillis = 100L))
        assertTrue(storage.deleteExpiredCookiesInSession(42L, storage.cookieSession(42L), nowEpochMillis = 200L))
        assertEquals(listOf("live"), delegate.getCookies(42L).map { it.name })
    }

    @Test
    fun removingAReservedNameLeavesNoMigrationBehind() = runTest {
        val markers = mutableMapOf<String, String>()
        val storage = MigratingPluginStorage(KeyValuePluginStorage(InMemoryPluginKeyValueStore()), mapStore(markers))
        assertFailsWith<IllegalArgumentException> { storage.removePreference(BILIMANGA_MANGA_SOURCE_ID, "cookies") }
        assertFailsWith<IllegalArgumentException> { storage.removePreference(BILIMANGA_MANGA_SOURCE_ID, "Credential.Password") }
        assertTrue(markers.isEmpty(), "no migration marker: $markers")
    }

    private fun mapStore(values: MutableMap<String, String>): KeyValueStore = object : KeyValueStore {
        override suspend fun getString(key: String): String? = values[key]
        override suspend fun putString(key: String, value: String) {
            values[key] = value
        }
        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    @Test
    fun explicitClearDoesNotResurrectLegacyState() = runTest {
        val delegate = RecordingPluginStorage().apply {
            credentials[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = PluginCredential("member", "secret")
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("session", "legacy"))
            preferences[LEGACY_BILIMANGA_MANGA_STORAGE_ID to "sessionToken"] = "legacy-token"
            userAgents[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = "Legacy Browser"
        }
        val markers = InMemoryPluginKeyValueStore()
        val storage = MigratingPluginStorage(delegate, markers)

        storage.clearCredential(BILIMANGA_MANGA_SOURCE_ID)
        storage.clearCookies(BILIMANGA_MANGA_SOURCE_ID)
        storage.removePreference(BILIMANGA_MANGA_SOURCE_ID, "sessionToken")

        assertNull(storage.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertEquals(emptyList(), storage.getCookies(BILIMANGA_MANGA_SOURCE_ID))
        assertNull(storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, "sessionToken"))
        assertNull(storage.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID))

        val reconstructed = MigratingPluginStorage(delegate, markers)
        assertNull(reconstructed.getCredential(BILIMANGA_MANGA_SOURCE_ID))
        assertEquals(emptyList(), reconstructed.getCookies(BILIMANGA_MANGA_SOURCE_ID))
        assertNull(reconstructed.getPreference(BILIMANGA_MANGA_SOURCE_ID, "sessionToken"))
        assertNull(reconstructed.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID))
    }

    @Test
    fun proxyAndBrowserUserAgentMigrateOnTheirOwnFirstAccess() = runTest {
        val delegate = RecordingPluginStorage().apply {
            preferences[LEGACY_BILIMANGA_MANGA_STORAGE_ID to ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE] = "on"
            userAgents[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = "Legacy Browser"
        }
        val storage = MigratingPluginStorage(delegate, InMemoryPluginKeyValueStore())

        assertEquals(
            "on",
            storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE),
        )
        assertEquals("Legacy Browser", storage.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID))
    }

    @Test
    fun persistentMigrationMarkersNeverEnterSensitiveStorage() = runTest {
        val delegate = RecordingPluginStorage().apply {
            credentials[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = PluginCredential("member", "secret")
            cookies[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = mutableListOf(cookie("session", "legacy"))
            preferences[
                LEGACY_BILIMANGA_MANGA_STORAGE_ID to ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE
            ] = "on"
            userAgents[LEGACY_BILIMANGA_MANGA_STORAGE_ID] = "Legacy Browser"
        }
        val markers = RecordingPluginKeyValueStore()
        val storage = MigratingPluginStorage(delegate, markers)

        storage.getCredential(BILIMANGA_MANGA_SOURCE_ID)
        storage.getCookies(BILIMANGA_MANGA_SOURCE_ID)
        storage.getPreference(BILIMANGA_MANGA_SOURCE_ID, ConfiguredPluginProxyResolver.SOURCE_PROXY_PREFERENCE)
        storage.getWebChallengeUserAgent(BILIMANGA_MANGA_SOURCE_ID)

        assertFalse(markers.accessedKeys.isEmpty())
        assertEquals(emptyList(), markers.accessedKeys.filter(::isSensitivePluginKey))
    }

    private fun cookie(name: String, value: String): PluginCookie = PluginCookie(
        name = name,
        value = value,
        domain = "www.bilimanga.net",
        secure = true,
    )
}

private class RecordingPluginKeyValueStore : KeyValueStore {
    private val values = mutableMapOf<String, String>()
    val accessedKeys = mutableListOf<String>()

    override suspend fun getString(key: String): String? {
        accessedKeys += key
        return values[key]
    }

    override suspend fun putString(key: String, value: String) {
        accessedKeys += key
        values[key] = value
    }

    override suspend fun remove(key: String) {
        accessedKeys += key
        values.remove(key)
    }
}

private class RecordingPluginStorage : PluginStorage, CookieJarCopyingPluginStorage {
    val preferences = mutableMapOf<Pair<Long, String>, String>()
    val credentials = mutableMapOf<Long, PluginCredential>()
    val cookies = mutableMapOf<Long, MutableList<PluginCookie>>()
    val userAgents = mutableMapOf<Long, String>()
    val credentialReads = mutableListOf<Long>()

    override suspend fun getPreference(sourceId: Long, key: String): String? = preferences[sourceId to key]
    override suspend fun setPreference(sourceId: Long, key: String, value: String) {
        preferences[sourceId to key] = value
    }
    override suspend fun removePreference(sourceId: Long, key: String) {
        preferences.remove(sourceId to key)
    }

    override suspend fun getCredential(sourceId: Long): PluginCredential? {
        credentialReads += sourceId
        return credentials[sourceId]
    }
    override suspend fun setCredential(sourceId: Long, credential: PluginCredential) {
        credentials[sourceId] = credential
    }
    override suspend fun clearCredential(sourceId: Long) {
        credentials.remove(sourceId)
    }

    override suspend fun getCookies(sourceId: Long): List<PluginCookie> = cookies[sourceId].orEmpty().toList()
    override suspend fun setCookie(sourceId: Long, cookie: PluginCookie) {
        val stored = cookies.getOrPut(sourceId) { mutableListOf() }
        stored.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
        stored += cookie
    }
    override suspend fun deleteCookie(sourceId: Long, name: String, domain: String) {
        cookies[sourceId]?.removeAll { it.name == name && it.domain == domain }
    }
    override suspend fun clearCookies(sourceId: Long) {
        cookies.remove(sourceId)
        userAgents.remove(sourceId)
        sessions[sourceId] = sessions[sourceId].orEmpty() + "+"
    }

    val sessions = mutableMapOf<Long, String>()
    override suspend fun cookieSession(sourceId: Long): String = sessions[sourceId].orEmpty()
    override suspend fun renewCookieSession(sourceId: Long): String =
        (sessions[sourceId].orEmpty() + "+").also { sessions[sourceId] = it }
    override suspend fun renewCookieSessionDeleting(sourceId: Long, name: String, domain: String): String =
        renewCookieSession(sourceId).also { deleteCookie(sourceId, name, domain) }
    override suspend fun commitInCookieSession(
        sourceId: Long,
        session: String,
        preferences: Map<String, String?>,
        userAgent: String?,
        cookies: List<PluginCookie>,
    ): String? {
        if (cookieSession(sourceId) != session) return null
        cookies.forEach { setCookie(sourceId, it) }
        preferences.forEach { (key, value) -> if (value == null) removePreference(sourceId, key) else setPreference(sourceId, key, value) }
        if (userAgent == null) clearWebChallengeUserAgent(sourceId) else setWebChallengeUserAgent(sourceId, userAgent)
        return renewCookieSession(sourceId)
    }
    override suspend fun renewCookieSessionIf(sourceId: Long, session: String): String? =
        if (cookieSession(sourceId) != session) null else renewCookieSession(sourceId)
    override suspend fun setCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential?): Boolean {
        if (cookieSession(sourceId) != session) return false
        if (credential == null) clearCredential(sourceId) else setCredential(sourceId, credential)
        return true
    }
    override suspend fun stageCredentialInCookieSession(sourceId: Long, session: String, credential: PluginCredential): Boolean {
        if (cookieSession(sourceId) != session) return false
        credentials[sourceId] = credential
        return true
    }
    override suspend fun unstageCredentialInCookieSession(sourceId: Long, session: String): Boolean =
        cookieSession(sourceId) == session
    override suspend fun clearWebChallengeUserAgentInSession(sourceId: Long, session: String): Boolean =
        (cookieSession(sourceId) == session).also { if (it) userAgents.remove(sourceId) }
    override suspend fun setPreferenceInSession(sourceId: Long, session: String, key: String, value: String): Boolean =
        (cookieSession(sourceId) == session).also { if (it) preferences[sourceId to key] = value }
    override suspend fun migrateUserAgent(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    ) {
        if (migrated()) return
        if (targetId !in userAgents) userAgents[legacyId]?.let { userAgents[targetId] = it }
        markMigrated()
    }

    override suspend fun migrateCredential(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
    ) {
        if (migrated()) return
        credentialReads += targetId
        if (targetId !in credentials) {
            credentialReads += legacyId
            credentials[legacyId]?.let { credentials[targetId] = it }
        }
        markMigrated()
    }
    override suspend fun clearCookiesInSession(sourceId: Long, session: String): String? {
        if (cookieSession(sourceId) != session) return null
        clearCookies(sourceId)
        return cookieSession(sourceId)
    }
    override suspend fun setCookieInSession(sourceId: Long, session: String, cookie: PluginCookie): Boolean =
        (cookieSession(sourceId) == session).also { if (it) setCookie(sourceId, cookie) }
    override suspend fun deleteExpiredCookiesInSession(sourceId: Long, session: String, nowEpochMillis: Long): Boolean =
        cookieSession(sourceId) == session

    override suspend fun deleteCookieExactInSession(
        sourceId: Long,
        session: String,
        name: String,
        domain: String,
        path: String,
    ): Boolean = (cookieSession(sourceId) == session).also {
        if (it) cookies[sourceId]?.removeAll { c -> c.name == name && c.domain == domain && c.path == path }
    }

    override suspend fun migrateCookieJar(
        targetId: Long,
        legacyId: Long,
        migrated: suspend () -> Boolean,
        markMigrated: suspend () -> Unit,
        check: (List<PluginCookie>) -> Unit,
    ) {
        if (migrated()) return
        val current = cookies[targetId].orEmpty()
        val legacy = if (current.isEmpty() && sessions[targetId].isNullOrEmpty()) cookies[legacyId].orEmpty() else emptyList()
        val jar = legacy.ifEmpty { current }
        check(jar)
        if (legacy.isNotEmpty()) cookies[targetId] = jar.toMutableList()
        markMigrated()
    }

    override suspend fun getWebChallengeUserAgent(sourceId: Long): String? = userAgents[sourceId]
    override suspend fun setWebChallengeUserAgent(sourceId: Long, userAgent: String) {
        userAgents[sourceId] = userAgent
    }
    override suspend fun clearWebChallengeUserAgent(sourceId: Long) {
        userAgents.remove(sourceId)
    }
}
