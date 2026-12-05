package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.plugins.serverJson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Tests of [asciiJson], which keeps the JSON of a response header to printable ASCII, so that Netty
 * does not turn the letters of Czech and Slovak names into `?`, while a JSON parser still reads the
 * document it was given.
 */
class AsciiJsonTest : FunSpec({

	test("leaves JSON that is all printable ASCII as it is") {
		val json = """{"signatureId":"sig-1","note":"tab\tand \"quote\" \\ escaped","ids":["C-1"]}"""

		asciiJson(json) shouldBe json
	}

	test("writes each character from U+007F up as a \\u escape") {
		asciiJson("""{"name":"Jiří Dvořák","rest":"č ľ ů ž"}""") shouldBe
			"""{"name":"Ji\u0159\u00ed Dvo\u0159\u00e1k","rest":"\u010d \u013e \u016f \u017e"}"""
	}

	test("escapes DEL and the Latin-1 letters, which Netty would pass as single bytes") {
		asciiJson("\u007f á") shouldBe """\u007f \u00e1"""
	}

	test("writes a character outside the Basic Multilingual Plane as the escapes of its two surrogates") {
		asciiJson("{\"seal\":\"\uD83D\uDD0F\"}") shouldBe """{"seal":"\ud83d\udd0f"}"""
	}

	test("a JSON parser reads the escaped result metadata back as the metadata it was") {
		val meta = SigningResultMeta(
			signatureId = "sig-přihláška",
			signatureLevel = "PADES_BASELINE_B",
			annotatedWarnings = listOf(
				AnnotatedWarning(
					summary = LocalizableText.Literal("Certifikát Jiřího Dvořáka brzy vyprší"),
					affectedIds = listOf("C-1"),
					idNames = mapOf("C-1" to "Jiří Dvořák"),
				),
			),
		)

		val header = asciiJson(serverJson.encodeToString(meta))

		header.all { it.code in 0x20..0x7E } shouldBe true
		serverJson.decodeFromString<SigningResultMeta>(header) shouldBe meta
	}
})
