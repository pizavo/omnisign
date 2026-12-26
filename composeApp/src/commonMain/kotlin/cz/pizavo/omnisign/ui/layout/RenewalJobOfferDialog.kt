package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.*
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import cz.pizavo.omnisign.ui.model.RenewalJobOfferState
import cz.pizavo.omnisign.ui.model.resolve
import cz.pizavo.omnisign.ui.platform.VerticalScrollableColumn
import cz.pizavo.omnisign.ui.platform.isBlankOrAbsoluteFilePath
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Modal dialog for assigning a newly signed or timestamped document to a renewal job.
 *
 * Shown once the document is saved, at whatever signature level it is, when the user opted in
 * via the "Add to renewal job" checkbox. The dialog lets the user either:
 * - Select an existing renewal job to add the file to, or
 * - Create a new renewal job with the file as its initial glob pattern.
 *
 * Either way the file's path becomes a glob that names that file alone ([literalRenewalGlob]), so
 * that a `[` or `{` in it is not read as a wildcard.
 *
 * The dialog is not shown for a file that one of the jobs read when the Sign or Timestamp dialog
 * opened already covers (a glob pattern matches the output path). When a job added since then
 * covers it, an informational message is shown instead of the assignment form.
 *
 * Both that message and the confirmation of an assignment say so when the user switched the OS scheduler
 * job off ([RenewalJobOfferState.schedulerSwitchedOff]), as the renewal job does not run then.
 *
 * @param state Current [RenewalJobOfferState] with available jobs, profiles, and coverage info.
 * @param onAssignExisting Called with the job name when the user assigns to an existing job.
 * @param onCreateNew Called with a new [RenewalJob] when the user creates a new job.
 * @param onDismiss Called when the user closes the dialog.
 */
@Composable
fun RenewalJobOfferDialog(
	state: RenewalJobOfferState,
	onAssignExisting: (String) -> Unit,
	onCreateNew: (RenewalJob) -> Unit,
	onDismiss: () -> Unit,
) {
	Dialog(
		onDismissRequest = onDismiss,
		modifier = Modifier
			.widthIn(min = 520.dp, max = 680.dp)
			.heightIn(min = 280.dp, max = 560.dp),
	) {
		Column(modifier = Modifier.fillMaxSize()) {
			RenewalOfferHeader(onClose = onDismiss)

			HorizontalDivider()

			Box(modifier = Modifier.weight(1f)) {
				if (state.assignedJobName != null) {
					RenewalOfferAssignedContent(state.assignedJobName, state.schedulerSwitchedOff)
				} else if (state.coveringJob != null) {
					RenewalOfferAlreadyCoveredContent(state.coveringJob, state.schedulerSwitchedOff)
				} else {
					RenewalOfferFormContent(
						state = state,
						onAssignExisting = onAssignExisting,
						onCreateNew = onCreateNew,
					)
				}
			}

			HorizontalDivider()

			RenewalOfferFooter(
				isAssigned = state.assignedJobName != null || state.coveringJob != null,
				onDismiss = onDismiss,
			)
		}
	}
}

/**
 * Header row for the renewal offer dialog.
 *
 * @param onClose Called when the close button is clicked.
 */
@Composable
private fun RenewalOfferHeader(onClose: () -> Unit) {
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 10.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Text(text = stringResource(Res.string.renewaloffer_title), style = LumoTheme.typography.h3)
		IconButton(
			variant = IconButtonVariant.Ghost,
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
 * Content shown when the file was successfully assigned to a renewal job.
 *
 * @param jobName Name of the job the file was assigned to.
 * @param schedulerSwitchedOff Whether the user switched off the OS scheduler job that runs it.
 */
@Composable
private fun RenewalOfferAssignedContent(jobName: String, schedulerSwitchedOff: Boolean) {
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
			Text(text = stringResource(Res.string.renewaloffer_assigned_heading), style = LumoTheme.typography.h4)
		}
		Spacer(modifier = Modifier.height(4.dp))
		Text(
			text = stringResource(Res.string.renewaloffer_assigned_message, jobName),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
		if (schedulerSwitchedOff) RenewalOfferSwitchedOffWarning()
	}
}

/**
 * Content shown when an existing job already covers the file.
 *
 * @param coveringJob The job that already covers the file.
 * @param schedulerSwitchedOff Whether the user switched off the OS scheduler job that runs it.
 */
@Composable
private fun RenewalOfferAlreadyCoveredContent(coveringJob: RenewalJob, schedulerSwitchedOff: Boolean) {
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
			Text(text = stringResource(Res.string.renewaloffer_covered_heading), style = LumoTheme.typography.h4)
		}
		Spacer(modifier = Modifier.height(4.dp))
		Text(
			text = stringResource(Res.string.renewaloffer_covered_message, coveringJob.name),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
		if (schedulerSwitchedOff) RenewalOfferSwitchedOffWarning()
	}
}

/** The warning that no renewal job runs, as the user switched the OS scheduler job off, and where to switch it on. */
@Composable
private fun RenewalOfferSwitchedOffWarning() {
	Row(
		horizontalArrangement = Arrangement.spacedBy(4.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Icon(
			painter = painterResource(Res.drawable.icon_alert_warning),
			contentDescription = null,
			modifier = Modifier.size(14.dp),
			tint = LumoTheme.colors.warning,
		)
		Text(
			text = stringResource(Res.string.renewaloffer_scheduler_switched_off),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.warning,
		)
	}
}

/**
 * Main form content for the renewal offer dialog.
 *
 * Lets the user choose between assigning to an existing job or creating a new one. A new job needs
 * buffer days that are a whole number greater than zero and, when it has a log file, an absolute path
 * to it, the rules the Settings form applies: until both hold, Create & assign stays disabled and the
 * form says why.
 *
 * @param state Current [RenewalJobOfferState].
 * @param onAssignExisting Called with the job name when assigning to an existing job.
 * @param onCreateNew Called with a new [RenewalJob] when creating.
 */
@Composable
private fun RenewalOfferFormContent(
	state: RenewalJobOfferState,
	onAssignExisting: (String) -> Unit,
	onCreateNew: (RenewalJob) -> Unit,
) {
	var selectedExistingJob: String? by remember { mutableStateOf(null) }
	var newJobName by remember { mutableStateOf("") }
	var newJobBufferDays by remember {
		mutableStateOf(ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS.toString())
	}
	var newJobProfile: String? by remember { mutableStateOf(state.activeProfile) }
	var newJobNotify by remember { mutableStateOf(true) }
	var newJobLogFile by remember { mutableStateOf("") }
	val newJobBuffer = newJobBufferDays.toIntOrNull()?.takeIf { it > 0 }
	val newJobLogFileValid = isBlankOrAbsoluteFilePath(newJobLogFile)

	VerticalScrollableColumn(
		modifier = Modifier.fillMaxSize(),
		contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
		verticalArrangement = Arrangement.spacedBy(12.dp),
	) {
		Text(
			text = stringResource(Res.string.renewaloffer_intro),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)

		Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(
				text = stringResource(Res.string.renewaloffer_file_label),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			Text(
				text = state.outputFile,
				style = LumoTheme.typography.body2,
			)
		}

		if (state.error != null) {
			Row(
				horizontalArrangement = Arrangement.spacedBy(4.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Icon(
					painter = painterResource(Res.drawable.icon_alert_warning),
					contentDescription = null,
					modifier = Modifier.size(14.dp),
					tint = LumoTheme.colors.error,
				)
				SelectableContent {
					Text(
						text = state.error.resolve(),
						style = LumoTheme.typography.body2,
						color = LumoTheme.colors.error,
					)
				}
			}
		}

		if (state.existingJobs.isNotEmpty()) {
			DropdownSelector(
				selected = selectedExistingJob,
				options = state.existingJobs.map { it.name },
				onSelect = { selectedExistingJob = it },
				label = { Text(text = stringResource(Res.string.renewaloffer_existing_job_label)) },
				nullLabel = stringResource(Res.string.renewaloffer_create_new_job),
				showNullOption = true,
				itemLabel = { it },
				modifier = Modifier.fillMaxWidth(),
			)
		}

		val currentSelectedJob = selectedExistingJob
		if (currentSelectedJob != null) {
			Button(
				text = stringResource(Res.string.renewaloffer_add_to_existing, currentSelectedJob),
				variant = ButtonVariant.Primary,
				onClick = { onAssignExisting(currentSelectedJob) },
				modifier = Modifier.fillMaxWidth(),
			)
		} else {
			Spacer(modifier = Modifier.height(4.dp))
			Text(text = stringResource(Res.string.renewaloffer_new_job_section), style = LumoTheme.typography.label1)

			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.spacedBy(8.dp),
				verticalAlignment = Alignment.Bottom,
			) {
				UnderlinedTextField(
					value = newJobName,
					onValueChange = { newJobName = it },
					label = { Text(text = stringResource(Res.string.renewaloffer_name_label)) },
					placeholder = { Text(text = stringResource(Res.string.label_job_name)) },
					singleLine = true,
					modifier = Modifier.weight(1f),
				)
				UnderlinedTextField(
					value = newJobBufferDays,
					onValueChange = { newJobBufferDays = it },
					label = { Text(text = stringResource(Res.string.label_buffer_days)) },
					placeholder = { Text(text = "${ArchivingRepository.DEFAULT_RENEWAL_BUFFER_DAYS}") },
					singleLine = true,
					isError = newJobBuffer == null,
					keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
					modifier = Modifier.width(120.dp),
				)
			}

			if (newJobBuffer == null) {
				Text(
					text = stringResource(Res.string.renewaljobs_error_buffer_days_invalid),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.error,
				)
			}

			DropdownSelector(
				selected = newJobProfile,
				options = state.availableProfiles,
				onSelect = { newJobProfile = it },
				label = { Text(text = stringResource(Res.string.renewaloffer_profile_label)) },
				nullLabel = stringResource(Res.string.label_profile_none),
				showNullOption = true,
				itemLabel = { it },
				modifier = Modifier.fillMaxWidth(),
			)

			UnderlinedTextField(
				value = newJobLogFile,
				onValueChange = { newJobLogFile = it },
				label = { Text(text = stringResource(Res.string.label_log_file_optional)) },
				placeholder = { Text(text = stringResource(renewalJobLogFileExample())) },
				singleLine = true,
				isError = !newJobLogFileValid,
				modifier = Modifier.fillMaxWidth(),
			)

			if (!newJobLogFileValid) {
				Text(
					text = stringResource(Res.string.renewaljobs_error_log_file_not_absolute),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.error,
				)
			}

			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.spacedBy(8.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
					modifier = Modifier.weight(1f),
				) {
					Checkbox(
						checked = newJobNotify,
						onCheckedChange = { newJobNotify = it },
					)
					Text(text = stringResource(Res.string.label_desktop_notifications), style = LumoTheme.typography.body2)
				}
				Button(
					text = stringResource(Res.string.renewaloffer_create_assign),
					variant = ButtonVariant.Primary,
					enabled = newJobName.isNotBlank() && newJobBuffer != null && newJobLogFileValid,
					onClick = {
						val bufferDays = newJobBuffer ?: return@Button
						onCreateNew(
							RenewalJob(
								name = newJobName.trim(),
								globs = listOf(literalRenewalGlob(state.outputFile)),
								renewalBufferDays = bufferDays,
								profile = newJobProfile,
								logFile = newJobLogFile.trim().ifBlank { null },
								notify = newJobNotify,
							)
						)
					},
				)
			}
		}
	}
}

/**
 * Footer with Close button.
 *
 * @param isAssigned Whether the file has already been assigned (or is already covered).
 * @param onDismiss Called when Close is clicked.
 */
@Composable
private fun RenewalOfferFooter(
	isAssigned: Boolean,
	onDismiss: () -> Unit,
) {
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 10.dp),
		horizontalArrangement = Arrangement.spacedBy(8.dp, alignment = Alignment.End),
	) {
		Button(
			text = stringResource(Res.string.action_close),
			variant = if (isAssigned) ButtonVariant.Primary else ButtonVariant.SecondaryOutlined,
			onClick = onDismiss,
		)
	}
}

