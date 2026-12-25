package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.enumerations.ExtendedKeyUsage
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import java.util.Date

/**
 * Decides by its certificates whether whoever signed a timestamp may state a time, for a check that has to know
 * before there is a verdict on the timestamp, or that gets none. DSS takes a timestamp for valid then that anyone
 * signed whose certificate has a trusted one above it, and the maker of a document can date such a one at will.
 *
 * It asks what the verdict asks: DSS's policy, that the certificate is marked for timestamping and every one between
 * it and the trusted one belongs to a certificate authority, and the trust policy, that the trusted one is trusted
 * for timestamps (see [isDowngradedByPolicy]) and is an authority itself (see [nonAuthoritiesAmong]). Unlike DSS, it
 * asks for the mark also when the signer is trusted itself, as it is the stricter one where they could differ.
 *
 * @param stored The certificates in the user's trust settings, each with its type.
 * @param trustedByList Whether a trusted list trusts a certificate.
 */
internal class TimestampAuthorityRule(
	stored: List<Pair<CertificateToken, TrustedCertificateType>>,
	private val trustedByList: (CertificateToken) -> Boolean,
) {
	private val anchorTypes = anchorTypesOf(stored)

	private val nonAuthorities = nonAuthoritiesAmong(stored.map { (certificate, _) -> certificate })

	/**
	 * Whether the holder of the first certificate of [chain] may state a time.
	 *
	 * @param chain The certificate that signed the timestamp, and those above it up to the first trusted one.
	 */
	fun mayStateTime(chain: List<CertificateToken>): Boolean {
		val anchor = chain.last()
		val entity = anchor.entityKey.asXmlId()
		val type = anchorTypes[anchor.dssIdAsString] ?: anchorTypes[entity]
		val trustedForTimestamps = trustedByList(anchor) ||
			!isDowngradedByPolicy(type, TrustedCertificateType.TSA) && (chain.size == 1 || entity !in nonAuthorities)
		return trustedForTimestamps && chain.first().isMarkedFor(ExtendedKeyUsage.TIMESTAMPING) &&
			chain.drop(1).dropLast(1).all { it.isMarkedAsAuthority() }
	}
}

/**
 * The [TimestampAuthorityRule] for the timestamps this verifier judges, where [stored] are the certificates in the
 * user's trust settings and the trusted lists are the ones this verifier trusts.
 */
internal fun CertificateVerifier.timestampAuthorityRule(
	stored: List<Pair<CertificateToken, TrustedCertificateType>>,
): TimestampAuthorityRule =
	TimestampAuthorityRule(stored) { isTrustedByListAt(trustedCertSources.sources, it, Date()) }
