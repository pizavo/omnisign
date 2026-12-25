package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.enumerations.ExtendedKeyUsage
import eu.europa.esig.dss.model.x509.CertificateToken
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * What [OcspResponderRule] decides, worked out without regard to the cost: the way up from a certificate
 * checks it against every authority that has its issuer's name. [OcspResponderRuleCostTest] compares both.
 *
 * @param stored The certificates in the user's trust settings, each with its type.
 * @param listed The certificates that a trusted list names.
 * @param known Every certificate that is at hand, the trusted ones among them.
 */
internal class PlainOcspResponderRule(
	stored: List<Pair<CertificateToken, TrustedCertificateType>>,
	private val listed: List<CertificateToken>,
	private val known: List<CertificateToken>,
) {
	private val trustedByUser = stored.map { (certificate, _) -> certificate }

	private val trustedByUserForSigners = stored.filter { (_, type) -> type != TrustedCertificateType.TSA }
		.map { (certificate, _) -> certificate }

	private val trustedForSigners = listed + trustedByUserForSigners

	private val nonAuthorities = nonAuthoritiesAmong(trustedByUser)

	/** Whether [signer] may answer for [certificate] in an answer that was [made] then. */
	fun mayAnswer(signer: CertificateToken, certificate: CertificateToken, made: Date): Boolean =
		!signer.isSameAs(certificate) &&
			(answersByItself(signer, certificate) || authoritiesBehind(signer, certificate, made).isNotEmpty())

	/** The certificates of a renewed key by which alone [signer] may answer for [certificate]. */
	fun renewedKeysBehind(
		signer: CertificateToken,
		certificate: CertificateToken,
		made: Date,
	): Set<CertificateToken> {
		val authorities = authoritiesBehind(signer, certificate, made).toSet()
		val isShared = authorities.any { it.isIn(listed + trustedByUser) || it.issued(certificate) }
		return if (isShared || answersByItself(signer, certificate)) emptySet() else authorities
	}

	/** Whether [signer] may answer for [certificate] because it is trusted for that, or is the issuer. */
	private fun answersByItself(signer: CertificateToken, certificate: CertificateToken): Boolean =
		signer.isIn(listed + trustedByUserForSigners.filter { it.isMarkedForOcsp() }) || signer.issued(certificate)

	/** The authorities that [signer] is, or is a responder of, whose responders may answer for [certificate]. */
	private fun authoritiesBehind(
		signer: CertificateToken,
		certificate: CertificateToken,
		made: Date,
	): List<CertificateToken> {
		val issuers = authoritiesNamed(certificate.issuerX500Principal, certificate).filter { it.issued(certificate) }
		val trusted = trustedAbove(certificate)
		val forSigners = trusted.filter { it.isIn(trustedForSigners) }
		val appointing = issuers + forSigners.ifEmpty { trusted }
		val renewed = appointing.flatMap { authoritiesNamed(it.subject.principal, certificate) }.filter { other ->
			other.isIn(trustedForSigners) || forSigners.isEmpty() && other.isIn(trustedByUser) ||
				other.notAfter >= made && appointing.any { it.issued(other) }
		}
		val hasIssuersName = signer.subject.principal == certificate.issuerX500Principal
		return (appointing + renewed).filter {
			signer.isMarkedForOcsp() && it.issued(signer) || hasIssuersName && it.isSameAs(signer)
		}
	}

	/** One certificate of each trusted authority above [certificate]. */
	private fun trustedAbove(certificate: CertificateToken): List<CertificateToken> {
		val trusted = mutableListOf<CertificateToken>()
		val passed = mutableListOf<CertificateToken>()
		val pending = ArrayDeque(listOf(certificate))
		while (pending.isNotEmpty()) {
			val below = pending.removeFirst()
			val above = authoritiesNamed(below.issuerX500Principal, certificate)
				.filter { it.issued(below) && !it.isIn(passed) }
			passed += above
			val originals = (trustedByUser + listed).filter { it.isIn(above) }
			trusted += originals
			pending += originals.ifEmpty { above }
		}
		return trusted
	}

	/** The known certificates of authorities called [name], other than the holder of [certificate]. */
	private fun authoritiesNamed(name: X500Principal, certificate: CertificateToken): List<CertificateToken> =
		known.filter { it.subject.principal == name && !it.isSameAs(certificate) && isAuthority(it) }

	/** Whether [other] is the certificate of an authority. */
	private fun isAuthority(other: CertificateToken): Boolean = when {
		other.isIn(listed) -> true
		other.isIn(trustedByUser) -> other.entityKey.asXmlId() !in nonAuthorities
		else -> other.isMarkedAsAuthority()
	}

	/** Whether this certificate's key signed [other], which names this certificate as its issuer. */
	private fun CertificateToken.issued(other: CertificateToken): Boolean =
		other.issuerX500Principal == subject.principal && other.isSignedBy(this)

	/** Whether this certificate and [other] are for the same name and key. */
	private fun CertificateToken.isSameAs(other: CertificateToken): Boolean = entityKey == other.entityKey

	/** Whether one of [others] is for the name and the key of this certificate. */
	private fun CertificateToken.isIn(others: List<CertificateToken>): Boolean = others.any { isSameAs(it) }

	/** Whether this certificate says that its holder may sign OCSP answers. */
	private fun CertificateToken.isMarkedForOcsp(): Boolean =
		certificate.extendedKeyUsage.orEmpty().contains(ExtendedKeyUsage.OCSP_SIGNING.oid)
}
