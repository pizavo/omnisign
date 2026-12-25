package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.pdf.modifications.CommonPdfModification
import eu.europa.esig.dss.pdf.modifications.PdfModificationDetection
import eu.europa.esig.dss.pdf.modifications.PdfObjectModifications

/** What a page takes in the memory that DSS names as changed, up to its place in the reports. */
private const val PAGE = 256L

/** What a changed object takes besides the path to it. */
private const val OBJECT = 256L

/** How many times its size the path to a changed object is kept, up to its place in the reports. */
private const val COPIES = 4L

/**
 * About how much memory these changes take, which DSS keeps for its reports until the validation is done. It has a
 * number for each page, and for each object the whole path that leads to it.
 */
internal fun PdfModificationDetection.keptSize(): Long {
	val pages = listOf(annotationOverlaps, pageDifferences, visualDifferences).sumOf { it.size }
	val objects = objectModifications.run {
		listOf(secureChanges, formFillInAndSignatureCreationChanges, annotCreationChanges, undefinedChanges)
	}
	return PAGE * pages + objects.sumOf { changes ->
		changes.sumOf { OBJECT + COPIES * it.objectTree.toString().length }
	}
}

/** What DSS says of a state of which it finds [pages] pages changed and nothing else. */
internal fun changesOfPages(pages: Int): PdfModificationDetection = PdfModificationDetection().apply {
	annotationOverlaps = emptyList()
	visualDifferences = emptyList()
	pageDifferences = (1..pages).map(::CommonPdfModification)
	objectModifications = PdfObjectModifications()
}
