package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastText
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.help_toast_logs_cancelled
import omnisign.composeapp.generated.resources.help_toast_logs_exported
import omnisign.composeapp.generated.resources.help_toast_logs_failed

/**
 * The toast that tells the user how an export of the logs ended ([outcome]): that the logs were exported, that the
 * export was cancelled, or why it failed, which stays up longer so that the reason can be read.
 *
 * @param outcome How the export ended.
 * @return The toast to show.
 */
internal fun logExportToast(outcome: SaveOutcome): ToastMessage = when (outcome) {
	is SaveOutcome.Saved, is SaveOutcome.SavedNameUnknown ->
		ToastMessage(ToastText.Resource(Res.string.help_toast_logs_exported))

	SaveOutcome.Cancelled -> ToastMessage(ToastText.Resource(Res.string.help_toast_logs_cancelled))

	is SaveOutcome.Failed -> ToastMessage(
		ToastText.Resource(Res.string.help_toast_logs_failed, listOf(outcome.reason)),
		duration = ToastDuration.Long,
	)
}
