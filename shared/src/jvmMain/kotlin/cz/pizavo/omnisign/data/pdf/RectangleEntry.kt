package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSFloat
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.io.ByteArrayOutputStream

/** The numbers a rectangle has. */
private const val CORNERS = 4

/** How a number that need not be whole is written in a PDF. */
private val NUMBER = Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)")

/**
 * The rectangle that every program reads from this entry, or `null` when programs may differ in that, or in whether
 * there is one: it has to be an array of exactly four numbers, each written as in a PDF. PDFBox takes nothing with
 * more numbers for the rectangle of an annotation, for example, and MuPDF takes the first four.
 */
internal fun COSBase?.plainRectangle(): PDRectangle? {
	if (this !is COSArray || size() != CORNERS) return null
	val numbers = (0 until CORNERS).map(::getObject)
	return if (numbers.all { it is COSInteger || it is COSFloat && it.oddlyWritten() == null }) PDRectangle(this) else null
}

/**
 * This entry, which is there to be a rectangle, in one form for all the ways to write it that every program reads
 * alike. It is left as it is when programs may differ, and is `null` when there is none.
 */
internal fun COSBase?.asRectangle(): COSBase? = plainRectangle()?.cosArray ?: this

/**
 * This number as the document has it, unless it is written as numbers are in a PDF. PDFBox reads one with an
 * exponent, for example, which a PDF must not have, and another program may take it for something else.
 */
internal fun COSFloat.oddlyWritten(): String? =
	ByteArrayOutputStream().also(::writePDF).toString(Charsets.ISO_8859_1).takeUnless(NUMBER::matches)
