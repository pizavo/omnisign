package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.cades.validation.CAdESAttribute
import eu.europa.esig.dss.cades.validation.CAdESCertificateSource
import eu.europa.esig.dss.cades.validation.CAdESSignedAttributes
import eu.europa.esig.dss.cades.validation.CAdESUnsignedAttributes
import eu.europa.esig.dss.enumerations.TimestampType
import eu.europa.esig.dss.model.identifier.EncapsulatedRevocationTokenIdentifier
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PdfCmsCRLSource
import eu.europa.esig.dss.pades.validation.PdfCmsOCSPSource
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPResponseBinary
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import org.bouncycastle.cms.SignerInformation
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Checks [work] before DSS works out what the timestamps of a PDF cover and what the references in them refer to.
 *
 * For each signature DSS goes through all revisions of the document, the oldest first, and puts what it finds in
 * them into a list, which it searches before it adds anything. At each document timestamp it makes such a list
 * again for every timestamp before it, and looks for what each reference in that timestamp refers to in everything
 * that the document held until then. It does the same with the certificates that the signature names as its
 * signer's, for each timestamp that covers the signature. When it describes the document for the report, it looks
 * for each reference again, in all that the signatures and the timestamps hold. Nothing is called back meanwhile.
 *
 * So [check] works out beforehand how long that takes, from the objects that DSS itself has read. The attributes
 * of a signature can carry timestamps as well, and so can what a document holds for the revocation of one
 * signature (VRI).
 */
class RevisionWorkCheck(private val work: DocumentWork) {

	private val covered = mutableSetOf<Any>()
	private var sizes = 0.0
	private var squares = 0.0
	private var references = Lookups()
	private var signers = Lookups()
	private var merged = Lookups()
	private var everything = Lookups()
	private var ownReferences = 0.0
	private var perSignature = 0.0
	private var forReport = 0.0

	/** About how long DSS takes for the revisions checked so far. */
	var time: Duration = Duration.ZERO
		private set

	/**
	 * [DocumentWork.check] that there is the time for what DSS does with [revisions], the newest of which is first.
	 *
	 * What cannot be read here counts for nothing, since DSS cannot read it either.
	 */
	fun check(revisions: List<PdfRevision>) {
		val signatures = revisions.filterIsInstance<PdfSignatureRevision>()
		signatures.forEach { runCatching { everything += Holdings(it.signer(), it).lookups() } }
		val dictionaries = revisions.filterIsInstance<PdfDocDssRevision>()
		merged = dictionaries.map(::Holdings).let { all ->
			Lookups(
				lists = NANOSECONDS_PER_MERGED * all.flatMapTo(mutableSetOf()) { it.lists }.size,
				answers = NANOSECONDS_PER_MERGED * all.flatMapTo(mutableSetOf()) { it.answers }.size,
			)
		}
		val dictionary = dictionaries.firstOrNull()?.let { Holdings(it).lookups() + merged } ?: Lookups()
		revisions.asReversed().forEach { revision ->
			when (revision) {
				is PdfDocDssRevision -> addDictionary(revision)
				is PdfDocTimestampRevision -> addDocumentTimestamp(revision.timestampToken, dictionary)
				is PdfSignatureRevision -> runCatching { addSignature(revision, dictionary) }
			}
			val sought = references.repeated(SEARCHES_IN_ALL) + Lookups(lists = LISTINGS, answers = LISTINGS)
			val inAll = sought * (everything + dictionary.repeated(signatures.size.toDouble()))
			time = ((signatures.size + 1) * perSignature + forReport + inAll).nanoseconds
			work.check(ahead = time)
		}
	}

	/**
	 * Add what DSS does with the certificates and the revocation data that came with [revision]. To find those of one
	 * dictionary, it goes through the revocation data of all of them.
	 */
	private fun addDictionary(revision: PdfDocDssRevision) {
		val holdings = Holdings(revision)
		val things = holdings.things()
		covered.addAll(things)
		perSignature += NANOSECONDS_PER_COMPARISON * things.size * (things.size + covered.size.toDouble())
		everything += holdings.lookups() + merged
		revision.dssDictionary.vrIs.filter { it.tsStream?.isNotEmpty() == true }.forEach { dictionary ->
			addTimestamp { TimestampToken(dictionary.tsStream, TimestampType.VRI_TIMESTAMP) }
			perSignature += addCovered(signers.certificates) + signers * everything
		}
	}

	/**
	 * Add what DSS does at the document timestamp [token], and what it does with it at each later one. The signature
	 * itself always has the newest [dictionary].
	 */
	private fun addDocumentTimestamp(token: TimestampToken, dictionary: Lookups) {
		val size = covered.size.toDouble()
		perSignature += NANOSECONDS_PER_COMPARISON * (size * size + squares / 2 + sizes * size / 2)
		perSignature += ownReferences + (references + signers) * (everything + dictionary)
		addTimestamp { token }
		addCovered(covered.size.toDouble())
	}

	/**
	 * Add the timestamps that the attributes of [revision] carry, and what DSS does with its references to
	 * certificates, which it looks for in the newest [dictionary] as well. Those that name the signer's certificate
	 * are covered by each of the timestamps.
	 */
	private fun addSignature(revision: PdfSignatureRevision, dictionary: Lookups) {
		val signer = revision.signer()
		val source = CAdESCertificateSource(revision.cms, signer)
		val holdings = Holdings(signer, revision)
		val signing = Lookups(certificates = source.signingCertificateRefs.size.toDouble())
		(CAdESSignedAttributes.build(signer).attributes + CAdESUnsignedAttributes.build(signer).attributes)
			.filter(CAdESAttribute::isTimeStampToken)
			.mapNotNull { it.toTimeStampToken() }
			.forEach {
				addTimestamp { TimestampToken(it, TimestampType.SIGNATURE_TIMESTAMP, emptyList()) }
				forReport += addCovered(signing.certificates) + signing * holdings.lookups()
			}
		signers += signing
		covered.addAll(holdings.things() + source.signingCertificateRefs.map { it.dssId })
		val named = source.allCertificateRefs.size.toDouble()
		forReport += SEARCHES_IN_OWN * (Lookups(certificates = named) * (holdings.lookups() + dictionary))
	}

	/**
	 * Add a timestamp that covers [count] things to those that each later document timestamp goes through.
	 *
	 * @return How many nanoseconds it takes to put the [count] things into a list.
	 */
	private fun addCovered(count: Double): Double {
		sizes += count
		squares += count * count
		return NANOSECONDS_PER_COMPARISON * count * count / 2
	}

	/**
	 * Add what the timestamp that [read] returns holds to what the document has held so far, and its references to
	 * those that DSS looks for.
	 */
	private fun addTimestamp(read: () -> TimestampToken) {
		val token = runCatching(read).getOrNull() ?: return
		val holdings = Holdings(
			token.certificateSource.certificates,
			token.crlSource.allRevocationBinaries,
			token.ocspSource.allRevocationBinaries,
		)
		val certificates = token.certificateSource.allCertificateRefs
		val lists = token.crlSource.allRevocationReferences
		val answers = token.ocspSource.allRevocationReferences
		val named = Lookups(
			certificates.size.toDouble(), lists.size.toDouble(), answers.size.toDouble(),
			answers.count { it.digest == null }.toDouble(),
		)
		val inOwn = named * holdings.lookups()
		ownReferences += inOwn
		forReport += SEARCHES_IN_OWN * inOwn
		references += named.copy(certificates = token.certificateSource.orphanCertificateRefs.size.toDouble())
		everything += holdings.lookups()
		covered.add(token.dssId)
		covered.addAll(holdings.things())
		covered.addAll(certificates.map { it.dssId } + lists.map { it.dssId } + answers.map { it.dssId })
	}

	/** Who made the signature, as DSS sees it. */
	private fun PdfSignatureRevision.signer(): SignerInformation =
		DSSASN1Utils.getFirstSignerInformation(cms.signerInfos)

	/**
	 * What one part of the document holds.
	 *
	 * @param certificates Its certificates.
	 * @param lists Its revocation lists.
	 * @param answers Its OCSP answers.
	 * @param dictionaries How many dictionaries for the revocation of one signature belong to it.
	 */
	private class Holdings(
		private val certificates: Collection<CertificateToken>,
		val lists: Collection<EncapsulatedRevocationTokenIdentifier<*>>,
		answers: Collection<EncapsulatedRevocationTokenIdentifier<*>>,
		private val dictionaries: Int = 0,
	) {
		/** Its OCSP answers. */
		val answers = answers.map { it as OCSPResponseBinary }

		/** What came with [revision]. */
		constructor(revision: PdfDocDssRevision) : this(
			revision.dssDictionary.let { it.cerTs.values + it.vrIs.flatMap { vri -> vri.cerTs.values } }.toSet(),
			revision.dssDictionary.let { it.crLs.values + it.vrIs.flatMap { vri -> vri.crLs.values } }.toSet(),
			revision.dssDictionary.let { it.ocsPs.values + it.vrIs.flatMap { vri -> vri.ocsPs.values } }.toSet(),
			revision.dssDictionary.vrIs.size,
		)

		/** What the signature of [signer] in [revision] holds itself. */
		constructor(signer: SignerInformation, revision: PdfSignatureRevision) : this(
			CAdESCertificateSource(revision.cms, signer).certificates,
			PdfCmsCRLSource(signer.signedAttributes).allRevocationBinaries,
			PdfCmsOCSPSource(signer.signedAttributes).allRevocationBinaries,
		)

		/** All of it as DSS lists it, with the certificates in the OCSP answers. */
		fun things(): List<Any> =
			certificates.map { it.dssId } + lists + answers + answers.flatMap { it.basicOCSPResp.certs.asList() }

		/**
		 * How many nanoseconds it takes to look for one reference of each kind here. For each piece of revocation
		 * data DSS asks which of the dictionaries it stands in, and it compares the responder's name with one that
		 * comes without a digest.
		 */
		fun lookups(): Lookups {
			val each = NANOSECONDS_PER_REVOCATION + NANOSECONDS_PER_DICTIONARY * dictionaries
			return Lookups(
				certificates = NANOSECONDS_PER_CERTIFICATE * certificates.size,
				lists = each * lists.size,
				answers = each * answers.size,
				responders = NANOSECONDS_PER_BYTE_OF_NAME *
					answers.sumOf { it.basicOCSPResp.responderId.toASN1Primitive().encoded.size.toDouble() },
			)
		}
	}

	/**
	 * A number for each kind of reference: how many there are, or how many nanoseconds it takes to look for one.
	 *
	 * @property certificates For references to certificates.
	 * @property lists For references to revocation lists.
	 * @property answers For references to OCSP answers.
	 * @property responders For those of them that have no digest, what is added.
	 */
	private data class Lookups(
		val certificates: Double = 0.0,
		val lists: Double = 0.0,
		val answers: Double = 0.0,
		val responders: Double = 0.0,
	) {
		/** The sums of both. */
		operator fun plus(other: Lookups) = Lookups(
			certificates + other.certificates, lists + other.lists, answers + other.answers,
			responders + other.responders,
		)

		/** How long it takes to look for as many references as this says, each for as long as [other] says. */
		operator fun times(other: Lookups): Double = certificates * other.certificates + lists * other.lists +
			answers * other.answers + responders * other.responders

		/** This, [count] times. */
		fun repeated(count: Double) =
			Lookups(certificates * count, lists * count, answers * count, responders * count)
	}

	companion object {
		private const val NANOSECONDS_PER_COMPARISON = 6.0
		private const val NANOSECONDS_PER_CERTIFICATE = 60.0
		private const val NANOSECONDS_PER_REVOCATION = 400.0
		private const val NANOSECONDS_PER_DICTIONARY = 20.0

		/** For each piece of revocation data of any dictionary, when DSS looks for those of one dictionary. */
		private const val NANOSECONDS_PER_MERGED = 15.0
		private const val NANOSECONDS_PER_BYTE_OF_NAME = 16.0

		/** How often DSS looks for a reference in the part of the document that it stands in, for the report. */
		private const val SEARCHES_IN_OWN = 4.0

		/** How often DSS looks for a reference in the whole document, for the report. */
		private const val SEARCHES_IN_ALL = 2.0

		/** How often DSS lists the revocation data of each part of the document, for the report. */
		private const val LISTINGS = 4.0
	}
}
