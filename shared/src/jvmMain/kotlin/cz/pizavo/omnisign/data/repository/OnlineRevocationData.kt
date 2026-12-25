package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.TrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * What the revocation sources of this verifier give for [certificate], as DSS asks them: first the answer of an
 * OCSP responder, then the revocation list, from the addresses the certificate names and those a trusted list
 * gives for [anchor]. Each is asked only once the sequence gets to it, and left out when it cannot be had.
 *
 * @param issuer The certificate that issued [certificate].
 * @param anchor The trusted certificate that the chain of [certificate] leads to.
 */
internal fun CertificateVerifier.onlineRevocationData(
	certificate: CertificateToken,
	issuer: CertificateToken,
	anchor: CertificateToken,
): Sequence<RevocationToken<*>> {
	val lists = trustedCertSources.sources.filterIsInstance<TrustedCertificateSource>()
	return sequence {
		ocspSource?.ask(certificate, issuer, lists.flatMap { it.getAlternativeOCSPUrls(anchor) })?.let { yield(it) }
		crlSource?.ask(certificate, issuer, lists.flatMap { it.getAlternativeCRLUrls(anchor) })?.let { yield(it) }
	}
}

/** What this source gives for [certificate], asked at [addresses] too where it can be, or `null` without an answer. */
private fun RevocationSource<*>.ask(
	certificate: CertificateToken,
	issuer: CertificateToken,
	addresses: List<String>,
): RevocationToken<*>? = try {
	if (addresses.isNotEmpty() && this is RevocationSourceAlternateUrlsSupport<*>) {
		getRevocationToken(certificate, issuer, addresses)
	} else {
		getRevocationToken(certificate, issuer)
	}
} catch (e: DSSException) {
	logger.debug { "No newer revocation data on the signer of an OCSP answer: ${e.message}" }
	null
}
