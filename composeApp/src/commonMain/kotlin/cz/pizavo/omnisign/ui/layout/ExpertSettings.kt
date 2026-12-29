package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.AlertDialog
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Icon
import cz.pizavo.omnisign.lumo.components.LocalReadOnly
import cz.pizavo.omnisign.lumo.components.Text
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_cancel
import omnisign.composeapp.generated.resources.expertsettings_locked
import omnisign.composeapp.generated.resources.expertsettings_on
import omnisign.composeapp.generated.resources.expertsettings_question_agree
import omnisign.composeapp.generated.resources.expertsettings_question_end
import omnisign.composeapp.generated.resources.expertsettings_question_harm
import omnisign.composeapp.generated.resources.expertsettings_question_title
import omnisign.composeapp.generated.resources.expertsettings_turn_off
import omnisign.composeapp.generated.resources.expertsettings_turn_on
import omnisign.composeapp.generated.resources.icon_lock
import omnisign.composeapp.generated.resources.icon_lock_open
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Settings that are not for everybody, as a wrong value can do harm: the controls in [content] show their values, but
 * nothing can be changed until the user has turned on the expert mode and agreed to what that means.
 *
 * Any section of the settings dialog can wrap such controls in this, and one agreement unlocks all of them, so the
 * texts here name no particular setting. The agreement lives in the open dialog and nowhere else, so whoever shows the
 * dialog keeps [expertMode] in its composition: never in the configuration, in the app's preferences or in a ViewModel
 * that outlives the dialog. Turning the mode off locks the controls again and keeps what was changed.
 *
 * @param expertMode Whether the user has agreed since the dialog opened.
 * @param onExpertModeChange Called with `true` once the user has agreed, and with `false` when they turn the mode off.
 * @param content The controls, which are locked by [LocalReadOnly]. One that only takes a setting back to what is safe
 *   may stay usable without the mode, under the [LocalReadOnly] of the form around these settings.
 */
@Composable
fun ExpertSettings(expertMode: Boolean, onExpertModeChange: (Boolean) -> Unit, content: @Composable () -> Unit) {
	var asking by remember { mutableStateOf(false) }
	Row(
		modifier = Modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		val color = if (expertMode) LumoTheme.colors.warning else LumoTheme.colors.textSecondary
		Icon(
			painter = painterResource(if (expertMode) Res.drawable.icon_lock_open else Res.drawable.icon_lock),
			contentDescription = null,
			tint = color,
			modifier = Modifier.size(16.dp),
		)
		Text(
			text = stringResource(if (expertMode) Res.string.expertsettings_on else Res.string.expertsettings_locked),
			style = LumoTheme.typography.body2,
			color = color,
			modifier = Modifier.weight(1f),
		)
		Button(
			text = stringResource(
				if (expertMode) Res.string.expertsettings_turn_off else Res.string.expertsettings_turn_on,
			),
			variant = ButtonVariant.PrimaryOutlined,
			onClick = { if (expertMode) onExpertModeChange(false) else asking = true },
		)
	}
	Spacer(modifier = Modifier.height(16.dp))
	CompositionLocalProvider(LocalReadOnly provides (LocalReadOnly.current || !expertMode)) {
		content()
	}
	if (asking) {
		ExpertModeQuestion(
			onAgree = {
				asking = false
				onExpertModeChange(true)
			},
			onCancel = { asking = false },
		)
	}
}

/**
 * The dialog that says what the expert mode is and asks whether to turn it on.
 *
 * @param onAgree Called when the user agrees.
 * @param onCancel Called when the user cancels or closes the dialog.
 */
@Composable
private fun ExpertModeQuestion(onAgree: () -> Unit, onCancel: () -> Unit) {
	AlertDialog(
		onDismissRequest = onCancel,
		onConfirmClick = onAgree,
		title = stringResource(Res.string.expertsettings_question_title),
		text = stringResource(Res.string.expertsettings_question_harm) + "\n\n" +
			stringResource(Res.string.expertsettings_question_end),
		confirmButtonText = stringResource(Res.string.expertsettings_question_agree),
		dismissButtonText = stringResource(Res.string.action_cancel),
		titleContentColor = LumoTheme.colors.warning,
		textContentColor = LumoTheme.colors.text,
	)
}
