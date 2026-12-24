package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Verifies that the error for a configuration document that cannot be read says where it goes wrong without the
 * credentials that a URL near that place holds, neither in its details nor in its cause, and that an error which
 * quotes no URL is left as Jackson or kotlinx.serialization words it. A URL that is part of a name in the document
 * is shown without its credentials.
 */
@OptIn(ExperimentalSerializationApi::class)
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

	test("a URL in the name of a profile is shown without its credentials where the name leads to the setting") {
		val error = errorOf(
			JsonConfigSerializer(),
			"""{"profiles": {"work:https://user:secret@host/path": {"name": "x", "hashAlgorithm": "SHA999"}}}""",
		)

		error.details.shouldNotBeNull() shouldContain
			"The value of profiles.work:https://...@host/path.hashAlgorithm at line 1, column "
		shouldHideSecrets(error)
	}

	test("a name that YAML makes of a setting and its URL, for want of a space, is shown without the credentials") {
		val shownName = "url:https://...@host/path?..."
		val foreign = "holds only properties it does not have in a configuration:"
		val longLogin = "s".repeat(80)
		mapOf(
			"{url:$url, timeout:5}" to "Top-level properties: $shownName, timeout:5",
			"{url:https://user:$longLogin@host}" to "Top-level properties: url:https://...@host",
			"{url:user:secret@host}" to "Top-level properties: ...",
			"global: {timestampServer: {url:$url, timeout:5}}" to
				"global.timestampServer $foreign $shownName, timeout:5",
			"profiles: {\"work:$url\": {rules: 1}}" to
				"profiles.work:https://...@host/path?... $foreign rules",
		).forEach { (document, details) ->
			withClue(document) {
				YamlConfigSerializer().deserializeApp(document).shouldBeLeft().details shouldBe details
			}
		}
	}

	test("a failure of kotlinx.serialization that quotes a URL is worded by its setting and its place alone") {
		val json = Json { exceptionsWithDebugInfo = false }
		val untilValueEnds = """{"global": {"validation": {"checkRevocation": "$url""""
		mapOf(
			"""{"global": {"defaultHashAlgorithm": "$url"}}""" to " of global.defaultHashAlgorithm",
			"""{"global": {"defaultHashAlgorithm": "$url at path $.x\n"}}""" to " of global.defaultHashAlgorithm",
			"""{"profiles": {"work": {"hashAlgorithm": "$url"}}}""" to " of profiles[...].hashAlgorithm",
			"""$untilValueEnds}}}""" to " of global.validation.checkRevocation at offset ${untilValueEnds.length}",
			"""@{}""" to " at offset 0",
		).forEach { (document, place) ->
			withClue(document) {
				val failure = shouldThrow<SerializationException> { json.decodeFromString<AppConfig>(document) }

				readFailureDetails(failure) shouldBe "The value$place is not of the kind that belongs there. " +
					"It is not repeated here, because a URL may hold a password."
			}
		}
	}

	test("a failure of kotlinx.serialization that quotes no URL keeps its own words") {
		val failure = shouldThrow<SerializationException> {
			Json.decodeFromString<AppConfig>("""{"global": {"defaultHashAlgorithm": "SHA999"}}""")
		}

		readFailureDetails(failure).shouldNotBeNull() shouldContain "'SHA999' at path $.global.defaultHashAlgorithm"
	}

	test("an error that quotes no URL keeps Jackson's words, which list the values a setting takes") {
		val error = errorOf(JsonConfigSerializer(), """{"global": {"defaultHashAlgorithm": "SHA999"}}""")

		error.details.shouldNotBeNull() shouldContain "SHA999"
		error.details.shouldNotBeNull() shouldContain "SHA512"
		error.cause.shouldNotBeNull().message shouldBe error.details
	}
})
