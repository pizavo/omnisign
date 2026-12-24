package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Verifies that the error for a configuration document that cannot be read says where it goes wrong without the
 * credentials that a URL near that place holds, neither in its details nor in its cause, and that an error which
 * quotes no URL is left as Jackson words it.
 */
class ReadFailureDetailsTest : FunSpec({

	val url = "https://user:secret@host/path?key=token#x"

	/** The error [serializer] reports for [document], which is no full configuration. */
	fun errorOf(serializer: JacksonConfigSerializer, document: String): ConfigurationError.LoadFailed =
		serializer.deserializeApp(document).shouldBeLeft().shouldBeInstanceOf<ConfigurationError.LoadFailed>()

	/** Check that neither the details nor a cause of [error] hold a part of [url] that is secret. */
	fun shouldHideSecrets(error: ConfigurationError.LoadFailed) {
		val shown = error.details + error.cause?.stackTraceToString()
		listOf("secret", "token", "user:", "#x").forEach { shown shouldNotContain it }
	}

	test("a YAML syntax error gives the problem and its place, not the line, which may hold a URL") {
		val atProblem = errorOf(YamlConfigSerializer(), "global:\n  timestampServer: {url: \"$url\" timeout: 5}\n")
		val atContext = errorOf(YamlConfigSerializer(), "global:\n  timestampServer:\n    url: \"$url\n")

		withClue(atProblem.details) {
			atProblem.details.shouldNotBeNull() shouldContain Regex("^expected .* at line 2, column [0-9]+$")
		}
		withClue(atContext.details) {
			atContext.details shouldBe "found unexpected end of stream at line 4, column 1"
		}
		listOf(atProblem, atContext).forEach { error ->
			shouldHideSecrets(error)
			error.cause.shouldBeNull()
		}
	}

	test("a URL that stands where a setting takes something else is not repeated, and the setting is named") {
		mapOf(
			JsonConfigSerializer() to """{"global": {"timestampServer": "$url"}}""",
			YamlConfigSerializer() to "global:\n  timestampServer: \"$url\"\n",
		).forEach { (serializer, document) ->
			withClue(document) {
				val error = errorOf(serializer, document)

				error.details.shouldNotBeNull() shouldContain "The value of global.timestampServer at line "
				error.details.shouldNotBeNull() shouldContain "is not of the kind that belongs there"
				shouldHideSecrets(error)
				error.cause.shouldBeNull()
			}
		}
	}

	test("a URL among the profiles is not repeated either, and the profile is named, its name escaped") {
		val error = errorOf(
			JsonConfigSerializer(),
			"""{"profiles": {"wo\nrk": {"name": "x", "validation": {"customTrustedLists": ["$url"]}}}}""",
		)

		error.details.shouldNotBeNull() shouldContain
			"The value of profiles.wo\\u000ark.validation.customTrustedLists[0] at line 1, column "
		shouldHideSecrets(error)
	}

	test("an address without a scheme is not repeated either") {
		val error = errorOf(JsonConfigSerializer(), """{"global": {"timestampServer": "user:secret@host"}}""")

		error.details.shouldNotBeNull() shouldContain "The value of global.timestampServer at line 1, column "
		shouldHideSecrets(error)
	}

	test("an error that quotes no URL keeps Jackson's words, which list the values a setting takes") {
		val error = errorOf(JsonConfigSerializer(), """{"global": {"defaultHashAlgorithm": "SHA999"}}""")

		error.details.shouldNotBeNull() shouldContain "SHA999"
		error.details.shouldNotBeNull() shouldContain "SHA512"
		error.cause.shouldNotBeNull().message shouldBe error.details
	}
})
