package dev.shinsou.kmp.plugin.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ADR-0014 §3: the self-hosted server sources are host code that only parses server data. They
 * must never reach the sandboxed script runtime, its hosts or the plugin bridge, so a server can
 * never be used to execute code and a sandbox change can never widen what a server reaches.
 */
class ServerSourceIsolationTest {
    @Test
    fun serverPackageDoesNotUseTheSandboxedRuntime() {
        val sourceRoot = File("src")
        assertTrue(sourceRoot.isDirectory, "Gradle runs this module's tests in feature-plugin/")
        val files = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.invariantSeparatorsPath.contains("/kotlin/dev/shinsou/kmp/plugin/server/") }
            .filterNot { it.invariantSeparatorsPath.contains("Test/") }
            .toList()
        assertTrue(files.isNotEmpty(), "the server package sources were not found")
        val violations = files.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> FORBIDDEN.any { prefix -> line.trim().startsWith("import $prefix") || line.contains("$prefix.") && !line.trimStart().startsWith("*") } }
                .map { (index, line) -> "${file.invariantSeparatorsPath}:${index + 1}: ${line.trim()}" }
        }
        if (violations.isNotEmpty()) fail("plugin.server must not use the sandbox runtime:\n" + violations.joinToString("\n"))
    }

    private companion object {
        val FORBIDDEN = listOf(
            "dev.shinsou.kmp.plugin.runtime",
            "dev.shinsou.kmp.plugin.sandbox",
            "dev.shinsou.kmp.plugin.events",
            "dev.shinsou.kmp.plugin.browser",
        )
    }
}
