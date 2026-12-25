package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.TokenIssuerSelector
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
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
 * For the same reason an answer counts for nothing here when the certificate of its signer was revoked, unless a
 * timestamp proves that the answer is older (see [withAnswersOfRevokedResponders]). DSS asks only whether the
 * certificate was good when it is first known to exist, which an older answer of the same signer may prove.
 *
 * Everything else is checked as a [WorkCheckingRevocationDataVerifier] does, which is how DSS checks it by
 * default, within the computing time a document may take.
 *
 * @param rule Decides who may answer for a certificate.
 * @param trusted Gives the certificates of the trusted lists and of the user's trust settings.
 */
internal class OcspResponderVerifier(
	private val rule: OcspResponderRule,
	private val trusted: () -> ListCertificateSource,
) : WorkCheckingRevocationDataVerifier() {

	private var validation: ValidationContext? = null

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
	 * given by a [signer] that may answer for the certificate and that was not revoked by then.
	 */
	private fun mayCount(answer: RevocationToken<*>, signer: CertificateToken?): Boolean =
		isAuthorised(answer, signer) && (signer == null || !isOutdated(answer, signer))

	/** Whether [answer] is a revocation list, or was given by a [signer] that may answer for the certificate. */
	private fun isAuthorised(answer: RevocationToken<*>, signer: CertificateToken?): Boolean {
		val certificate = answer.relatedCertificate
		if (answer.revocationType != RevocationType.OCSP || certificate == null) return true
		DocumentWork.current()?.check()
		if (signer == null) return false
		processIssuerOf(signer, answer)
		return rule.mayAnswer(signer, certificate, knownBeside(signer))
	}

	/**
	 * Whether the certificate of the [signer] of [answer] was revoked and no timestamp proves that the answer is
	 * older than that. A signer that needs no revocation data, as one that is trusted itself, is not asked about.
	 */
	private fun isOutdated(answer: RevocationToken<*>, signer: CertificateToken): Boolean {
		val context = validation ?: return false
		if (answer.revocationType != RevocationType.OCSP || isRevocationDataSkip(signer)) return false
		context.addCertificateTokenForVerification(signer)
		val revoked = context.getRevocationData(signer)
			.filter { it.status?.isKnown == true && it.isValid && isAuthorised(it, signerOf(it)) }
			.map {
				val since = if (it.status.isRevoked) it.revocationDate else null
				RevocationStatement(it.productionDate, since, it.reason == RevocationReason.CERTIFICATE_HOLD)
			}.revokedSince() ?: return false
		return context.processedTimestamps.none { timestamp ->
			timestamp.generationTime.before(revoked) && timestamp.isValid && isTrusted(timestamp) &&
				timestamp.timestampedReferences.any { it.objectId == answer.dssIdAsString }
		}
	}

	/** Whether the certificate that signed [timestamp], or one above it, is trusted. */
	private fun isTrusted(timestamp: TimestampToken): Boolean {
		val seen = mutableSetOf<CertificateToken>()
		val signer = TokenIssuerSelector(timestamp, processed()).issuer
		return generateSequence(signer) { rule.issuerOf(it, knownBeside(it)) }
			.takeWhile { seen.add(it) }
			.any { trusted().isKnown(it) }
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
