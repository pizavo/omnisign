package cz.pizavo.omnisign.web.auth

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.Button
import cz.pizavo.omnisign.lumo.components.Text
import cz.pizavo.omnisign.lumo.components.progressindicators.CircularProgressIndicator
import cz.pizavo.omnisign.web.GatePage
import kotlinx.coroutines.launch
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.gate_retry
import omnisign.composeapp.generated.resources.login_failed
import omnisign.composeapp.generated.resources.login_heading
import omnisign.composeapp.generated.resources.login_no_providers
import omnisign.composeapp.generated.resources.login_prompt
import omnisign.composeapp.generated.resources.login_providers_failed
import omnisign.composeapp.generated.resources.login_refused_access_denied
import omnisign.composeapp.generated.resources.login_refused_claims_not_satisfied
import omnisign.composeapp.generated.resources.login_refused_domain_not_allowed
import omnisign.composeapp.generated.resources.login_refused_email_not_verified
import omnisign.composeapp.generated.resources.login_refused_id_token_invalid
import omnisign.composeapp.generated.resources.login_refused_id_token_missing
import omnisign.composeapp.generated.resources.login_refused_id_token_sub_mismatch
import omnisign.composeapp.generated.resources.login_refused_oauth_failed
import omnisign.composeapp.generated.resources.login_refused_proxy_failed
import omnisign.composeapp.generated.resources.login_refused_userinfo_failed
import omnisign.composeapp.generated.resources.login_site_data_blocked
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * What the web app's login screen shows: a button for each provider the browser can sign in through.
 *
 * Only the OIDC providers get a button, since a click can start no other sign-in. A server that lists none of them
 * is said to have no interactive sign-in method, which only its operator can change, while a list that could not be
 * read is said to be missing for now, with a button to ask for it again.
 *
 * A browser that blocks the app's site data can complete no sign-in, and only its user can change that, so the page
 * says it, and what to allow, in place of anything else it would say of the last sign-in: when that sign-in returned,
 * or once the user chooses a provider and none starts.
 *
 * @param organizationName Deploy-time branding label shown at the top, or the plain product name when `null`.
 * @param loginFailed Whether this page load followed a sign-in that did not succeed, which is then said above the
 *   providers.
 * @param refusal Why the server refused that sign-in, which is then said in its place, or `null` when the app does
 *   not know.
 * @param siteDataBlocked Whether that sign-in did not succeed because the browser blocks the app's site data.
 * @param options The providers the server lists, the error with which reading them failed, or `null` while they are
 *   being read.
 * @param onLogin Starts a sign-in through the provider the user chose, and answers whether it did: `false` when the
 *   browser blocks the app's site data.
 * @param onRetry Asks the server for its providers again.
 */
@Composable
fun LoginPage(
    organizationName: String?,
    loginFailed: Boolean,
    refusal: LoginRefusal?,
    siteDataBlocked: Boolean,
    options: OperationResult<List<LoginOptionsResponse.ProviderInfo>>?,
    onLogin: suspend (LoginOptionsResponse.ProviderInfo) -> Boolean,
    onRetry: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var blocked by remember(siteDataBlocked) { mutableStateOf(siteDataBlocked) }

    GatePage(organizationName = organizationName, heading = stringResource(Res.string.login_heading)) {
        if (options?.isLeft() != true) {
            LoginText(stringResource(Res.string.login_prompt), style = LumoTheme.typography.body2)
        }
        if (blocked) {
            LoginText(stringResource(Res.string.login_site_data_blocked), color = LumoTheme.colors.error)
        } else if (loginFailed) {
            LoginText(stringResource(loginFailure(refusal)), color = LumoTheme.colors.error)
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
                        onClick = { scope.launch { if (!onLogin(provider)) blocked = true } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        ) ?: CircularProgressIndicator(modifier = Modifier.size(SPINNER_SIZE_DP.dp))
    }
}

/**
 * What the login screen says of a sign-in that did not succeed.
 *
 * @param refusal Why the server refused it, or `null` when the app does not know.
 */
private fun loginFailure(refusal: LoginRefusal?): StringResource = when (refusal) {
    null -> Res.string.login_failed
    LoginRefusal.ACCESS_DENIED -> Res.string.login_refused_access_denied
    LoginRefusal.OAUTH_FAILED -> Res.string.login_refused_oauth_failed
    LoginRefusal.PROXY_FAILED -> Res.string.login_refused_proxy_failed
    LoginRefusal.ID_TOKEN_MISSING -> Res.string.login_refused_id_token_missing
    LoginRefusal.ID_TOKEN_INVALID -> Res.string.login_refused_id_token_invalid
    LoginRefusal.ID_TOKEN_SUB_MISMATCH -> Res.string.login_refused_id_token_sub_mismatch
    LoginRefusal.USERINFO_FAILED -> Res.string.login_refused_userinfo_failed
    LoginRefusal.DOMAIN_NOT_ALLOWED -> Res.string.login_refused_domain_not_allowed
    LoginRefusal.EMAIL_NOT_VERIFIED -> Res.string.login_refused_email_not_verified
    LoginRefusal.CLAIMS_NOT_SATISFIED -> Res.string.login_refused_claims_not_satisfied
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
