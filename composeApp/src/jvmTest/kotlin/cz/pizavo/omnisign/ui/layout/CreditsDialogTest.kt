package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * UI tests for the artifact count beside each component in [CreditsDialog]: the count takes the plural form its
 * number needs in English, Czech and Slovak, so a component of one artifact reads `1 modul` in Czech, not `1 modulů`.
 */
@OptIn(ExperimentalTestApi::class)
class CreditsDialogTest : FunSpec({

	val count = Regex("""(\d+) modul\p{L}*""")

	/** The artifact counts this dialog shows, such as `2 moduly`. */
	fun ComposeUiTest.shownCounts(): List<String> =
		onAllNodesWithText(" modul", substring = true).fetchSemanticsNodes()
			.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
			.filter(count::matches)

	/**
	 * The distinct artifact counts [CreditsDialog] shows under the language [tag]. A link handler that records the
	 * links it is asked to open stands in for the app's, and the JVM's default locale, which the desktop's
	 * [LocalAppLocale] sets, is restored afterwards.
	 */
	fun countsShownIn(tag: String): Set<String> {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			/** Record [uri] instead of opening it: the test opens no link. */
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		var counts = emptySet<String>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag, LocalUriHandler provides uriHandler) {
						CreditsDialog(onDismiss = {})
					}
				}
				waitUntil(timeoutMillis = 10_000) { shownCounts().isNotEmpty() }
				counts = shownCounts().toSet()
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
		return counts
	}

	/** The plural form of [number] modules in the language [tag], by the CLDR plural rules of that language. */
	fun pluralForm(tag: String, number: Int): String = "$number " + when (tag) {
		"en" -> if (number == 1) "module" else "modules"
		"cs" -> if (number == 1) "modul" else if (number in 2..4) "moduly" else "modulů"
		else -> if (number == 1) "modul" else if (number in 2..4) "moduly" else "modulov"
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
