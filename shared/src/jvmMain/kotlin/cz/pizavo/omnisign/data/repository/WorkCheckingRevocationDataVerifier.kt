package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.Revocation
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.OID
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.revocation.OfflineRevocationSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.revocation.crl.OfflineCRLSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OfflineOCSPSource
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.x509.Extension
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * DSS's default [RevocationDataVerifier], which also checks the current [DocumentWork] for each certificate whose
 * revocation data DSS looks for.
 *
 * DSS asks it whether a certificate needs revocation data right before it goes through all that the document
 * holds. A revocation list is checked against the certificate's issuer there, once for each signature that carries
 * it, with a provider of its own that tells nobody. So the time that all lists take counts beforehand, and a
 * source without any stands between two of the signatures' to check the work.
 *
 * DSS builds the default verifier anew for each validation and lets it judge trust as that validation does. One
 * instance serves several here, so it takes the judge of trust from the validation that asks, each time.
 */
open class WorkCheckingRevocationDataVerifier : RevocationDataVerifier() {

	private var trust: TrustAnchorVerifier? = null
	private var context: ValidationContext? = null
	private var preparedContext: ValidationContext? = null
	private var preparedSources = 0
	private var timeForLists = Duration.ZERO

	private val crlCheck = object : OfflineCRLSource() {
		override fun getRevocationTokens(
			certificateToken: CertificateToken,
			issuerToken: CertificateToken,
		): List<RevocationToken<CRL>> = emptyList<RevocationToken<CRL>>().also { DocumentWork.current()?.check() }
	}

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
		trust = trustAnchorVerifier
	}

	public override fun setValidationContext(validationContext: ValidationContext?) {
		super.setValidationContext(validationContext)
		context = validationContext
	}

	override fun isTrustedAtTime(certificateToken: CertificateToken, controlTime: Date?): Boolean =
		trust?.isTrustedAtTime(certificateToken, controlTime, Context.REVOCATION) == true

	override fun isRevocationDataSkip(certificateToken: CertificateToken, controlTime: Date?): Boolean {
		DocumentWork.current()?.let { work ->
			context?.let { prepare(it) }
			work.check(ahead = timeForLists)
		}
		return super.isRevocationDataSkip(certificateToken, controlTime)
	}

	/**
	 * Count the revocation lists that [context] took from the document and put a check after each of its sources,
	 * unless that was done before and no source has come since.
	 */
	private fun prepare(context: ValidationContext) {
		val crls = context.documentCRLSource
		val ocsps = context.documentOCSPSource
		if (context === preparedContext && crls.sources.size + ocsps.sources.size == preparedSources) return
		timeForLists = TIME_PER_LIST * crls.allRevocationBinaries.size
		crls.sources.putAfterEach(crlCheck)
		ocsps.sources.putAfterEach(ocspCheck)
		preparedContext = context
		preparedSources = crls.sources.size + ocsps.sources.size
	}

	/** Put [check] after each of these sources, which it may already follow. */
	private fun <R : Revocation> MutableList<OfflineRevocationSource<R>>.putAfterEach(
		check: OfflineRevocationSource<R>,
	) {
		val sources = filter { it !== check }
		clear()
		sources.forEach {
			add(it)
			add(check)
		}
	}

	companion object {
		/** How long it takes to check one revocation list with the most costly key that a certificate may have. */
		private val TIME_PER_LIST = 5.milliseconds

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
