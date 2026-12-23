package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.io.path.walk

/**
 * Verifies that the desktop and web apps can show every message of the domain in each of their languages: each
 * [MessageKey] has a string, that string has a text of its own in Czech and in Slovak, and every text has the
 * placeholders of the English one, so that no English text and no missing argument reaches a Czech or Slovak user.
 * Nothing else tells: a string that a language lacks is shown in English. Gradle runs the specs in the module's
 * directory, where the string files lie under `src`.
 */
@OptIn(ExperimentalPathApi::class)
class MessageKeyTextTest : FunSpec({

	/** A `%n$s` placeholder of a text. */
	val placeholder = Regex("""%\d+\${'$'}s""")

	/** The name of a string in a string file. */
	val stringName = Regex("<string name=\"(\\w+)\">")

	/** The names of the strings that the files of the resource directory [directory] hold. */
	fun namesIn(directory: String): Set<String> =
		Path("src", "commonMain", "composeResources", directory).walk()
			.flatMap { file -> stringName.findAll(file.readText()).map { it.groupValues[1] } }
			.toSet()

	test("every message key has a string") {
		MessageKey.entries.filterNot { it in MESSAGE_RES }.shouldBeEmpty()
	}

	test("the string of every message key has a text of its own in Czech and in Slovak") {
		listOf("values", "values-cs", "values-sk").forAll { directory ->
			val names = namesIn(directory)

			names.shouldNotBeEmpty()
			MESSAGE_RES.filterValues { it.key !in names }.keys.shouldBeEmpty()
		}
	}

	test("each text has the placeholders of the English template") {
		val locale = Locale.getDefault()
		try {
			listOf("en", "cs", "sk").forEach { tag ->
				Locale.setDefault(Locale.forLanguageTag(tag))
				MESSAGE_RES.forEach { (key, resource) ->
					val template = LocalizableText.Keyed(key).english()
					val text = getString(resource)

					"$tag $key ${placeholder.findAll(text).map { it.value }.toSortedSet()}" shouldBe
						"$tag $key ${placeholder.findAll(template).map { it.value }.toSortedSet()}"
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}
})
