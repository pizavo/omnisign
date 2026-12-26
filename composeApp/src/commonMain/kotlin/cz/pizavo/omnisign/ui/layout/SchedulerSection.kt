package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.result.RenewalRunError
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.*
import cz.pizavo.omnisign.lumo.components.textfield.UnderlinedTextField
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.platform.formattedDateTime
import cz.pizavo.omnisign.ui.platform.isLinuxPlatform
import cz.pizavo.omnisign.ui.platform.isWindowsPlatform
import cz.pizavo.omnisign.ui.platform.platformFilePath
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Settings section for configuring the OS-level daily renewal scheduler.
 *
 * When the executable path was auto-detected from the running process, it is
 * displayed as a read-only information line and the user does not need to
 * configure anything. When auto-detection is unavailable (e.g. launched via
 * `java -jar`), a manual text field with a file picker is shown as a fallback.
 *
 * Below the installation status, a line says that the job runs only while the user is logged in, as
 * [loggedOutNotice] words it for the operating system. On Linux a warning takes its place once the job is
 * installed and stops running while the user is logged out, as
 * [GlobalConfigEditState.schedulerNeedsLingering] tells, and says how to keep it running.
 *
 * Where the user switched the job off with the tools of their system, a warning says that renewal does not run
 * instead, with a checkbox, empty at first, that has the next save switch the job on again, as long as that save
 * keeps the job ([GlobalConfigEditState.canSwitchSchedulerOn]).
 *
 * @param state Current global config edit state containing scheduler fields.
 * @param onFieldChange Called with a transform to update the edit state.
 * @param isLinux Whether the app runs on Linux, and so hands the job to systemd rather than to Task
 *   Scheduler or launchd.
 */
@Composable
fun SchedulerSection(
	state: GlobalConfigEditState,
	onFieldChange: ((GlobalConfigEditState) -> GlobalConfigEditState) -> Unit,
	isLinux: Boolean = isLinuxPlatform(),
) {
	Row(
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		Icon(
			painter = painterResource(Res.drawable.icon_circle_filled),
			contentDescription = null,
			tint = when (state.schedulerStatus) {
				SchedulerStatus.NOT_INSTALLED -> LumoTheme.colors.textDisabled
				SchedulerStatus.INSTALLED -> LumoTheme.colors.success
				SchedulerStatus.SWITCHED_OFF -> LumoTheme.colors.warning
			},
			modifier = Modifier.size(10.dp),
		)
		Text(
			text = stringResource(
				when (state.schedulerStatus) {
					SchedulerStatus.NOT_INSTALLED -> Res.string.scheduler_not_installed
					SchedulerStatus.INSTALLED -> Res.string.scheduler_installed
					SchedulerStatus.SWITCHED_OFF -> Res.string.scheduler_switched_off
				}
			),
			style = LumoTheme.typography.label1,
			color = when (state.schedulerStatus) {
				SchedulerStatus.NOT_INSTALLED -> LumoTheme.colors.textSecondary
				SchedulerStatus.INSTALLED -> LumoTheme.colors.success
				SchedulerStatus.SWITCHED_OFF -> LumoTheme.colors.warning
			},
		)
		InfoTooltip(
			text = stringResource(Res.string.scheduler_auto_install_tooltip),
		)
	}

	if (state.schedulerStatus == SchedulerStatus.SWITCHED_OFF) {
		SwitchedOffNotice(state, onFieldChange)
	}

	loggedOutNotice(state, isLinux)?.let { notice ->
		Spacer(modifier = Modifier.height(8.dp))
		Text(
			text = stringResource(notice),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
	}

	if (state.schedulerNeedsLingering) {
		Spacer(modifier = Modifier.height(8.dp))
		Row(
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(4.dp),
		) {
			Icon(
				painter = painterResource(Res.drawable.icon_alert_warning),
				contentDescription = null,
				tint = LumoTheme.colors.warning,
				modifier = Modifier.size(14.dp),
			)
			Text(
				text = stringResource(Res.string.scheduler_needs_lingering),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.warning,
			)
		}
	}

	state.renewalRunRecord?.let { record ->
		if (state.renewalJobs.isNotEmpty() || state.schedulerStatus.isSetUp) {
			Spacer(modifier = Modifier.height(12.dp))
			Text(
				text = stringResource(
					Res.string.scheduler_last_success,
					record.lastSuccessAt?.formattedDateTime()
						?: stringResource(Res.string.scheduler_last_success_never),
				),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			Spacer(modifier = Modifier.height(4.dp))
			Text(
				text = if (record.holdsRun) {
					stringResource(
						Res.string.scheduler_last_run,
						record.lastRunAt.formattedDateTime(),
						renewalRunOutcomeText(record.outcome),
						record.checked,
						record.renewed,
						record.errors,
					)
				} else {
					stringResource(Res.string.scheduler_no_run_finished)
				},
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.textSecondary,
			)
			record.runStartedAt?.let { startedAt ->
				Spacer(modifier = Modifier.height(4.dp))
				if (state.renewalRunInFlight) {
					Text(
						text = stringResource(
							Res.string.scheduler_run_in_progress,
							startedAt.formattedDateTime(),
						),
						style = LumoTheme.typography.body2,
						color = LumoTheme.colors.textSecondary,
					)
				} else {
					Row(
						verticalAlignment = Alignment.CenterVertically,
						horizontalArrangement = Arrangement.spacedBy(4.dp),
					) {
						Icon(
							painter = painterResource(Res.drawable.icon_alert_warning),
							contentDescription = null,
							tint = LumoTheme.colors.warning,
							modifier = Modifier.size(14.dp),
						)
						Text(
							text = stringResource(
								Res.string.scheduler_run_interrupted,
								startedAt.formattedDateTime(),
							),
							style = LumoTheme.typography.body2,
							color = LumoTheme.colors.warning,
						)
					}
				}
			}
			if (record.unrecoverable > 0) {
				Spacer(modifier = Modifier.height(4.dp))
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
				) {
					Icon(
						painter = painterResource(Res.drawable.icon_alert_warning),
						contentDescription = null,
						tint = LumoTheme.colors.warning,
						modifier = Modifier.size(14.dp),
					)
					Text(
						text = pluralStringResource(
							Res.plurals.scheduler_unrecoverable,
							record.unrecoverable,
							record.unrecoverable,
						),
						style = LumoTheme.typography.body2,
						color = LumoTheme.colors.warning,
					)
				}
			}
			if (record.failuresSinceSuccess > 0) {
				Spacer(modifier = Modifier.height(4.dp))
				Row(
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
				) {
					Icon(
						painter = painterResource(Res.drawable.icon_alert_warning),
						contentDescription = null,
						tint = LumoTheme.colors.warning,
						modifier = Modifier.size(14.dp),
					)
					Text(
						text = pluralStringResource(
							Res.plurals.scheduler_failures_since_success,
							record.failuresSinceSuccess,
							record.failuresSinceSuccess,
						),
						style = LumoTheme.typography.body2,
						color = LumoTheme.colors.warning,
					)
				}
				RenewalRunErrors(record.errorDetails)
			}
		}
	}

	Spacer(modifier = Modifier.height(16.dp))

	if (state.schedulerAutoDetectedPath != null) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			horizontalArrangement = Arrangement.spacedBy(4.dp),
		) {
			Text(
				text = stringResource(Res.string.scheduler_executable_label),
				style = LumoTheme.typography.label1,
				color = LumoTheme.colors.textSecondary,
			)
			Text(
				text = state.schedulerAutoDetectedPath,
				style = LumoTheme.typography.body2,
			)
		}
	} else {
		val cliFilePicker = rememberFilePickerLauncher(
			type = FileKitType.File(),
		) { file: PlatformFile? ->
			val path = file?.let { platformFilePath(it) }
			if (path != null) {
				onFieldChange { it.copy(schedulerCliPath = path) }
			}
		}

		UnderlinedTextField(
			value = state.schedulerCliPath,
			onValueChange = { value -> onFieldChange { it.copy(schedulerCliPath = value) } },
			label = { Text(text = stringResource(Res.string.scheduler_cli_path_label)) },
			placeholder = { Text(text = stringResource(Res.string.scheduler_cli_path_placeholder)) },
			singleLine = true,
			modifier = Modifier.fillMaxWidth(),
			trailingIcon = {
				TooltipBox(
					tooltip = { Tooltip { Text(text = stringResource(Res.string.action_browse)) } },
					state = rememberTooltipState(),
				) {
					IconButton(
						modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
						variant = IconButtonVariant.Ghost,
						onClick = { cliFilePicker.launch() },
					) {
						Icon(
							painter = painterResource(Res.drawable.icon_folder),
							contentDescription = stringResource(Res.string.scheduler_browse_content_desc),
							modifier = Modifier.size(18.dp),
						)
					}
				}
			},
		)
	}

	Spacer(modifier = Modifier.height(8.dp))

	Row(
		modifier = Modifier.fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(8.dp),
		verticalAlignment = Alignment.Bottom,
	) {
		UnderlinedTextField(
			value = state.schedulerHour,
			onValueChange = { value ->
				if (value.all { c -> c.isDigit() } && value.length <= 2) {
					onFieldChange { it.copy(schedulerHour = value) }
				}
			},
			label = { Text(text = stringResource(Res.string.scheduler_hour_label)) },
			isError = !state.isSchedulerHourValid,
			singleLine = true,
			keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
			modifier = Modifier.width(100.dp),
		)
		UnderlinedTextField(
			value = state.schedulerMinute,
			onValueChange = { value ->
				if (value.all { c -> c.isDigit() } && value.length <= 2) {
					onFieldChange { it.copy(schedulerMinute = value) }
				}
			},
			label = { Text(text = stringResource(Res.string.scheduler_minute_label)) },
			isError = !state.isSchedulerMinuteValid,
			singleLine = true,
			keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
			modifier = Modifier.width(100.dp),
		)
	}

	if (state.hasSchedulerTimeError) {
		val hourRangeError = stringResource(Res.string.scheduler_hour_range_error)
		val minuteRangeError = stringResource(Res.string.scheduler_minute_range_error)
		Spacer(modifier = Modifier.height(4.dp))
		Text(
			text = buildString {
				if (!state.isSchedulerHourValid) append(hourRangeError).append(' ')
				if (!state.isSchedulerMinuteValid) append(minuteRangeError)
			}.trim(),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.error,
		)
	}

	Spacer(modifier = Modifier.height(8.dp))

	UnderlinedTextField(
		value = state.schedulerLogFile,
		onValueChange = { value -> onFieldChange { it.copy(schedulerLogFile = value) } },
		label = { Text(text = stringResource(Res.string.label_log_file_optional)) },
		placeholder = { Text(text = stringResource(schedulerLogFileExample())) },
		isError = !state.isSchedulerLogFileValid,
		singleLine = true,
		modifier = Modifier.fillMaxWidth(),
	)

	if (!state.isSchedulerLogFileValid) {
		Spacer(modifier = Modifier.height(4.dp))
		Text(
			text = stringResource(Res.string.settings_error_scheduler_log_file_not_absolute),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.error,
		)
	}

	Spacer(modifier = Modifier.height(16.dp))

	Row(
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Checkbox(
			checked = state.stalenessNotificationEnabled,
			onCheckedChange = { value -> onFieldChange { it.copy(stalenessNotificationEnabled = value) } },
		)
		Text(
			text = stringResource(Res.string.scheduler_staleness_label),
			style = LumoTheme.typography.body2,
		)
		InfoTooltip(text = stringResource(Res.string.scheduler_staleness_tooltip))
	}

	if (state.stalenessNotificationEnabled) {
		Spacer(modifier = Modifier.height(8.dp))
		UnderlinedTextField(
			value = state.stalenessThresholdDays,
			onValueChange = { value ->
				if (value.all { c -> c.isDigit() } && value.length <= 4) {
					onFieldChange { it.copy(stalenessThresholdDays = value) }
				}
			},
			label = { Text(text = stringResource(Res.string.scheduler_staleness_threshold_label)) },
			isError = !state.isStalenessThresholdDaysValid,
			singleLine = true,
			keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
			modifier = Modifier.width(160.dp),
		)
		if (!state.isStalenessThresholdDaysValid) {
			Spacer(modifier = Modifier.height(4.dp))
			Text(
				text = stringResource(Res.string.scheduler_staleness_threshold_range_error),
				style = LumoTheme.typography.body2,
				color = LumoTheme.colors.error,
			)
		}
	}

	if (state.renewalJobs.isEmpty()) {
		Spacer(modifier = Modifier.height(12.dp))
		Text(
			text = stringResource(Res.string.scheduler_no_jobs_hint),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
	} else if (state.schedulerAutoDetectedPath == null && state.schedulerCliPath.isBlank()) {
		Spacer(modifier = Modifier.height(12.dp))
		Text(
			text = stringResource(Res.string.scheduler_no_auto_detect_hint),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.warning,
		)
	}
}

/**
 * What the scheduler section says about a scheduler job the user switched off: that renewal does not run, and,
 * where the next save keeps the job, a checkbox to have that save switch it on again.
 *
 * @param state Current global config edit state containing scheduler fields.
 * @param onFieldChange Called with a transform to update the edit state.
 */
@Composable
private fun SwitchedOffNotice(
	state: GlobalConfigEditState,
	onFieldChange: ((GlobalConfigEditState) -> GlobalConfigEditState) -> Unit,
) {
	Spacer(modifier = Modifier.height(8.dp))
	Row(
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Icon(
			painter = painterResource(Res.drawable.icon_alert_warning),
			contentDescription = null,
			tint = LumoTheme.colors.warning,
			modifier = Modifier.size(14.dp),
		)
		Text(
			text = stringResource(Res.string.scheduler_switched_off_notice),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.warning,
		)
	}
	if (!state.canSwitchSchedulerOn) return
	Spacer(modifier = Modifier.height(8.dp))
	Row(
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Checkbox(
			checked = state.schedulerSwitchOn,
			onCheckedChange = { value -> onFieldChange { it.copy(schedulerSwitchOn = value) } },
		)
		Text(
			text = stringResource(Res.string.scheduler_switch_on_label),
			style = LumoTheme.typography.body2,
		)
		InfoTooltip(text = stringResource(Res.string.scheduler_switch_on_tooltip))
	}
}

/**
 * What the scheduler section says about renewal while the user is logged out, or `null` where there is
 * nothing to say: without renewal jobs, as long as no job is installed either, and about a job the user
 * switched off, which does not run while they are logged in either.
 *
 * Task Scheduler and launchd start the job only while the user is logged in. A systemd user timer also runs
 * while they are logged out when lingering is enabled for their account, which is asked only about an
 * installed job; [GlobalConfigEditState.schedulerNeedsLingering] then tells the answer, so on Linux the
 * notice is for a job the next save installs.
 *
 * @param state Current global config edit state containing scheduler fields.
 * @param isLinux Whether the app runs on Linux.
 */
internal fun loggedOutNotice(state: GlobalConfigEditState, isLinux: Boolean): StringResource? = when {
	state.schedulerStatus == SchedulerStatus.SWITCHED_OFF -> null
	state.renewalJobs.isEmpty() && !state.schedulerStatus.isSetUp -> null
	!isLinux -> Res.string.scheduler_runs_while_logged_in
	state.schedulerStatus.isSetUp -> null
	else -> Res.string.scheduler_runs_with_lingering
}

/**
 * How the sentence on the last renewal run words [outcome] in the UI language: the string stands inside
 * `scheduler_last_run`, so its translations agree with that sentence.
 */
@Composable
internal fun renewalRunOutcomeText(outcome: RenewalRunOutcome): String = stringResource(
	when (outcome) {
		RenewalRunOutcome.SUCCESS -> Res.string.scheduler_outcome_success
		RenewalRunOutcome.COMPLETED_WITH_ERRORS -> Res.string.scheduler_outcome_completed_with_errors
		RenewalRunOutcome.FAILED -> Res.string.scheduler_outcome_failed
		RenewalRunOutcome.INTERRUPTED -> Res.string.scheduler_outcome_interrupted
	}
)

/** The most errors of the last renewal run the scheduler section lists; the rest it only counts. */
private const val MAX_LISTED_RUN_ERRORS = 5

/**
 * The [errors] of the last renewal run, one line each and in the order they came, up to
 * [MAX_LISTED_RUN_ERRORS], and how many more there were.
 */
@Composable
private fun RenewalRunErrors(errors: List<RenewalRunError>) {
	val more = errors.size - MAX_LISTED_RUN_ERRORS
	val lines = errors.take(MAX_LISTED_RUN_ERRORS).map { renewalRunErrorText(it) } +
			listOfNotNull(
				if (more > 0) pluralStringResource(Res.plurals.scheduler_more_run_errors, more, more) else null
			)
	lines.forEach { line ->
		Spacer(modifier = Modifier.height(4.dp))
		Text(text = line, style = LumoTheme.typography.body2, color = LumoTheme.colors.textSecondary)
	}
}

/**
 * How the scheduler section words [error]: the job, the file when the error is about one, and the reason,
 * which is in English, as the run recorded it. An error recorded by a version that did not keep the job
 * has none to name.
 */
@Composable
internal fun renewalRunErrorText(error: RenewalRunError): String {
	val reason = listOfNotNull(error.path.ifEmpty { null }, error.message).joinToString(": ")
	return error.job?.let { stringResource(Res.string.scheduler_run_error, it, reason) } ?: reason
}

/**
 * The example shown in the empty scheduler log file field, a path the field accepts on this platform:
 * on Windows, where a path without a drive is not absolute, one in the local application data, and
 * elsewhere one in the user's state folder.
 */
internal fun schedulerLogFileExample(): StringResource = if (isWindowsPlatform()) {
	Res.string.scheduler_log_file_placeholder_windows
} else {
	Res.string.scheduler_log_file_placeholder
}








