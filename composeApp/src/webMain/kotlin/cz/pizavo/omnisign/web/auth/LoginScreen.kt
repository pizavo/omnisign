package cz.pizavo.omnisign.web.auth

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cz.pizavo.omnisign.api.model.responses.LoginOptionsResponse
import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.web.GateTheme

/**
 * The full-screen sign-in gate shown, before the app renders, whenever the server requires
 * authentication and no session could be established at boot.
 *
 * It asks the server for its sign-in providers as it opens, and again when the user retries after that
 * failed, and shows them as [LoginPage]. Clicking one starts the PKCE hand-off via [startLogin], which
 * navigates away to the identity provider.
 *
 * It provides [GateTheme] itself, because it renders outside [cz.pizavo.omnisign.App], which is where
 * the in-app theme state normally lives.
 *
 * @param authApi Auth API used to list providers and, via [startLogin], to begin a login.
 * @param serverBaseUrl Base URL of the server (empty for same-origin), used to build the redirect.
 * @param organizationName Deploy-time branding label shown above the heading, or a plain product
 *   name when unset.
 * @param loginFailed Whether this load returned from a sign-in that did not succeed, in which case a
 *   short explanation is shown above the providers.
 * @param refusal Why the server refused that sign-in, or `null` when the app does not know.
 * @param siteDataBlocked Whether that sign-in did not succeed because the browser blocks the app's site data.
 */
@Composable
fun LoginScreen(
    authApi: WebAuthApi,
    serverBaseUrl: String,
    organizationName: String?,
    loginFailed: Boolean,
    refusal: LoginRefusal?,
    siteDataBlocked: Boolean,
) {
    var options by remember { mutableStateOf<OperationResult<List<LoginOptionsResponse.ProviderInfo>>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        options = null
        options = authApi.loginOptions()
    }

    GateTheme {
        LoginPage(
            organizationName = organizationName,
            loginFailed = loginFailed,
            refusal = refusal,
            siteDataBlocked = siteDataBlocked,
            options = options,
            onLogin = { provider -> startLogin(serverBaseUrl, provider) },
            onRetry = { attempt++ },
        )
    }
}
