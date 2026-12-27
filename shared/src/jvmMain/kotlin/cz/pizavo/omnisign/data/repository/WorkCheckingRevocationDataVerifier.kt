package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.OID
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OfflineOCSPSource
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.x509.Extension
import java.util.Date

/**
 * DSS's default [RevocationDataVerifier], which also checks the current [DocumentWork] for each certificate whose
 * revocation data DSS looks for.
 *
 * DSS asks it whether a certificate needs revocation data right before it goes through all that the document
 * holds. A source of OCSP answers that has none stands between two of the signatures' there and checks the work,
 * as DSS looks through all answers of a signature before anything else notices. The revocation lists need no such
 * source, since a [WorkCheckingCrlReader] checks the work before each of them.
 *
 * DSS builds the default verifier anew for each validation and lets it judge trust as that validation does. One
 * instance serves several here, so it takes the judge of trust from the validation that asks, each time.
 *
 * It also remembers which data it found to be genuine ([isGenuine]), which DSS keeps to itself when the data cannot
 * count, and tells which certificates DSS found not to be revoked ([findingNotRevoked]), as DSS logs only the others.
 */
open class WorkCheckingRevocationDataVerifier : RevocationDataVerifier() {

	/** The judge of trust of the validation that asked last. */
	private var asking: TrustAnchorVerifier? = null

	/** The judge of trust that [judgedBy] was given, for as long as its question takes. */
	private var given: TrustAnchorVerifier? = null

	/**
	 * The judge of trust of the validation that asks, or the one that [judgedBy] was given. An offline copy of a
	 * verifier has one of its own.
	 */
	protected val trust: TrustAnchorVerifier? get() = given ?: asking

	private var context: ValidationContext? = null
	private var preparedContext: ValidationContext? = null
	private var preparedSources = 0
	private val genuine = mutableSetOf<Pair<String, String>>()

	/** Whether each certificate DSS asked about was not revoked, whenever it asked, by its DSS identifier. */
	private val statuses = mutableMapOf<String, Boolean>()

	private val ocspCheck = object : OfflineOCSPSource() {
		override fun getRevocationTokens(
			certificateToken: CertificateToken,
			issuerToken: CertificateToken,
		): List<RevocationToken<OCSP>> = emptyList<RevocationToken<OCSP>>().also { DocumentWork.current()?.check() }
	}

	init {
		setAcceptableDigestAlgorithms(DIGEST_ALGORITHMS)
		setAcceptableEncryptionAlgorithmKeyLength(KEY_LENGTHS)
		setRevocationSkipCertificateExtensions(SKIPPING_EXTENSIONS)
		setSignatureMaximumRevocationFreshness(0)
		setTimestampMaximumRevocationFreshness(0)
		setRevocationMaximumRevocationFreshness(0)
	}

	/** Always `null`, which makes each validation set its own through [setTrustAnchorVerifier] before it asks. */
	override fun getTrustAnchorVerifier(): TrustAnchorVerifier? = null

	override fun setTrustAnchorVerifier(trustAnchorVerifier: TrustAnchorVerifier?) {
		asking = trustAnchorVerifier
	}

	/**
	 * What [question] returns while [judge] decides whom to trust, or the judge of the last validation if it is `null`.
	 * A question that comes from no validation has the last one look things up, which sets its own judge each time.
	 */
	fun <T> judgedBy(judge: TrustAnchorVerifier?, question: () -> T): T {
		given = judge
		try {
			return question()
		} finally {
			given = null
		}
	}

	public override fun setValidationContext(validationContext: ValidationContext?) {
		super.setValidationContext(validationContext)
		context = validationContext
	}

	/**
	 * Whether any validation found that [revocation] is what the authority of its certificate says of that certificate,
	 * even if it cannot count, as when it was issued after the certificate expired.
	 */
	fun isGenuine(revocation: RevocationToken<*>): Boolean = revocation.identity() in genuine

	/**
	 * Whether the time of [revocation] fits its certificate. DSS asks only once all else about the data is in order,
	 * so it is genuine.
	 */
	override fun isConsistent(revocation: RevocationToken<*>): Boolean {
		genuine += revocation.identity()
		return super.isConsistent(revocation)
	}

	/**
	 * What [read] returns, and the DSS identifiers of the certificates that DSS asked about while it ran and found not
	 * to be revoked each time, by data that it accepts. It does not ask about every certificate.
	 */
	fun <T> findingNotRevoked(read: () -> T): Pair<T, Set<String>> {
		statuses.clear()
		return read() to statuses.filterValues { it }.keys
	}

	override fun isCertificateNotRevoked(
		certificateToken: CertificateToken,
		certificateChain: Collection<CertificateToken>?,
		controlTime: Date?,
	): Boolean = super.isCertificateNotRevoked(certificateToken, certificateChain, controlTime)
		.also { statuses.merge(certificateToken.dssIdAsString, it, Boolean::and) }

	/** The certificate this data is for and the data itself, as one list can be for many certificates. */
	private fun RevocationToken<*>.identity(): Pair<String, String> =
		relatedCertificate.dssIdAsString to dssIdAsString

	override fun isTrustedAtTime(certificateToken: CertificateToken, controlTime: Date?): Boolean =
		trust?.isTrustedAtTime(certificateToken, controlTime, Context.REVOCATION) == true

	override fun isRevocationDataSkip(certificateToken: CertificateToken, controlTime: Date?): Boolean {
		DocumentWork.current()?.let { work ->
			context?.let { prepare(it) }
			work.check()
		}
		return super.isRevocationDataSkip(certificateToken, controlTime)
	}

	/**
	 * Put a check after each source of OCSP answers that [context] took from the document, unless that was done
	 * before and no source has come since.
	 */
	private fun prepare(context: ValidationContext) {
		val sources = context.documentOCSPSource.sources
		if (context === preparedContext && sources.size == preparedSources) return
		val own = sources.filter { it !== ocspCheck }
		sources.clear()
		own.forEach {
			sources.add(it)
			sources.add(ocspCheck)
		}
		preparedContext = context
		preparedSources = sources.size
	}

	companion object {
		private val DIGEST_ALGORITHMS = listOf(
			DigestAlgorithm.SHA224, DigestAlgorithm.SHA256, DigestAlgorithm.SHA384, DigestAlgorithm.SHA512,
			DigestAlgorithm.SHA3_256, DigestAlgorithm.SHA3_384, DigestAlgorithm.SHA3_512,
		)

		private val KEY_LENGTHS = mapOf(
			EncryptionAlgorithm.DSA to 2048,
			EncryptionAlgorithm.RSA to 1900,
			EncryptionAlgorithm.RSASSA_PSS to 1900,
			EncryptionAlgorithm.ECDSA to 256,
			EncryptionAlgorithm.PLAIN_ECDSA to 256,
		)

		private val SKIPPING_EXTENSIONS = listOf(
			OID.id_etsi_ext_valassured_ST_certs.id,
			OCSPObjectIdentifiers.id_pkix_ocsp_nocheck.id,
			Extension.noRevAvail.id,
		)
	}
}
