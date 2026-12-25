package cz.pizavo.omnisign.data.pdf

import cz.pizavo.omnisign.data.repository.DocumentWork
import cz.pizavo.omnisign.data.repository.WorkCheckingPdfReader
import eu.europa.esig.dss.pdf.PdfAnnotation
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.modifications.CommonPdfModification
import eu.europa.esig.dss.pdf.modifications.DefaultPdfDifferencesFinder
import eu.europa.esig.dss.pdf.modifications.PdfDifferencesFinder
import eu.europa.esig.dss.pdf.modifications.PdfModification
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.github.oshai.kotlinlogging.KotlinLogging
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup

private val logger = KotlinLogging.logger {}

/**
 * Tells which pages of a document look different now from when it was signed, by what they are drawn from.
 *
 * DSS's [DefaultPdfDifferencesFinder] draws both states of each page to find that out, and nothing else in a report
 * tells that the look of a form field or of an annotation was changed after signing. PDFBox reserves whatever memory
 * a page asks for, though, so a small document could take up all there is. Here no page is drawn: a page looks
 * different when its [PageFingerprints] do. That also holds for a page that was written anew and looks the same, for
 * one with a form field that has another value and still shows the old one, and for one that cannot be read in one of
 * the states or in both.
 *
 * DSS leaves out documents of more than ten pages, as drawing is slow, and here all pages are compared. As with DSS,
 * what was added on top of a page after signing does not count, as other checks tell of it.
 *
 * What the document carries besides its pages is compared too (see [CarriedPart]).
 *
 * One comparison serves one validation, which compares each signature's state of the document with the last one.
 */
class PageComparison : PdfDifferencesFinder by DefaultPdfDifferencesFinder() {

	private var last: LastState? = null

	/**
	 * The ids that DSS gives the signatures and document timestamps whose state could not be compared with the last
	 * one. All their pages count as changed, although nobody knows whether any was.
	 */
	val uncompared = mutableSetOf<String>()

	/** What the document carries that changed after each signature and document timestamp, by the id DSS gives these. */
	val carriedChanges = mutableMapOf<String, Set<CarriedPart>>()

	/** What the document carries that is not in its last state as it was in the state that was compared with it last. */
	var changedParts: Set<CarriedPart> = emptySet()
		private set

	/**
	 * The pages that one of the two states lacks, and those that a program comes to in another way than before (see
	 * [PageListReader.wayTo]), since it may show them in one state alone.
	 */
	override fun getPagesDifferences(
		signedRevisionReader: PdfDocumentReader,
		finalRevisionReader: PdfDocumentReader,
	): List<PdfModification> {
		val signed = signedRevisionReader.ofPdfBox() as PageListReader
		val final = finalRevisionReader.ofPdfBox() as PageListReader
		return (1..maxOf(signed.numberOfPages, final.numberOfPages)).filter { signed.wayTo(it) != final.wayTo(it) }
			.map { CommonPdfModification(it) }
	}

	override fun getVisualDifferences(
		signedRevisionReader: PdfDocumentReader,
		finalRevisionReader: PdfDocumentReader,
	): List<PdfModification> {
		val signed = signedRevisionReader.ofPdfBox()
		val final = finalRevisionReader.ofPdfBox()
		val before = PageFingerprints(signed.pdDocument)
		val now = last?.takeIf { it.reader === final } ?: LastState(final, ::carriedParts).also { last = it }
		changedParts = changedParts(signed, now)
		return (1..minOf(signed.numberOfPages, final.numberOfPages)).filter { number ->
			DocumentWork.current()?.check()
			try {
				before.of(signed.getPDPage(number), annotationsBefore(number, signed, final), signed.partsAbove(number)) !=
					now.pages.of(final.getPDPage(number), annotationsKept(number, signed, final), final.partsAbove(number))
			} catch (e: Exception) {
				unreadable(number, e)
			} catch (e: StackOverflowError) {
				unreadable(number, e)
			}
		}.map { CommonPdfModification(it) }
	}

	/** What the document carries in [last] that is not as it was in [signed], which is all of it if nobody can tell. */
	private fun changedParts(signed: PdfBoxDocumentReader, last: LastState): Set<CarriedPart> = try {
		carriedParts(signed, signed.pdDocument).changedIn(last.parts)
	} catch (e: Exception) {
		allParts(e)
	} catch (e: StackOverflowError) {
		allParts(e)
	}

	/** What [document], which [reader] reads, carries. */
	private fun carriedParts(reader: PdfBoxDocumentReader, document: PDDocument): CarriedParts {
		val holders = (1..reader.numberOfPages).asSequence()
			.flatMap { listOf(reader.getPDPage(it).cosObject) + reader.partsAbove(it) }
		return CarriedParts(document.documentCatalog.cosObject, holders)
	}

	/** Take all that the document carries for changed, as [cause] keeps it from being read. */
	private fun allParts(cause: Throwable): Set<CarriedPart> {
		logger.warn { "What the document carries cannot be compared with its signed state: ${cause.message ?: cause}" }
		return CarriedPart.entries.toSet()
	}

	/** The reader that PDFBox gives the pages through, which a [WorkCheckingPdfReader] stands in front of. */
	private fun PdfDocumentReader.ofPdfBox(): PdfBoxDocumentReader =
		(if (this is WorkCheckingPdfReader) reader else this) as PdfBoxDocumentReader

	/** The parts of the page tree that name the page with [number], if this reads the tree itself. */
	private fun PdfBoxDocumentReader.partsAbove(number: Int): List<COSDictionary> =
		(this as? PageListReader)?.partsAbove(number).orEmpty()

	/** Take the page with [number] for one that looks different, as [cause] keeps it from being read. */
	private fun unreadable(number: Int, cause: Throwable): Boolean {
		logger.warn { "Page $number cannot be read to compare it with its signed state: ${cause.message ?: cause}" }
		return true
	}

	/**
	 * The annotations on the page with [number] of [signed], in their order, without the signature fields that showed
	 * nothing and that somebody has signed in by the state of [final]. Such a field is another annotation now.
	 */
	private fun annotationsBefore(
		number: Int,
		signed: PdfBoxDocumentReader,
		final: PdfBoxDocumentReader,
	): List<PDAnnotation> {
		val annotations = signed.getPDPage(number).annotations
		if (annotations.none { it.isOpenPlace() }) return annotations
		val signedNow =
			final.getPDPage(number).annotations.map(::FormField).filter { it.isSigned }.map { it.name }.toSet()
		return annotations.filterNot { FormField(it).name in signedNow && it.isOpenPlace() }
	}

	/** Whether this is a field that nobody has signed in yet, and that does not show it. */
	private fun PDAnnotation.isOpenPlace(): Boolean =
		FormField(this).run { isSignature && !isSigned } && (isHidden || isNoView || shownLook() == null)

	/**
	 * The annotations on the page with [number] of [final], in their order, without those that are not in [signed], by
	 * the place, the name and the state that DSS tells them apart by.
	 *
	 * A reply to a comment lies in the same place as the comment, though it is another annotation, and so does the
	 * window of the one as that of the other. Programs hide the reply, as its words are in the window of the comment.
	 * So one that shows nothing on the page is left out when its number is a new one.
	 */
	private fun annotationsKept(
		number: Int,
		signed: PdfBoxDocumentReader,
		final: PdfBoxDocumentReader,
	): List<PDAnnotation> {
		val before = signed.annotationsOn(number)
		val known = before.map { it.second }.toSet()
		val numbers = before.mapNotNull { (annotation, _) -> annotation.cosObject.key }.toSet()
		return final.annotationsOn(number).filter { (annotation, place) ->
			val isNew = annotation.cosObject.key?.let { it !in numbers } ?: false
			place == null || place in known && !(isNew && annotation.isOffPage())
		}.map { it.first }
	}

	/** Whether this shows nothing on the page: it is hidden, or a window, which programs open beside the page. */
	private fun PDAnnotation.isOffPage(): Boolean = isHidden || this is PDAnnotationPopup && shownLook() == null

	/**
	 * The annotations on the page with [number], each with what DSS tells it apart by if it has a place. DSS takes any
	 * field that has a value itself for a signed one, which would make another annotation of a field that was filled
	 * in, and none of a signature field that has its signature in a field above it.
	 */
	private fun PdfBoxDocumentReader.annotationsOn(number: Int): List<Pair<PDAnnotation, PdfAnnotation?>> {
		val places = getPdfAnnotations(number).iterator()
		return getPDPage(number).annotations.map { annotation ->
			val place = if (annotation.rectangle == null) null else places.next()
			annotation to place?.apply { isSigned = FormField(annotation).isSigned }
		}
	}

	/** The last state of the document, which [reader] reads, and what every state before it is compared with. */
	private class LastState(
		val reader: PdfBoxDocumentReader,
		partsOf: (PdfBoxDocumentReader, PDDocument) -> CarriedParts,
	) {
		private val document = reader.pdDocument
		val pages = PageFingerprints(document)
		val parts by lazy { partsOf(reader, document) }
	}
}
