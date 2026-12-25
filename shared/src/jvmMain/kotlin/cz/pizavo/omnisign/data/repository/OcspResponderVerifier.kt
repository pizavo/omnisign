package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.OID
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.TokenIssuerSelector
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers
import org.bouncycastle.asn1.x509.Extension
import java.util.Date

/**
 * DSS's check of the revocation data it gathers, which also asks whether the signer of an OCSP answer may
 * answer for the certificate, as [rule] decides. An answer whose signer may not is neither acceptable nor
 * fresh, so DSS goes on as if it did not have it: it downloads newer data although the document holds the
 * answer, turns to the revocation list when a responder gave it, and says that newer data is missing when
 * none can be had. DSS alone would be content with any answer whose signer needs no revocation data itself,
 * and [refusedOcspAnswers], which leaves the answer out of the verdict, comes too late to download anything.
 *
 * Both decide from the same certificates: those DSS has processed, which its report names, and the trusted
 * ones (see [knownCertificates]). A certificate that only lies in an answer, or in the document, decides
 * nothing. If it did here, an answer the verdict leaves out could keep the revocation list from being
 * downloaded, and the report would only say that nothing is known about the certificate. DSS does process
 * such a certificate once it takes it for the issuer of something, a downloaded revocation list for one,
 * which it may where an authority has several certificates. One that a trusted authority issued counts then.
 *
 * Everything else is checked as DSS checks it by default, with the settings of
 * [RevocationDataVerifier.createDefaultRevocationDataVerifier], which has no way to be extended.
 *
 * @param rule Decides who may answer for a certificate.
 * @param trusted Gives the certificates of the trusted lists and of the user's trust settings.
 */
internal class OcspResponderVerifier(
	private val rule: OcspResponderRule,
	private val trusted: () -> ListCertificateSource,
) : RevocationDataVerifier() {

	private var validation: ValidationContext? = null

	init {
		setAcceptableDigestAlgorithms(
			listOf(
				DigestAlgorithm.SHA224, DigestAlgorithm.SHA256, DigestAlgorithm.SHA384, DigestAlgorithm.SHA512,
				DigestAlgorithm.SHA3_256, DigestAlgorithm.SHA3_384, DigestAlgorithm.SHA3_512,
			),
		)
		setAcceptableEncryptionAlgorithmKeyLength(
			mapOf(
				EncryptionAlgorithm.DSA to 2048,
				EncryptionAlgorithm.RSA to 1900,
				EncryptionAlgorithm.RSASSA_PSS to 1900,
				EncryptionAlgorithm.ECDSA to 256,
				EncryptionAlgorithm.PLAIN_ECDSA to 256,
			),
		)
		setRevocationSkipCertificateExtensions(
			listOf(
				OID.id_etsi_ext_valassured_ST_certs.id,
				OCSPObjectIdentifiers.id_pkix_ocsp_nocheck.id,
				Extension.noRevAvail.id,
			),
		)
		setSignatureMaximumRevocationFreshness(0)
		setTimestampMaximumRevocationFreshness(0)
		setRevocationMaximumRevocationFreshness(0)
	}

	public override fun setValidationContext(validationContext: ValidationContext?) {
		super.setValidationContext(validationContext)
		validation = validationContext
	}

	/** Whether DSS may rely on [revocationToken]. DSS's other overloads end here too. */
	override fun isAcceptable(
		revocationToken: RevocationToken<*>,
		issuerCertificateToken: CertificateToken?,
		certificateChain: List<CertificateToken>,
		controlTime: Date,
	): Boolean = mayCount(revocationToken, issuerCertificateToken) &&
		super.isAcceptable(revocationToken, issuerCertificateToken, certificateChain, controlTime)

	override fun isRevocationDataFresh(
		revocationToken: RevocationToken<*>,
		validationTime: Date,
		context: Context,
	): Boolean = super.isRevocationDataFresh(revocationToken, validationTime, context) &&
		mayCount(revocationToken, signerOf(revocationToken))

	/**
	 * The certificate that signed [answer]: the one DSS found when it read the answer, or when the answer came
	 * without it, the one DSS has processed since that its report will name.
	 */
	private fun signerOf(answer: RevocationToken<*>): CertificateToken? = answer.issuerCertificateToken
		?: answer.publicKeyOfTheSigner?.let { TokenIssuerSelector(answer, processed()).issuer }

	/** The certificates DSS has processed by now. */
	private fun processed(): Collection<CertificateToken> = validation?.processedCertificates.orEmpty()

	/**
	 * Whether [answer] is a revocation list, which DSS takes from the issuer of the certificate alone, or was
	 * given by a [signer] that may answer for the certificate.
	 */
	private fun mayCount(answer: RevocationToken<*>, signer: CertificateToken?): Boolean {
		val certificate = answer.relatedCertificate
		if (answer.revocationType != RevocationType.OCSP || certificate == null) return true
		if (signer == null) return false
		processIssuerOf(signer, answer)
		return rule.mayAnswer(signer, certificate, knownBeside(signer))
	}

	/** The certificates known by now, [signer] among them, which DSS processes when it takes its answer. */
	private fun knownBeside(signer: CertificateToken): (X500PrincipalHelper) -> Collection<CertificateToken> =
		knownCertificates(processed() + signer, trusted())

	/**
	 * Have DSS process the certificate that issued the [signer]'s, unless it is known already. It decides
	 * whether the signer may answer, and an answer often comes without it, or DSS has not processed it yet.
	 *
	 * DSS looks for it when it validates the signer, which it does for every signer sooner or later and once
	 * only, so having it done here costs no request more. The signer has to be added first, because DSS leaves
	 * a certificate out of its results that it validated without having been given it. So has an issuer that
	 * came with an [answer] DSS has just downloaded, as DSS does not know the certificates of that one yet.
	 */
	private fun processIssuerOf(signer: CertificateToken, answer: RevocationToken<*>) {
		val context = validation ?: return
		if (rule.issuerOf(signer, knownBeside(signer)) != null) return
		context.addCertificateTokenForVerification(signer)
		rule.issuerOf(signer, knownCertificates(answer.certificates, ListCertificateSource()))
			?.let { context.addCertificateTokenForVerification(it) }
		context.getRevocationData(signer)
	}
}
