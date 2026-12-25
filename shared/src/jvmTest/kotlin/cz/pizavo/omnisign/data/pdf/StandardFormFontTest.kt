package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString

/**
 * Verifies that [isStandardFormFont] knows the fonts that PDFBox and Acrobat add to a form, and takes no other font
 * for one of them.
 */
class StandardFormFontTest : FunSpec({

	/** The name [text] stands for in a PDF. */
	fun name(text: String): COSName = COSName.getPDFName(text)

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<String, COSBase>) = COSDictionary().apply {
		entries.forEach { (key, value) -> setItem(name(key), value) }
	}

	/** The font [base] as a program writes a standard one, with [entries]. */
	fun font(base: String, vararg entries: Pair<String, COSBase>) = dictionary(
		"Type" to COSName.FONT, "Subtype" to COSName.TYPE1, "BaseFont" to name(base), *entries,
	)

	/** An encoding with the differences in [text], written as in a PDF. */
	fun encoding(text: String) = "Encoding" to dictionary(
		"Type" to COSName.ENCODING,
		"Differences" to COSArray(text.replace("/", " /").trim().split(Regex("\\s+")).map { item ->
			if (item.startsWith("/")) name(item.drop(1)) else COSInteger.get(item.toLong())
		}),
	)

	/** What Acrobat gives its Helvetica as the encoding. */
	val ofAcrobat = "24/breve/caron/circumflex/dotaccent/hungarumlaut/ogonek/ring/tilde 39/quotesingle 96/grave " +
		"128/bullet/dagger/daggerdbl/ellipsis/emdash/endash/florin/fraction/guilsinglleft/guilsinglright/minus" +
		"/perthousand/quotedblbase/quotedblleft/quotedblright/quoteleft/quoteright/quotesinglbase/trademark/fi/fl" +
		"/Lslash/OE/Scaron/Ydieresis/Zcaron/dotlessi/lslash/oe/scaron/zcaron 160/Euro 164/currency 166/brokenbar " +
		"168/dieresis/copyright/ordfeminine 172/logicalnot/.notdef/registered/macron/degree/plusminus/twosuperior" +
		"/threesuperior/acute/mu 183/periodcentered/cedilla/onesuperior/ordmasculine 188/onequarter/onehalf" +
		"/threequarters 192/Agrave/Aacute"
	val winAnsi = "Encoding" to COSName.WIN_ANSI_ENCODING

	test("a font that a form lacks, or that PDFBox or Acrobat adds to it, is a standard one") {
		listOf(
			COSName.HELV to null,
			COSName.HELV to font("Helvetica"),
			COSName.HELV to font("Helvetica", winAnsi),
			COSName.HELV to font("Helvetica", "Encoding" to COSName.PDF_DOC_ENCODING),
			COSName.HELV to font("Helvetica", "Name" to COSName.HELV, encoding(ofAcrobat)),
			COSName.HELV to font("Helvetica", "Encoding" to dictionary("Type" to COSName.ENCODING)),
			COSName.ZA_DB to null,
			COSName.ZA_DB to font("ZapfDingbats"),
			COSName.ZA_DB to font("ZapfDingbats", "Name" to COSName.ZA_DB),
		).forEach { (name, font) ->
			withClue("$name $font") { isStandardFormFont(name, font) shouldBe true }
		}
	}

	test("a font that could draw a text otherwise is no standard one") {
		listOf(
			name("F") to null,
			name("F") to font("Helvetica", winAnsi),
			COSName.HELV to font("ZapfDingbats"),
			COSName.ZA_DB to font("Helvetica"),
			COSName.HELV to font("Courier"),
			COSName.HELV to font("Helvetica", "Subtype" to COSName.TRUE_TYPE),
			COSName.HELV to font("Helvetica", "Subtype" to COSString("Type1")),
			COSName.HELV to font("Helvetica", "FontDescriptor" to dictionary()),
			COSName.HELV to font("Helvetica", "Widths" to COSArray()),
			COSName.HELV to COSString("Helvetica"),
			COSName.HELV to COSArray(),
			COSName.ZA_DB to font("ZapfDingbats", winAnsi),
			COSName.HELV to font("Helvetica", "Encoding" to name("MacExpertEncoding")),
			COSName.HELV to font("Helvetica", "Encoding" to COSString("WinAnsiEncoding")),
			COSName.HELV to font("Helvetica", "Encoding" to dictionary("BaseEncoding" to COSName.WIN_ANSI_ENCODING)),
		).forEach { (name, font) ->
			withClue("$name $font") { isStandardFormFont(name, font) shouldBe false }
		}
	}

	test("a font that gives a code another character than usual, or none, is no standard one") {
		listOf(
			"49/nine", "49/.notdef", "49/one.alt", "49/uni0031", "48/zero/two", "65/B", "128/Euro", "256/.notdef",
			"/bullet", "-1/bullet", "128/bullet(", "39/quotesingle 40/x",
		).forEach { differences ->
			withClue(differences) {
				isStandardFormFont(COSName.HELV, font("Helvetica", encoding(differences))) shouldBe false
			}
		}
		listOf("49/one", "48/zero/one", "0/.notdef", "173/.notdef", "255/ydieresis").forEach { differences ->
			withClue(differences) {
				isStandardFormFont(COSName.HELV, font("Helvetica", encoding(differences))) shouldBe true
			}
		}
		isStandardFormFont(
			COSName.HELV,
			font("Helvetica", "Encoding" to dictionary("Differences" to COSArray(listOf(COSString("one"))))),
		) shouldBe false
	}
})
