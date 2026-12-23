package cz.pizavo.omnisign.web

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.progressindicators.CircularProgressIndicator
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.gate_retry
import omnisign.composeapp.generated.resources.server_unreachable_heading
import omnisign.composeapp.generated.resources.server_unreachable_text
import org.jetbrains.compose.resources.stringResource

/**
 * The page the web app shows until its server has said what it allows and whether it requires a sign-in: a spinner
 * while the server is being asked, and once it has not answered, that it cannot be reached, with a button to ask it
 * again.
 *
 * Nothing of the app is shown until then, because without that answer the app cannot tell whether the user has to
 * sign in.
 *
 * @param organizationName Deploy-time branding label shown at the top, or the plain product name when `null`.
 * @param unreachable `true` once the server has not answered, `false` while it is being asked.
 * @param onRetry Asks the server again.
 */
@Composable
fun ServerConnectionPage(organizationName: String?, unreachable: Boolean, onRetry: () -> Unit) {
    GatePage(
        organizationName = organizationName,
        heading = if (unreachable) stringResource(Res.string.server_unreachable_heading) else null,
    ) {
        if (unreachable) {
            Text(
                text = stringResource(Res.string.server_unreachable_text),
                color = LumoTheme.colors.textSecondary,
                style = LumoTheme.typography.body2,
                textAlign = TextAlign.Center,
            )
            Button(
                text = stringResource(Res.string.gate_retry),
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.size(SPINNER_SIZE_DP.dp))
        }
    }
}

private const val SPINNER_SIZE_DP = 32
