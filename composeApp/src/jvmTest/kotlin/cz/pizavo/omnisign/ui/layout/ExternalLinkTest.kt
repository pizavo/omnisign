package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import io.mockk.mockk
import io.mockk.verify
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.externallink_content_description
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [ExternalLink]: a web address becomes a link that opens through [LocalUriHandler], and any other URL,
 * such as a `javascript:` one a server could send for its source code or a component's homepage, or one no browser
 * opens, is shown as plain text that opens nothing.
 */
@OptIn(ExperimentalTestApi::class)
class ExternalLinkTest : FunSpec({

	test("opens a web address through the URI handler when clicked, and marks it as leaving the app") {
		val handler = mockk<UriHandler>(relaxed = true)
		val glyph = getString(Res.string.externallink_content_description)
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides handler) {
					ExternalLink(text = "Documentation", url = "https://example.org/docs")
				}
			}

			onNodeWithContentDescription(glyph).assertExists()
			onNodeWithText("Documentation").assertHasClickAction().performClick()
		}

		verify(exactly = 1) { handler.openUri("https://example.org/docs") }
	}

	test("shows a javascript: URL's label as plain text that opens nothing") {
		val handler = mockk<UriHandler>(relaxed = true)
		val glyph = getString(Res.string.externallink_content_description)
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides handler) {
					ExternalLink(text = "Server source code", url = "javascript:alert(document.domain)")
				}
			}

			onNodeWithContentDescription(glyph).assertDoesNotExist()
			onNodeWithText("Server source code").assertHasNoClickAction().performClick()
		}

		verify(exactly = 0) { handler.openUri(any()) }
	}

	test("shows a URL that names one host before another, or one no browser opens, as plain text that opens nothing") {
		listOf("https://github.com@attacker.example/", "https://h:99999/", "https://256.1.1.1/").forEach { url ->
			val handler = mockk<UriHandler>(relaxed = true)
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalUriHandler provides handler) {
						ExternalLink(text = url, url = url)
					}
				}

				onNodeWithText(url).assertHasNoClickAction().performClick()
			}

			verify(exactly = 0) { handler.openUri(any()) }
		}
	}
})
