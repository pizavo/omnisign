package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Verifies that the error for a configuration document that cannot be read says where it goes wrong and what kind
 * of mistake it is in words of its own, and repeats nothing that stands in the document, whether or not it looks
 * like a URL: neither what the parser stopped at, nor a value that does not fit its setting, nor the name of an
 * entry of a map, nor a name that may be a piece of a URL. It carries no exception, since that quotes the document.
 * A character that YAML does not take, which nobody sees, is told by the place it stands at.
 */
class ReadFailureDetailsTest : FunSpec({

	val notRepeated = "What stands there is not repeated here, because it may be part of a password."
	val json = JsonConfigSerializer()
	val yaml = YamlConfigSerializer()
	val xml = XmlConfigSerializer()

	/** What the error for a document that is no valid [format] says, given the [place] the parser stopped at. */
	fun invalid(format: String, place: String): String = "The document is not valid $format at $place. $notRepeated " +
		when (format) {
			"JSON" -> "Check the quotes, the commas and the brackets."
			"YAML" -> "Check the indentation, the space after each colon, and the quotes, which a value with special " +
				"characters needs."
			else -> "Check that every element is closed by its own name, and that & is written as &amp; and < as &lt;."
		}

	/** Check that [serializer] refuses [document] as no configuration it can read, for the reason in [details]. */
	fun shouldBeRefused(serializer: JacksonConfigSerializer, document: String, details: String) = withClue(document) {
		val error = serializer.deserializeApp(document).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.LoadFailed>().details shouldBe details
		error.cause.shouldBeNull()
	}

	test("an XML syntax error names its place, not what the parser takes for an entity in the password of a URL") {
		val before = "<AppConfig>\n<global>\n" + "<note>filler</note>\n".repeat(40)
		listOf("x&pA55wd99!@", "x&pA55wd99;@").forEach { login ->
			shouldBeRefused(
				xml,
				"$before<url>https://alice:${login}tsa.example.org</url>\n</global>\n</AppConfig>",
				invalid("XML", "line 43, column 31"),
			)
		}
	}

	test("a wrong closing tag in XML is told as such a mistake, though a URL stands near it") {
		val url = "<url>https://alice:secret@tsa.example.org</url>"
		shouldBeRefused(xml, "<AppConfig>\n$url\n<a></pA55wd99>\n</AppConfig>", invalid("XML", "line 3, column 14"))
		shouldBeRefused(xml, "<AppConfig>\n$url\n", invalid("XML", "line 3, column 1"))
		shouldBeRefused(xml, "pA55wd99", invalid("XML", "line 1, column 2"))
	}

	test("a JSON syntax error names its place, not the word or the character the parser stopped at") {
		shouldBeRefused(json, "{\"activeProfile\":\n pA55wd99}", invalid("JSON", "line 2, column 2"))
		shouldBeRefused(json, """{"activeProfile": "alice:p"A55wd99@host"}""", invalid("JSON", "line 1, column 28"))
		shouldBeRefused(json, """{"activeProfile": "pA55wd99""", invalid("JSON", "line 1, column 28"))
	}

	test("a YAML syntax error names its place and where what it is in begins, not what the parser stopped at") {
		shouldBeRefused(yaml, "activeProfile: !pA55wd99!x y\n", invalid("YAML", "line 1, column 16"))
		shouldBeRefused(yaml, "activeProfile: a\nglobal: \"wd99\\pA55\"\n", invalid("YAML", "line 2, column 15"))
		shouldBeRefused(
			yaml,
			"global:\n  timestampServer:\n    url: \"https://alice:pA55wd99@host\n",
			invalid("YAML", "line 4, column 1, in what begins at line 3, column 10"),
		)
	}

	test("a character that YAML does not take is told as such, by the place it stands at") {
		val advice = "that a YAML file may not hold, such as a control character. Delete it, or write it as an " +
			"escape in double quotes, such as \\x01, and check that the file is saved as UTF-8."
		mapOf(
			"a: 1\nb: 2\nc: 3\nd: \"x\u0001y\"" to "line 4, column 6",
			"a: 1\r\nb: 2\rc: \"x\u0001y\"" to "line 3, column 6",
			(1..299).joinToString("") { "k$it: 1\n" } + "c: \"x\u0001y\"" to "line 300, column 6",
			"a: \uD83D\uDE00\nb: \"x\u0001y\"" to "line 2, column 6",
			"\uFEFF\u0001" to "line 1, column 1",
		).forEach { (document, place) ->
			shouldBeRefused(yaml, document, "The document holds a character at $place $advice")
		}
		shouldBeRefused(yaml, "a: \uD83D", "The document holds a character $advice")
	}

	test("a document that goes on after its end is told so, by the place where it does") {
		val oneOnly = "It may hold one document only."
		val goesOn = "The document goes on after its end at"
		shouldBeRefused(json, "{}\n{\"pA55wd99\": 1}", "$goesOn line 2, column 1. $oneOnly")
		shouldBeRefused(yaml, "a: 1\n---\npA55wd99", "$goesOn line 3, column 1. $oneOnly")
	}

	test("a document with more levels than the parsers take is told so") {
		shouldBeRefused(
			json,
			"[".repeat(2000),
			"The document is nested too deeply, or a name, a number or a text in it is too long.",
		)
	}

	test("a value that does not fit its setting is not repeated, the setting and the names it takes are given") {
		val names = HashAlgorithm.entries.joinToString()
		val setting = "global.defaultHashAlgorithm"
		listOf("https://alice:secret@host/path?key=token#x", "alice:secret@host", "pA55wd99").forEach { value ->
			shouldBeRefused(
				json,
				"""{"global": {"defaultHashAlgorithm": "$value"}}""",
				"The value of $setting at line 1, column 37 is not one of $names. $notRepeated",
			)
			shouldBeRefused(
				yaml,
				"global:\n  defaultHashAlgorithm: \"$value\"\n",
				"The value of $setting at line 2, column 25 is not one of $names. $notRepeated",
			)
		}
	}

	test("a value of another kind than its setting takes is not repeated, and the setting is given") {
		val another = "is not of the kind that belongs there. $notRepeated"
		shouldBeRefused(
			json,
			"""{"global": {"timestampServer": "https://alice:secret@host"}}""",
			"The value of global.timestampServer at line 1, column 32 $another",
		)
		shouldBeRefused(
			json,
			"""{"schedulerConfig": {"runAtHour": 99999999999}}""",
			"The value of schedulerConfig.runAtHour at line 1, column 46 $another",
		)
	}

	test("a setting within an entry of a map or a list is given without the entry's name, which may hold anything") {
		shouldBeRefused(
			json,
			"""{"profiles": {"pA55wd99": {"name": "x", "validation": {"customTrustedLists": ["wd99"]}}}}""",
			"The value of profiles[...].validation.customTrustedLists[0] at line 1, column 79 is not of the kind " +
				"that belongs there. $notRepeated",
		)
	}

	test("a value that is missing is told by the setting that needs it") {
		shouldBeRefused(
			json,
			"""{"profiles": {"pA55wd99": {"hashAlgorithm": "SHA512"}}}""",
			"The document has no value for profiles[...].name at line 1, column 53, which needs one.",
		)
	}

	test("a document that is empty, a text or a list is told so") {
		val none = "The document holds no named settings: it is empty, a single value or a list."
		listOf("" to json, "\"pA55wd99\"" to json, "[1]" to json, "https://alice:secret@host" to yaml, "" to yaml)
			.forEach { (document, serializer) -> shouldBeRefused(serializer, document, none) }
	}

	test("a name that YAML makes of a piece of a URL is not shown, whether or not the piece looks like one") {
		mapOf(
			"{url:https://alice:pA55,wd99@host}" to "Top-level properties: url:..., ...",
			"{url:https://alice:pA55,\nwd99,x@host}" to "Top-level properties: url:..., ..., ...",
			"{url:alice:pA55,wd99:x@host,\"t0k3n\"}" to "Top-level properties: url:..., ..., ...",
			"{url: https://alice:pA55,wd99,x@host, y: 1}" to "Top-level properties: url, ..., ..., ...",
			"{url: https://host/?a=1,t0k3n, timeout: 5}" to "Top-level properties: url, ..., timeout",
			"{https://host/?a=1,t0k3n}" to "Top-level properties: https:..., ...",
			"{host/?key=t0k3n}" to "Top-level properties: host/?...",
			"{wd99@host}" to "Top-level properties: ...",
			"activeProfile: a\nb: {}\nc: {url: https://alice:pA55,b@host}" to
				"Top-level properties a full configuration does not have: b, c",
			"global: {timestampServer: {uri:https://alice:pA55,wd99, a: 1}}" to
				"global.timestampServer holds only properties it does not have in a configuration: uri:..., ..., ...",
			"profiles: {wd99@host: {a: 1}}" to
				"profiles[...] holds only properties it does not have in a configuration: a",
			"profiles: {work: {a: 1}}" to "profiles.work holds only properties it does not have in a configuration: a",
		).forEach { (document, details) ->
			withClue(document) { yaml.deserializeApp(document).shouldBeLeft().details shouldBe details }
		}
	}

	test("the names of a YAML document that stand at the start of a line or a block are shown as they are") {
		mapOf(
			"image: nginx\n\"a b\": 1\n'c d' : 2" to "Top-level properties: image, a b, c d",
			"{\n  image: nginx,\n  ports: [80],\n}" to "Top-level properties: image, ports",
			"{ image: nginx }" to "Top-level properties: image",
			"image: nginx,port" to "Top-level properties: image",
		).forEach { (document, details) ->
			withClue(document) { yaml.deserializeApp(document).shouldBeLeft().details shouldBe details }
		}
	}

	test("a name that XML makes of a piece of a URL, which text stands before, is not shown") {
		xml.deserializeApp("<a><url>x</url><b/>https://alice:pA55<wd99/>x@host <x:t0k3n xmlns:x='u'/></a>")
			.shouldBeLeft().details shouldBe "Top-level properties: url, b, ..., ..."
	}

	test("a name in JSON and XML is shown up to its first colon or query, and not at all when it holds an address") {
		mapOf(
			"""{"a,b": 1, "work:https://alice:pA55wd99@host": 2, "url:https://host/?key=t0k3n": 3, "why?": 4}""" to
				"a,b, ..., url:..., why?",
			"""{"/path#t0k3n": 1, "R&D \u2013 (2)": 2}""" to "/path#..., R&D – (2)",
		).forEach { (document, names) ->
			withClue(document) {
				json.deserializeApp(document).shouldBeLeft().details shouldBe "Top-level properties: $names"
			}
		}
		xml.deserializeApp("<a><image>x</image><t0k3n/></a>").shouldBeLeft().details shouldBe
			"Top-level properties: image, t0k3n"
	}
})
