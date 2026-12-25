package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [visibleTextFont] keeps DSS's own font for every text it can show, takes the font with Greek letters
 * for one it cannot, and names the first character that neither shows.
 */
class VisibleTextFontTest : FunSpec({

	val serif = "PTSerifRegular.ttf"
	val sans = "LiberationSans.ttf"

	/** The first character of [text] that no font shows. */
	fun notShownIn(text: String): String = Character.toString(visibleTextFont(text).shouldBeLeft())

	test("a text that DSS's own font has every character of keeps that font") {
		val texts = listOf("Signed here", "Příliš žluťoučký kůň", "Ľubomír Šťastný", "Иван Петров", "100 € – №", "")

		texts.forEach { text ->
			withClue(text) { visibleTextFont(text).shouldBeRight().name shouldBe serif }
		}
	}

	test("a text with Greek letters is shown whole in the font that has them") {
		listOf("Υπογραφή", "Ὀδυσσεύς", "Podpis: Υ").forEach { text ->
			withClue(text) { visibleTextFont(text).shouldBeRight().name shouldBe sans }
		}
	}

	test("line breaks take no letter of a font, with a carriage return before them or without one") {
		visibleTextFont("Signed\nhere\r\nby me").shouldBeRight().name shouldBe serif
		visibleTextFont("Υπογραφή\r\nεδώ\n").shouldBeRight().name shouldBe sans
		notShownIn("Signed\rhere") shouldBe "\r"
	}

	test("the first character that no font shows is named, also one that is written as two halves") {
		notShownIn("Signed 签名") shouldBe "签"
		notShownIn("Signed\there 签") shouldBe "\t"
		notShownIn("Υπογραφή 😀 签") shouldBe "😀"
	}

	test("a letter that is read from right to left is not shown, as nothing would put it into its order") {
		notShownIn("Signed by שלום") shouldBe "ש"
		notShownIn("Signed by سلام") shouldBe "س"
		notShownIn("Υ\u200F") shouldBe "\u200F"
	}

	test("a character that only DSS's own font has is not named before one that neither font has") {
		val onlyInSerif = "\uF6C3"

		visibleTextFont(onlyInSerif).shouldBeRight().name shouldBe serif
		notShownIn("$onlyInSerif Υ 签") shouldBe "签"
		notShownIn("Υ $onlyInSerif") shouldBe onlyInSerif
	}
})
