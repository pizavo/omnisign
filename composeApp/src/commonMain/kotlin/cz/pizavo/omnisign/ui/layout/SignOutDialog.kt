package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.AlertDialog
import cz.pizavo.omnisign.lumo.components.BasicAlertDialog
import cz.pizavo.omnisign.lumo.components.Surface
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.progressindicators.CircularProgressIndicator
import cz.pizavo.omnisign.ui.model.SignOutStatus
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.logout_failed_text
import omnisign.composeapp.generated.resources.logout_failed_title
import omnisign.composeapp.generated.resources.logout_in_progress
import omnisign.composeapp.generated.resources.logout_retry
import org.jetbrains.compose.resources.stringResource

/**
 * Shows a sign-out while the server has yet to confirm it, and says so when the server did not.
 *
 * Nothing is shown at [SignOutStatus.IDLE]. At [SignOutStatus.SIGNING_OUT], a dialog that cannot be
 * dismissed says the sign-out is under way, so the app is not used on while the session ends. At
 * [SignOutStatus.FAILED], a dialog says that the server did not confirm the sign-out, that the user
 * is therefore still signed in, and that the app opened again in this browser would carry on with
 * the session, and offers to try again.
 *
 * @param status Where the sign-out stands.
 * @param onRetry Starts the sign-out again.
 * @param onDismiss Closes the report of a failed sign-out, leaving the user signed in.
 */
@Composable
fun SignOutDialog(status: SignOutStatus, onRetry: () -> Unit, onDismiss: () -> Unit) {
	when (status) {
		SignOutStatus.IDLE -> Unit

		SignOutStatus.SIGNING_OUT -> BasicAlertDialog(
			onDismissRequest = {},
			properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
		) {
			Surface(
				shape = RoundedCornerShape(16.dp),
				color = LumoTheme.colors.surface,
				shadowElevation = 4.dp,
			) {
				Row(
					modifier = Modifier.padding(24.dp),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(16.dp),
				) {
					CircularProgressIndicator(modifier = Modifier.size(24.dp))
					Text(
						text = stringResource(Res.string.logout_in_progress),
						style = LumoTheme.typography.body1,
						color = LumoTheme.colors.text,
					)
				}
			}
		}

		SignOutStatus.FAILED -> AlertDialog(
			onDismissRequest = onDismiss,
			onConfirmClick = onRetry,
			title = stringResource(Res.string.logout_failed_title),
			text = stringResource(Res.string.logout_failed_text),
			confirmButtonText = stringResource(Res.string.logout_retry),
			dismissButtonText = stringResource(Res.string.action_close),
			titleContentColor = LumoTheme.colors.error,
		)
	}
}
