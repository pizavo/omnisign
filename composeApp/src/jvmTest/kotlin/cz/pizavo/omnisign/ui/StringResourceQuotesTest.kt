package cz.pizavo.omnisign.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.kotest.matchers.shouldNotBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.allPluralStringResources
import omnisign.composeapp.generated.resources.allStringArrayResources
import omnisign.composeapp.generated.resources.allStringResources
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.getStringArray
import java.util.Locale

/**
 * Verifies that no text of the desktop and web apps shows the backslash of an Android escape, in
 * any of their languages.
 *
 * Android's string resources write a quote as `\'` or `\"`, and `@` and `?` as `\@` and `\?`, but
 * Compose's resources keep the backslash of each: their converter translates only `\n`, `\t`,
 * `\uXXXX` and `\\`. A string written the Android way showed `Profile \'Work\' does not exist`,
 * where the CLI prints the same message without backslashes.
 */
class StringResourceQuotesTest : FunSpec({

	/** A backslash before a character only Android unescapes. */
	val androidEscape = Regex("""\\['"@?]""")

	/** The quantities whose plural forms are read: none, one, a few and many in each language. */
	val quantities = listOf(0, 1, 2, 5)

	/**
	 * Every text the resources hold under the language [tag], keyed by resource name, an item of a
	 * string array under its index and a plural form under its quantity, resolved as the app
	 * resolves them under the JVM's default locale, which is restored afterwards.
	 */
	suspend fun textsIn(tag: String): Map<String, String> {
		val locale = Locale.getDefault()
		Locale.setDefault(Locale.forLanguageTag(tag))
		try {
			return buildMap {
				Res.allStringResources.forEach { (name, resource) -> put(name, getString(resource)) }
				Res.allStringArrayResources.forEach { (name, resource) ->
					getStringArray(resource).forEachIndexed { index, text -> put("$name[$index]", text) }
				}
				Res.allPluralStringResources.forEach { (name, resource) ->
					quantities.forEach { quantity -> put("$name($quantity)", getPluralString(resource, quantity)) }
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("no text in English, Czech or Slovak shows a backslash before a quote, @ or ?") {
		val escaped = listOf("en", "cs", "sk").flatMap { tag ->
			textsIn(tag).filterValues { androidEscape.containsMatchIn(it) }.map { (name, text) -> "$tag $name: $text" }
		}

		escaped.shouldBeEmpty()
	}

	test("the texts are read in each language, so that the check covers all three") {
		val english = textsIn("en")

		english.shouldNotBeEmpty()
		textsIn("cs") shouldNotBe english
		textsIn("sk") shouldNotBe english
	}
})
