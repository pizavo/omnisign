package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.MeasuredPdfDict
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import eu.europa.esig.dss.pades.validation.PdfSignatureDictionary
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pdf.PdfAnnotation
import eu.europa.esig.dss.pdf.PdfDict
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.PdfDssDict
import eu.europa.esig.dss.pdf.PdfSigDictWrapper
import eu.europa.esig.dss.pdf.SingleDssDict

/**
 * Reads a PDF through [reader] and checks [work] on the way, with [WorkCheckingPdfDict]s and
 * [WorkCheckingPdfArray]s in place of the dictionaries and arrays that DSS compares with those of another state of
 * the document. What they hold is what [reader] reads.
 *
 * @property reader The reader of the PDF library, for code that needs the library's own objects.
 */
class WorkCheckingPdfReader(
	val reader: PdfDocumentReader,
	private val work: DocumentWork,
) : PdfDocumentReader by reader {

	private val signatures by lazy {
		reader.extractSigDictionaries().onEach { signature ->
			work.checkBeforeReading(signature.contents)
			(signature as? PdfSigDictWrapper)?.setSignatureFields(
				signature.signatureFields.map { PdfSignatureField(WorkCheckingPdfDict(it.dictionary, work)) }
			)
		}
	}

	override fun getCatalogDictionary(): PdfDict = WorkCheckingPdfDict(reader.catalogDictionary, work)

	/** The certificates and the revocation data in the document, which the [UnpackingBudget] in force counts. */
	override fun getDSSDictionary(): PdfDssDict? {
		val budget = UnpackingBudget.current ?: return SingleDssDict.extract(catalogDictionary)
		return budget.countCopies { SingleDssDict.extract(MeasuredPdfDict(catalogDictionary, it)) }
	}

	override fun extractSigDictionaries(): List<PdfSignatureDictionary> = signatures

	/**
	 * The annotations of a [page], unless comparing each of them with every other, as DSS does next, takes longer
	 * than the document may.
	 */
	override fun getPdfAnnotations(page: Int): List<PdfAnnotation> {
		work.check()
		return reader.getPdfAnnotations(page).also { annotations ->
			work.checkBeforeComparing(annotations.size, annotations.sumOf { it.name.orEmpty().length.toLong() }, 10.0)
		}
	}
}
