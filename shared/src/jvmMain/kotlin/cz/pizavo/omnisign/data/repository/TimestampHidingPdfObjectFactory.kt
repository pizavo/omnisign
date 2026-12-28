package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESUtils
import eu.europa.esig.dss.pades.validation.ByteRange
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/** The blanks that may follow the end of a PDF document. */
private const val BLANKS = " \t\r\n"

/** How many blanks [TimestampHidingPdfObjectFactory.readyToExtend] adds, too many for anybody to guess. */
private const val BLANK_COUNT = 32

/**
 * The PDF object factory for work on a document without the document timestamps that count for nothing in an extension
 * or a renewal. It is [factory], except that DSS does not see these:
 *
 * - Those that do not verify ([isBroken]), as they prove nothing, even when their servers are trusted. Anybody can
 *   copy a timestamp into a document from another one.
 * - Those that do harm, as nobody trusts their servers ([UntrustedTimestamp]). Their DSS identifiers are [hidden].
 *
 * DSS takes from the revisions of a document which timestamps cover a signature, when it was made at the latest, which
 * revocation data its level asks for, and whether an archive timestamp seals that data. It does not ask there whether
 * a timestamp verifies, so a document with one that does not would pass for archived. All of these come out as if the
 * timestamps left out were not there. Nor does the newest of the others seal any data that came into the document after
 * it, whatever else claims to cover that ([withoutLaterData]).
 *
 * Whoever reads a document for one operation has to hide the same ones each time, or a level read after an extension
 * would not be the one the extension went by. They stay in the document, and those that did not verify still must not
 * once it is extended ([readyToExtend]).
 */
internal class TimestampHidingPdfObjectFactory(
	private val factory: IPdfObjFactory,
	private val hidden: Set<String> = emptySet(),
) : IPdfObjFactory by factory {

	private val found = mutableSetOf<String>()

	/** The DSS identifiers of the timestamps that do not verify, of all in the documents that were read with this. */
	val broken: Set<String> get() = found.toSet()

	override fun newPAdESSignatureService(): PDFSignatureService {
		val service = factory.newPAdESSignatureService()
		return object : PDFSignatureService by service {
			override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> =
				service.getRevisions(document, pwd)
					.filterNot { it is PdfDocTimestampRevision && leavesOut(it) }
					.withoutLaterData { service.getRevisions(PAdESUtils.getRevisionContent(document, it), pwd) }
		}
	}

	/**
	 * The PDF [document] as an extension is to get it, once it has been read with this: with blanks at its end if it
	 * has timestamps that do not verify, and as it is if it has none.
	 *
	 * All extensions begin with the same bytes, so somebody can have a timestamp made for a document and those. It
	 * would verify as soon as the document is extended, and count without the revocation data that it then needs. So
	 * the blanks are random, and others take their place when one of these timestamps verifies with them.
	 */
	fun readyToExtend(document: ByteArray): ByteArray {
		if (found.isEmpty()) return document
		val service = factory.newPAdESSignatureService()
		val random = SecureRandom().asKotlinRandom()
		return generateSequence { document + ByteArray(BLANK_COUNT) { BLANKS.random(random).code.toByte() } }
			.first { extended ->
				service.getRevisions(InMemoryDocument(extended), null).filterIsInstance<PdfDocTimestampRevision>()
					.none { it.timestampToken.dssIdAsString in found && !it.isBroken() }
			}
	}

	/** Whether DSS is not to see [timestamp]. */
	private fun leavesOut(timestamp: PdfDocTimestampRevision): Boolean {
		val id = timestamp.timestampToken.dssIdAsString
		val isBroken = timestamp.isBroken()
		if (isBroken) found += id
		return isBroken || id in hidden
	}
}

/**
 * Whether this timestamp does not verify: what it says it covers is not in the document, is not what it was made for,
 * or was not signed by the server whose certificate it brought. DSS takes a timestamp of the first kind for one of no
 * data at all, which any server gives.
 *
 * One that came without the certificate of its server may verify, as somebody else may have that certificate.
 */
private fun PdfDocTimestampRevision.isBroken(): Boolean {
	val server = timestampToken.candidatesForSigningCertificate.theBestCandidate?.certificateToken
	return !byteRange.isValid || !timestampToken.isMessageImprintDataIntact ||
		server != null && !timestampToken.isSignedBy(server)
}

/**
 * These revisions of a document, the newest first, without the validation data that stands below the newest timestamp
 * although it came into the document after that.
 *
 * DSS finds the place of the data by the lengths that the signatures and timestamps of the document say they cover,
 * whether they verify or not. One that says more than there was when it was made puts what came later below the next
 * timestamp above it, which would then pass for an archive timestamp over that data. The newest timestamp among these
 * does cover what it says, so only the data that [readUpTo] finds in there belongs below it. It gives the revisions of
 * the document up to the end of a range. Without data above that timestamp, none came later.
 */
private fun List<PdfRevision>.withoutLaterData(readUpTo: (ByteRange) -> List<PdfRevision>): List<PdfRevision> {
	val newest = filterIsInstance<PdfDocTimestampRevision>().firstOrNull() ?: return this
	val above = takeWhile { it !== newest }
	val below = drop(above.size)
	if (above.none { it is PdfDocDssRevision } || below.none { it is PdfDocDssRevision }) return this
	val held = try {
		readUpTo(newest.byteRange).filterIsInstance<PdfDocDssRevision>().map { it.dssDictionary }
	} catch (_: DSSException) {
		return this
	}
	return above + below.filter { it !is PdfDocDssRevision || it.dssDictionary in held }
}
