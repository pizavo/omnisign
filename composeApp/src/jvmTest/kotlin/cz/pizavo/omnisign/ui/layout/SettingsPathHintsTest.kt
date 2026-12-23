package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.service.Pkcs11DiagnosticSnapshot
import cz.pizavo.omnisign.ui.model.SettingsCategory
import cz.pizavo.omnisign.ui.model.SigningDialogState
import cz.pizavo.omnisign.ui.model.TrustedCertsPanelState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_settings
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

/**
 * UI tests for the hints that send the user to a page of the settings: the Sign dialog and the PKCS#11 diagnostic
 * when no token or library was found, and the Trusted Certificates panel. In English, Czech and Slovak alike, each
 * names the page by the title of [SettingsDialog] and the labels of its navigation, group and page, so that the user
 * finds every step of the path on the screen.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsPathHintsTest : FunSpec({

	/** The path to [page] as the settings label it: the dialog's title, the page's group and the page. */
	@Composable
	fun pathTo(page: SettingsCategory): String = listOf(
		stringResource(Res.string.label_settings),
		checkNotNull(page.parent).label(readOnly = false),
		page.label(readOnly = false),
	).joinToString(" → ")

	/**
	 * Show [content] under the language [tag] and check that the settings label [page] by the path [expected], and
	 * that one text shown names it, with no other path in it. A link handler that records the links it is asked to
	 * open stands in for the app's, and the JVM's default locale, which the desktop's [LocalAppLocale] sets, is
	 * restored afterwards.
	 */
	fun checkPath(tag: String, page: SettingsCategory, expected: String, content: @Composable () -> Unit) {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			/** Record [uri] instead of opening it: the test opens no link. */
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		try {
			runComposeUiTest {
				var path = ""
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag, LocalUriHandler provides uriHandler) {
						path = pathTo(page)
						Column { content() }
					}
				}
				waitForIdle()
				val hints = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
					.fetchSemanticsNodes()
					.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
					.filter { "→" in it }

				withClue("$tag: $hints") {
					path shouldBe expected
					hints shouldHaveSize 1
					hints.single() shouldContain expected
					hints.single().count { it == '→' } shouldBe 2
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
	}

	val libraries = mapOf(
		"en" to "Settings → Tokens → PKCS#11 Libraries",
		"cs" to "Nastavení → Tokeny → Knihovny PKCS#11",
		"sk" to "Nastavenia → Tokeny → Knižnice PKCS#11",
	)

	test("the Sign dialog without a token names the path to the PKCS#11 libraries as the settings label it") {
		libraries.forEach { (tag, path) ->
			checkPath(tag, SettingsCategory.Pkcs11Libraries, path) {
				SigningDialog(
					state = SigningDialogState.Ready(),
					signsOnServer = false,
					onFieldChange = {},
					onSign = {},
					onAbortRevocation = {},
					onAcceptRevocation = {},
					onUnlockToken = {},
					onImportPkcs12 = {},
					onRescan = {},
					onShowDiagnostic = {},
					onDismiss = {},
				)
			}
		}
	}

	test("the PKCS#11 diagnostic without a library names the path to the libraries as the settings label it") {
		val nothingFound = Pkcs11DiagnosticSnapshot(
			pcscReaders = emptyList(),
			candidateLibraries = emptyList(),
			dropDirectoryPath = null,
		)
		libraries.forEach { (tag, path) ->
			checkPath(tag, SettingsCategory.Pkcs11Libraries, path) {
				Pkcs11DiagnosticDialog(snapshot = nothingFound, onDismiss = {})
			}
		}
	}

	test("the Trusted Certificates panel names the path to the global certificates as the settings label it") {
		mapOf(
			"en" to "Settings → Validation → Trusted Certificates",
			"cs" to "Nastavení → Ověření platnosti → Důvěryhodné certifikáty",
			"sk" to "Nastavenia → Validácia → Dôveryhodné certifikáty",
		).forEach { (tag, path) ->
			checkPath(tag, SettingsCategory.TrustedCertificates, path) {
				TrustedCertsPanel(TrustedCertsPanelState(readOnly = false))
			}
		}
	}
})
