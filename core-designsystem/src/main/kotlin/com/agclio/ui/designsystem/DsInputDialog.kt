package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * FlClash-aligned centered single-field input dialog (`InputDialog` equivalent).
 *
 * Uses [DsConfirmDialog] with a single [DsTextField] or [DsPasswordField], live validation,
 * optional [unit] suffix, [digitsOnly] / [maxLength] / [isUrl] input discipline, and optional
 * [resetValue] support that swaps the secondary button from [dismissLabel] to [resetLabel]
 * whenever the current input diverges from [resetValue].
 */
@Composable
fun DsInputDialog(
    title: String,
    initialValue: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    placeholder: String? = null,
    label: String? = null,
    supportingText: String? = null,
    unit: String? = null,
    secret: Boolean = false,
    digitsOnly: Boolean = false,
    isUrl: Boolean = false,
    maxLength: Int? = null,
    showPasswordDescription: String = "Show",
    hidePasswordDescription: String = "Hide",
    singleLine: Boolean = true,
    resetValue: String? = null,
    resetLabel: String? = null,
    validator: ((String) -> String?)? = null,
    keyboardOptions: KeyboardOptions? = null,
    showFieldLabel: Boolean = true,
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }
    var touched by remember(initialValue) { mutableStateOf(false) }
    val errorText = remember(text, touched, validator) {
        if (touched) validator?.invoke(text) else null
    }
    val canSubmit = validator?.invoke(text) == null
    val canReset = resetValue != null && !resetLabel.isNullOrBlank() && text != resetValue

    val resolvedKeyboardOptions = keyboardOptions ?: when {
        secret -> KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        )
        digitsOnly -> KeyboardOptions(
            keyboardType = KeyboardType.Number,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        )
        isUrl -> KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        )
        else -> KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        )
    }

    fun filterInput(raw: String): String {
        var next = if (digitsOnly) raw.filter(Char::isDigit) else raw
        if (maxLength != null && maxLength > 0 && next.length > maxLength) {
            next = next.take(maxLength)
        }
        return next
    }

    fun submit() {
        touched = true
        if (validator?.invoke(text) == null) {
            onConfirm(text)
        }
    }

    DsConfirmDialog(
        title = title,
        confirmLabel = confirmLabel,
        dismissLabel = if (canReset) resetLabel.orEmpty() else dismissLabel,
        onConfirm = ::submit,
        onDismiss = {
            if (canReset && resetValue != null) {
                onConfirm(resetValue)
            } else {
                onDismiss()
            }
        },
        confirmEnabled = canSubmit,
    ) {
        if (secret) {
            DsPasswordField(
                value = text,
                onValueChange = {
                    text = filterInput(it)
                    touched = true
                },
                label = label ?: placeholder ?: title,
                showDescription = showPasswordDescription,
                hideDescription = hidePasswordDescription,
                modifier = Modifier.fillMaxWidth(),
                isError = errorText != null,
                supportingText = errorText ?: supportingText,
                showLabel = showFieldLabel,
                placeholder = placeholder,
                keyboardOptions = resolvedKeyboardOptions,
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        } else {
            DsTextField(
                value = text,
                onValueChange = {
                    text = filterInput(it)
                    touched = true
                },
                modifier = Modifier.fillMaxWidth(),
                label = label,
                showLabel = showFieldLabel,
                placeholder = placeholder,
                supportingText = errorText ?: supportingText,
                isError = errorText != null,
                singleLine = singleLine,
                keyboardOptions = resolvedKeyboardOptions,
                keyboardActions = KeyboardActions(onDone = { submit() }),
                trailingIcon = if (!unit.isNullOrBlank()) {
                    {
                        Text(
                            text = unit,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    }
                } else null,
            )
        }
    }
}
