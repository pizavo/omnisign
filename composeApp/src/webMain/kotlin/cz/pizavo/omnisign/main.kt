package cz.pizavo.omnisign

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.window.ComposeViewport
import cz.pizavo.omnisign.data.remote.BrowserProfileSelectionStore
import cz.pizavo.omnisign.di.appModule
import cz.pizavo.omnisign.di.webDataModule
import cz.pizavo.omnisign.ui.branding.brandedTitle
import cz.pizavo.omnisign.ui.platform.LocalStorageProfileSelectionStore
import cz.pizavo.omnisign.ui.platform.MuPdfShim
import cz.pizavo.omnisign.ui.platform.NewTabUriHandler
import cz.pizavo.omnisign.ui.platform.applyWebLocale
import cz.pizavo.omnisign.ui.platform.loadUiPreferences
import cz.pizavo.omnisign.web.GateTheme
import cz.pizavo.omnisign.web.ServerConnectionPage
import cz.pizavo.omnisign.web.WebBoot
import cz.pizavo.omnisign.web.WebBootState
import cz.pizavo.omnisign.web.auth.LoginScreen
import cz.pizavo.omnisign.web.auth.WebAuthApi
import cz.pizavo.omnisign.web.auth.WebSessionState
import cz.pizavo.omnisign.web.resolveWebRuntimeConfig
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.mp.KoinPlatform

/**
 * Web (Wasm) entry point for the OmniSign Compose Multiplatform UI.
 *
 * It provides [NewTabUriHandler] as the [LocalUriHandler] of what it renders, so that links open only web addresses,
 * in a tab that gets no hold on this one, instead of through Compose's own handler, which opens any URL and hands the
 * page it opens `window.opener`. Compose provides its own handler again in every dialog and popup it shows, so lumo's
 * `Dialog` and `BasicAlertDialog` hand this one on to their content.
 *
 * Boot sequence:
 *  1. Touch [MuPdfShim.init] so the MuPDF WebAssembly module's top-level await
 *     resolves before any later sync `getPdfPageCount` / `rememberPdfPageBitmap`
 *     call from the file picker.
 *  2. Resolve the server base URL via [resolveWebRuntimeConfig], which reads an
 *     optional deploy-time `web-config.json` served next to the bundle and falls
 *     back to the build-time [BuildConfig.SERVER_URL] (empty by default, meaning
 *     "same origin"). The lookup is asynchronous, so the rest of the boot runs in
 *     a coroutine once the URL resolves.
 *  3. Start Koin with the platform-agnostic [appModule] (use cases) plus the
 *     web-specific [webDataModule] (Ktor [io.ktor.client.HttpClient] and the
 *     `Remote*Repository` impls), anchored at the resolved server URL and given a
 *     language provider so every request advertises the UI language (persisted preference,
 *     else the browser locale) via `Accept-Language` — letting the server localize the DSS
 *     validation report to the user's language.
 *  4. Seed the runtime UI-language override from the persisted preference (via [applyWebLocale] and
 *     the `index.html` navigator shim) so the first render already uses the chosen language rather
 *     than the browser locale.
 *  5. Gate on authentication through [WebBoot], which reads the server capabilities; when they report
 *     `authEnabled`, [cz.pizavo.omnisign.web.auth.establishSession] resolves a session — redeeming a
 *     hand-off code on return from the identity provider, or resuming from the refresh cookie. When
 *     the browser returns with the server's refusal instead, or blocks the site data a sign-in needs,
 *     the login screen says so. The sign-in requests carry the browser's cookies to a server on another
 *     origin only when the capabilities report that its CORS settings allow them
 *     ([cz.pizavo.omnisign.web.auth.signInApi]). With a session (or with auth disabled) the [App]
 *     mounts; otherwise the [cz.pizavo.omnisign.web.auth.LoginScreen] does. This is deliberately
 *     all-or-nothing: a server that requires auth shows nothing operational until the user is signed
 *     in. Until the server has answered with its capabilities, nobody knows whether it requires a
 *     sign-in, so [ServerConnectionPage] shows neither: it waits, and after a few requests without an
 *     answer it says that the server cannot be reached and offers to ask again. Once [App] mounts,
 *     [cz.pizavo.omnisign.ui.viewmodel.CapabilitiesViewModel] re-fetches capabilities to narrow the
 *     visible affordances (hiding Sign / Timestamp or the validation panel) to what the server
 *     allows and to pick up the now-authenticated profile list. Because the switch is reactive, both
 *     a sign-out and a mid-session refresh that returns
 *     [cz.pizavo.omnisign.web.auth.RefreshOutcome.SessionOver] fall back to the login screen in
 *     place, with no page reload. A sign-out does so only once the server has confirmed it; until
 *     then the app shows it under way, and when the server does not confirm, the user stays signed
 *     in and can try again.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    MuPdfShim.init()
    val webPlatformModule = module {
        single<BrowserProfileSelectionStore> { LocalStorageProfileSelectionStore() }
        single { WebBoot(capabilities = get(), authApi = get(), sessionState = get()) }
    }
    CoroutineScope(Dispatchers.Default).launch {
        val runtimeConfig = resolveWebRuntimeConfig(BuildConfig.SERVER_URL)
        document.title = brandedTitle(runtimeConfig.organizationName, serverOrganizationName = null)
        startKoin {
            modules(
                appModule,
                webDataModule(runtimeConfig.url) {
                    loadUiPreferences().languageTag ?: window.navigator.language.takeIf { it.isNotBlank() }
                },
                webPlatformModule,
            )
        }
        applyWebLocale(loadUiPreferences().languageTag)

        val koin = KoinPlatform.getKoin()
        val sessionState = koin.get<WebSessionState>()
        val boot = koin.get<WebBoot>()
        launch { boot.connect() }

        ComposeViewport {
            val uriHandler = remember { NewTabUriHandler() }
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                val authenticated by sessionState.authenticated.collectAsState()
                val state by boot.state.collectAsState()
                when (val current = state) {
                    is WebBootState.Connected -> if (authenticated) {
                        val onLogout = remember(current) { current.signInApi?.let { signOut(it, sessionState) } }
                        App(organizationName = runtimeConfig.organizationName, onLogout = onLogout)
                    } else {
                        LoginScreen(
                            authApi = koin.get(),
                            serverBaseUrl = runtimeConfig.url,
                            organizationName = runtimeConfig.organizationName,
                            loginFailed = current.session.loginFailed,
                            refusal = current.session.refusal,
                            siteDataBlocked = current.session.siteDataBlocked,
                        )
                    }

                    WebBootState.Connecting, WebBootState.ServerUnreachable -> GateTheme {
                        ServerConnectionPage(
                            organizationName = runtimeConfig.organizationName,
                            unreachable = current == WebBootState.ServerUnreachable,
                            onRetry = { scope.launch { boot.connect() } },
                        )
                    }
                }
            }
        }
    }
}

/**
 * The sign-out the app offers: it ends the session through [api] and, once the server has confirmed that, makes
 * [sessionState] show the login screen.
 *
 * @return The sign-out, which returns whether the server confirmed it.
 */
private fun signOut(api: WebAuthApi, sessionState: WebSessionState): suspend () -> Boolean =
    { api.logout().also { confirmed -> if (confirmed) sessionState.set(false) } }
