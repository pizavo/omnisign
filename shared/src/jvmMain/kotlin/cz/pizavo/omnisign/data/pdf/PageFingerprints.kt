package cz.pizavo.omnisign.data.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFreeText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLine
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import java.util.zip.DataFormatException
import java.util.zip.Inflater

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
	 * Whether this look paints nothing in any program, as that of a signature field often does until someone signs
	 * there. Only a few bytes are read to find that out.
	 *
	 * Programs differ in how they read a stream that is damaged or odd: what one takes for a comment, or cannot unpack
	 * at all, may be a drawing for the next. So a look is blank only if it can be read in one way, and all that is in
	 * it is known to paint nothing.
	 */
	private fun COSStream.isBlank(): Boolean {
		if (READ_IN_OTHER_WAYS.any(::containsKey)) return false
		val packed = if (hasData()) createRawInputStream().use { it.readNBytes(BLANK_SIZE) } else ByteArray(0)
		if (packed.size == BLANK_SIZE) return false
		val steps = filters.let { if (it is COSArray) it.toList() else listOfNotNull(it) }
		val content = when {
			packed.isEmpty() || steps.isEmpty() -> packed
			steps == listOf(COSName.FLATE_DECODE) -> inflated(packed) ?: return false
			else -> return false
		}
		return content.decodeToString().split(' ', '\t', '\r', '\n').all { it in PAINTS_NOTHING }
	}

	/** What [packed] unpacks to, or `null` when that is not all there is in it, too much, or in doubt. */
	private fun inflated(packed: ByteArray): ByteArray? {
		val inflater = Inflater()
		val content = ByteArray(BLANK_SIZE)
		return try {
			inflater.setInput(packed)
			val size = inflater.inflate(content)
			content.copyOf(size).takeIf { size < BLANK_SIZE && inflater.finished() && inflater.remaining == 0 }
		} catch (_: DataFormatException) {
			null
		} finally {
			inflater.end()
		}
	}

	private companion object {
		/** Fewer bytes than this a look has to have, packed and unpacked, to be taken for one that paints nothing. */
		const val BLANK_SIZE = 64

		/**
		 * What the look of a field that shows nothing is made of: marks around its text, which is missing, and the
		 * comment that some programs leave in a signature field. The comment is known word by word, as programs do not
		 * agree where one ends.
		 */
		val PAINTS_NOTHING = setOf("", "q", "Q", "/Tx", "BMC", "EMC", "%", "DSBlank", "%DSBlank")

		/** The entries of a stream that make its data something else than its filter alone would. */
		val READ_IN_OTHER_WAYS = listOf(
			COSName.DECODE_PARMS, COSName.DP, COSName.F, COSName.getPDFName("FFilter"), COSName.F_DECODE_PARMS,
		)

		/** The entries of an annotation that do not show in the look PDFBox makes up for it. */
		val NOT_DRAWN = listOf(
			COSName.P, COSName.PARENT, COSName.POPUP, COSName.A, COSName.AA, COSName.PA, COSName.DEST, COSName.M,
			COSName.NM, COSName.T, COSName.CREATION_DATE, COSName.STRUCT_PARENT, COSName.IRT, COSName.RC,
		)
	}
}
