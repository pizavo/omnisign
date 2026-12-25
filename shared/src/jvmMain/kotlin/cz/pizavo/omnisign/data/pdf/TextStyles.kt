package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdfparser.PDFStreamParser
import java.io.IOException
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
	 * @throws IOException When a font cannot be read.
	 */
	fun of(field: FormField): List<COSBase?> {
		val style = field.entry(COSName.DA)
			?: form?.getDictionaryObject(COSName.DA)?.takeUnless { it is COSString && it.bytes.isEmpty() }
			?: USUAL_STYLE
		val side = if (field.entry(COSName.Q) == null) form?.getDictionaryObject(COSName.Q) else null
		return listOf(styles.getOrPut(style) { drawnWith(style) }, side)
	}

	/** The fingerprint of [style] and the fonts it names, which is worked out once, as many fields can share it. */
	private fun drawnWith(style: COSBase) = COSString(fingerprints.of(style, *fontsIn(style).toTypedArray()))

	/** The fingerprint of what the form has under each name in [style], or `null` for a font every program has. */
	private fun fontsIn(style: COSBase): List<COSBase?> = namesIn(style).map { name ->
		val font = fonts?.getDictionaryObject(name)
		if (isStandardFormFont(name, font)) null else COSString(fingerprints.ofResource(font))
	}

	/** The names in [style], or those of all fonts if it cannot be read. */
	private fun namesIn(style: COSBase): List<COSName> = try {
		PDFStreamParser((style as? COSString)?.bytes ?: ByteArray(0)).parse().filterIsInstance<COSName>().distinct()
	} catch (_: IOException) {
		fonts?.keySet().orEmpty().sorted()
	}

	private companion object {
		/** What PDFBox and Acrobat give a form without a style. */
		val USUAL_STYLE = COSString("/Helv 0 Tf 0 g ")
	}
}
