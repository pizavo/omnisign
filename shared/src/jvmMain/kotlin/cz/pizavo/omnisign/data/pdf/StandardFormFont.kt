package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.font.encoding.GlyphList

/** The fonts that every program has for the names Acrobat gives them in a form. */
private val STANDARD_FONTS = mapOf(
	COSName.HELV to COSName.getPDFName("Helvetica"),
	COSName.ZA_DB to COSName.getPDFName("ZapfDingbats"),
)

/** All that such a font has. Anything else, such as a font file or widths of its own, could change how it looks. */
private val STANDARD_ENTRIES =
	setOf(COSName.TYPE, COSName.SUBTYPE, COSName.BASE_FONT, COSName.NAME, COSName.ENCODING)

/** What stands in an encoding for a code without a character. */
private const val NO_CHARACTER = ".notdef"

/** What PDFBox reads a code as that stands for no character in the texts of a PDF. */
private val UNREADABLE = setOf("\u0000", "\uFFFD")

/** The names of all characters that the standard fonts for texts have. */
private val CHARACTERS by lazy { Standard14Fonts.getAFM("Helvetica").charMetrics.map { it.name }.toSet() }

/**
 * Whether a text in the font [name] of a form, which has [font] under it, looks as it would without that font. A
 * program that signs a document adds these fonts to a form that lacks them, PDFBox and Acrobat each in its own way.
 */
internal fun isStandardFormFont(name: COSName, font: COSBase?): Boolean {
	val standard = STANDARD_FONTS[name] ?: return false
	if (font == null) return true
	return font is COSDictionary && font !is COSStream && STANDARD_ENTRIES.containsAll(font.keySet()) &&
		font.getCOSName(COSName.SUBTYPE) == COSName.TYPE1 && font.getCOSName(COSName.BASE_FONT) == standard &&
		font.getDictionaryObject(COSName.ENCODING).let { it == null || name == COSName.HELV && isUsualEncoding(it) }
}

/** Whether [encoding] gives each code the character that it stands for in the texts of a PDF. */
private fun isUsualEncoding(encoding: COSBase): Boolean = when (encoding) {
	COSName.WIN_ANSI_ENCODING, COSName.PDF_DOC_ENCODING -> true
	is COSDictionary -> (encoding.keySet() - COSName.TYPE).all { it == COSName.DIFFERENCES } &&
		encoding.getCOSArray(COSName.DIFFERENCES).let { it == null || isUsual(it) }
	else -> false
}

/** Whether [differences], numbers of codes each with the names of the characters from there on, name the usual ones. */
private fun isUsual(differences: COSArray): Boolean {
	var code = -1
	return (0 until differences.size()).all { index ->
		when (val item = differences.getObject(index)) {
			is COSNumber -> true.also { code = item.intValue() }
			is COSName -> isUsual(code++, item.name)
			else -> false
		}
	}
}

/** Whether [character] is the name of the one that [code] stands for in the texts of a PDF. */
private fun isUsual(code: Int, character: String): Boolean {
	if (code !in 0..255) return false
	val usual = COSString(byteArrayOf(code.toByte())).string
	return if (character == NO_CHARACTER) usual in UNREADABLE
	else character in CHARACTERS && GlyphList.getAdobeGlyphList().toUnicode(character) == usual
}
