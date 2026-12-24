package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Verifies that [decodeDocument] reads what the file holds, and that its exception for a file it cannot read says
 * where and what kind of mistake it is in words of its own. It repeats nothing of the file, whether or not that looks
 * like a URL, and carries no cause, which would.
 */
@OptIn(ExperimentalSerializationApi::class)
class DecodeDocumentTest : FunSpec({

	val json = Json { exceptionsWithDebugInfo = false }
	val notRepeated = "What stands there is not repeated here, because it may be part of a password."

	/** Check that [text] cannot be read with [deserializer], and that the exception gives [message] alone. */
	fun shouldBeRefused(
		text: String,
		message: String,
		deserializer: DeserializationStrategy<*> = AppConfig.serializer(),
	) = withClue(text) {
		val failure = shouldThrow<SerializationException> { json.decodeDocument(deserializer, text) }

		failure.message shouldBe message
		failure.cause.shouldBeNull()
	}

	test("a file that can be read gives the value it holds") {
		json.decodeDocument(AppConfig.serializer(), """{"activeProfile": "work"}""") shouldBe
			AppConfig(activeProfile = "work")
	}

	test("a file that is not valid JSON is told by the line and the column of the mistake") {
		val check = "$notRepeated Check the quotes, the commas and the brackets."
		mapOf(
			"}" to "line 1, column 1",
			"@{}" to "line 1, column 3",
			"{\n  \"activeProfile\": \"a\"\n  \"pA55wd99\": 1\n}" to "line 3, column 4",
			"{\"global\": {\"timestampServer\": {\n\"url\": \"https://alice:secret@host" to "line 2, column 14",
			"{\"global\": {\"timestampServer\": \"pA55wd99\"},\nx" to "line 2, column 1",
		).forEach { (text, place) -> shouldBeRefused(text, "The document is not valid JSON at $place. $check") }
		shouldBeRefused("", "The document is not valid JSON. $check")
	}

	test("a value that does not fit its setting is told by the setting, without the name of an entry of a map") {
		val another = "is not of the kind that belongs there. $notRepeated"
		listOf("https://alice:secret@host/path?key=token#x", "pA55wd99", "pA55 at path $.x\\n").forEach { value ->
			shouldBeRefused(
				"""{"global": {"defaultHashAlgorithm": "$value"}}""",
				"The value of global.defaultHashAlgorithm $another",
			)
			shouldBeRefused(
				"""{"profiles": {"pA55wd99": {"hashAlgorithm": "$value"}}}""",
				"The value of profiles[...].hashAlgorithm $another",
			)
			shouldBeRefused(
				"{\"global\": {\n\"timestampServer\": \"$value\"}}",
				"The value of global.timestampServer at line 2, column 20 $another",
			)
		}
		shouldBeRefused(
			"""{"profiles": {"pA55wd99": {"name": null}}}""",
			"The value of profiles[...].name at line 1, column 36 $another",
		)
	}

	test("a setting this version does not know is told by its place, without its name") {
		mapOf(
			"{\"activeProfile\": \"a\",\n \"pA55wd99\": 1}" to " at line 2, column 3",
			"{\r\n\"global\": {\"pA55wd99\": {}}}" to " at line 2, column 13",
			"""{"\u0070A55wd99": 1}""" to "",
		).forEach { (text, place) ->
			shouldBeRefused(text, "The document holds a setting$place that this version of OmniSign does not know.")
		}
	}

	test("a value of a file that is a map is told by its place in an entry, whose name is left out") {
		val entries = MapSerializer(String.serializer(), RenewalCheckCacheEntry.serializer())
		shouldBeRefused(
			"""{"C:/a.pdf": {"sizeBytes": 1, "lastModifiedMillis": 2, "earliestRenewalAt": "pA55wd99"}}""",
			"The value of [...].earliestRenewalAt is not of the kind that belongs there. $notRepeated",
			entries,
		)
	}

	test("a value that is missing is told by the setting that needs it") {
		shouldBeRefused(
			"""{"profiles": {"pA55wd99": {"hashAlgorithm": "SHA512"}}}""",
			"The document has no value for profiles[...].name, which needs one.",
		)
		shouldBeRefused(
			"""{"sizeBytes": 1, "earliestRenewalAt": "2030-01-01T00:00:00Z"}""",
			"The document has no value for lastModifiedMillis, which needs one.",
			RenewalCheckCacheEntry.serializer(),
		)
	}

	test("a file that holds a text or a list instead of settings is told so") {
		listOf("\"pA55wd99\"", "[1]", "null").forEach { text ->
			shouldBeRefused(text, "The document holds no named settings: it is empty, a single value or a list.")
		}
	}
})
