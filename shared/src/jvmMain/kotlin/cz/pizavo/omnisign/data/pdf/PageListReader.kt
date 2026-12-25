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
 * within itself is left out there. Programs do not agree on what is a page where the entries of one contradict each
 * other. All that some of them show as a page is one here, so that nobody can add one that a validation does not see.
 */
internal class PageListReader(document: DSSDocument, password: String?, memory: PdfMemoryUsageSetting) :
	PdfBoxDocumentReader(document, password, memory) {

	private val pages by lazy {
		UnpackingBudget.current?.countAlone(::readPages) ?: readPages(ObjectMeter(Long.MAX_VALUE))
	}

	override fun getNumberOfPages(): Int = pages.size

	override fun getPDPage(page: Int): PDPage = PDPage(pages[page - 1].part.dictionary)

	/**
	 * How programs come to the [page], or `null` if there is none with this number: the number it has for a program
	 * that skips parts of the tree by the number of pages each part gives, if such a program finds it at all, and
	 * whether every program takes it for a page.
	 */
	fun wayTo(page: Int): Pair<Long?, Boolean>? = pages.getOrNull(page - 1)?.let { it.number to it.isPlain }

	/** The parts of the page tree that name the [page], the nearest first, whatever the page says is above it. */
	fun partsAbove(page: Int): List<COSDictionary> =
		generateSequence(pages[page - 1].part.above) { it.above }.map { it.dictionary }.toList()

	/**
	 * The pages in their order, and with them whatever only some programs take for one. Every step on the way counts in
	 * [meter], as a few parts that each name another one several times make up any number of pages.
	 */
	private fun readPages(meter: ObjectMeter): List<Leaf> {
		val found = mutableListOf<Leaf>()
		val above = mutableSetOf<COSDictionary>()
		var passed = 0L
		val read = DeepRecursiveFunction<Pair<Part, Long>, Unit> { (part, last) ->
			meter.add(STEP)
			val dictionary = part.dictionary
			val kids = dictionary.getCOSArray(COSName.KIDS)
			if (kids == null || !dictionary.isOnlyTreePart()) {
				passed++
				found += Leaf(part, passed.takeIf { it <= last }, dictionary.isPlainPage())
			}
			if (kids != null && above.add(dictionary)) {
				val end = passed + dictionary.getInt(COSName.COUNT, 0)
				kids.forEach { kid ->
					val named = if (kid is COSObject) kid.`object` else kid
					if (named is COSDictionary) callRecursive(Part(named, part) to minOf(last, end))
				}
				passed = end
				above -= dictionary
			}
		}
		pdDocument.documentCatalog.cosObject.getCOSDictionary(COSName.PAGES)
			?.let { read(Part(it, above = null) to Long.MAX_VALUE) }
		return found
	}

	/**
	 * Whether every program takes this, which names other parts of the tree, for a part of it and no page. PDFBox and
	 * Chrome go by what it names, MuPDF, pdf.js and others by its type first.
	 */
	private fun COSDictionary.isOnlyTreePart(): Boolean = when (getDictionaryObject(COSName.TYPE)) {
		COSName.PAGES -> true
		null -> !containsKey(COSName.MEDIA_BOX)
		else -> false
	}

	/** Whether every program takes this for a page. */
	private fun COSDictionary.isPlainPage(): Boolean =
		getDictionaryObject(COSName.TYPE).let { it == null || it == COSName.PAGE } && !containsKey(COSName.KIDS)

	/** A part of the page tree, or a page, with the part [above] it that names it. */
	private class Part(val dictionary: COSDictionary, val above: Part?)

	/** The [part] that is a page, as [wayTo] tells of it. */
	private class Leaf(val part: Part, val number: Long?, val isPlain: Boolean)

	private companion object {
		/** What a page takes in the list, and in those DSS makes of the pages while it compares two states. */
		const val STEP = 160L
	}
}
