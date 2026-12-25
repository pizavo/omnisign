package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.model.x509.revocation.Revocation
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken

/**
 * Keeps what the sources of revocation data of [verifier] answer from now on, to tell whether an authority has said
 * all it has to say of a certificate ([isAnswered]).
 *
 * A signature that no revocation data counts for is given up for good only then. A source that did not answer today
 * may have what counts tomorrow, although another one has answered: an OCSP responder may go on vouching for the
 * certificates that have expired where the revocation list no longer names them.
 *
 * @param verifier The verifier of one operation, which gets each source again as one that is asked once.
 */
internal class RevocationInquiry(private val verifier: CertificateVerifier) {

	private val ocsp = verifier.ocspSource?.let { RememberingRevocationSource(it) }?.also { verifier.ocspSource = it }
	private val crl = verifier.crlSource?.let { RememberingRevocationSource(it) }?.also { verifier.crlSource = it }

	/**
	 * Whether every source that [certificate] names, or that a trusted list names for it, has answered with genuine
	 * data, and there is at least one. An answer that nobody may give, or that cannot be verified, is none.
	 */
	fun isAnswered(certificate: CertificateWrapper): Boolean {
		val byOcsp = ocsp?.answersFor(certificate.id).orEmpty()
		val byCrl = crl?.answersFor(certificate.id).orEmpty()
		return (byOcsp + byCrl).any { (_, answer) -> answer != null } &&
			isComplete(byOcsp, certificate.ocspAccessUrls.orEmpty()) &&
			isComplete(byCrl, certificate.crlDistributionPoints.orEmpty())
	}

	/**
	 * Whether each of [answers], which one source gave, is genuine data, and none is missing: a source without an
	 * answer had no address to ask, neither one of the [named] ones in the certificate nor another.
	 */
	private fun isComplete(answers: List<Pair<List<String>, RevocationToken<out Revocation>?>>, named: List<String>) =
		(answers.isNotEmpty() || named.isEmpty()) && answers.all { (others, answer) ->
			if (answer == null) (named + others).isEmpty() else isGenuine(answer)
		}

	/** Whether the verifier found [answer] to be genuine, which only one of this app's own can tell. */
	private fun isGenuine(answer: RevocationToken<*>): Boolean =
		(verifier.revocationDataVerifier as? WorkCheckingRevocationDataVerifier)?.isGenuine(answer) == true
}
