package cz.pizavo.omnisign.domain.model.text

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies how [shownInMessage] writes a text that a document or another file gives, for an error
 * message: cut to its first 64 characters, with control, format and separator characters and
 * surrogates written as escapes and backslashes doubled. Verifies too how [shownInReport] writes
 * such a text for a line of a report: whole, with the same characters written as escapes except the
 * two halves of a whole character, and with its backslashes as they are.
 */
class ShownTextTest : FunSpec({

	test("leaves a text of printable characters as it is") {
		shownInMessage("expirationDateOverrides.RSA:1900") shouldBe "expirationDateOverrides.RSA:1900"
	}

	test("cuts a text after its first 64 characters and ends it with three dots") {
		shownInMessage("a".repeat(64)) shouldBe "a".repeat(64)
		shownInMessage("a".repeat(65)) shouldBe "a".repeat(64) + "..."
	}

	test("writes control, format and separator characters as escapes") {
		shownInMessage("a\u001B[31mb") shouldBe "a\\u001b[31mb"
		shownInMessage("a\nb") shouldBe "a\\u000ab"
		shownInMessage("x\u202Ey") shouldBe "x\\u202ey"
		shownInMessage("p\u2028q\u2029r") shouldBe "p\\u2028q\\u2029r"
	}

	test("doubles a backslash, so the text of an escape does not read as the escape") {
		shownInMessage("a\\u001bb") shouldBe "a\\\\u001bb"
	}

	test("writes the half of a character that the cut leaves as an escape") {
		shownInMessage("a".repeat(63) + "\uD83D\uDE00") shouldBe "a".repeat(63) + "\\ud83d..."
	}

	test("writes control, format and separator characters in a report value as escapes") {
		shownInReport("Jan Novák\n  Trust tier:     Qualified") shouldBe "Jan Novák\\u000a  Trust tier:     Qualified"
		shownInReport("a\r\u0085b\u2028c\u2029d\te") shouldBe "a\\u000d\\u0085b\\u2028c\\u2029d\\u0009e"
		shownInReport("a\u001B[2Kb") shouldBe "a\\u001b[2Kb"
		shownInReport("x\u202Ey") shouldBe "x\\u202ey"
	}

	test("keeps a report value whole, with its backslashes and its characters outside the Basic Multilingual Plane") {
		val name = "CN=Doe\\, John, O=" + "a".repeat(100)
		shownInReport(name) shouldBe name
		shownInReport("signer \uD83D\uDE00") shouldBe "signer \uD83D\uDE00"
	}

	test("writes a format character outside the Basic Multilingual Plane in a report value as two escapes") {
		shownInReport("a\uDB40\uDC01b") shouldBe "a\\udb40\\udc01b"
		shownInReport("x\uDB40\uDC20\uDB40\uDC7Fy") shouldBe "x\\udb40\\udc20\\udb40\\udc7fy"
		shownInReport("\uD804\uDCBD\uD834\uDD73\uD834\uDD7A") shouldBe "\\ud804\\udcbd\\ud834\\udd73\\ud834\\udd7a"
		shownInReport("\uDB40\uDC00\uDB40\uDC1F\uDB40\uDC80\uD834\uDD72") shouldBe
			"\uDB40\uDC00\uDB40\uDC1F\uDB40\uDC80\uD834\uDD72"
	}

	test("writes half of a character in a report value as an escape") {
		shownInReport("a\uD83Db") shouldBe "a\\ud83db"
		shownInReport("a\uDE00") shouldBe "a\\ude00"
		shownInReport("\uDE00\uD83D") shouldBe "\\ude00\\ud83d"
	}

	test("gives back a report value it has written unchanged") {
		val shown = shownInReport("a\nb\u001B\uDE00")
		shownInReport(shown) shouldBe shown
	}
})
