package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.Revocation
import eu.europa.esig.dss.spi.x509.revocation.RevocationSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import java.util.concurrent.ConcurrentHashMap

/**
 * Asks [source] once for each certificate and gives the same answer from then on, a failure included.
 *
 * One validation may gather the revocation data of a document twice (see [DssValidationRepository]). Both
 * rounds have to judge the document by the same data: a server that answered the first request and not the
 * second would otherwise leave the second round without a revocation the first one knew of. It also spares
 * the servers the second request, and the user the wait for it.
 *
 * @param source The source that is asked.
 */
internal class RememberingRevocationSource<R : Revocation>(
	private val source: RevocationSource<R>,
) : RevocationSourceAlternateUrlsSupport<R> {

	private val answers = ConcurrentHashMap<List<String>, Result<RevocationToken<R>?>>()

	override fun getRevocationToken(
		certificateToken: CertificateToken,
		issuerCertificateToken: CertificateToken,
	): RevocationToken<R>? = getRevocationToken(certificateToken, issuerCertificateToken, emptyList())

	override fun getRevocationToken(
		certificateToken: CertificateToken,
		issuerCertificateToken: CertificateToken,
		alternativeUrls: List<String>,
	): RevocationToken<R>? =
		answers.getOrPut(
			listOf(certificateToken.dssIdAsString, issuerCertificateToken.dssIdAsString) + alternativeUrls,
		) {
			runCatching { ask(certificateToken, issuerCertificateToken, alternativeUrls) }
		}.getOrThrow()

	/**
	 * What [source] has answered for the certificate with the DSS identifier [certificateId] so far: each time it was
	 * asked, the addresses it was given besides those in the certificate, and its answer, `null` where it had none.
	 */
	fun answersFor(certificateId: String): List<Pair<List<String>, RevocationToken<R>?>> =
		answers.filterKeys { it.first() == certificateId }.map { (key, answer) -> key.drop(2) to answer.getOrNull() }

	/**
	 * Ask [source] about [certificate] as it was asked about another certificate of [issuer], with the same addresses
	 * besides those in the certificate. If it was asked about none, this does nothing.
	 */
	fun askAlike(certificate: CertificateToken, issuer: CertificateToken) {
		val asked = answers.keys.firstOrNull { it[1] == issuer.dssIdAsString } ?: return
		runCatching { getRevocationToken(certificate, issuer, asked.drop(2)) }
	}

	/** What [source] answers for [certificate], issued by [issuer], asked at [urls] too where it can be. */
	private fun ask(certificate: CertificateToken, issuer: CertificateToken, urls: List<String>): RevocationToken<R>? =
		if (urls.isNotEmpty() && source is RevocationSourceAlternateUrlsSupport) {
			source.getRevocationToken(certificate, issuer, urls)
		} else {
			source.getRevocationToken(certificate, issuer)
		}
}
