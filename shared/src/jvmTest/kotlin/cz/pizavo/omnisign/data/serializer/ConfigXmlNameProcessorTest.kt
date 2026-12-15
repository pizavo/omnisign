package cz.pizavo.omnisign.data.serializer

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import tools.jackson.dataformat.xml.XmlNameProcessor
import tools.jackson.dataformat.xml.XmlNameProcessors

/**
 * Verifies [ConfigXmlNameProcessor]: it encodes a name that the namespace-aware XML reader refuses as
 * an element name, the way Jackson's own Base64 name processor does, and a name that starts with its
 * prefix; it leaves every other name as it is, Czech and Slovak letters included; and it decodes what it
 * encodes, reading a prefixed name that does not decode to UTF-8 text as it stands.
 */
class ConfigXmlNameProcessorTest : FunSpec({

	val processor = ConfigXmlNameProcessor()

	/** [name] as [by] writes it. */
	fun encoded(name: String, by: XmlNameProcessor = processor): String =
		XmlNameProcessor.XmlName().apply { localPart = name }.also(by::encodeName).localPart

	/** [name] as the processor reads it. */
	fun decoded(name: String): String =
		XmlNameProcessor.XmlName().apply { localPart = name }.also(processor::decodeName).localPart

	test("a name the reader refuses is encoded as Jackson's own Base64 name processor encodes it") {
		for (name in listOf("2 Production & test", "a/b (c)", "-x", ".y", "", "<tag>", "🔏 seal")) {
			encoded(name) shouldStartWith "base64_tag_"
			encoded(name) shouldBe encoded(name, XmlNameProcessors.newBase64Processor())
		}
	}

	test("a name with a colon is encoded, since the reader would take it for an undeclared prefix") {
		encoded("cz:qualified") shouldStartWith "base64_tag_"
	}

	test("a name the reader accepts is written as it is, Czech and Slovak letters included") {
		for (name in listOf("work", "work_2", "a.b-c", "_x", "Výchozí", "Ľudovít", "kvalifikovaný-podpis")) {
			encoded(name) shouldBe name
		}
	}

	test("a name that starts with the prefix is encoded, so that it reads back unchanged") {
		encoded("base64_tag_QQ") shouldNotBe "base64_tag_QQ"
		decoded(encoded("base64_tag_QQ")) shouldBe "base64_tag_QQ"
	}

	test("every encoded name reads back as it was") {
		for (name in listOf("2 Production & test", "cz:qualified", "", "🔏 seal", "Výchozí profil")) {
			decoded(encoded(name)) shouldBe name
		}
	}

	test("a prefixed name that does not decode to UTF-8 text is read as it stands") {
		for (name in listOf("base64_tag_x.y", "base64_tag_QQ==", "base64_tag__w")) {
			decoded(name) shouldBe name
		}
	}

	test("a name without the prefix is read as it stands") {
		decoded("Výchozí") shouldBe "Výchozí"
	}
})
