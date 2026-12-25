package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.DocumentOpenController
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.OsDocumentOpenController
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.toolbar_sign_description
import omnisign.composeapp.generated.resources.toolbar_timestamp_description
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File

/**
 * UI tests for the hold on the documents the operating system asks to open, as [IslandLayout] wires it: a document
 * requested while the Sign or the Timestamp dialog is open stays out of the viewer, and loads once the dialog has
 * closed.
 *
 * The shell runs with no Koin definition but the [DocumentOpenController], so every Koin-backed view model is
 * absent and nothing reaches a token, a keychain or a server, and with a [LocalUriHandler] that opens nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutOpenRequestsTest : FunSpec({

	/**
	 * Writes a one-page PDF to a new temporary file whose name starts with [prefix].
	 */
	fun pdfFile(prefix: String): File =
		File.createTempFile(prefix, ".pdf").apply {
			deleteOnExit()
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(this)
			}
		}

	/**
	 * Shows the shell in the app's light theme, with a view model store of its own.
	 */
	fun ComposeUiTest.showShell() {
		val uriHandler = mockk<UriHandler>(relaxed = true)
		setContent {
			CompositionLocalProvider(
				LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
				LocalUriHandler provides uriHandler,
				LocalAppLocale provides "en",
				LocalAppDateFormat provides DateFormat.SYSTEM,
			) {
				LumoTheme(isDarkTheme = false) {
					IslandLayout(
						isDarkTheme = false,
						onToggleTheme = { true },
						languageTag = null,
						dateFormat = DateFormat.SYSTEM,
						onLanguageChange = {},
						onFormatChange = {},
						onPersistLocale = { _, _ -> true },
					)
				}
			}
		}
	}

	/**
	 * Whether a node shows [text].
	 */
	fun ComposeUiTest.shows(text: String): Boolean = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

	/**
	 * Opens a first document through the operating system's requests, clicks the toolbar button described as
	 * [button] to open a dialog, requests a second document, and checks that it stays out of the viewer until the
	 * dialog's close button is clicked, and then loads.
	 */
	suspend fun checkHoldWhileOpen(button: String) {
		val close = getString(Res.string.action_close)
		val first = pdfFile("first-")
		val second = pdfFile("second-")
		val controller = OsDocumentOpenController()
		startKoin { modules(module { single<DocumentOpenController> { controller } }) }
		try {
			runComposeUiTest {
				showShell()
				controller.offer(PlatformFile(first))
				waitUntil(timeoutMillis = 10_000) { shows(first.name) }

				onNodeWithContentDescription(button).performClick()
				waitUntil(timeoutMillis = 10_000) {
					onAllNodesWithContentDescription(close).fetchSemanticsNodes().isNotEmpty()
				}
				controller.offer(PlatformFile(second))
				val openedMeanwhile = runCatching { waitUntil(timeoutMillis = 1_500) { shows(second.name) } }.isSuccess
				openedMeanwhile shouldBe false
				shows(first.name) shouldBe true

				onNodeWithContentDescription(close).performClick()
				waitUntil(timeoutMillis = 10_000) { shows(second.name) }
			}
		} finally {
			stopKoin()
		}
	}

	test("a document requested while the Timestamp dialog is open loads once the dialog has closed") {
		checkHoldWhileOpen(getString(Res.string.toolbar_timestamp_description))
	}

	test("a document requested while the Sign dialog is open loads once the dialog has closed") {
		checkHoldWhileOpen(getString(Res.string.toolbar_sign_description))
	}
})
