package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget

/**
 * Verifies that [TextStyles] tells the fields of two states of a form apart by what their text is drawn with, and not
 * by what a program adds to the form that only signs the document.
 */
class TextStylesTest : FunSpec({

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<String, COSBase>) = COSDictionary().apply {
		entries.forEach { (key, value) -> setItem(COSName.getPDFName(key), value) }
	}

	/** The font [base], which is embedded and holds [data], if there is any. */
	fun font(base: String, data: String? = null) = dictionary(
		"Type" to COSName.FONT, "Subtype" to COSName.TYPE1, "BaseFont" to COSName.getPDFName(base),
		*listOfNotNull(data?.let { "FontDescriptor" to dictionary("X" to COSString(it)) }).toTypedArray(),
	)

	/** The entry of a form or a field with the style [text]. */
	fun style(text: String) = "DA" to COSString(text)

	/** The entry of a form with [fonts]. */
	fun fonts(vararg fonts: Pair<String, COSBase>) = "DR" to dictionary("Font" to dictionary(*fonts))

	/** What the text of a field with [entries] is drawn with in a document with [form], or without one. */
	fun drawn(form: COSDictionary?, vararg entries: Pair<String, COSBase>): List<COSBase?> =
		TextStyles(form, Fingerprints { true }).of(FormField(PDAnnotationWidget(dictionary(*entries))))

	val own = style("/F 9 Tf 0 g")
	val form = dictionary(style("/Helv 12 Tf 0 g"), fonts("F" to font("Courier", "a"), "Helv" to font("Helvetica")))

	test("a field without a style is drawn with that of the form, and one with a style is not") {
		val white = dictionary(style("/Helv 1 Tf 1 g"), fonts("F" to font("Courier", "a")))

		drawn(white) shouldNotBe drawn(form)
		drawn(white, own) shouldBe drawn(form, own)
		drawn(white, "Parent" to dictionary(own)) shouldBe drawn(form, "Parent" to dictionary(own))
		drawn(form, own) shouldNotBe drawn(form)
	}

	test("the side the text stands at counts when the field takes it from the form") {
		val left = dictionary("Q" to COSInteger.ZERO)
		val right = dictionary("Q" to COSInteger.TWO)

		drawn(left) shouldNotBe drawn(right)
		drawn(left, "Q" to COSInteger.ONE) shouldBe drawn(right, "Q" to COSInteger.ONE)
	}

	test("a font of the form counts for a field that is drawn with it, and for no other one") {
		mapOf(
			"another font" to fonts("F" to font("ZapfDingbats", "a"), "Helv" to font("Helvetica")),
			"another file of the font" to fonts("F" to font("Courier", "b"), "Helv" to font("Helvetica")),
			"no font" to fonts("Helv" to font("Helvetica")),
		).forEach { (what, fonts) ->
			val changed = dictionary(style("/Helv 12 Tf 0 g"), fonts)
			withClue(what) {
				drawn(changed, own) shouldNotBe drawn(form, own)
				drawn(changed, style("/#46 9 Tf 0 g")) shouldNotBe drawn(form, style("/#46 9 Tf 0 g"))
				drawn(changed) shouldBe drawn(form)
			}
		}
		drawn(dictionary(style("/Helv 12 Tf 0 g"), fonts("Helv" to font("ZapfDingbats")))) shouldNotBe drawn(form)
	}

	test("what a program adds to a form that lacks a style or a font does not count") {
		val added = dictionary(
			style("/Helv 0 Tf 0 g "),
			fonts("Helv" to font("Helvetica"), "ZaDb" to font("ZapfDingbats"), "Mine" to font("Mine", "a")),
		)

		listOf(null, dictionary(), dictionary(style("")), dictionary("DR" to dictionary())).forEach { before ->
			withClue(before) {
				drawn(before) shouldBe drawn(added)
				drawn(before, style("/ZaDb 0 Tf 0 g")) shouldBe drawn(added, style("/ZaDb 0 Tf 0 g"))
				drawn(before) shouldNotBe drawn(form)
			}
		}
	}

	test("a style that is more than a few names, numbers and operators is drawn with any of the fonts") {
		/** A form with two fonts, of which the second holds [data]. */
		fun form(data: String) = dictionary(fonts("F" to font("Courier", "a"), "G" to font("Courier", data)))

		listOf(
			"/F 9 Tf <41", "/F 9 Tf <41>", "/F 9 Tf (/G 9 Tf)", "/F 9 Tf % /G 9 Tf", "/F 9 Tf [/G]", "/F\u000c9 Tf",
			"/F 9 Tf / 1", "/F 9 5e1 Tf", "/F 9 Tf \u00e9", "/F 9 Tf" + " ".repeat(1018),
		).forEach { text ->
			withClue(text.trim()) {
				drawn(form("a"), style(text)) shouldBe drawn(form("a"), style(text))
				drawn(form("a"), style(text)) shouldNotBe drawn(form("b"), style(text))
			}
		}
		listOf(
			"/F 9 Tf", "0 0 .5 rg/F 9.5 Tf", "\r\n/F +9 Tf\t0 g", "0.2 0.3 0.4 0.5 k /F 9 Tf 0 Tr T* '", "",
			"/F 9 Tf" + " ".repeat(1017),
		).forEach { text ->
			withClue(text.trim()) { drawn(form("a"), style(text)) shouldBe drawn(form("b"), style(text)) }
		}
		listOf("/F 9 Tf BI /W 1 ID /G 9 Tf EI", "/#47 9 Tf").forEach { text ->
			withClue(text) { drawn(form("a"), style(text)) shouldNotBe drawn(form("b"), style(text)) }
		}
		drawn(form("a"), "DA" to COSInteger.ONE) shouldBe drawn(form("b"), "DA" to COSInteger.ONE)
	}

	test("a font that many fields are drawn with is read once") {
		var reads = 0
		val counted = object : COSDictionary() {
			override fun entrySet() = super.entrySet().also { reads++ }
		}.apply { setItem(COSName.BASE_FONT, COSName.getPDFName("Mine")) }
		val shared = COSString("/F 9 Tf")
		val styles = TextStyles(dictionary(fonts("F" to counted)), Fingerprints { true })

		listOf(shared, shared, COSString("/F 8 Tf")).forEach {
			styles.of(FormField(PDAnnotationWidget(dictionary("DA" to it))))
		}
		reads shouldBe 1
	}
})
