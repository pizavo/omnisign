package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESUtils
import eu.europa.esig.dss.pades.validation.ByteRange
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/**
 * The blanks that may follow the end of a PDF document. [TimestampHidingPdfObjectFactory.readyToExtend] makes one try
 * with each of them, and no more.
 */
private const val BLANKS = " \t\r\n"

/** How many blanks [TimestampHidingPdfObjectFactory.readyToExtend] adds, too many for anybody to guess. */
private const val BLANK_COUNT = 32

/**
 * The PDF object factory for work on a document without the document timestamps that count for nothing in an extension
 * or a renewal. It is [factory], except that DSS does not see these:
 *
 * - Those that do not verify, as they prove nothing, even when their servers are trusted. Anybody can copy a timestamp
 *   into a document from another one.
 * - Those that do harm, as nobody trusts their servers ([UntrustedTimestamp]). Their DSS identifiers are [hidden].
 *
 * DSS takes from the revisions of a document which timestamps cover a signature, when it was made at the latest, which
 * revocation data its level asks for, and whether an archive timestamp seals that data. It does not ask there whether
 * a timestamp verifies, so a document with one that does not would pass for archived. All of these come out as if the
 * timestamps left out were not there. Nor does the newest of the others seal any data that came into the document after
 * it, whatever else claims to cover that ([withoutLaterData]).
 *
 * A timestamp verifies when what it says it covers is in the document and is what it was made for, and when it was
 * signed with a certificate that it brought, that was in the document before it, or that is [trusted]
 * ([ServerCertificateSource]). One whose certificate is none of these proves nothing either. That the certificate came
 * into the document later does not help. An extension can bring it with new revocation data, which that timestamp would
 * then seem to seal, although it is older.
 *
 * Whoever reads a document for one operation has to hide the same ones each time, or a level read after an extension
 * would not be the one the extension went by. They stay in the document, and those that did not verify still must not
 * once it is extended. For one whose certificate is missing that is so whatever is added, and for one that was made
 * for other data [readyToExtend] sees to it.
 *
 * @param trusted Gives the certificates that the configuration trusts. It is asked only when a timestamp came without
 *   the certificate of its server.
 */
internal class TimestampHidingPdfObjectFactory(
	private val factory: IPdfObjFactory,
	private val hidden: Set<String> = emptySet(),
	private val trusted: () -> Collection<CertificateToken> = { emptySet() },
) : IPdfObjFactory by factory {

	private val found = mutableSetOf<String>()
	private val madeForOther = mutableSetOf<String>()
	private val withoutServer = mutableSetOf<String>()

	/** The DSS identifiers of the timestamps that do not verify, of all in the documents that were read with this. */
	val broken: Set<String> get() = found.toSet()

	/**
	 * Those of the [broken] ones that do not verify only because the certificate of the server that made them is
	 * missing. They may count once the configuration trusts that certificate.
	 */
	val unattributed: Set<String> get() = withoutServer.toSet()

	override fun newPAdESSignatureService(): PDFSignatureService {
		val service = factory.newPAdESSignatureService()
		return object : PDFSignatureService by service {
			override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> =
				service.getRevisions(document, pwd)
					.filterNot { timestamp ->
						timestamp is PdfDocTimestampRevision && leavesOut(timestamp) {
							val covered = PAdESUtils.getRevisionContent(document, timestamp.byteRange)
							certificatesOf(covered, pwd) + trusted()
						}
					}
					.withoutLaterData { service.getRevisions(PAdESUtils.getRevisionContent(document, it), pwd) }
		}
	}

	/**
	 * The PDF [document] as an extension is to get it, once it has been read with this: with blanks at its end if it
	 * has timestamps that were made for other data, and as it is if it has none.
	 *
	 * All extensions begin with the same bytes, so somebody can have a timestamp made for a document and those. It
	 * would verify as soon as the document is extended, and count without the revocation data that it then needs. So
	 * the blanks are random, and others take their place when they are what one of these timestamps was made for. Each
	 * try begins with another blank, so such a timestamp spoils one of them at most. When none fits all the same, the
	 * extension ends with an error rather than looking for others without end.
	 *
	 * @throws DSSException when one of these timestamps verifies whatever blanks follow the document.
	 */
	fun readyToExtend(document: ByteArray): ByteArray {
		if (madeForOther.isEmpty()) return document
		val service = factory.newPAdESSignatureService()
		val random = SecureRandom().asKotlinRandom()
		return BLANKS.toList().shuffled(random).asSequence()
			.map { first ->
				document + ByteArray(BLANK_COUNT) { (if (it == 0) first else BLANKS.random(random)).code.toByte() }
			}
			.firstOrNull { extended ->
				service.getRevisions(InMemoryDocument(extended), null).filterIsInstance<PdfDocTimestampRevision>()
					.none { it.timestampToken.dssIdAsString in madeForOther && !it.isForOtherData() }
			}
			?: throw DSSException("No blanks keep a timestamp in the document from verifying once it is extended")
	}

	/**
	 * Every certificate in [document], which [pwd] opens, whatever this leaves out of it. It has none when it cannot be
	 * read, as when a timestamp covers only a part of what was written with it.
	 */
	private fun certificatesOf(document: DSSDocument, pwd: CharArray?): Set<CertificateToken> = try {
		factory.allCertificates(document, pwd)
	} catch (_: DSSException) {
		emptySet()
	}

	/** Whether DSS is not to see [timestamp], whose server may have one of these [certificates]. */
	private fun leavesOut(
		timestamp: PdfDocTimestampRevision,
		certificates: () -> Collection<CertificateToken>,
	): Boolean {
		val token = timestamp.timestampToken
		val id = token.dssIdAsString
		val isForOtherData = timestamp.isForOtherData()
		if (isForOtherData) madeForOther += id
		val isBroken = isForOtherData || !isSignedByServer(token, certificates)
		if (isBroken) found += id
		return isBroken || id in hidden
	}

	/**
	 * Whether [timestamp] was signed with the certificate that it brought or, without one, with one of [certificates].
	 * DSS keeps the certificate that is found here, and goes by it from then on. When it was not, only a certificate
	 * with the digest that the timestamp states is sure to be that of its server.
	 */
	private fun isSignedByServer(timestamp: TimestampToken, certificates: () -> Collection<CertificateToken>): Boolean {
		val best = timestamp.certificateSource
			.getCandidatesForSigningCertificate(ServerCertificateSource(timestamp, certificates)).theBestCandidate
		val isSigned = best?.certificateToken?.let(timestamp::isSignedBy) == true
		if (!isSigned && best?.isDigestEqual != true) withoutServer += timestamp.dssIdAsString
		return isSigned
	}
}

/**
 * Whether what this timestamp says it covers is not in the document, or is not what it was made for. DSS takes a
 * timestamp of the first kind for one of no data at all, which any server gives.
 */
private fun PdfDocTimestampRevision.isForOtherData(): Boolean =
	!byteRange.isValid || !timestampToken.isMessageImprintDataIntact

/**
 * These revisions of a document, the newest first, without the validation data that stands below the newest timestamp
 * although it came into the document after that.
 *
 * DSS finds the place of the data by the lengths that the signatures and timestamps of the document say they cover,
 * whether they verify or not. One that says more than there was when it was made puts what came later below the next
 * timestamp above it, which would then pass for an archive timestamp over that data. The newest timestamp among these
 * does cover what it says, so only the data that [readUpTo] finds in there belongs below it. It gives the revisions of
 * the document up to the end of a range. Without data above that timestamp, none came later.
 *
 * When the document cannot be read as that timestamp covers it, nobody can tell what was in there, and no data counts
 * as sealed. An extension then adds one timestamp more at most, as no data stands above the new one.
 */
private fun List<PdfRevision>.withoutLaterData(readUpTo: (ByteRange) -> List<PdfRevision>): List<PdfRevision> {
	val newest = filterIsInstance<PdfDocTimestampRevision>().firstOrNull() ?: return this
	val above = takeWhile { it !== newest }
	val below = drop(above.size)
	if (above.none { it is PdfDocDssRevision } || below.none { it is PdfDocDssRevision }) return this
	val held = try {
		readUpTo(newest.byteRange).filterIsInstance<PdfDocDssRevision>().map { it.dssDictionary }
	} catch (_: DSSException) {
		emptyList()
	}
	return above + below.filter { it !is PdfDocDssRevision || it.dssDictionary in held }
}
