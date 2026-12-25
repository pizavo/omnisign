package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.ByteRange
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

/** Verifies what counts as something that follows the end of a signature in a document. */
class FollowingBytesTest : FunSpec({

	/** Whether a document goes on that has [rest] after what a signature covers. */
	fun goesOn(rest: String): Boolean {
		val document = "signed<>signed".encodeToByteArray() + rest.toByteArray(Charsets.ISO_8859_1)
		return InMemoryDocument(document).goesOnAfter(ByteRange(intArrayOf(0, 6, 8, 6)))
	}

	test("nothing, white space and marks for the end of the file do not count") {
		listOf("", " ", "\r\n", "\u0000\t\u000c\n\r ", "%%EOF", "\n%%EOF\r\n", "%%EOF%%EOF ").forEach { rest ->
			withClue("'$rest'") { goesOn(rest) shouldBe false }
		}
	}

	test("anything else counts, wherever it is") {
		listOf(
			"a", " \n1 0 obj", "%%EOF\nx", "%%EO", "%", "%%EOFF", "x%%EOF", "\u00a0", "\u0085", "\u000b",
		).forEach { rest -> withClue("'$rest'") { goesOn(rest) shouldBe true } }
	}

	test("a signature that says it covers more than there is has nothing after it") {
		InMemoryDocument(ByteArray(10)).goesOnAfter(ByteRange(intArrayOf(0, 2, 4, 1_000))) shouldBe false
	}

	test("a signature whose range has no sense covers nothing") {
		InMemoryDocument(ByteArray(10) { 'x'.code.toByte() })
			.goesOnAfter(ByteRange(intArrayOf(0, 2, Int.MAX_VALUE, Int.MAX_VALUE))) shouldBe true
	}

	test("a document that is not in memory is read") {
		val document = mockk<DSSDocument> { every { openStream() } answers { "signed\n1".byteInputStream() } }

		document.goesOnAfter(ByteRange(intArrayOf(0, 2, 4, 2))) shouldBe true
		document.goesOnAfter(ByteRange(intArrayOf(0, 2, 4, 4))) shouldBe false
	}
})
