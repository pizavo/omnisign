package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSBoolean
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFreeText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import java.util.IdentityHashMap

/**
 * Tells two states of a page of [document] apart by what the page is drawn from. A page with the same fingerprints as
 * another looks the same, so neither has to be drawn to know it.
 *
 * An annotation counts with everything it has, and so does the form field it shows, since programs differ in what they
 * draw from it, and much of it shows only when somebody opens a comment, prints the page or types into the field. The
 * exceptions are what a program changes that only signs the document, and what leads elsewhere.
 *
 * What counts is what the document says, not what PDFBox reads from it. Where programs differ in how they come to an
 * entry, as to what a page takes from above it or to the fields above an annotation, all that is there on each way
 * counts. An entry that is not written as a PDF has it counts by how it is written.
 */
internal class PageFingerprints(document: PDDocument) {

	private val catalog = document.documentCatalog.cosObject
	private val layers = document.documentCatalog.ocProperties
	private val fingerprints =
		Fingerprints(NamedPlaces(catalog)) { layers == null || layers.isGroupEnabled(it) }
	private val form = catalog.getCOSDictionary(COSName.ACRO_FORM)
	private val styles = TextStyles(form, fingerprints)
	private val fields = FieldTree(form)
	private val entriesAbove = IdentityHashMap<COSDictionary, COSString>()
	private val fieldsListing = IdentityHashMap<COSDictionary, COSString>()
	private val passedOn = IdentityHashMap<COSDictionary, Map<COSName, String>>()
	private val shownBelow = IdentityHashMap<COSDictionary, COSString>()
	private val notTurned = fingerprints.of(COSInteger.ZERO)

	/**
	 * The fingerprint of [page] without its annotations, and those of [annotations], in the order they are drawn in.
	 *
	 * @param partsAbove The parts of the page tree that lead to the page, the nearest first.
	 * @throws java.io.IOException When what the page is drawn from cannot be read.
	 */
	fun of(page: PDPage, annotations: List<PDAnnotation>, partsAbove: List<COSDictionary> = emptyList()): List<String> {
		val dictionary = page.cosObject
		val drawn = COSDictionary().apply {
			setItem(COSName.CONTENTS, dictionary.getItem(COSName.CONTENTS))
			setItem(COSName.RESOURCES, page.resources?.cosObject)
		}
		val others = COSDictionary().apply { ONLY_OF_PAGE.forEach { setItem(it, dictionary.getItem(it)) } }
		val own = fingerprints.of(
			page.cropBox.cosArray, COSInteger.get(page.rotation.toLong()), drawn,
			inherited(dictionary.andAbove()), inherited(listOf(dictionary) + partsAbove),
			COSString(fingerprints.ofPart(others)),
		)
		return listOf(own) + annotations.map(::of)
	}

	/** This page and the parts of the page tree above it, as each says itself what is above it, whatever its type. */
	private fun COSDictionary.andAbove(): List<COSDictionary> {
		val found = mutableSetOf<COSDictionary>()
		return generateSequence(this) { it.getCOSDictionary(COSName.PARENT, COSName.P) }.takeWhile(found::add).toList()
	}

	/**
	 * The fingerprint of all that the first of [parts], a page, can take from itself and from the others, which are
	 * above it. PDFBox takes the nearest and goes no further than a part that lacks its type, others go on, and pdf.js
	 * takes the resources of all.
	 *
	 * What is there again further up counts once, and what every program takes when there is nothing counts as if it
	 * were there. A program that signs a page, as Acrobat does, may write into it what it took from above it before.
	 *
	 * No page can take annotations from above it, but pdf.js shows those of a part above it on a page without any.
	 */
	private fun inherited(parts: List<COSDictionary>): COSArray {
		val work = DocumentWork.current()
		val found = parts.map { part ->
			work?.step()
			passedOn.getOrPut(part) { passedOnBy(part) }
		}
		val sizes = found.mapNotNull { it[COSName.MEDIA_BOX] }
		return COSArray(
			listOf(
				found.mapNotNull { it[COSName.RESOURCES] },
				sizes,
				found.mapNotNull { it[COSName.CROP_BOX] } + sizes,
				found.mapNotNull { it[COSName.ROTATE] } + notTurned,
			).map { values -> COSArray(values.distinct().map(::COSString)) } +
				COSArray(parts.drop(1).filter { it.containsKey(COSName.ANNOTS) }.map(::shownBelow)),
		)
	}

	/** The fingerprint of the annotations that [part], which is above a page, has itself. */
	private fun shownBelow(part: COSDictionary): COSString = shownBelow.getOrPut(part) {
		val annotations = COSDictionary().apply { setItem(COSName.ANNOTS, part.getItem(COSName.ANNOTS)) }
		COSString(fingerprints.ofPart(annotations))
	}

	/** The fingerprints of what [part], a page or a part of the page tree, has for itself and for all below it. */
	private fun passedOnBy(part: COSDictionary): Map<COSName, String> =
		listOf(COSName.RESOURCES, COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE).filter(part::containsKey)
			.associateWith { key ->
				val value = part.getDictionaryObject(key)
				fingerprints.of(
					when (key) {
						COSName.RESOURCES -> COSDictionary().apply { setItem(key, value) }
						COSName.ROTATE -> value
						else -> value.asRectangle()
					},
				)
			}

	/** The fingerprint of [annotation], of the form field it shows, and of what its text is drawn with. */
	private fun of(annotation: PDAnnotation): String {
		val entries = annotation.cosObject
		val field = FormField(annotation)
		val isWidget = annotation is PDAnnotationWidget
		val hasText = isWidget && !field.isSignature || annotation is PDAnnotationFreeText
		val comment = if (annotation is PDAnnotationPopup) entries.getCOSDictionary(COSName.PARENT) else null
		val elsewhere = if (annotation is PDAnnotationPopup) LEADS_ELSEWHERE - COSName.PARENT else LEADS_ELSEWHERE
		val listing = fields.above(entries) - field.levels.toSet()
		return fingerprints.of(
			annotation.shownLook(),
			COSString(fingerprints.of(*annotation.otherLooks().toTypedArray())),
			entries.getDictionaryObject(COSName.RECT).asRectangle(),
			flags(entries.getDictionaryObject(COSName.F), ONLY_FOR_EDITING),
			flags(field.entry(COSName.FF), READ_ONLY),
			COSBoolean.getBoolean(isWidget || annotation.appearance?.normalAppearance != null),
			entriesOf(entries, elsewhere),
			*(if (hasText) styles.of(field) else emptyList()).toTypedArray(),
			*(field.levels.drop(1) + listOfNotNull(comment)).map { entriesAbove.getOrPut(it) { entriesOf(it) } }
				.toTypedArray(),
			*listing.map { fieldsListing.getOrPut(it) { listed(it) } }.toTypedArray(),
		)
	}

	/**
	 * The fingerprint of [field], which lists an annotation or a field above it, although neither says that it is below
	 * this one. Some programs take its value, its flags and its style for those of the annotation.
	 */
	private fun listed(field: COSDictionary): COSString {
		val style = field.getDictionaryObject(COSName.DA)?.let(styles::of)
		return COSString(
			fingerprints.of(entriesOf(field), flags(field.getDictionaryObject(COSName.FF), READ_ONLY), style),
		)
	}

	/** The flags in [entry] without the [ignored] ones, none if there is no entry, or what is there instead of flags. */
	private fun flags(entry: COSBase?, ignored: Int): COSBase = when (entry) {
		null -> COSInteger.ZERO
		is COSInteger -> COSInteger.get(entry.longValue() and ignored.inv().toLong())
		else -> entry
	}

	/**
	 * The fingerprint of what [part], an annotation or a form field, has, without what counts otherwise or not at all,
	 * such as the entries that lead [elsewhere]. A signature does not count either, as it is validated by itself.
	 */
	private fun entriesOf(part: COSDictionary, elsewhere: Collection<COSName> = LEADS_ELSEWHERE): COSString {
		val counted = COSDictionary(part).apply {
			(COMPARED_OTHERWISE + elsewhere + HARMLESS).forEach(::removeItem)
			if (getDictionaryObject(COSName.V).let { it is COSDictionary && it !is COSStream }) removeItem(COSName.V)
		}
		return COSString(fingerprints.ofPart(counted) + fingerprints.of(part.getItem(COSName.DR)))
	}

	private companion object {
		/**
		 * What a page has besides what it is drawn from and what it can take from above it: how it is mixed with what
		 * is below it, how large its units are, what happens when it is opened, and the files that belong to it.
		 */
		val ONLY_OF_PAGE = listOf(COSName.GROUP, COSName.USER_UNIT, COSName.AA, COSName.AF)

		/** What [of] looks at for itself. */
		val COMPARED_OTHERWISE = listOf(COSName.AP, COSName.RECT, COSName.F, COSName.FF, COSName.DR)

		/**
		 * The page, the fields and the window of an annotation. What the window of a comment has as its parent is not
		 * among these for the window, as it shows the words of that comment, which need not be on any page.
		 */
		val LEADS_ELSEWHERE = setOf(COSName.P, COSName.PARENT, COSName.KIDS, COSName.POPUP)

		/** When something was changed last, two ways to refer to it, and whether its window is open at first. */
		val HARMLESS = listOf(COSName.M, COSName.NM, COSName.STRUCT_PARENT, COSName.getPDFName("Open"))

		/** The flags of an annotation that keep people from changing it: that it is read-only or locked. */
		const val ONLY_FOR_EDITING = 64 or 128 or 512

		/** The flag of a field that nobody can fill in, which a program sets when a new signature locks the field. */
		const val READ_ONLY = 1
	}
}
