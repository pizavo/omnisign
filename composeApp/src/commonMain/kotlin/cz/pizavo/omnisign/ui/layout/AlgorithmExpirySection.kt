package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.AlertDialog
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.LocalReadOnly
import cz.pizavo.omnisign.lumo.components.SelectableContent
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.ui.model.AlgorithmDateRow
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.SettingsCategory
import cz.pizavo.omnisign.ui.model.dateRow
import cz.pizavo.omnisign.ui.model.localized
import kotlinx.datetime.LocalDate
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_cancel
import omnisign.composeapp.generated.resources.algorithmexpiry_from_other_date
import omnisign.composeapp.generated.resources.algorithmexpiry_none
import omnisign.composeapp.generated.resources.algorithmexpiry_own_date
import omnisign.composeapp.generated.resources.algorithmexpiry_question_accept
import omnisign.composeapp.generated.resources.algorithmexpiry_question_dates
import omnisign.composeapp.generated.resources.algorithmexpiry_question_others
import omnisign.composeapp.generated.resources.algorithmexpiry_question_title
import omnisign.composeapp.generated.resources.algorithmexpiry_until
import omnisign.composeapp.generated.resources.algorithmexpiry_until_policy
import omnisign.composeapp.generated.resources.settings_policy_differences_follow
import org.jetbrains.compose.resources.stringResource

/**
 * Until when the algorithms are accepted that the validation policy chosen in the dialog lets expire: a row for each,
 * in which an expert can choose a later date ([ExpertSettings]). A date later than the one that applies is asked about
 * first, as other programs do not follow it. An algorithm with a date of the user's own can follow the policy again at
 * any time, without the expert mode too, as nothing is accepted by that but what the policy accepts.
 *
 * A policy file that cannot be used is reported in place of the rows, and a policy without such algorithms said to
 * have none. Nothing is shown while the policy is read.
 *
 * @param state The settings being edited, whose policy need not be saved yet.
 * @param onFieldChange Called with a transform to update a single field.
 * @param readExpiringAlgorithms Reads the algorithms from the policy of the given type and path.
 * @param expertMode Whether the user has turned on the expert mode since the dialog opened.
 * @param onExpertModeChange Called when the user turns it on or off.
 */
@Composable
fun AlgorithmExpirySection(
	state: GlobalConfigEditState,
	onFieldChange: ((GlobalConfigEditState) -> GlobalConfigEditState) -> Unit,
	readExpiringAlgorithms: suspend (ValidationPolicyType, String) -> OperationResult<List<ExpiringAlgorithm>>,
	expertMode: Boolean,
	onExpertModeChange: (Boolean) -> Unit,
) {
	val policyType = state.validationPolicyType
	val policyPath = state.customPolicyPath
	val read by produceState<OperationResult<List<ExpiringAlgorithm>>?>(null, policyType, policyPath) {
		value = null
		value = readExpiringAlgorithms(policyType, policyPath)
	}
	read?.fold(
		ifLeft = { error ->
			SelectableContent {
				Text(
					text = error.localizableText().localized(),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.error,
				)
			}
		},
		ifRight = { algorithms ->
			if (algorithms.isEmpty()) {
				Text(text = stringResource(Res.string.algorithmexpiry_none), style = LumoTheme.typography.body2)
			} else {
				val formReadOnly = LocalReadOnly.current
				ExpertSettings(expertMode, onExpertModeChange) {
					AlgorithmDateRows(
						rows = algorithms.map { state.pendingAlgorithmConstraints.dateRow(it) },
						formReadOnly = formReadOnly,
						onChoose = { algorithm, date ->
							onFieldChange { it.withAlgorithmDate(algorithm, date) }
						},
						onFollowPolicy = { algorithm ->
							onFieldChange { it.followingValidationPolicyFor(algorithm) }
						},
					)
				}
			}
		},
	)
}

/**
 * The [rows], each with the name of its algorithm and the date that applies in a dropdown of the dates to choose from.
 * Below a row with a date of the user's own, [OwnDateLine] offers the way back to the validation policy. A row whose
 * date comes from another date of the settings says so in place of offering a choice that would change nothing.
 *
 * @param formReadOnly Whether the form around the expert settings is read-only, which alone disables the way back.
 * @param onChoose Called with an algorithm and the date chosen for it, a later one only once the user confirmed it.
 * @param onFollowPolicy Called with an algorithm that is to follow the validation policy again.
 */
@Composable
private fun AlgorithmDateRows(
	rows: List<AlgorithmDateRow>,
	formReadOnly: Boolean,
	onChoose: (ExpiringAlgorithm, LocalDate) -> Unit,
	onFollowPolicy: (ExpiringAlgorithm) -> Unit,
) {
	var question by remember { mutableStateOf<Pair<AlgorithmDateRow, LocalDate>?>(null) }
	rows.forEach { row ->
		val algorithm = row.algorithm
		Column {
			DropdownSelector(
				selected = row.date,
				options = row.options,
				onSelect = { date ->
					when {
						date == null -> Unit
						row.acceptsLonger(date) -> question = row to date
						else -> onChoose(algorithm, date)
					}
				},
				label = { Text(text = algorithmText(algorithm.algorithm, algorithm.keySize)) },
				showNullOption = false,
				itemLabel = { date ->
					val label = if (date == algorithm.date) {
						Res.string.algorithmexpiry_until_policy
					} else {
						Res.string.algorithmexpiry_until
					}
					stringResource(label, date.shown())
				},
				enabled = !row.setByOtherDate,
				modifier = Modifier.fillMaxWidth(),
			)
			if (row.setByOtherDate) {
				Text(
					text = stringResource(
						Res.string.algorithmexpiry_from_other_date,
						stringResource(Res.string.settings_policy_differences_follow),
						SettingsCategory.ValidationPolicy.label(readOnly = false),
					),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.textSecondary,
					modifier = Modifier.padding(top = 4.dp),
				)
			} else if (row.hasOwnDate) {
				CompositionLocalProvider(LocalReadOnly provides formReadOnly) {
					OwnDateLine(policyDate = algorithm.date, onFollowPolicy = { onFollowPolicy(algorithm) })
				}
			}
			Spacer(modifier = Modifier.height(16.dp))
		}
	}
	question?.let { (row, date) ->
		LongerAcceptanceQuestion(
			row = row,
			chosen = date,
			onAccept = {
				question = null
				onChoose(row.algorithm, date)
			},
			onCancel = { question = null },
		)
	}
}

/**
 * The line below an algorithm with a date of the user's own: that it is one, until when the validation policy accepts
 * the algorithm, and a button to follow the policy again. It is there for a date that equals [policyDate] too, as that
 * one stays when another policy moves its own.
 *
 * @param onFollowPolicy Called when the user chooses to follow the policy.
 */
@Composable
private fun OwnDateLine(policyDate: LocalDate, onFollowPolicy: () -> Unit) {
	Row(
		modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Text(
			text = stringResource(Res.string.algorithmexpiry_own_date, policyDate.shown()),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
			modifier = Modifier.weight(1f),
		)
		Button(
			text = stringResource(Res.string.settings_policy_differences_follow),
			variant = ButtonVariant.PrimaryOutlined,
			onClick = onFollowPolicy,
		)
	}
}

/**
 * The dialog that asks whether to accept the algorithm of [row] until [chosen], which is later than now, and says what
 * that means for others.
 *
 * @param onAccept Called when the user confirms the date.
 * @param onCancel Called when the user cancels or closes the dialog.
 */
@Composable
private fun LongerAcceptanceQuestion(
	row: AlgorithmDateRow,
	chosen: LocalDate,
	onAccept: () -> Unit,
	onCancel: () -> Unit,
) {
	val algorithm = row.algorithm
	AlertDialog(
		onDismissRequest = onCancel,
		onConfirmClick = onAccept,
		title = stringResource(Res.string.algorithmexpiry_question_title),
		text = stringResource(
			Res.string.algorithmexpiry_question_dates,
			algorithmText(algorithm.algorithm, algorithm.keySize),
			algorithm.date.shown(),
			chosen.shown(),
		) + "\n\n" + stringResource(Res.string.algorithmexpiry_question_others),
		confirmButtonText = stringResource(Res.string.algorithmexpiry_question_accept),
		dismissButtonText = stringResource(Res.string.action_cancel),
		titleContentColor = LumoTheme.colors.warning,
		textContentColor = LumoTheme.colors.text,
	)
}
