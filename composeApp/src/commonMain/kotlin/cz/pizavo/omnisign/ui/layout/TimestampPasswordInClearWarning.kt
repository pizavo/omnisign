package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Icon
import cz.pizavo.omnisign.lumo.components.Text
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.icon_alert_warning
import omnisign.composeapp.generated.resources.warning_timestamp_password_in_clear
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * An inline warning, below a timestamp server's username, that the server at [url] receives the
 * password of [username] in clear text, as [TimestampServerConfig.sendsPasswordInClear] decides.
 * Shows nothing otherwise. The settings are saved all the same: the warning refuses nothing.
 *
 * @param url The timestamp server URL as entered.
 * @param username The username as entered.
 */
@Composable
fun TimestampPasswordInClearWarning(url: String, username: String) {
	if (!TimestampServerConfig.sendsPasswordInClear(url, username)) return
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
			text = stringResource(Res.string.warning_timestamp_password_in_clear),
			style = LumoTheme.typography.body2,
			color = LumoTheme.colors.warning,
		)
	}
}
