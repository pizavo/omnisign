package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Dialog
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Modal dialog that prompts the user for a password or PIN.
 *
 * Rendered when the [cz.pizavo.omnisign.ui.platform.PasswordDialogController]
 * posts a [cz.pizavo.omnisign.ui.platform.PasswordDialogRequest]. The dialog blocks
 * the DSS background thread until the user confirms or cancels.
 *
 * The password field receives focus automatically when the dialog opens, and pressing
 * Enter / Done on the keyboard confirms the dialog when the field is non-empty.
 *
 * The text field needs the typed text as it is, so it is kept bare in this composable alone, for as long
 * as the dialog is shown, and leaves it wrapped in [Sensitive].
 *
 * @param title Dialog title text.
 * @param prompt Descriptive message explaining what the password is for.
 * @param onConfirm Called with the entered password when the user clicks Confirm or presses Enter.
 * @param onCancel Called when the user dismisses the dialog without entering a password.
 */
@Composable
fun PasswordDialog(
	title: String,
	prompt: String,
	onConfirm: (Sensitive<String>) -> Unit,
	onCancel: () -> Unit,
) {
	var password by remember { mutableStateOf("") }
	val focusRequester = remember { FocusRequester() }

	LaunchedEffect(Unit) {
		focusRequester.requestFocus()
	}

	Dialog(
		onDismissRequest = onCancel,
		modifier = Modifier.widthIn(min = 360.dp, max = 460.dp),
		showToast = false,
	) {
		Column(modifier = Modifier.padding(24.dp)) {
			Text(text = title, style = LumoTheme.typography.h3)

			Spacer(modifier = Modifier.height(12.dp))

			Text(
				text = prompt,
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)

			Spacer(modifier = Modifier.height(16.dp))

			UnderlinedTextField(
				value = password,
				onValueChange = { password = it },
				singleLine = true,
				visualTransformation = PasswordVisualTransformation(),
				label = { Text(stringResource(Res.string.label_password)) },
				keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
				keyboardActions = KeyboardActions(
					onDone = { if (password.isNotEmpty()) onConfirm(password.sensitive()) },
				),
				modifier = Modifier
					.fillMaxWidth()
					.focusRequester(focusRequester),
			)

			Spacer(modifier = Modifier.height(20.dp))

			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.spacedBy(8.dp, alignment = androidx.compose.ui.Alignment.End),
			) {
				Button(
					text = stringResource(Res.string.action_cancel),
					variant = ButtonVariant.SecondaryOutlined,
					onClick = onCancel,
				)
				Button(
					text = stringResource(Res.string.action_confirm),
					variant = ButtonVariant.Primary,
					enabled = password.isNotEmpty(),
					onClick = { onConfirm(password.sensitive()) },
				)
			}
		}
	}
}
