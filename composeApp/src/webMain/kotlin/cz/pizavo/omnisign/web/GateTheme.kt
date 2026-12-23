package cz.pizavo.omnisign.web

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.loadUiPreferences

/**
 * The theme of a page shown in place of [cz.pizavo.omnisign.App], where the app's own theme state lives: the one the
 * user chose in the app, else the browser's.
 *
 * @param content The page.
 */
@Composable
fun GateTheme(content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val preferences = remember { loadUiPreferences() }
    LumoTheme(isDarkTheme = preferences.isDark ?: systemDark, content = content)
}
