package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.ButtonVariant
import cz.pizavo.omnisign.lumo.components.Icon
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.ui.model.PolicyDifference
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.icon_alert_warning
import omnisign.composeapp.generated.resources.settings_policy_differences_accepted_until
import omnisign.composeapp.generated.resources.settings_policy_differences_accepted_until_latest
import omnisign.composeapp.generated.resources.settings_policy_differences_all_accepted
import omnisign.composeapp.generated.resources.settings_policy_differences_all_rejected
import omnisign.composeapp.generated.resources.settings_policy_differences_before_accepted
import omnisign.composeapp.generated.resources.settings_policy_differences_before_rejected
import omnisign.composeapp.generated.resources.settings_policy_differences_expired_on
import omnisign.composeapp.generated.resources.settings_policy_differences_follow
import omnisign.composeapp.generated.resources.settings_policy_differences_follow_on_save
import omnisign.composeapp.generated.resources.settings_policy_differences_key_size
import omnisign.composeapp.generated.resources.settings_policy_differences_since_not_warned
import omnisign.composeapp.generated.resources.settings_policy_differences_since_rejected
import omnisign.composeapp.generated.resources.settings_policy_differences_since_warned
import omnisign.composeapp.generated.resources.settings_policy_differences_title
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * A notice, below the choice of the validation policy, that names each way in which the stored settings
 * judge expired algorithms differently than the policy does, with a button to go back to the policy.
 * Shows nothing without such a difference.
 *
 * @param differences What the stored settings change about the policy.
 * @param followOnSave Whether the user chose to follow the policy, which the next save does: the notice then says so
 *   in place of the button.
 * @param onFollow Called when the user chooses to follow the policy.
 */
@Composable
fun PolicyDifferencesNotice(differences: List<PolicyDifference>, followOnSave: Boolean, onFollow: () -> Unit) {
	if (differences.isEmpty()) return
	Spacer(modifier = Modifier.height(12.dp))
	Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
		Icon(
			painter = painterResource(Res.drawable.icon_alert_warning),
			contentDescription = null,
			tint = LumoTheme.colors.warning,
			modifier = Modifier.padding(top = 2.dp).size(16.dp),
		)
		Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
			Text(
				text = stringResource(Res.string.settings_policy_differences_title),
				style = LumoTheme.typography.label1,
				color = LumoTheme.colors.warning,
			)
			differences.forEach { Text(text = it.text(), style = LumoTheme.typography.body2) }
			if (followOnSave) {
				Text(
					text = stringResource(Res.string.settings_policy_differences_follow_on_save),
					style = LumoTheme.typography.body2,
					color = LumoTheme.colors.textSecondary,
				)
			} else {
				Button(
					text = stringResource(Res.string.settings_policy_differences_follow),
					modifier = Modifier.padding(top = 4.dp),
					variant = ButtonVariant.PrimaryOutlined,
					onClick = onFollow,
				)
			}
		}
	}
}

/** The line that names this difference. */
@Composable
private fun PolicyDifference.text(): String = when (this) {
	is PolicyDifference.OwnDate -> text()
	PolicyDifference.ExpiredAlgorithms.ALL_ACCEPTED ->
		stringResource(Res.string.settings_policy_differences_all_accepted)
	PolicyDifference.ExpiredAlgorithms.ALL_REJECTED ->
		stringResource(Res.string.settings_policy_differences_all_rejected)
	PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_ACCEPTED ->
		stringResource(Res.string.settings_policy_differences_before_accepted)
	PolicyDifference.ExpiredAlgorithms.EXPIRED_BEFORE_POLICY_REJECTED ->
		stringResource(Res.string.settings_policy_differences_before_rejected)
	PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_REJECTED ->
		stringResource(Res.string.settings_policy_differences_since_rejected)
	PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_WARNED ->
		stringResource(Res.string.settings_policy_differences_since_warned)
	PolicyDifference.ExpiredAlgorithms.EXPIRED_SINCE_POLICY_NOT_WARNED ->
		stringResource(Res.string.settings_policy_differences_since_not_warned)
}

/** The line that says until when this algorithm is accepted, or since when it has been expired. */
@Composable
private fun PolicyDifference.OwnDate.text(): String {
	val name = shownInReport(algorithm)
	val subject = keySize?.let { stringResource(Res.string.settings_policy_differences_key_size, name, it) } ?: name
	val line = when {
		passed -> Res.string.settings_policy_differences_expired_on
		onlyShortens -> Res.string.settings_policy_differences_accepted_until_latest
		else -> Res.string.settings_policy_differences_accepted_until
	}
	return stringResource(line, subject, date.shown())
}

/** This day in the date format and the language of the app, whatever time zone the user is in. */
@Composable
private fun LocalDate.shown(): String = atStartOfDayIn(TimeZone.UTC).formatDate(
	timeZone = TimeZone.UTC,
	dateFormat = LocalAppDateFormat.current,
	language = LocalAppLocale.current,
)
