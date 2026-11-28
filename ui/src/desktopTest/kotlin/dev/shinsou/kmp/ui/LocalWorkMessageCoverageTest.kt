package dev.shinsou.kmp.ui

import dev.shinsou.kmp.local.LocalContentImportException
import dev.shinsou.kmp.local.LocalContentUnavailableException
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import dev.shinsou.kmp.ui.i18n.text
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 stage S8: no message the import and maintenance code throws for the user reaches the screen only in English. Every
 * message literal of [LocalContentImportException] and [LocalContentUnavailableException] in the local-content sources is thrown here (its
 * `$names` filled in), and what the screen shows must be a text of the language chosen, not the English one and not the generic lead
 * over an English detail.
 */
class LocalWorkMessageCoverageTest {
    private val sources = File("../feature-reader/src/commonMain/kotlin/dev/shinsou/kmp/local")
    private val literal = Regex("""(LocalContentImportException|LocalContentUnavailableException)\(\s*("(?:[^"\\]|\\.)*"(?:\s*\+\s*"(?:[^"\\]|\\.)*")*)""")

    /** A message literal, the exception class that carries it, and whether the call names a reason code (then the screen tells the reason). */
    private class Thrown(val file: String, val message: String, val unavailable: Boolean, val hasReason: Boolean)

    private fun messages(): List<Thrown> = sources.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
        val text = file.readText()
        literal.findAll(text).map { match ->
            val joined = Regex(""""((?:[^"\\]|\\.)*)"""").findAll(match.groupValues[2]).joinToString("") { it.groupValues[1] }
            val filled = joined.replace(Regex("""\$\{[^}]*}"""), "NAME").replace(Regex("""\$\w+"""), "NAME")
            val call = text.substring(match.range.last, minOf(text.length, match.range.last + CALL_TAIL_CHARS)).substringBefore("\n\n")
            Thrown(file.name, filled, match.groupValues[1] == "LocalContentUnavailableException", "LocalImportFailureReason" in call)
        }
    }.toList()

    @Test
    fun everyMessageTheLocalContentCodeThrowsIsToldInTheUsersLanguage() {
        val found = messages()
        assertTrue(found.size > 20, "found ${found.size} messages")
        val zhTw = shinsouStringsFor("zh-TW")
        val lead = zhTw.text(dev.shinsou.kmp.ui.i18n.StringKey.WORK_ERROR_GENERIC, "")
        val untold = found.filter { thrown ->
            val failure: Throwable =
                if (thrown.unavailable) LocalContentUnavailableException(thrown.message) else LocalContentImportException(thrown.message)
            val told = localWorkFailureText(failure, zhTw)
            // A message with a reason code where it is thrown is told by the reason (checked by the reason tests); the others by their text.
            !thrown.hasReason && (told == null || told.startsWith(lead) || thrown.message in told)
        }
        assertEquals(emptyList(), untold.map { "${it.file}: ${it.message}" })
    }

    private companion object {
        /** How far after its message a call is looked at for a reason code. */
        const val CALL_TAIL_CHARS: Int = 220
    }
}
