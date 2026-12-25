package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdfparser.PDFStreamParser
import java.util.IdentityHashMap

/**
 * Tells what the texts in the fields of [form] are drawn with, by a program that draws them itself: the font with its
 * size and color, which a field can take from the form, and what the form has under the name of the font.
 *
 * A program that signs a document adds what the form lacks of that, and fonts of its own. So only the fonts that a
 * field is drawn with count, and what every program takes when there is nothing counts as if it were there.
 */
internal class TextStyles(private val form: COSDictionary?, private val fingerprints: Fingerprints) {

	private val fonts = form?.getCOSDictionary(COSName.DR)?.getCOSDictionary(COSName.FONT)
	private val styles = IdentityHashMap<COSBase, COSString>()

	/**
	 * What the text in [field] is drawn with, apart from what the field itself says.
	 *
	 * @throws java.io.IOException When a font cannot be read.
	 */
	fun of(field: FormField): List<COSBase?> {
		val style = field.entry(COSName.DA)
			?: form?.getDictionaryObject(COSName.DA)?.takeUnless { it is COSString && it.bytes.isEmpty() }
			?: USUAL_STYLE
		val side = if (field.entry(COSName.Q) == null) form?.getDictionaryObject(COSName.Q) else null
		return listOf(of(style), side)
	}

	/**
	 * The fingerprint of [style] and the fonts it names, which is worked out once, as many fields can share it.
	 *
	 * @throws java.io.IOException When a font cannot be read.
	 */
	fun of(style: COSBase): COSString =
		styles.getOrPut(style) { COSString(fingerprints.of(style, *fontsIn(style).toTypedArray())) }

	/** The fingerprint of what the form has under each name in [style], or `null` for a font every program has. */
	private fun fontsIn(style: COSBase): List<COSBase?> = namesIn(style).map { name ->
		val font = fonts?.getDictionaryObject(name)
		if (isStandardFormFont(name, font)) null else COSString(fingerprints.ofResource(font))
	}

	/**
	 * The names in [style], or those of all fonts when it is more than a few names, numbers and operators, as programs
	 * may find other names in it then.
	 */
	private fun namesIn(style: COSBase): List<COSName> {
		val text = (style as? COSString)?.bytes ?: return emptyList()
		val words = text.takeIf { it.size <= LONGEST }?.toString(Charsets.ISO_8859_1)?.replace("/", " /")
			?.split(' ', '\t', '\r', '\n')?.filter { it.isNotEmpty() }?.takeIf { it.all(WORD::matches) }
			?: return fonts?.keySet().orEmpty().sorted()
		return words.filter { it.startsWith("/") }.flatMap(::namesOf).distinct()
	}

	/** What [word], a name in a style, stands for: its characters, and what those written by their number stand for. */
	private fun namesOf(word: String): List<COSName> = listOfNotNull(
		COSName.getPDFName(word.drop(1)),
		if ('#' in word) PDFStreamParser(word.encodeToByteArray()).parseNextToken() as? COSName else null,
	)

	private companion object {
		/** What PDFBox and Acrobat give a form without a style. */
		val USUAL_STYLE = COSString("/Helv 0 Tf 0 g ")

		/** No style has more bytes than this, which leaves room for all that a text can be drawn with. */
		const val LONGEST = 1024

		/** A name, a number or an operator, as they stand in a style. */
		val WORD = Regex("/[!-~&&[^()<>\\[\\]{}%/]]+|[+-]?(\\d+\\.?\\d*|\\.\\d+)|[A-Za-z]{1,3}\\*?|['\"]")
	}
}
