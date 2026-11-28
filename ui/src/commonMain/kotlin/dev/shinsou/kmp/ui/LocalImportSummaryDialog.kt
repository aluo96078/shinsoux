package dev.shinsou.kmp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.shinsou.kmp.contract.LocalBatchImportLog
import dev.shinsou.kmp.contract.LocalImportSkipReason
import dev.shinsou.kmp.contract.ZipNameEncoding
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

/** How many failed or skipped files the summary names before it says how many more there are. */
internal const val IMPORT_SUMMARY_MAX_LINES: Int = 40

/**
 * What a batch import did (docs/architecture/0011 section 8): the lines of its summary, in the user's language. The counts, then each failure with
 * its reason, then each skipped entry with why.
 */
internal class LocalImportSummaryText(
    val counts: String,
    val failedHeading: String?,
    val failed: List<String>,
    val skippedHeading: String?,
    val skipped: List<String>,
    /** The offer to read the names inside the ZIPs as another code page ([ZipNameEncoding]); null when no ZIP of the batch had names that needed one. */
    val nameEncoding: NameEncodingOffer? = null,
)

/** The choice of a code page for the names inside a ZIP: [heading], a [hint] of what choosing does, and one [options] entry for each encoding, the one used now [NameEncodingOption.selected]. */
internal class NameEncodingOffer(val heading: String, val hint: String, val options: List<NameEncodingOption>)

internal class NameEncodingOption(val encoding: ZipNameEncoding, val label: String, val selected: Boolean)

internal fun importSummaryText(log: LocalBatchImportLog, strings: ShinsouStrings): LocalImportSummaryText {
    val failed = log.failed.map { failure ->
        // A failure nothing is known of is not shown by its own words (English, and they may quote the user's files or the machine's paths).
        val reason = localWorkFailureText(failure.error, strings) ?: strings.text(StringKey.IMPORT_SUMMARY_UNKNOWN_FAILURE)
        "${failure.name}\n$reason"
    }
    val skipped = log.skipped.map { entry -> "${entry.name}\n${strings.text(skipKey(entry.reason))}" }
    return LocalImportSummaryText(
        counts = strings.text(StringKey.IMPORT_SUMMARY_COUNTS, log.imported.size, log.failed.size, log.skipped.size),
        failedHeading = strings.text(StringKey.IMPORT_SUMMARY_FAILED_HEADING).takeIf { failed.isNotEmpty() },
        failed = failed.capped(strings),
        skippedHeading = strings.text(StringKey.IMPORT_SUMMARY_SKIPPED_HEADING).takeIf { skipped.isNotEmpty() },
        skipped = skipped.capped(strings),
        nameEncoding = nameEncodingOffer(log, strings),
    )
}

/** Offered when a ZIP of the batch had names that were not UTF-8 (guessed or chosen): the user can have them read as another code page. */
private fun nameEncodingOffer(log: LocalBatchImportLog, strings: ShinsouStrings): NameEncodingOffer? =
    if (!log.legacyNames && log.nameEncoding == ZipNameEncoding.AUTO) {
        null
    } else {
        NameEncodingOffer(
            heading = strings.text(StringKey.IMPORT_NAME_ENCODING_HEADING),
            hint = strings.text(StringKey.IMPORT_NAME_ENCODING_HINT),
            options = ZipNameEncoding.entries.map { NameEncodingOption(it, strings.text(nameEncodingKey(it)), selected = it == log.nameEncoding) },
        )
    }

private fun nameEncodingKey(encoding: ZipNameEncoding): StringKey = when (encoding) {
    ZipNameEncoding.AUTO -> StringKey.IMPORT_NAME_ENCODING_AUTO
    ZipNameEncoding.UTF_8 -> StringKey.IMPORT_NAME_ENCODING_UTF8
    ZipNameEncoding.GBK -> StringKey.IMPORT_NAME_ENCODING_GBK
    ZipNameEncoding.BIG5 -> StringKey.IMPORT_NAME_ENCODING_BIG5
    ZipNameEncoding.SHIFT_JIS -> StringKey.IMPORT_NAME_ENCODING_SJIS
    ZipNameEncoding.CP437 -> StringKey.IMPORT_NAME_ENCODING_CP437
}

private fun skipKey(reason: LocalImportSkipReason): StringKey = when (reason) {
    LocalImportSkipReason.UNSUPPORTED_TYPE -> StringKey.IMPORT_SKIP_UNSUPPORTED
    LocalImportSkipReason.NESTED_ARCHIVE -> StringKey.IMPORT_SKIP_NESTED_ARCHIVE
    LocalImportSkipReason.USER_SKIPPED -> StringKey.IMPORT_SKIP_USER
    LocalImportSkipReason.NOTE_TEXT -> StringKey.IMPORT_SKIP_NOTE_TEXT
    LocalImportSkipReason.INVALID_ENTRY -> StringKey.IMPORT_SKIP_INVALID_ENTRY
    LocalImportSkipReason.DUPLICATE -> StringKey.IMPORT_SKIP_DUPLICATE
}

private fun List<String>.capped(strings: ShinsouStrings): List<String> =
    if (size <= IMPORT_SUMMARY_MAX_LINES) this else take(IMPORT_SUMMARY_MAX_LINES) + strings.text(StringKey.IMPORT_SUMMARY_MORE, size - IMPORT_SUMMARY_MAX_LINES)

/** The dialog that tells the user how a batch import went; [LocalImportActivity.summary] is what it shows. */
@Composable
internal fun LocalImportSummaryDialog(shown: Boolean) {
    val log = LocalImportActivity.summary?.takeIf { shown } ?: return
    val strings = LocalShinsouStrings.current
    val text = importSummaryText(log, strings)
    AlertDialog(
        onDismissRequest = LocalImportActivity::dismissSummary,
        modifier = Modifier.testTag("local-import-summary"),
        title = { Text(strings.text(StringKey.IMPORT_SUMMARY_TITLE)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text.counts, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("local-import-summary-counts"))
                text.failedHeading?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error) }
                text.failed.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                text.skippedHeading?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                text.skipped.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                text.nameEncoding?.let { offer ->
                    Text(offer.heading, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                    Text(offer.hint, style = MaterialTheme.typography.bodySmall)
                    offer.options.forEach { option ->
                        TextButton(
                            onClick = { LocalImportActivity.retryWithNameEncoding(option.encoding) },
                            modifier = Modifier.testTag("local-import-name-encoding-${option.encoding.name}"),
                        ) { Text(if (option.selected) "✓ ${option.label}" else option.label) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = LocalImportActivity::dismissSummary) { Text(strings.text(StringKey.CLOSE)) } },
    )
}
