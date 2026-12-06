package cz.pizavo.omnisign.domain.model.text

import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Verifies [LocalizableTextSerializer]: a keyed message travels with its English, a reader that
 * does not know its key shows that English instead of failing to read the response around it, and
 * the form stays the one that readers and writers built before the serializer use.
 */
class LocalizableTextSerializerTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }
	val keyed: LocalizableText = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "2 certificates")
	val literal: LocalizableText = LocalizableText.Literal("Verbatim DSS message")
	val keyedType = "cz.pizavo.omnisign.domain.model.text.LocalizableText.Keyed"
	val literalType = "cz.pizavo.omnisign.domain.model.text.LocalizableText.Literal"

	test("a keyed message travels with its English beside its key and arguments") {
		Json.parseToJsonElement(Json.encodeToString(keyed)).jsonObject shouldBe buildJsonObject {
			put("type", keyedType)
			put("key", "WARNING_REVOCATION_NOT_FOUND")
			putJsonArray("args") { add("2 certificates") }
			put("english", keyed.english())
		}
	}

	test("a literal keeps the form it had") {
		Json.encodeToString(literal) shouldBe """{"type":"$literalType","value":"Verbatim DSS message"}"""
	}

	test("both kinds read back as they were written, by a reader that knows every property") {
		Json.decodeFromString<LocalizableText>(Json.encodeToString(keyed)) shouldBe keyed
		Json.decodeFromString<LocalizableText>(Json.encodeToString(literal)) shouldBe literal
	}

	test("a message reads the same whatever order its properties come in") {
		val reversedKeyed = buildJsonObject {
			put("english", keyed.english())
			putJsonArray("args") { add("2 certificates") }
			put("key", "WARNING_REVOCATION_NOT_FOUND")
			put("type", keyedType)
		}
		val reversedLiteral = buildJsonObject {
			put("value", "Verbatim DSS message")
			put("type", literalType)
		}

		json.decodeFromString<LocalizableText>(reversedKeyed.toString()) shouldBe keyed
		json.decodeFromString<LocalizableText>(reversedLiteral.toString()) shouldBe literal
	}

	test("a keyed message sent without arguments reads as one that has none") {
		val text = json.decodeFromString<LocalizableText>(
			"""{"type":"$keyedType","key":"ARCHIVING_REVOCATION_INFO_FAILED"}""",
		)

		text shouldBe LocalizableText.Keyed(MessageKey.ARCHIVING_REVOCATION_INFO_FAILED)
		text.english() shouldBe "Failed to obtain revocation information"
	}

	test("a key this build does not know reads as the English the writer sent") {
		val text = json.decodeFromString<LocalizableText>(
			"""{"type":"$keyedType","key":"WARNING_FROM_A_NEWER_SERVER","args":["2 certificates"],""" +
				""""english":"2 certificates name no revocation source"}""",
		)

		text shouldBe LocalizableText.Literal("2 certificates name no revocation source")
	}

	test("a key this build does not know, sent without English, reads as the key and its arguments") {
		val text = json.decodeFromString<LocalizableText>(
			"""{"type":"$keyedType","key":"WARNING_FROM_A_NEWER_SERVER","args":["2 certificates","CA"]}""",
		)

		text shouldBe LocalizableText.Literal("WARNING_FROM_A_NEWER_SERVER, 2 certificates, CA")
	}

	test("a message from a writer that sends no English reads as the message it names") {
		val legacyKeyed: LegacyLocalizableText =
			LegacyLocalizableText.Keyed(MessageKey.WARNING_REVOCATION_NOT_FOUND, listOf("2 certificates"))
		val legacyLiteral: LegacyLocalizableText = LegacyLocalizableText.Literal("Verbatim DSS message")

		json.decodeFromString<LocalizableText>(Json.encodeToString(legacyKeyed)) shouldBe keyed
		json.decodeFromString<LocalizableText>(Json.encodeToString(legacyLiteral)) shouldBe literal
	}

	test("a reader built before the English was added reads both kinds as it did") {
		json.decodeFromString<LegacyLocalizableText>(Json.encodeToString(keyed)) shouldBe
			LegacyLocalizableText.Keyed(MessageKey.WARNING_REVOCATION_NOT_FOUND, listOf("2 certificates"))
		json.decodeFromString<LegacyLocalizableText>(Json.encodeToString(literal)) shouldBe
			LegacyLocalizableText.Literal("Verbatim DSS message")
	}

	test("a warning with a key this build does not know leaves the rest of the signing result readable") {
		val meta = json.decodeFromString<SigningResultMeta>(
			"""{"signatureId":"sig-1","signatureLevel":"PADES_BASELINE_LT","annotatedWarnings":[""" +
				"""{"summary":${Json.encodeToString(keyed)},"affectedIds":["C-1"]},""" +
				"""{"summary":{"type":"$keyedType","key":"WARNING_FROM_A_NEWER_SERVER","args":[],""" +
				""""english":"A warning this build does not know"}}],"hasRevocationWarnings":true}""",
		)

		meta.signatureId shouldBe "sig-1"
		meta.hasRevocationWarnings shouldBe true
		meta.annotatedWarnings.map { it.summary } shouldBe
			listOf(keyed, LocalizableText.Literal("A warning this build does not know"))
		meta.annotatedWarnings.first().affectedIds shouldBe listOf("C-1")
	}

	test("a message of a type this build does not know reads as its English, and fails without it") {
		val pluralType = "cz.pizavo.omnisign.domain.model.text.LocalizableText.Plural"

		json.decodeFromString<LocalizableText>("""{"type":"$pluralType","english":"2 files"}""") shouldBe
			LocalizableText.Literal("2 files")
		shouldThrow<SerializationException> { json.decodeFromString<LocalizableText>("""{"type":"$pluralType"}""") }
	}

	test("a keyed message without a key, or a literal without a value, fails to read") {
		shouldThrow<SerializationException> { json.decodeFromString<LocalizableText>("""{"type":"$keyedType"}""") }
		shouldThrow<SerializationException> { json.decodeFromString<LocalizableText>("""{"type":"$literalType"}""") }
	}
})
