package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Text
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * The text that shows the [level] a signature or a document reached: its name, or a phrase of the UI
 * language for [SigningResult.UNKNOWN_LEVEL].
 */
@Composable
internal fun shownLevel(level: String): String =
	if (level == SigningResult.UNKNOWN_LEVEL) stringResource(Res.string.signing_level_unknown) else level

/**
 * A single label-value row in the summary of a result.
 *
 * @param label Field label, without the colon that follows it.
 * @param value Field value.
 */
@Composable
internal fun ResultRow(label: String, value: String) {
	Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
		Text(
			text = "$label:",
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.textSecondary,
		)
		Text(text = value, style = LumoTheme.typography.body2)
	}
}

/**
 * The level a result reached beside the one it was asked for, which the Sign and the Timestamp dialog
 * show when it falls short.
 *
 * @param reached The level reached, or [SigningResult.UNKNOWN_LEVEL].
 * @param requested The level asked for.
 */
@Composable
internal fun MissedLevelRows(reached: String, requested: SignatureLevel) {
	Spacer(modifier = Modifier.height(4.dp))
	ResultRow(label = stringResource(Res.string.signing_level_reached_label), value = shownLevel(reached))
	ResultRow(label = stringResource(Res.string.signing_level_requested_label), value = requested.name)
}
