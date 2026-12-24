package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.*
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import cz.pizavo.omnisign.ui.model.TimestampDialogState
import cz.pizavo.omnisign.ui.model.TimestampType
import cz.pizavo.omnisign.ui.platform.VerticalScrollableColumn
import cz.pizavo.omnisign.ui.platform.isWebPlatform
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Modal dialog for extending a signed PDF to a higher PAdES level (timestamp / archival).
 *
 * The dialog adapts its content to the current [TimestampDialogState]:
 * - [TimestampDialogState.Inspecting]: progress indicator while the document's current level is read.
 * - [TimestampDialogState.Ready]: form with the timestamp type selector.
 * - [TimestampDialogState.Extending]: progress indicator.
 * - [TimestampDialogState.RevocationWarning]: revocation data warning with abort/continue options.
 * - [TimestampDialogState.RevocationNotRefreshed]: the extension obtained nothing newer than what was
 *   already embedded, offered for saving before the save prompt rather than reported after it.
 * - [TimestampDialogState.Success]: summary of the extension result.
 * - [TimestampDialogState.Error]: error message.
 *
 * @param state Current timestamp dialog state from [cz.pizavo.omnisign.ui.viewmodel.TimestampViewModel].
 * @param onFieldChange Called with a transform to update a field in the [TimestampDialogState.Ready] state.
 * @param onExtend Called when the user clicks the Extend button.
 * @param onAbortRevocation Called when the user clicks Abort on the revocation warning.
 * @param onAcceptRevocation Called when the user clicks Continue on the revocation warning.
 * @param onDismiss Called when the user cancels or closes the dialog.
 */
@Composable
fun TimestampDialog(
	state: TimestampDialogState,
	onFieldChange: ((TimestampDialogState.Ready) -> TimestampDialogState.Ready) -> Unit,
	onExtend: () -> Unit,
	onAbortRevocation: () -> Unit,
	onAcceptRevocation: () -> Unit,
	onDismiss: () -> Unit,
) {
	val inProgress = state is TimestampDialogState.Extending || state is TimestampDialogState.AwaitingSave
	Dialog(
		onDismissRequest = {
			if (!inProgress) onDismiss()
		},
		modifier = Modifier
			.widthIn(min = 480.dp, max = 620.dp)
			.heightIn(min = 300.dp, max = 500.dp),
	) {
		Column(modifier = Modifier.fillMaxSize()) {
			TimestampDialogHeader(
				onClose = onDismiss,
				closeable = !inProgress,
			)

			HorizontalDivider()

			Box(modifier = Modifier.weight(1f)) {
				when (state) {
					is TimestampDialogState.Idle -> {}
					is TimestampDialogState.Inspecting -> LoadingContent(stringResource(Res.string.timestamp_inspecting))
					is TimestampDialogState.Ready -> TimestampFormContent(
						state = state,
						onFieldChange = onFieldChange,
					)
					is TimestampDialogState.Extending -> LoadingContent(stringResource(Res.string.timestamp_extending))
					is TimestampDialogState.AwaitingSave -> LoadingContent(stringResource(Res.string.timestamp_extending))
					is TimestampDialogState.RevocationWarning -> TimestampRevocationWarningContent(state)
					is TimestampDialogState.RevocationNotRefreshed ->
						TimestampRevocationNotRefreshedContent(state)
					is TimestampDialogState.Success -> TimestampSuccessContent(state)
					is TimestampDialogState.Error -> ErrorContent(error = state.content)
				}
			}

			HorizontalDivider()

			TimestampDialogFooter(
				state = state,
				onExtend = onExtend,
				onAbortRevocation = onAbortRevocation,
				onAcceptRevocation = onAcceptRevocation,
				onDismiss = onDismiss,
			)
		}
	}
}

/**
 * Header row with the dialog title and close button.
 *
 * @param onClose Callback invoked when the close button is clicked.
 * @param closeable Whether the close button is enabled.
 */
@Composable
private fun TimestampDialogHeader(onClose: () -> Unit, closeable: Boolean) {
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Text(text = stringResource(Res.string.timestamp_dialog_title), style = LumoTheme.typography.h3)
		IconButton(
			variant = IconButtonVariant.Ghost,
			enabled = closeable,
			onClick = onClose,
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_x),
				contentDescription = stringResource(Res.string.action_close),
				modifier = Modifier.size(20.dp),
			)
		}
	}
}

/**
 * Form section for configuring the extension operation.
 *
 * Displays a dropdown of [TimestampType] options, each labelled by the change it performs
 * relative to the document's current level. Types in [TimestampDialogState.Ready.unavailableTypes]
 * are omitted because they do not apply at the current level.
 *
 * @param state Current [TimestampDialogState.Ready] state.
 * @param onFieldChange Called with a transform to update a field.
 */
@Composable
private fun TimestampFormContent(
	state: TimestampDialogState.Ready,
	onFieldChange: ((TimestampDialogState.Ready) -> TimestampDialogState.Ready) -> Unit,
) {
	Column(
		modifier = Modifier
			.fillMaxSize()
			.padding(horizontal = 24.dp, vertical = 16.dp),
		verticalArrangement = Arrangement.spacedBy(16.dp),
	) {
		DropdownSelector(
			selected = state.timestampType,
			options = TimestampType.entries.filterNot { it in state.unavailableTypes },
			onSelect = { type ->
				if (type != null) onFieldChange { it.copy(timestampType = type) }
			},
			label = { Text(stringResource(Res.string.timestamp_type_label)) },
			showNullOption = false,
			itemLabel = { it.label(state.currentLevel) },
			modifier = Modifier.fillMaxWidth(),
		)

		if (!state.ltMaterialUsable) {
			Row(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalAlignment = Alignment.Top,
			) {
				Icon(
					painter = painterResource(Res.drawable.icon_alert_warning),
					contentDescription = null,
					modifier = Modifier.padding(top = 2.dp).size(16.dp),
					tint = LumoTheme.colors.warning,
				)
				Text(
					text = stringResource(Res.string.timestamp_lt_material_unusable),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.textSecondary,
				)
			}
		}

		if (!isWebPlatform()) {
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(8.dp),
			) {
				Checkbox(
					checked = state.addToRenewalJob,
					onCheckedChange = { checked ->
						onFieldChange { it.copy(addToRenewalJob = checked) }
					},
				)
				Text(text = stringResource(Res.string.label_add_to_renewal_job), style = LumoTheme.typography.body2)
				InfoTooltip(
					text = stringResource(
						if (state.timestampType == TimestampType.ARCHIVAL_TIMESTAMP) {
							Res.string.timestamp_add_to_renewal_tooltip
						} else {
							Res.string.signing_add_to_renewal_job_owed_tooltip
						}
					),
				)
			}
		}
	}
}

/**
 * Warning content shown when an extension did not reach the level asked for, or could not obtain
 * revocation data that level needs.
 *
 * For a document below its level the level it reached and the one asked for are shown
 * ([TimestampDialogState.RevocationWarning.missedLevel]). Otherwise the explanation follows
 * [TimestampDialogState.RevocationWarning.outputHeld]: either the extension failed and continuing
 * falls back to B-T, or it produced a document that lacks some revocation data and continuing saves
 * that document as it is. Each warning is a [WarningRow], whose count of certificates lists them when
 * clicked, and the details DSS gave of a failure follow without the internal identifiers
 * [sanitizeDssDetails] removes, as [ErrorContent] shows them.
 *
 * @param state The [TimestampDialogState.RevocationWarning] state.
 */
@Composable
private fun TimestampRevocationWarningContent(state: TimestampDialogState.RevocationWarning) {
	VerticalScrollableColumn(
		modifier = Modifier.fillMaxSize(),
		contentPadding = PaddingValues(24.dp),
		verticalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Row(
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_alert_warning),
				contentDescription = null,
				modifier = Modifier.size(20.dp),
				tint = LumoTheme.colors.warning,
			)
			Text(
				text = stringResource(
					if (state.missedLevel != null) Res.string.timestamp_level_not_reached_title
					else Res.string.label_revocation_unavailable
				),
				style = LumoTheme.typography.h4,
			)
		}

		Spacer(modifier = Modifier.height(4.dp))

		Text(
			text = stringResource(
				when {
					state.missedLevel != null -> Res.string.timestamp_level_not_reached_body
					state.outputHeld -> Res.string.timestamp_revocation_incomplete_message
					else -> Res.string.timestamp_revocation_message
				}
			),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)

		state.missedLevel?.let { MissedLevelRows(reached = state.reachedLevel, requested = it) }

		Spacer(modifier = Modifier.height(8.dp))

		state.warnings.forEach { warning ->
			WarningRow(warning = warning)
		}

		if (!state.details.isNullOrBlank()) {
			SelectableContent {
				Text(
					text = sanitizeDssDetails(state.details),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.textSecondary,
				)
			}
		}
	}
}

/**
 * Content shown when the extension succeeded but obtained no revocation data newer than the
 * signature, so the document is unchanged in the respect the user asked about.
 *
 * Deliberately not framed as a failure: the output is sound and keeps its level, which is why saving
 * is the primary action here while it is the secondary one on
 * [TimestampDialogState.RevocationWarning]. What the screen is for is the fact that running the same
 * operation again now will achieve just as little — the warnings beneath name the time after which it
 * will not. Each warning is a [WarningRow], whose count of certificates lists them when clicked.
 *
 * @param state The state carrying the extension's warnings.
 */
@Composable
private fun TimestampRevocationNotRefreshedContent(state: TimestampDialogState.RevocationNotRefreshed) {
	Column(
		modifier = Modifier
			.fillMaxSize()
			.padding(24.dp),
		verticalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Row(
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_alert_warning),
				contentDescription = null,
				modifier = Modifier.size(20.dp),
				tint = LumoTheme.colors.warning,
			)
			Text(
				text = stringResource(Res.string.label_revocation_not_refreshed),
				style = LumoTheme.typography.h4,
			)
		}

		Spacer(modifier = Modifier.height(4.dp))

		Text(
			text = stringResource(Res.string.timestamp_revocation_not_refreshed_message),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)

		Spacer(modifier = Modifier.height(8.dp))

		state.warnings.forEach { warning ->
			WarningRow(warning = warning)
		}
	}
}

/**
 * Success summary shown after a successful extension operation.
 *
 * @param state The [TimestampDialogState.Success] state with result details.
 */
@Composable
private fun TimestampSuccessContent(state: TimestampDialogState.Success) {
	Column(
		modifier = Modifier
			.fillMaxSize()
			.padding(24.dp),
		verticalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Row(
			horizontalArrangement = Arrangement.spacedBy(6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_check),
				contentDescription = null,
				modifier = Modifier.size(20.dp),
				tint = LumoTheme.colors.success,
			)
			Text(text = stringResource(Res.string.timestamp_success_title), style = LumoTheme.typography.h4)
		}

		Spacer(modifier = Modifier.height(8.dp))

		Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(
				text = stringResource(Res.string.label_output_file),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			Text(text = state.outputFile, style = LumoTheme.typography.body2)
		}

		Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(
				text = stringResource(Res.string.timestamp_new_level_label),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			Text(text = shownLevel(state.newLevel), style = LumoTheme.typography.body2)
		}

		if (state.warnings.isNotEmpty()) {
			Spacer(modifier = Modifier.height(8.dp))
			state.warnings.forEach { warning ->
				WarningRow(warning = warning)
			}
		}
	}
}

/**
 * Footer with Cancel / Extend / Continue / Abort / Close buttons.
 *
 * @param state Current dialog state determining which buttons to show.
 * @param onExtend Called when the Extend button is clicked.
 * @param onAbortRevocation Called when Abort is clicked on the revocation warning.
 * @param onAcceptRevocation Called when Continue is clicked on the revocation warning.
 * @param onDismiss Called when Cancel or Close is clicked.
 */
@Composable
private fun TimestampDialogFooter(
	state: TimestampDialogState,
	onExtend: () -> Unit,
	onAbortRevocation: () -> Unit,
	onAcceptRevocation: () -> Unit,
	onDismiss: () -> Unit,
) {
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 10.dp),
		horizontalArrangement = Arrangement.spacedBy(8.dp, alignment = Alignment.End),
	) {
		when (state) {
			is TimestampDialogState.Ready -> {
				Button(
					text = stringResource(Res.string.action_cancel),
					variant = ButtonVariant.SecondaryOutlined,
					onClick = onDismiss,
				)
				Button(
					text = stringResource(Res.string.timestamp_extend_button),
					variant = ButtonVariant.Primary,
					onClick = onExtend,
				)
			}

			is TimestampDialogState.RevocationWarning -> {
				Button(
					text = stringResource(Res.string.action_continue_anyway),
					variant = ButtonVariant.SecondaryOutlined,
					onClick = onAcceptRevocation,
				)
				Button(
					text = stringResource(Res.string.action_abort),
					variant = ButtonVariant.Primary,
					onClick = onAbortRevocation,
				)
			}

			is TimestampDialogState.RevocationNotRefreshed -> {
				Button(
					text = stringResource(Res.string.action_abort),
					variant = ButtonVariant.SecondaryOutlined,
					onClick = onAbortRevocation,
				)
				Button(
					text = stringResource(Res.string.action_save),
					variant = ButtonVariant.Primary,
					onClick = onAcceptRevocation,
				)
			}

			is TimestampDialogState.Success -> {
				Button(
					text = stringResource(Res.string.action_close),
					variant = ButtonVariant.Primary,
					onClick = onDismiss,
				)
			}

			is TimestampDialogState.Error -> {
				Button(
					text = stringResource(Res.string.action_close),
					variant = ButtonVariant.SecondaryOutlined,
					onClick = onDismiss,
				)
			}

			else -> {}
		}
	}
}

