package cz.pizavo.omnisign.lumo.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.layout.ExternalLink
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import io.mockk.verify

/**
 * UI tests for the URI handler inside lumo's dialogs. Compose provides its own platform handler again in every dialog
 * it shows, so [Dialog] and [BasicAlertDialog] hand the one their caller provides on to their content, as the web
 * entry point relies on for links in dialogs such as the credits.
 *
 * Each test checks which handler the dialog's content sees before it clicks a link there, so that a dialog that has
 * lost the handler fails the test before the click could reach the desktop's own handler, which opens the system's
 * browser.
 */
@OptIn(ExperimentalTestApi::class)
class DialogUriHandlerTest : FunSpec({

	test("a link in a Dialog opens through the URI handler provided around the dialog") {
		val handler = mockk<UriHandler>(relaxed = true)
		var inDialog: UriHandler? = null
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides handler) {
					Dialog(onDismissRequest = {}) {
						inDialog = LocalUriHandler.current
						ExternalLink(text = "Documentation", url = "https://example.org/docs")
					}
				}
			}
			waitForIdle()

			inDialog shouldBeSameInstanceAs handler
			onNodeWithText("Documentation").performClick()
		}

		verify(exactly = 1) { handler.openUri("https://example.org/docs") }
	}

	test("a link in a BasicAlertDialog opens through the URI handler provided around the dialog") {
		val handler = mockk<UriHandler>(relaxed = true)
		var inDialog: UriHandler? = null
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides handler) {
					BasicAlertDialog(onDismissRequest = {}) {
						inDialog = LocalUriHandler.current
						ExternalLink(text = "Server source code", url = "https://example.org/source")
					}
				}
			}
			waitForIdle()

			inDialog shouldBeSameInstanceAs handler
			onNodeWithText("Server source code").performClick()
		}

		verify(exactly = 1) { handler.openUri("https://example.org/source") }
	}
})
