package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.model.TimestampDialogState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.util.Locale

/**
 * UI tests for the revocation screens of [TimestampDialog] in Czech: a warning that names a count of certificates
 * gives the count in the Czech plural form, not in the English phrase the sanitizer writes for the CLI and the server.
 */
@OptIn(ExperimentalTestApi::class)
class TimestampDialogTest : FunSpec({

	/**
	 * Show [TimestampDialog] in [state] under the Czech language and run [check] on it. A link handler that opens
	 * nothing stands in for the app's, and the JVM's default locale, which the desktop's [LocalAppLocale] sets, is
	 * restored afterwards.
	 */
	fun showInCzech(state: TimestampDialogState, check: ComposeUiTest.() -> Unit) {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "cs", LocalUriHandler provides uriHandler) {
						TimestampDialog(
							state = state,
							onFieldChange = {},
							onExtend = {},
							onAbortRevocation = {},
							onAcceptRevocation = {},
							onDismiss = {},
						)
					}
				}
				waitForIdle()
				check()
				onAllNodesWithText("certificate", substring = true, ignoreCase = true)
					.fetchSemanticsNodes()
					.shouldBeEmpty()
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
	}

	test("the warning about missing revocation data gives the count of certificates in Czech") {
		showInCzech(
			TimestampDialogState.RevocationWarning(
				warnings = listOf(LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "3 certificates")),
				outputHeld = true,
			),
		) {
			onNodeWithText("se nepodařilo získat pro 3 certifikáty.", substring = true).assertIsDisplayed()
		}
	}

	test("the warning about revocation data that was not refreshed gives the count in Czech and keeps the due time") {
		showInCzech(
			TimestampDialogState.RevocationNotRefreshed(
				warnings = listOf(
					LocalizableText.of(
						MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME,
						"1 certificate",
						"2026-12-31 10:00 UTC",
					),
				),
			),
		) {
			onNodeWithText("Data o zneplatnění pro 1 certifikát v podpisovém řetězci", substring = true)
				.assertIsDisplayed()
			onNodeWithText("do 2026-12-31 10:00 UTC;", substring = true).assertIsDisplayed()
		}
	}
})
