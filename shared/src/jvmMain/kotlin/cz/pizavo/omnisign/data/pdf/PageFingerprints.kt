package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFreeText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLine
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import java.util.zip.InflaterInputStream

/**
 * Tells what the pages of one state of a document, [document], are drawn from. Where that is the same in two states, a
 * page looks the same in both, so neither has to be drawn to know it.
 */
internal class PageFingerprints(document: PDDocument) {

	private val form = document.documentCatalog.cosObject.getCOSDictionary(COSName.ACRO_FORM)
	private val layers = document.documentCatalog.ocProperties
	private val fingerprints = Fingerprints { layers == null || layers.isGroupEnabled(it) }

	/**
	 * The fingerprint of [page] without its annotations, and those of the ones among [annotations] that are drawn, in
	 * the order they are drawn in.
	 *
	 * @throws java.io.IOException When what the page is drawn from cannot be read.
	 */
	fun of(page: PDPage, annotations: List<PDAnnotation>): List<String> {
		val drawn = COSDictionary().apply {
			setItem(COSName.CONTENTS, page.cosObject.getItem(COSName.CONTENTS))
			setItem(COSName.RESOURCES, page.resources?.cosObject)
		}
		val own = fingerprints.of(page.cropBox.cosArray, COSInteger.get(page.rotation.toLong()), drawn)
		return listOf(own) + annotations.mapNotNull(::of)
	}

	/**
	 * The fingerprint of all that decides how [annotation] looks, or `null` when nothing is drawn for it. A text
	 * without a look takes its font from the form of the document, and its style too when it has none of its own.
	 *
	 * The value of a form field counts like its look, as some programs draw the field from it.
	 */
	private fun of(annotation: PDAnnotation): String? {
		if (annotation.isHidden || annotation.isNoView) return null
		val box = annotation.rectangle
		val hasRoom = box != null && box.width > 0 && box.height > 0
		val look = if (hasRoom) annotation.normalAppearanceStream?.cosObject?.takeUnless { it.isBlank() } else null
		val hasNoLook = annotation.appearance?.normalAppearance == null
		val source = if (hasNoLook || annotation.isNoRotate) madeUpFrom(annotation) else null
		val values = if (hasRoom && annotation.isFillable()) annotation.fieldValues() else emptyList()
		if (look == null && source == null && values.all { it == null }) return null
		val style = if (source != null && annotation is PDAnnotationFreeText) form else null
		return fingerprints.of(
			box?.cosArray,
			COSBoolean.getBoolean(annotation.isNoRotate),
			COSBoolean.getBoolean(annotation.isInvisible),
			annotation.cosObject.getItem(COSName.OC),
			look,
			source,
			style?.getItem(COSName.DR),
			style?.getItem(COSName.DA),
			*values.toTypedArray(),
		)
	}

	/**
	 * What PDFBox makes up a look for [annotation] from, or `null` when it makes up none, as for a form field. It does
	 * that for an annotation without a look, even one without any room, and for some that do not turn with the page.
	 */
	private fun madeUpFrom(annotation: PDAnnotation): COSDictionary? {
		if (annotation is PDAnnotationWidget) return null
		return COSDictionary(annotation.cosObject).apply {
			NOT_DRAWN.forEach(::removeItem)
			if (annotation !is PDAnnotationFreeText && annotation !is PDAnnotationLine) removeItem(COSName.CONTENTS)
		}
	}

	/**
	 * Whether this look is seen to paint nothing, as that of a signature field often does until someone signs there.
	 * Only a few bytes are read to find that out.
	 */
	private fun COSStream.isBlank(): Boolean {
		val packed = createRawInputStream().use { it.readNBytes(BLANK_SIZE) }
		val content = when (PDStream(this).filters) {
			emptyList<COSName>() -> packed
			listOf(COSName.FLATE_DECODE) ->
				runCatching { InflaterInputStream(packed.inputStream()).readNBytes(BLANK_SIZE) }
					.getOrElse { return packed.isEmpty() }
			else -> return false
		}
		val words = content.decodeToString().lines().flatMap { it.substringBefore('%').split(' ') }
		return content.size < BLANK_SIZE && words.all { it in PAINTS_NOTHING }
	}

	private companion object {
		/** Fewer bytes than this a look has to have, packed and unpacked, to be taken for one that paints nothing. */
		const val BLANK_SIZE = 64

		/** What the look of a field that shows nothing is made of: marks around its text, which is missing. */
		val PAINTS_NOTHING = setOf("", "q", "Q", "/Tx", "BMC", "EMC")

		/** The entries of an annotation that do not show in the look PDFBox makes up for it. */
		val NOT_DRAWN = listOf(
			COSName.P, COSName.PARENT, COSName.POPUP, COSName.A, COSName.AA, COSName.PA, COSName.DEST, COSName.M,
			COSName.NM, COSName.T, COSName.CREATION_DATE, COSName.STRUCT_PARENT, COSName.IRT, COSName.RC,
		)
	}
}
