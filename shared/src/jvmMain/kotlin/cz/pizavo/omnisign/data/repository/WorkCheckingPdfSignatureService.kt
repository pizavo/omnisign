package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.CarriedPart
import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.data.pdf.PageListReader
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.changesOfPages
import cz.pizavo.omnisign.data.pdf.goesOnAfter
import cz.pizavo.omnisign.data.pdf.keptSize
import cz.pizavo.omnisign.data.pdf.placeFieldOf
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSMessageDigest
import eu.europa.esig.dss.pades.PAdESCommonParameters
import eu.europa.esig.dss.pades.PAdESUtils
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pades.validation.timestamp.PdfTimestampToken
import eu.europa.esig.dss.pdf.PDFServiceMode
import eu.europa.esig.dss.pdf.PdfCMSRevision
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxSignatureService
import eu.europa.esig.dss.pdf.pdfbox.visible.PdfBoxSignatureDrawerFactory
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import io.github.oshai.kotlinlogging.KotlinLogging
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import java.util.IdentityHashMap

private val logger = KotlinLogging.logger {}

/**
 * DSS's [PdfBoxSignatureService], which also checks the current [DocumentWork] whenever it opens the document and,
 * through a [WorkCheckingPdfReader], while it reads it.
 *
 * DSS opens a document that carries signatures several times for each of them, at the state that the signature
 * covers, and compares every object of that state with the document as it is now.
 *
 * Before DSS opens a document, the [UnpackingBudget] in force counts its objects. That holds for every state of it,
 * as an earlier one can name objects that the last one does not, and for one that is about to be signed. What DSS
 * makes of a document while it signs or extends it holds little more than the document, and is not counted.
 *
 * DSS would only log that a comparison failed, and its reports would then say nothing of any change, for this
 * signature and all after it. Here each signature and each document timestamp is compared on its own. Where that
 * fails and the document goes on after what was signed, all pages count as changed, so that the validation policy
 * decides as it does about changed pages. [PageComparison.uncompared] tells that nothing is known of a change, and
 * [PageComparison.carriedChanges] what is known of the attachments and scripts, which DSS has no place for.
 *
 * A document timestamp gets its field on the page of the earliest signature where the first page has no annotations
 * (see [placeFieldOf]), and on the first page otherwise, as DSS and PDFBox place it.
 */
class WorkCheckingPdfSignatureService(
	mode: PDFServiceMode,
	signatureDrawerFactory: PdfBoxSignatureDrawerFactory,
) : PdfBoxSignatureService(mode, signatureDrawerFactory) {

	private val comparison get() = pdfDifferencesFinder as? PageComparison
	private val carriedChanges = IdentityHashMap<PdfCMSRevision, Set<CarriedPart>>()

	override fun computeDigest(toSignDocument: DSSDocument, parameters: PAdESCommonParameters): DSSMessageDigest {
		UnpackingBudget.current?.countObjects(toSignDocument)
		return super.computeDigest(toSignDocument, parameters)
	}

	/** The signature dictionary DSS makes for [pdDocument], whose field has its place already if it is a timestamp. */
	override fun createSignatureDictionary(
		pdDocument: PDDocument,
		parameters: PAdESCommonParameters,
	): PDSignature = super.createSignatureDictionary(pdDocument, parameters)
		.also { if (isDocumentTimestampLayer) pdDocument.placeFieldOf(it) }

	override fun loadPdfDocumentReader(dssDocument: DSSDocument, passwordProtection: CharArray?): PdfDocumentReader {
		UnpackingBudget.current?.countObjects(dssDocument)
		val work = DocumentWork.current()
		work?.check()
		val reader = PageListReader(dssDocument, passwordProtection?.concatToString(), pdfMemoryUsageSetting)
		return if (work == null) reader else WorkCheckingPdfReader(reader, work)
	}

	override fun analyzePdfModifications(
		document: DSSDocument,
		signatures: List<AdvancedSignature>,
		pwd: CharArray?,
	) {
		signatures.forgetDataOfUnknownSigners()
		super.analyzePdfModifications(document, signatures, pwd)
		signatures.forEach { tell(document, it.id, (it as PAdESSignature).pdfRevision, pwd) }
		tell(document, signatures.flatMap { it.documentTimestamps }, pwd)
	}

	override fun analyzeTimestampPdfModifications(
		document: DSSDocument,
		timestamps: List<TimestampToken>,
		pwd: CharArray?,
	) {
		super.analyzeTimestampPdfModifications(document, timestamps, pwd)
		tell(document, timestamps, pwd)
	}

	/** Compare the state that [pdfRevision] covers with the last one, and leave it without a result if that fails. */
	override fun analyzePdfModifications(
		document: DSSDocument,
		pdfRevision: PdfCMSRevision,
		finalRevisionReader: PdfDocumentReader,
		pwd: CharArray?,
	) {
		try {
			super.analyzePdfModifications(document, pdfRevision, finalRevisionReader, pwd)
			UnpackingBudget.current?.countKept(pdfRevision.modificationDetection.keptSize())
			comparison?.let { carriedChanges[pdfRevision] = it.changedParts }
		} catch (e: Exception) {
			logger.warn { "Cannot compare the document with what was signed or timestamped: ${e.message ?: e}" }
		}
	}

	/** [tell] for the document timestamps among [timestamps]. */
	private fun tell(document: DSSDocument, timestamps: List<TimestampToken>, pwd: CharArray?) =
		timestamps.filterIsInstance<PdfTimestampToken>().forEach {
			tell(document, it.dssIdAsString, it.pdfRevision, pwd)
		}

	/**
	 * Note in the [comparison] what was found out about the signature or document timestamp with [id], which covers
	 * [revision], or that nothing was (see [countAsChanged]).
	 */
	private fun tell(document: DSSDocument, id: String, revision: PdfCMSRevision, pwd: CharArray?) {
		carriedChanges[revision]?.takeIf { it.isNotEmpty() }?.let { comparison?.carriedChanges?.put(id, it) }
		countAsChanged(document, id, revision, pwd)
	}

	/**
	 * Take every page of the state that [revision] covers, that of the signature or document timestamp with [id], for
	 * changed, if it was not compared and [document] goes on after it.
	 */
	private fun countAsChanged(document: DSSDocument, id: String, revision: PdfCMSRevision, pwd: CharArray?) {
		if (revision.modificationDetection != null || !document.goesOnAfter(revision.byteRange)) return
		val pages = try {
			loadPdfDocumentReader(PAdESUtils.getRevisionContent(document, revision.byteRange), pwd)
				.use { it.numberOfPages }
		} catch (e: Exception) {
			logger.warn { "Cannot read what was signed or timestamped: ${e.message ?: e}" }
			0
		}
		revision.modificationDetection = changesOfPages(maxOf(1, pages))
		comparison?.uncompared?.add(id)
	}

	/**
	 * The revisions of [document], with each signature told apart from any copy of it ([withCopiesRenamed]) and no
	 * validation data for one that nobody can verify ([withoutDataOfUnknownSigners]), unless what DSS does with them
	 * next takes too long (see [RevisionWorkCheck]). That is found out before anybody looks for a signer, which takes
	 * long too where there are many certificates.
	 */
	override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> =
		super.getRevisions(document, pwd).withCopiesRenamed()
			.also { revisions -> DocumentWork.current()?.let { RevisionWorkCheck(it).check(revisions) } }
			.withoutDataOfUnknownSigners()
}
