package cz.pizavo.omnisign

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeContentPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.branding.LocalOrganizationName
import cz.pizavo.omnisign.ui.layout.IslandLayout
import cz.pizavo.omnisign.ui.layout.SignOutDialog
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.LocalTitleBarDarkControls
import cz.pizavo.omnisign.ui.platform.loadUiPreferences
import cz.pizavo.omnisign.ui.platform.saveFormatPreference
import cz.pizavo.omnisign.ui.platform.saveLanguagePreference
import cz.pizavo.omnisign.ui.platform.saveThemePreference
import cz.pizavo.omnisign.ui.viewmodel.SignOutViewModel

/**
 * Root composable for the OmniSign application.
 *
 * Wraps the entire UI in [LumoTheme] and renders the IntelliJ "Island"-inspired
 * desktop shell via [IslandLayout]. The dark/light theme toggle state is owned
 * here and threaded down to the layout and theme provider.
 *
 * On the first launch, the theme follows the OS preference. Once the user explicitly
 * toggles it, the choice is persisted via [saveThemePreference] and restored on
 * subsequent launches via [loadUiPreferences].
 *
 * The UI language and date format are likewise owned here. They are provided through
 * [LocalAppLocale] and [LocalAppDateFormat] so the entire composition re-resolves its
 * strings and dates when the user changes them in settings — without losing UI or ViewModel
 * state. All three are loaded together via [loadUiPreferences]. The theme is persisted the moment
 * it is toggled via [saveThemePreference]; the language and date format instead apply live only as
 * a preview while the Settings dialog is open and are persisted via [saveLanguagePreference] /
 * [saveFormatPreference] only when the user clicks its Save with either changed, whether or not the
 * other settings then save — reverting on cancel to the values last persisted — which is why the
 * dialog drives them through separate apply and persist callbacks. A `null` language tag follows
 * the system/browser locale. A choice that cannot be persisted stays in force until the app closes, and
 * [IslandLayout], which is told, says so.
 *
 * Every ViewModel beneath it lives in a store remembered here with [rememberViewModelStoreOwner],
 * or in one nested inside it, rather than in the window's own store, so all of them are cleared,
 * and their coroutines cancelled, when this composable leaves the composition. On the web, signing
 * out does exactly that, so the next session starts without the previous one's document or state.
 *
 * @param organizationName Deploy-time branding label of the party that deployed this frontend (web
 *   only; `null` on desktop), provided through [LocalOrganizationName]. It is combined with the server
 *   operator's label (from the capabilities) and the fixed OmniSign name to compose the title, so the
 *   toolbar logo tooltip and the no-document branding block read the same de-duplicated chain.
 * @param onLogout Signs the user out, returning `true` once the server has ended the session, by which
 *   time the caller has taken the user out of the app, and `false` when the server did not confirm
 *   it and the user is still signed in. It backs the toolbar's sign-out button (web only, and only
 *   when the server has auth enabled), and a [SignOutDialog] shows it under way and any failure.
 *   `null` — the default and the desktop value — hides the button.
 */
@Composable
@Preview
fun App(organizationName: String? = null, onLogout: (suspend () -> Boolean)? = null) {
    val systemDark = isSystemInDarkTheme()
    val initialPreferences = remember { loadUiPreferences() }
    var isDarkTheme by remember { mutableStateOf(initialPreferences.isDark ?: systemDark) }
    var languageTag by remember { mutableStateOf(initialPreferences.languageTag) }
    var dateFormat by remember { mutableStateOf(initialPreferences.format.dateFormat) }

    val updateDarkControls = LocalTitleBarDarkControls.current
    SideEffect { updateDarkControls?.invoke(isDarkTheme) }
    val sessionViewModels = rememberViewModelStoreOwner()

    CompositionLocalProvider(
        LocalViewModelStoreOwner provides sessionViewModels,
        LocalAppLocale provides languageTag,
        LocalAppDateFormat provides dateFormat,
        LocalOrganizationName provides organizationName,
    ) {
        LumoTheme(isDarkTheme = isDarkTheme) {
            val signOutViewModel = onLogout?.let { signOut -> viewModel { SignOutViewModel(signOut) } }
            IslandLayout(
                isDarkTheme = isDarkTheme,
                onToggleTheme = {
                    isDarkTheme = !isDarkTheme
                    saveThemePreference(isDarkTheme)
                },
                languageTag = languageTag,
                dateFormat = dateFormat,
                onLanguageChange = { tag -> languageTag = tag },
                onFormatChange = { fmt -> dateFormat = fmt },
                onPersistLocale = { tag, fmt ->
                    val languageSaved = saveLanguagePreference(tag)
                    saveFormatPreference(fmt) && languageSaved
                },
                onLogout = signOutViewModel?.let { it::start },
                modifier = Modifier
                    .fillMaxSize()
                    .background(LumoTheme.colors.background)
                    .safeContentPadding(),
            )
            if (signOutViewModel != null) {
                val signOutStatus by signOutViewModel.status.collectAsState()
                SignOutDialog(
                    status = signOutStatus,
                    onRetry = signOutViewModel::start,
                    onDismiss = signOutViewModel::dismiss,
                )
            }
        }
    }
}