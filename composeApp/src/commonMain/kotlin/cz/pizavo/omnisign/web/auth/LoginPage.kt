package cz.pizavo.omnisign.web.auth

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.progressindicators.CircularProgressIndicator
import cz.pizavo.omnisign.web.GatePage
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.gate_retry
import omnisign.composeapp.generated.resources.login_failed
import omnisign.composeapp.generated.resources.login_heading
import omnisign.composeapp.generated.resources.login_no_providers
import omnisign.composeapp.generated.resources.login_prompt
import omnisign.composeapp.generated.resources.login_providers_failed
import org.jetbrains.compose.resources.stringResource

/**
 * What the web app's login screen shows: a button for each provider the browser can sign in through.
 *
 * Only the OIDC providers get a button, since a click can start no other sign-in. A server that lists none of them
 * is said to have no interactive sign-in method, which only its operator can change, while a list that could not be
 * read is said to be missing for now, with a button to ask for it again.
 *
 * @param organizationName Deploy-time branding label shown at the top, or the plain product name when `null`.
 * @param loginFailed Whether this page load followed a sign-in that could not be completed, which is then said above
 *   the providers.
 * @param options The providers the server lists, the error with which reading them failed, or `null` while they are
 *   being read.
 * @param onLogin Starts a sign-in through the provider the user chose.
 * @param onRetry Asks the server for its providers again.
 */
@Composable
fun LoginPage(
    organizationName: String?,
    loginFailed: Boolean,
    options: OperationResult<List<LoginOptionsResponse.ProviderInfo>>?,
    onLogin: (LoginOptionsResponse.ProviderInfo) -> Unit,
    onRetry: () -> Unit,
) {
    GatePage(organizationName = organizationName, heading = stringResource(Res.string.login_heading)) {
        if (options?.isLeft() != true) {
            LoginText(stringResource(Res.string.login_prompt), style = LumoTheme.typography.body2)
        }
        if (loginFailed) {
            LoginText(stringResource(Res.string.login_failed), color = LumoTheme.colors.error)
        }
        options?.fold(
            ifLeft = {
                LoginText(stringResource(Res.string.login_providers_failed), color = LumoTheme.colors.error)
                Button(
                    text = stringResource(Res.string.gate_retry),
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            ifRight = { listed ->
                val providers = listed.filter { it.type == OIDC_PROVIDER_TYPE }
                if (providers.isEmpty()) {
                    LoginText(stringResource(Res.string.login_no_providers))
                }
                providers.forEach { provider ->
                    Button(
                        text = provider.displayName,
                        onClick = { onLogin(provider) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        ) ?: CircularProgressIndicator(modifier = Modifier.size(SPINNER_SIZE_DP.dp))
    }
}

/**
 * A centred paragraph of the login screen.
 *
 * @param text What it says.
 * @param color The colour it is written in.
 * @param style The size it is written in.
 */
@Composable
private fun LoginText(
    text: String,
    color: Color = LumoTheme.colors.textSecondary,
    style: TextStyle = LumoTheme.typography.body3,
) {
    Text(text = text, color = color, style = style, textAlign = TextAlign.Center)
}

/** `type` value in [LoginOptionsResponse.ProviderInfo] for the OIDC providers a click can sign in through. */
private const val OIDC_PROVIDER_TYPE = "oidc"

private const val SPINNER_SIZE_DP = 32
