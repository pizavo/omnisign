package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.legal.ThirdPartyComponent
import cz.pizavo.omnisign.ui.model.ServerCreditsState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.collections.shouldNotContainAnyOf
import java.util.Locale

/**
 * UI tests for where [CreditsDialog] says the licence texts are, in its intro above the components and in its footer.
 * The desktop app has them installed beside it. The web app installs nothing: its page is served with them, and
 * those of the server's components come with the server's source. Each app lists the components of its own package,
 * with the number of artifacts that package holds.
 */
@OptIn(ExperimentalTestApi::class)
class CreditsDialogLicenseTextsTest : FunSpec({

	/** Every text shown, each as one string. */
	fun ComposeUiTest.texts(): List<String> =
		onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
			.fetchSemanticsNodes()
			.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

	/**
	 * The texts [content] shows under the language [tag] once one of them is [awaited]. A link handler that records
	 * the links it is asked to open stands in for the app's, and the JVM's default locale, which the desktop's
	 * [LocalAppLocale] sets, is restored afterwards.
	 */
	fun shownTexts(tag: String, awaited: String, content: @Composable () -> Unit): List<String> {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			/** Record [uri] instead of opening it: the test opens no link. */
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		val shown = mutableListOf<String>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(
						LocalAppLocale provides tag,
						LocalUriHandler provides uriHandler,
						content = content,
					)
				}
				waitUntil(timeoutMillis = 10_000) { awaited in texts() }
				shown += texts()
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
		return shown
	}

	/**
	 * The texts [CreditsDialog] shows under the language [tag] once it has read its components, as the web app shows
	 * it when [servedToBrowser] and as the desktop app does otherwise.
	 */
	fun dialogTexts(tag: String, servedToBrowser: Boolean): List<String> =
		shownTexts(tag, awaited = "Compose Multiplatform") {
			CreditsDialog(onDismiss = {}, servedToBrowser = servedToBrowser)
		}

	/** How the intro begins in each language, whichever app shows it. */
	val opening = mapOf(
		"en" to "OmniSign is built on the open-source components below. Each is used under its own licence, " +
			"separately from OmniSign's own.",
		"cs" to "OmniSign staví na níže uvedených open-source komponentách. Každá z nich se užívá pod vlastní " +
			"licencí, oddělenou od licence aplikace OmniSign.",
		"sk" to "OmniSign stavia na nižšie uvedených open-source komponentoch. Každý z nich sa používa pod " +
			"vlastnou licenciou, oddelenou od licencie aplikácie OmniSign.",
	)

	/** The web app's intro and footer in each language. */
	val web = mapOf(
		"en" to listOf(
			opening.getValue("en") + " The full licence texts of the components your browser loaded are served " +
				"with this page; those of the server's components come with the server's source code.",
			"Licence texts are in the licenses folder next to this page; those of the server's components are " +
				"in the server's source code.",
		),
		"cs" to listOf(
			opening.getValue("cs") + " Úplná znění licencí komponent, které načetl váš prohlížeč, jsou dostupná " +
				"spolu s touto stránkou; licence komponent serveru jsou součástí jeho zdrojového kódu.",
			"Znění licencí najdete ve složce licenses vedle této stránky; licence komponent serveru jsou v " +
				"jeho zdrojovém kódu.",
		),
		"sk" to listOf(
			opening.getValue("sk") + " Úplné znenia licencií komponentov, ktoré načítal váš prehliadač, sú " +
				"dostupné spolu s touto stránkou; licencie komponentov servera sú súčasťou jeho zdrojového kódu.",
			"Znenia licencií nájdete v priečinku licenses vedľa tejto stránky; licencie komponentov servera sú " +
				"v jeho zdrojovom kóde.",
		),
	)

	/** The desktop app's intro and footer in each language. */
	val desktop = mapOf(
		"en" to listOf(
			opening.getValue("en") + " The full text of every licence named here is installed with the application.",
			"Licence texts are installed in the licenses folder next to the application.",
		),
		"cs" to listOf(
			opening.getValue("cs") + " Úplné znění každé zde jmenované licence se instaluje spolu s aplikací.",
			"Znění licencí se instaluje do složky licenses vedle aplikace.",
		),
		"sk" to listOf(
			opening.getValue("sk") + " Úplné znenie každej tu menovanej licencie sa inštaluje spolu s aplikáciou.",
			"Znenia licencií sa inštalujú do priečinka licenses vedľa aplikácie.",
		),
	)

	test("the web app says that its page is served with the licence texts, and the server's source has the others") {
		web.forEach { (tag, texts) ->
			val shown = dialogTexts(tag, servedToBrowser = true)

			withClue(tag) {
				shown shouldContainAll texts
				shown shouldNotContainAnyOf desktop.getValue(tag)
			}
		}
	}

	test("the desktop app says that the licence texts are installed with it") {
		desktop.forEach { (tag, texts) ->
			val shown = dialogTexts(tag, servedToBrowser = false)

			withClue(tag) {
				shown shouldContainAll texts
				shown shouldNotContainAnyOf web.getValue(tag)
			}
		}
	}

	test("each app lists the components of its own package") {
		val inBrowser = dialogTexts("en", servedToBrowser = true)
		val installed = dialogTexts("en", servedToBrowser = false)

		inBrowser shouldContain "MuPDF"
		inBrowser shouldNotContain "Logback"
		installed shouldContain "Logback"
		installed shouldNotContain "MuPDF"
	}

	test("each app counts the artifacts of a component in its own package") {
		val component = ThirdPartyComponent(
			name = "Ktor",
			licenseId = "Apache-2.0",
			licenseName = "Apache License, Version 2.0",
			licenseText = "Apache-2.0.txt",
			surfaces = listOf("desktop", "web"),
			artifacts = 22,
			artifactsBySurface = mapOf("desktop" to 5, "web" to 17),
		)

		mapOf(true to "17 modules", false to "5 modules").forEach { (servedToBrowser, count) ->
			val shown = shownTexts("en", awaited = component.name) {
				CreditsList(
					components = listOf(component),
					serverCredits = ServerCreditsState.NotApplicable,
					servedToBrowser = servedToBrowser,
				)
			}

			shown.filter { it.endsWith(" modules") } shouldContainExactly listOf(count)
		}
	}
})
