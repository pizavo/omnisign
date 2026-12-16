package cz.pizavo.omnisign.data.preferences

import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Behavioural tests for [saveFormatPreferences], which the CLI's `config date-format` and the desktop's
 * Settings save the date format through, each into a file in a temporary directory of its own.
 *
 * A save that fails has to say so, because the CLI reports success only on its word: a store that
 * swallowed the failure let `config date-format` print its success line and exit with status 0 while the
 * old format stayed in use. The failure names the file and keeps the exception that stopped the write,
 * and the file the save was to replace keeps what it held.
 */
class FormatPreferencesStoreTest : FunSpec({

	val directory = tempdir().toPath()

	/** Read the preferences the file at [name] in the spec's directory holds. */
	fun savedIn(name: String): FormatPreferences =
		Json.decodeFromString(FormatPreferences.serializer(), directory.resolve(name).readText())

	test("saves the preferences, creating the directories the file needs") {
		val file = directory.resolve("new/preferences/format.json")

		saveFormatPreferences(FormatPreferences(DateFormat.DMY_DOT), file).shouldBeRight()

		savedIn("new/preferences/format.json") shouldBe FormatPreferences(DateFormat.DMY_DOT)
	}

	test("replaces the preferences the file already holds") {
		val file = directory.resolve("format.json")
		saveFormatPreferences(FormatPreferences(DateFormat.ISO_8601), file).shouldBeRight()

		saveFormatPreferences(FormatPreferences(DateFormat.MDY_SLASH), file).shouldBeRight()

		savedIn("format.json") shouldBe FormatPreferences(DateFormat.MDY_SLASH)
	}

	test("returns a save failure naming the file it could not write, and leaves what is in its way as it was") {
		val blocker = directory.resolve("blocker").also { it.writeText("kept") }
		val file = blocker.resolve("format.json")

		val error = saveFormatPreferences(FormatPreferences(DateFormat.DMY_DOT), file).shouldBeLeft()

		val failure = error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		failure.message shouldBe "Could not save the format preferences to $file"
		failure.cause.shouldBeInstanceOf<IOException>()
		blocker.readText() shouldBe "kept"
	}
})
