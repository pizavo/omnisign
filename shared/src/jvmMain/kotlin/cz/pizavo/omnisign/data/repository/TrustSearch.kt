package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.CertificateExtensionsUtils
import eu.europa.esig.dss.spi.x509.CertificateSource
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource

/**
 * Finds out whether the certificate of a timestamp server leads to a trusted one.
 *
 * DSS goes up a chain by one issuer for each certificate, and picks any of them when several certificates hold the key
 * of the issuer, as those of a cross-certified authority do. This goes up by all of them, so that a verdict that
 * nothing trusted stands above a certificate holds whichever ones DSS picks.
 *
 * The issuers come from where DSS takes them: from the document, from the trusted certificates and, for a certificate
 * whose issuer neither holds, from the addresses that it names.
 *
 * @property anchors The trusted certificates.
 * @property downloads Gives the certificates at the addresses that one names for its issuer. It is not the source of
 *   the verifier that the document is extended with, as whoever made the document could have the search use up what
 *   that one may download ([DssServiceFactory.buildSearchAiaSource]).
 * @param held The certificates of the document.
 */
internal class TrustSearch(
	private val anchors: ListCertificateSource,
	private val downloads: AIASource,
	held: List<CertificateSource>,
) {

	private val known = ListCertificateSource(held).apply { addAll(anchors) }
	private val findings = mutableMapOf<CertificateToken, Finding>()

	/** What is known of the certificates that stand above one. */
	sealed interface Finding {

		/** One of them is trusted, or the certificate itself is. */
		data object Trusted : Finding

		/**
		 * None of them is trusted.
		 *
		 * @property chain The certificate itself, followed by all of them.
		 */
		data class Untrusted(val chain: List<CertificateToken>) : Finding

		/**
		 * Nobody can tell yet: an issuer is missing, and the address that the certificate below it names gave none. Or
		 * nothing at all is trusted, as such a configuration says nothing of anybody.
		 */
		data object Open : Finding
	}

	/**
	 * What is known of the certificates above [server]. The first answer stands, whatever is downloaded for another
	 * certificate later.
	 */
	fun above(server: CertificateToken): Finding = findings.getOrPut(server) { search(server) }

	/**
	 * Go up from [server], and once more after each download that gave something, until no issuer is left to ask for.
	 * A trusted certificate settles it, whatever else is missing.
	 */
	private fun search(server: CertificateToken): Finding {
		if (anchors.numberOfCertificates == 0) return Finding.Open
		val asked = mutableSetOf<CertificateToken>()
		while (true) {
			val chain = chainAbove(server)
			if (chain.keys.any(anchors::isTrusted)) return Finding.Trusted
			val incomplete = chain.filterValues { it.isEmpty() }.keys.filter(::namesIssuer)
			val answer = incomplete.firstNotNullOfOrNull { if (asked.add(it)) download(it) else null }
				?: return if (incomplete.isEmpty()) Finding.Untrusted(chain.keys.toList()) else Finding.Open
			known.add(answer)
		}
	}

	/** [server] and all certificates known to stand above it, the nearest ones first, each with its known issuers. */
	private fun chainAbove(server: CertificateToken): Map<CertificateToken, List<CertificateToken>> {
		val chain = linkedMapOf<CertificateToken, List<CertificateToken>>()
		val pending = ArrayDeque(listOf(server))
		while (pending.isNotEmpty()) {
			val next = pending.removeFirst()
			if (next !in chain) chain[next] = issuersOf(next).also(pending::addAll)
		}
		return chain
	}

	/** The certificates that issued [certificate], of all that are known by now, or none when it issued itself. */
	private fun issuersOf(certificate: CertificateToken): List<CertificateToken> {
		DocumentWork.current()?.check()
		if (certificate.isSelfSigned) return emptyList()
		return known.getBySubject(X500PrincipalHelper(certificate.issuerX500Principal)).filter(certificate::isSignedBy)
	}

	/** Whether [certificate] names an address for an issuer that it has. */
	private fun namesIssuer(certificate: CertificateToken): Boolean =
		!certificate.isSelfSigned && CertificateExtensionsUtils.getCAIssuersAccessUrls(certificate).isNotEmpty()

	/**
	 * The certificates at the addresses that [certificate] names, or `null` when there are none. All of them count from
	 * then on, as for DSS: an authority may publish its whole chain at one address.
	 */
	private fun download(certificate: CertificateToken): CertificateSource? =
		downloads.getCertificatesByAIA(certificate).orEmpty().takeIf { it.isNotEmpty() }
			?.let { answer -> CommonCertificateSource().apply { answer.forEach { addCertificate(it) } } }
}
