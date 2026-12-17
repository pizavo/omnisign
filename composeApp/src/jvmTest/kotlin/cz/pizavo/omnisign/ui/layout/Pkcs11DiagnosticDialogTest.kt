package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.service.Pkcs11DiagnosticSnapshot
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * UI tests for the hint [Pkcs11DiagnosticDialog] shows when discovery found no candidate library: in Czech and Slovak
 * the name of the drop directory follows the preposition "do" in the genitive it requires.
 */
@OptIn(ExperimentalTestApi::class)
class Pkcs11DiagnosticDialogTest : FunSpec({

	val nothingFound = Pkcs11DiagnosticSnapshot(
		pcscReaders = emptyList(),
		candidateLibraries = emptyList(),
		dropDirectoryPath = null,
	)

	/**
	 * The number of nodes whose text contains [text] while [Pkcs11DiagnosticDialog] shows [nothingFound] under the
	 * language [tag]. A link handler that records the links it is asked to open stands in for the app's, and the
	 * JVM's default locale, which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun shownCount(tag: String, text: String): Int {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			/** Record [uri] instead of opening it: the test opens no link. */
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		var count = 0
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag, LocalUriHandler provides uriHandler) {
						Pkcs11DiagnosticDialog(snapshot = nothingFound, onDismiss = {})
					}
				}
				waitForIdle()
				count = onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
		return count
	}

	test("the hint puts the drop directory in the genitive after the preposition in Czech and Slovak") {
		listOf(
			shownCount("sk", "nevložili knižnicu do priečinka na vkladanie."),
			shownCount("cs", "nevložili knihovnu do složky pro vkládání."),
		) shouldBe listOf(1, 1)
	}
})
