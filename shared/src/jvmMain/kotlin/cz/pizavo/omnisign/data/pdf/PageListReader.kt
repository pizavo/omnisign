package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.pdf.PdfMemoryUsageSetting
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObject
import org.apache.pdfbox.pdmodel.PDPage

/**
 * DSS's reader of a PDF, which goes by the pages that are there.
 *
 * DSS asks PDFBox how many pages a document has, and for each of them by its number. PDFBox takes both from the
 * number of pages that every part of the page tree gives for itself, and fails when such a number is wrong. Here the
 * whole tree is read once instead, and what it says about its size does not matter; [PageComparison] looks at that. A
 * page that the tree names several times is as many pages, since a program shows it as often, and a part that lies
 * within itself is left out there.
 */
internal class PageListReader(document: DSSDocument, password: String?, memory: PdfMemoryUsageSetting) :
	PdfBoxDocumentReader(document, password, memory) {

	private val pages by lazy {
		UnpackingBudget.current?.countAlone(::readPages) ?: readPages(ObjectMeter(Long.MAX_VALUE))
	}

	override fun getNumberOfPages(): Int = pages.size

	override fun getPDPage(page: Int): PDPage = PDPage(pages[page - 1])

	/**
	 * The pages in their order. Every step on the way counts in [meter], as a few parts that each name another one
	 * several times make up any number of pages.
	 */
	private fun readPages(meter: ObjectMeter): List<COSDictionary> {
		val found = mutableListOf<COSDictionary>()
		val above = mutableSetOf<COSDictionary>()
		val read = DeepRecursiveFunction<COSDictionary, Unit> { part ->
			meter.add(STEP)
			if (!part.isTreePart()) {
				found += part
			} else if (above.add(part)) {
				part.getCOSArray(COSName.KIDS)?.forEach { kid ->
					val named = if (kid is COSObject) kid.`object` else kid
					if (named is COSDictionary) callRecursive(named)
				}
				above -= part
			}
		}
		pdDocument.documentCatalog.cosObject.getCOSDictionary(COSName.PAGES)?.let(read::invoke)
		return found
	}

	/** Whether this is a part of the page tree and no page. PDFBox tells them apart in the same way. */
	private fun COSDictionary.isTreePart(): Boolean =
		getCOSName(COSName.TYPE) == COSName.PAGES || containsKey(COSName.KIDS)

	private companion object {
		/** What a page takes in the list, and in those DSS makes of the pages while it compares two states. */
		const val STEP = 64L
	}
}
