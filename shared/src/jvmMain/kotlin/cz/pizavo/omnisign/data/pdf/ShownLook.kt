package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Fewer bytes than this a look has to have, packed and unpacked, to be taken for one that paints nothing. */
private const val BLANK_SIZE = 64

/**
 * What the look of a field that shows nothing is made of: marks around its text, which is missing, and the comment
 * that some programs leave in a signature field. The comment is known word by word, as programs do not agree where one
 * ends.
 */
private val PAINTS_NOTHING = setOf("", "q", "Q", "/Tx", "BMC", "EMC", "%", "DSBlank", "%DSBlank")

/** The entries of a stream that make its data something else than its filter alone would. */
private val READ_IN_OTHER_WAYS = listOf(
	COSName.DECODE_PARMS, COSName.DP, COSName.F, COSName.getPDFName("FFilter"), COSName.F_DECODE_PARMS,
)

/** The look that is painted for this annotation, or `null` if it has none, no room for one, or one that is blank. */
internal fun PDAnnotation.shownLook(): COSStream? =
	if (hasRoom) normalAppearanceStream?.cosObject?.takeUnless { it.isBlank() } else null

/**
 * The looks this annotation shows only at times, each after the names it stands under: the ones for the mouse being
 * over it or pressed on it, and the ones of the states it is not in.
 *
 * One that is blank is there as `null`, as it hides what the annotation shows otherwise. Where that is nothing, it is
 * left out.
 */
internal fun PDAnnotation.otherLooks(): List<COSBase?> {
	val looks = cosObject.getCOSDictionary(COSName.AP)
	if (looks == null || !hasRoom) return emptyList()
	val work = DocumentWork.current()
	val namesOfShown = setOf(listOf(COSName.N), listOfNotNull(COSName.N, appearanceState))
	val hidesNothing = shownLook() == null
	return looks.byName().filter { (names, _) -> names !in namesOfShown }.flatMap { (names, look) ->
		work?.step()
		val painted = (look as? COSStream)?.takeUnless { it.isBlank() }
		if (painted == null && hidesNothing) emptyList() else names + painted
	}
}

/** Whether any program finds room to paint this annotation in, as some do where PDFBox reads no rectangle. */
private val PDAnnotation.hasRoom: Boolean
	get() = cosObject.getDictionaryObject(COSName.RECT).plainRectangle()?.let { it.width > 0 && it.height > 0 } ?: true

/** What this dictionary of looks has, each with its name and, where that stands for several, that of the state. */
private fun COSDictionary.byName(): List<Pair<List<COSName>, COSBase?>> = keySet().sorted().flatMap { kind ->
	val look = getDictionaryObject(kind)
	if (look is COSDictionary && look !is COSStream) {
		look.keySet().sorted().map { state -> listOf(kind, state) to look.getDictionaryObject(state) }
	} else listOf(listOf(kind) to look)
}

/**
 * Whether this look paints nothing in any program, as that of a signature field often does until someone signs there.
 * Only a few bytes are read to find that out.
 *
 * Programs differ in how they read a stream that is damaged or odd: what one takes for a comment, or cannot unpack at
 * all, may be a drawing for the next. So a look is blank only if it can be read in one way, and all that is in it is
 * known to paint nothing.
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
