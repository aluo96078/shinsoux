package dev.shinsou.kmp.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.shinsou.kmp.ui.core.dismissKeyboardOnMobileBlankTap
import dev.shinsou.kmp.ui.i18n.LocalShinsouStrings
import dev.shinsou.kmp.ui.i18n.StringKey
import dev.shinsou.kmp.ui.i18n.text

// 0008 §7-5: from SettingsScreen; the library and the settings both name categories with it.
@Composable
public fun CategoryNameDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    failed: Boolean = false,
    busy: Boolean = false,
) {
    val strings = LocalShinsouStrings.current
    AlertDialog(
        modifier = Modifier.dismissKeyboardOnMobileBlankTap(),
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text(strings.text(StringKey.CATEGORY_NAME)) },
                singleLine = true,
                enabled = !busy,
                isError = failed,
                supportingText = if (failed) {
                    { Text(strings.text(StringKey.THE_OPERATION_COULD_NOT_BE_COMPLETED)) }
                } else {
                    null
                },
            )
        },
        confirmButton = {
            TextButton(enabled = value.isNotBlank() && !busy, onClick = onConfirm) { Text(strings.save) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(strings.cancel) } },
    )
}
