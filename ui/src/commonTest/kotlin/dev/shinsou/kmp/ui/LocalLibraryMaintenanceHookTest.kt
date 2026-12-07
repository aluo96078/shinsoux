package dev.shinsou.kmp.ui

import dev.shinsou.kmp.contract.LocalLibraryMaintenance
import dev.shinsou.kmp.data.ShinsouRepository
import dev.shinsou.kmp.domain.model.Chapter
import dev.shinsou.kmp.domain.model.LOCAL_SOURCE_ID
import dev.shinsou.kmp.domain.model.MainSection
import dev.shinsou.kmp.domain.model.Manga
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import kotlin.test.Test
import kotlin.coroutines.coroutineContext
import kotlin.test.assertEquals
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/** The shell tells the background conversion of local texts which title is open in the reader, and shows its notice. */
class LocalLibraryMaintenanceHookTest {
    private class FakeMaintenance : LocalLibraryMaintenance {
        val converted = MutableStateFlow(0)
        var openProvider: () -> Set<Long> = { emptySet() }
        override val convertedTitles: StateFlow<Int> get() = converted
        override fun acknowledgeConvertedTitles() {
            converted.value = 0
        }
        override fun setOpenTitles(provider: () -> Set<Long>) {
            openProvider = provider
        }
    }

    private fun shell(scope: TestScope, repository: ShinsouRepository, maintenance: FakeMaintenance, shown: MutableList<String>) =
        ShinsouAppState(
            repository = repository,
            appServices = object : ShinsouAppServices {
                override val localLibraryMaintenance: LocalLibraryMaintenance = maintenance
            },
            autoBackupService = null,
            environment = HolderEnvironment(
                scope = scope,
                messages = AppMessages({ shinsouStringsFor("zh-TW") }) { shown += it },
                workDispatcher = StandardTestDispatcher(scope.testScheduler),
            ),
            start = ShellStart(MainSection.LIBRARY, appLocked = false, downloadsPaused = false, dismissMobileInput = {}),
        )

    @Test
    fun theTitleOpenInTheReaderIsTheOneTheConversionWaitsFor() = runTest {
        val repository = ShinsouRepository()
        val manga = repository.upsertManga(Manga(source = LOCAL_SOURCE_ID, url = "local://typed/v1/x", title = "t", favorite = true))
        val chapter = repository.upsertChapter(Chapter(mangaId = manga.id, url = "local://typed/v1/x/y/z", name = "c"))
        val maintenance = FakeMaintenance()
        val app = shell(this, repository, maintenance, mutableListOf())

        assertEquals(emptySet(), maintenance.openProvider())
        app.openReader(manga.id, chapter.id)
        assertEquals(setOf(manga.id), maintenance.openProvider())
        coroutineContext.cancelChildren()
    }

    @Test
    fun aConversionIsAnnouncedOnceInTheLanguageOfTheApp() = runTest {
        val shown = mutableListOf<String>()
        val maintenance = FakeMaintenance()
        shell(this, ShinsouRepository(), maintenance, shown)
        advanceUntilIdle()
        assertEquals(emptyList(), shown)

        maintenance.converted.value = 3
        advanceUntilIdle()

        assertEquals(listOf("已將 3 本書依章節重新整理"), shown)
        assertEquals(0, maintenance.converted.value, "taken: it is not shown again")
        coroutineContext.cancelChildren()
    }
}
