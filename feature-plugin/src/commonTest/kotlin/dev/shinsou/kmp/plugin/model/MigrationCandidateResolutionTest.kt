package dev.shinsou.kmp.plugin.model

import dev.shinsou.kmp.domain.model.SourceKey
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.shinsou.kmp.plugin.contracts.BrowseSource
import dev.shinsou.kmp.plugin.contracts.MigrationCandidate
import dev.shinsou.kmp.plugin.contracts.InstalledSourceIdentity
import dev.shinsou.kmp.plugin.contracts.SuggestedMigrationTarget
import dev.shinsou.kmp.plugin.contracts.resolvedAgainst

/** R5-1: from BrowseSearchTest (:ui), which keeps the migration targets the browse screen offers. */
class MigrationCandidateResolutionTest {
    @Test
    fun theInstalledSourceNamesTheTitlesCurrentSourceAndKind() {
        val novelKey = SourceKey(2, "zh.current", "1")
        val sources = listOf(
            BrowseSource(id = 1, name = "Legacy manga", language = "zh", contentType = PluginContentType.MANGA),
            BrowseSource(id = 2, name = "Legacy unknown", language = "zh"),
            BrowseSource(id = 3, name = "Current", language = "zh", sourceKey = novelKey, contentType = PluginContentType.NOVEL),
            BrowseSource(id = 4, name = "Other novel", language = "zh", sourceKey = SourceKey(2, "zh.other", "1"), contentType = PluginContentType.NOVEL),
        )
        val novel = MigrationCandidate(
            mangaId = 1, title = "書", currentSourceName = "zh.current", sourceId = 0,
            sourceKey = novelKey, remotePublicationId = "b", contentType = PluginContentType.NOVEL,
        )

        val resolved = novel.copy(contentType = PluginContentType.BOTH).resolvedAgainst(sources, emptyList())
        assertEquals("Current", resolved.currentSourceName)
        assertEquals(PluginContentType.NOVEL, resolved.contentType)
    }

    private val scoped = "all.mangadex~0123456789abcdef"

    private fun orphan(packageId: String = "all.mangadex", sourceId: String = "2499283") = MigrationCandidate(
        mangaId = 1, title = "T", currentSourceName = packageId, sourceId = -1,
        sourceKey = SourceKey(2, packageId, sourceId), remotePublicationId = "r",
    )

    private fun source(id: Long, packageId: String, sourceId: String) =
        BrowseSource(id = id, name = "S$id", language = "all", sourceKey = SourceKey(2, packageId, sourceId))

    private fun installed(installKey: String, publishedSourceId: String, localId: Long = 0L) =
        InstalledSourceIdentity(installKey, localId, publishedSourceId)

    private fun MigrationCandidate.suggestion(sources: List<BrowseSource>, installedSources: List<InstalledSourceIdentity>) =
        resolvedAgainst(sources, installedSources).suggestedTarget

    @Test
    fun orphanedBareKeyTitleIsSuggestedTheSameSourceOfTheScopedPackage() {
        val target = source(10, scoped, "2499283")
        val suggested = orphan().suggestion(
            listOf(source(11, "other.pkg", "2499283"), target),
            listOf(installed("other.pkg", "2499283"), installed(scoped, "2499283")),
        )
        assertEquals(SuggestedMigrationTarget(target.identityKey, "0123456789abcdef"), suggested)
    }

    @Test
    fun noSuggestionWhileTheBareKeyPackageIsStillInstalledListedOrNot() {
        val target = source(10, scoped, "2499283")
        val both = listOf(installed("all.mangadex", "2499283"), installed(scoped, "2499283"))
        assertEquals(null, orphan().suggestion(listOf(source(1, "all.mangadex", "2499283"), target), both))
        // Installed yet unauthorized: its sources are absent from the browse list.
        assertEquals(null, orphan().suggestion(listOf(target), both))
    }

    @Test
    fun noSuggestionForADifferentPackageOrSourceIdOrADeveloperBuild() {
        assertEquals(null, orphan().suggestion(listOf(source(10, "all.other~0123456789abcdef", "2499283")), listOf(installed("all.other~0123456789abcdef", "2499283"))))
        assertEquals(null, orphan().suggestion(listOf(source(10, scoped, "999")), listOf(installed(scoped, "999"))))
        assertEquals(null, orphan().suggestion(listOf(source(10, "all.mangadex~dev", "2499283")), listOf(installed("all.mangadex~dev", "2499283"))))
    }

    @Test
    fun noSuggestionForAScopedTitleOrAnAmbiguousMatch() {
        val target = source(10, scoped, "2499283")
        val installedTarget = installed(scoped, "2499283")
        assertEquals(null, orphan(packageId = "all.mangadex~ffffffffffffffff").suggestion(listOf(target), listOf(installedTarget)))
        val twinKey = "all.mangadex~aaaaaaaaaaaaaaaa"
        assertEquals(null, orphan().suggestion(listOf(target, source(12, twinKey, "2499283")), listOf(installedTarget, installed(twinKey, "2499283"))))
    }

    @Test
    fun anUnauthorizedTwinStillMakesTheMatchAmbiguous() {
        val target = source(10, scoped, "2499283")
        // The twin is installed but not authorized, so only the target is listed.
        val installedSources = listOf(installed(scoped, "2499283"), installed("all.mangadex~aaaaaaaaaaaaaaaa", "2499283"))
        assertEquals(null, orphan().suggestion(listOf(target), installedSources))
    }

    @Test
    fun theMatchMustBeListedToBeSuggested() {
        // Installed but not authorized (not listed): nothing the card could preselect.
        assertEquals(null, orphan().suggestion(emptyList(), listOf(installed(scoped, "2499283"))))
    }

    @Test
    fun aLegacyMangaTitleIsSuggestedTheProjectedSourceOfTheScopedPackage() {
        // A legacy (Long-keyed) favourite of a bare-key image package: source 2499283. Reinstalled
        // under a publisher, that source runs under a projected id and the row is orphaned.
        val projected = 0x4123_4567_89ab_cdefL
        val legacyTitle = MigrationCandidate(mangaId = 3, title = "M", currentSourceName = "2499283", sourceId = 2499283)
        val target = BrowseSource(id = projected, name = "MangaDex", language = "all")
        val suggested = legacyTitle.suggestion(listOf(target), listOf(installed(scoped, "2499283", localId = projected)))
        assertEquals(SuggestedMigrationTarget("legacy:$projected", "0123456789abcdef"), suggested)
    }

    @Test
    fun aLegacyTitleWhoseSourceIsStillInstalledOrAmbiguousGetsNoSuggestion() {
        val projected = 0x4123_4567_89ab_cdefL
        val legacyTitle = MigrationCandidate(mangaId = 3, title = "M", currentSourceName = "2499283", sourceId = 2499283)
        val target = BrowseSource(id = projected, name = "MangaDex", language = "all")
        // The bare package is still installed (unauthorized, so not listed).
        assertEquals(null, legacyTitle.suggestion(listOf(target), listOf(installed("all.mangadex", "2499283", localId = 2499283), installed(scoped, "2499283", localId = projected))))
        // Two scoped packages publish the same numeric source id: a legacy row cannot tell them apart.
        assertEquals(null, legacyTitle.suggestion(listOf(target), listOf(installed(scoped, "2499283", localId = projected), installed("other.pkg~0123456789abcdef", "2499283", localId = 5L))))
        // An imported file (no source) and the unset default never get one.
        assertEquals(null, legacyTitle.copy(sourceId = 0).suggestion(listOf(target), listOf(installed(scoped, "0", localId = projected))))
        // A legacy title is never offered a v2 source as its rebind target.
        assertEquals(null, legacyTitle.suggestion(listOf(source(projected, scoped, "2499283")), listOf(installed(scoped, "2499283", localId = projected))))
    }

    @Test
    fun aLegacyTitleOfAStringIdSourceIsMatchedByItsLegacyNumericId() {
        // A v2 image source published as "example.manga" with legacyLongId 77: the bare install ran it
        // as 77, which is what the legacy favourite recorded.
        val projected = 0x4123_4567_89ab_cdefL
        val legacyTitle = MigrationCandidate(mangaId = 4, title = "M", currentSourceName = "77", sourceId = 77)
        val target = BrowseSource(id = projected, name = "Example", language = "all")
        val reinstalled = InstalledSourceIdentity(scoped, projected, "example.manga", legacyNumericId = 77)
        assertEquals(
            SuggestedMigrationTarget("legacy:$projected", "0123456789abcdef"),
            legacyTitle.suggestion(listOf(target), listOf(reinstalled)),
        )
        // Another package whose numeric source id is 77 makes the number ambiguous.
        val numeric77 = installed("other.pkg~0123456789abcdef", "77", localId = 9L)
        assertEquals(null, legacyTitle.suggestion(listOf(target), listOf(reinstalled, numeric77)))
        // Matching by the string id alone would not find it; the published id is never read as the number.
        assertEquals(null, legacyTitle.suggestion(listOf(target), listOf(reinstalled.copy(legacyNumericId = null))))
    }
}
