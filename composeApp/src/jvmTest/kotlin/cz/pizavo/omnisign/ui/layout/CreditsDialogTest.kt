package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.legal.ThirdPartyComponent
import cz.pizavo.omnisign.ui.model.ServerCreditsState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * UI tests for the artifact count beside each component in [CreditsDialog]: it is the count of the package the
 * component is listed for, this app's or the connected server's, and none where a server sends none. It takes the
 * plural form its number needs in English, Czech and Slovak, so a component of one artifact reads `1 modul` in Czech,
 * not `1 modulů`.
 */
@OptIn(ExperimentalTestApi::class)
class CreditsDialogTest : FunSpec({

	val count = Regex("""(\d+) modul\p{L}*""")

	/** The artifact counts shown, such as `2 moduly`, from the top down. */
	fun ComposeUiTest.shownCounts(): List<String> =
		onAllNodesWithText(" modul", substring = true).fetchSemanticsNodes()
			.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
			.filter(count::matches)

	/**
	 * What [read] finds once [content] is shown under the language [tag]. A link handler that records the links it is
	 * asked to open stands in for the app's, and the JVM's default locale, which the desktop's [LocalAppLocale] sets,
	 * is restored afterwards.
	 */
	fun <T> shownIn(tag: String, content: @Composable () -> Unit, read: ComposeUiTest.() -> T): T {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			/** Record [uri] instead of opening it: the test opens no link. */
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		val found = mutableListOf<T>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(
						LocalAppLocale provides tag,
						LocalUriHandler provides uriHandler,
						content = content,
					)
				}
				found += read()
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
		return found.single()
	}

	/** The distinct artifact counts [CreditsDialog] shows under the language [tag]. */
	fun countsShownIn(tag: String): Set<String> = shownIn(tag, content = { CreditsDialog(onDismiss = {}) }) {
		waitUntil(timeoutMillis = 10_000) { shownCounts().isNotEmpty() }
		shownCounts().toSet()
	}

	/** A component of 53 artifacts in all, of which each package contains the number [bySurface] gives it. */
	fun component(bySurface: Map<String, Int>) = ThirdPartyComponent(
		name = "Ktor",
		licenseId = "Apache-2.0",
		licenseName = "Apache License, Version 2.0",
		licenseText = "Apache-2.0.txt",
		surfaces = listOf("cli", "server", "desktop", "web"),
		artifacts = 53,
		artifactsBySurface = bySurface,
	)

	/** The counts the dialog shows for [bundled], a component of this app, and for [served], one of the server. */
	fun countsOf(bundled: ThirdPartyComponent, served: ThirdPartyComponent): List<String> = shownIn(
		tag = "en",
		content = {
			CreditsList(
				components = listOf(bundled),
				serverCredits = ServerCreditsState.Loaded(
					components = listOf(served),
					license = "AGPL-3.0-or-later",
					source = "https://github.com/pizavo/omnisign",
				),
			)
		},
		read = { shownCounts() },
	)

	/** The plural form of [number] modules in the language [tag], by the CLDR plural rules of that language. */
	fun pluralForm(tag: String, number: Int): String = "$number " + when (tag) {
		"en" -> if (number == 1) "module" else "modules"
		"cs" -> if (number == 1) "modul" else if (number in 2..4) "moduly" else "modulů"
		else -> if (number == 1) "modul" else if (number in 2..4) "moduly" else "modulov"
	}

	test("a component counts the artifacts of the app that lists it, and of the server in the server's section") {
		val everywhere = component(mapOf("cli" to 9, "server" to 36, "desktop" to 5, "web" to 17))

		countsOf(bundled = everywhere, served = everywhere) shouldBe listOf("5 modules", "36 modules")
	}

	test("a component of a server that sends no counts of its own shows none, not the total of every package") {
		countsOf(bundled = component(mapOf("desktop" to 1)), served = component(emptyMap())) shouldBe listOf("1 module")
	}

	test("every artifact count takes the plural form of its number in English, Czech and Slovak") {
		for (tag in listOf("en", "cs", "sk")) {
			val shown = countsShownIn(tag)
			val numbers = shown.map { count.matchEntire(it)!!.groupValues[1].toInt() }

			listOf(numbers.any { it == 1 }, numbers.any { it in 2..4 }, numbers.any { it >= 5 }) shouldBe
				listOf(true, true, true)
			shown shouldBe numbers.map { pluralForm(tag, it) }.toSet()
		}
	}
})
