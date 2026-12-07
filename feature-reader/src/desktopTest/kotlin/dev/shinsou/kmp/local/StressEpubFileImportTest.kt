package dev.shinsou.kmp.local

import java.io.File
import kotlin.test.Test

/**
 * docs/architecture/0012 stage T1, for files made elsewhere (the Python generator of `scripts/stress-epub/`): imports the EPUB
 * `SHINSOU_STRESS_FILE=<path>` twice, as rich text and with the EPUB layout kept, opens its chapters, and records the same numbers as
 * [ExtremeEpubStressTest] in `build/reports/0012-stress.txt`. Off unless the variable is set; set the heap with `SHINSOU_PERF_HEAP`.
 * The file is only read, never changed or deleted.
 */
class StressEpubFileImportTest {
    @Test
    fun theFileOfTheEnvironmentImportsAndItsChaptersOpen() {
        val path = System.getenv("SHINSOU_STRESS_FILE")?.takeIf { it.isNotBlank() } ?: return
        val file = File(path)
        require(file.isFile) { "SHINSOU_STRESS_FILE is not a file: $path" }
        println("== file ${file.name} (${file.length() / MIB} MiB, max heap ${Runtime.getRuntime().maxMemory() / MIB} MB)")
        val modes = System.getenv("SHINSOU_STRESS_MODES")?.split(',')?.map { it.trim().uppercase() }
        StressMode.entries.filter { modes == null || it.name in modes || it.name.substringBefore('_') in modes }.forEach { mode ->
            val record = ExtremeStressHarness.run(file.name, mode, file.name, StressFileSource(file))
            ExtremeStressHarness.write(listOf(record))
        }
    }
}
