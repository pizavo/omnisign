package cz.pizavo.omnisign.data.repository

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.DSSFileFont
import org.apache.fontbox.ttf.TTFParser
import org.apache.pdfbox.io.RandomAccessReadBuffer
import org.apache.pdfbox.pdmodel.font.PDFont

/** The font with Greek letters that PDFBox brings along, and where it lies on the class path. */
private const val LIBERATION_SANS = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf"

/**
 * The font that a visible signature shows [text] in, or the first character that it cannot show.
 *
 * That is PT Serif, DSS's own font, wherever it has every character, which leaves out most Greek letters. Liberation
 * Sans then takes the whole text. It has Hebrew letters too, but nothing puts letters that are read from right to left
 * into their order, so none of those are shown.
 */
internal fun visibleTextFont(text: String): Either<Int, DSSFileFont> {
	val drawn = text.replace("\r\n", "").replace("\n", "")
	val serif = DSSFileFont.initializeDefault()
	val notInSerif = serif.missingIn(drawn)
	if (notInSerif.isEmpty()) return serif.right()
	val sansFile = PDFont::class.java.getResourceAsStream(LIBERATION_SANS)
	val sans = DSSFileFont(InMemoryDocument(sansFile, "LiberationSans.ttf"))
	val notInSans = sans.missingIn(drawn).toSet()
	val notShown = drawn.codePoints().toArray().filter { it in notInSans || it.isReadFromRightToLeft() }
	if (notShown.isEmpty()) return sans.right()
	return (notShown.firstOrNull { it in notInSerif } ?: notShown.first()).left()
}

/**
 * The characters of [text] that this font has no glyph for, in their order, looked up in the font's Unicode character
 * map as PDFBox looks a character up to draw it.
 */
internal fun DSSFileFont.missingIn(text: String): List<Int> =
	inputStream.use { TTFParser().parse(RandomAccessReadBuffer(it)) }.use { trueType ->
		val characterMap = trueType.unicodeCmapLookup
		text.codePoints().toArray().filter { characterMap.getGlyphId(it) == 0 }
	}

/** Whether this character belongs to a script that is read from right to left, as Hebrew and Arabic are. */
private fun Int.isReadFromRightToLeft(): Boolean =
	Character.getDirectionality(this) in RIGHT_TO_LEFT

/** The directions Java gives such characters. */
private val RIGHT_TO_LEFT =
	setOf(Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC)
