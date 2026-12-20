package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType

/**
 * FlClash-aligned centered single-field input dialog (`InputDialog` equivalent).
 *
 * Uses [DsConfirmDialog] with a single [DsTextField] or [DsPasswordField], live validation, and
 * optional [resetValue] support that swaps the secondary button from [dismissLabel] to [resetLabel]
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
    secret: Boolean = false,
    showPasswordDescription: String = "Show",
    hidePasswordDescription: String = "Hide",
    singleLine: Boolean = true,
    resetValue: String? = null,
    resetLabel: String? = null,
    validator: ((String) -> String?)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
        imeAction = ImeAction.Done,
    ),
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }
    var touched by remember(initialValue) { mutableStateOf(false) }
    val errorText = remember(text, touched, validator) {
        if (touched) validator?.invoke(text) else null
    }
    val canSubmit = validator?.invoke(text) == null
    val canReset = resetValue != null && !resetLabel.isNullOrBlank() && text != resetValue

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
                    text = it
                    touched = true
                },
                label = label ?: placeholder ?: title,
                showDescription = showPasswordDescription,
                hideDescription = hidePasswordDescription,
                modifier = Modifier.fillMaxWidth(),
                isError = errorText != null,
                supportingText = errorText,
                keyboardOptions = keyboardOptions,
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        } else {
            DsTextField(
                value = text,
                onValueChange = {
                    text = it
                    touched = true
                },
                modifier = Modifier.fillMaxWidth(),
                label = label,
                placeholder = placeholder,
                supportingText = errorText,
                isError = errorText != null,
                singleLine = singleLine,
                keyboardOptions = keyboardOptions,
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        }
    }
}
