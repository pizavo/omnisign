package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.detailedreport.jaxb.XmlXCV
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CertificateSource
import java.util.Date

/**
 * Decide whether a validated component (signature or timestamp) is distrusted by the per-reference
 * trust policy.
 *
 * A component is downgraded when the trust anchor DSS validated its chain against is managed by the
 * trust store and typed for the other role: [anchorType] is set, and it grants neither
 * [requiredRole] nor [TrustedCertificateType.ANY]. When [anchorType] is `null`, trust came from a
 * trusted list or an anchor the store does not manage, and it is never downgraded.
 *
 * @param anchorType The per-reference type of the store-managed anchor DSS validated the
 *   component's chain against, as [managedAnchorType] finds it, or `null` when the store does not
 *   decide the trust.
 * @param requiredRole The role the component needs - [TrustedCertificateType.CA] for a signature,
 *   [TrustedCertificateType.TSA] for a timestamp.
 * @return True when the component should be marked policy-untrusted.
 */
internal fun isDowngradedByPolicy(
	anchorType: TrustedCertificateType?,
	requiredRole: TrustedCertificateType,
): Boolean = anchorType != null && anchorType != requiredRole && anchorType != TrustedCertificateType.ANY

/**
 * The per-reference type of each of the [trusted] certificates, by its DSS identifier, and by the entity key
 * of its public key and name. DSS trusts every certificate that shares these two with a trusted one, such
 * as a renewed or a cross-signed certificate of the same authority, so one the store does not hold takes
 * the type of the one it does hold. When it holds several of different types, that one is trusted for all.
 */
internal fun anchorTypesOf(
	trusted: List<Pair<CertificateToken, TrustedCertificateType>>,
): Map<String, TrustedCertificateType> {
	val byEntity = trusted.groupBy({ (certificate, _) -> certificate.entityKey.asXmlId() }, { (_, type) -> type })
		.mapValues { (_, types) -> types.distinct().singleOrNull() ?: TrustedCertificateType.ANY }
	return byEntity + trusted.associate { (certificate, type) -> certificate.dssIdAsString to type }
}

/**
 * The per-reference type of the store-managed trust anchor DSS validated the chain of
 * [signingCertificate] against: the last trusted certificate that [xcv], DSS's X.509 certificate
 * validation of the component, checked.
 *
 * DSS checks the certificates of a chain in turn, signing certificate first, and stops at the first
 * trusted one it can take for an anchor: one it still trusts at the validation time, unless the
 * policy lets an ended trust count, or else the topmost trusted certificate. A trusted certificate
 * it passed over, such as a CA a trusted list stopped trusting before the validation time, is
 * therefore not the anchor, and neither are the trusted certificates above the anchor, which DSS
 * lists up to the self-signed root.
 *
 * A trust ends only where a source records trust periods. The trust store records none, and DSS's
 * trusted-list job records them only for a list that sets a trust-anchor validity predicate, which
 * OmniSign's lists do not, so today the anchor is always the first trusted certificate in [chain].
 * Reading it from [xcv] keeps to DSS's choice should a list record trust periods, whatever the
 * policy says of ended trust.
 *
 * `null` when DSS reached no anchor, when the store does not manage the anchor, and when a trusted
 * list trusts the anchor at the validation time too, since trust a trusted list gives is never
 * downgraded.
 *
 * @param signingCertificate The certificate that signed the component, whose own chain is the one DSS
 *   checks, or `null` when DSS found none.
 * @param xcv DSS's X.509 certificate validation of the component, from its basic building blocks in
 *   the detailed report, or `null` when DSS ran none.
 * @param anchorTypes The per-reference trust type of each store-managed anchor, as [anchorTypesOf] finds it.
 * @param trustedByList Whether a trusted list trusts a certificate at the validation time, as
 *   [isTrustedByListAt] decides it.
 * @return The anchor's type, or `null` when the store does not decide the component's trust.
 */
internal fun managedAnchorType(
	signingCertificate: CertificateWrapper?,
	xcv: XmlXCV?,
	anchorTypes: Map<String, TrustedCertificateType>,
	trustedByList: (CertificateWrapper) -> Boolean,
): TrustedCertificateType? {
	val anchorId = xcv?.subXCV?.lastOrNull { it.isTrustAnchor == true }?.id ?: return null
	val chain = signingCertificate?.let { listOf(it) + it.certificateChain }.orEmpty()
	val anchor = chain.firstOrNull { it.id == anchorId } ?: return null
	return storedTypeOf(anchor, anchorTypes, trustedByList)
}

/**
 * The identifiers of the timestamps in this data whose authority the trust store does not trust for
 * timestamping, before DSS has judged them. The result that [managedAnchorType] reads the anchor from does
 * not exist yet then, so the anchor is the first trusted certificate of the chain.
 *
 * @param anchorTypes The per-reference trust type of each store-managed anchor, as [anchorTypesOf] finds it.
 * @param trustedByList Whether a trusted list trusts a certificate at the validation time.
 */
internal fun DiagnosticData.timestampsDowngradedByPolicy(
	anchorTypes: Map<String, TrustedCertificateType>,
	trustedByList: (CertificateWrapper) -> Boolean,
): Set<String> = timestampList
	.filter { timestamp ->
		val chain = timestamp.signingCertificate?.let { listOf(it) + it.certificateChain }.orEmpty()
		val type = chain.firstOrNull { it.isTrusted }?.let { storedTypeOf(it, anchorTypes, trustedByList) }
		isDowngradedByPolicy(type, TrustedCertificateType.TSA)
	}
	.map { it.id }.toSet()

/**
 * The type of the [anchor] in [anchorTypes], or `null` when the trust store does not decide its trust: when
 * it does not manage the anchor, or a trusted list trusts it as well.
 */
private fun storedTypeOf(
	anchor: CertificateWrapper,
	anchorTypes: Map<String, TrustedCertificateType>,
	trustedByList: (CertificateWrapper) -> Boolean,
): TrustedCertificateType? =
	(anchorTypes[anchor.id] ?: anchorTypes[anchor.entityKey])?.takeUnless { trustedByList(anchor) }

/**
 * Whether one of [sources] that is a trusted list trusts [certificate] at [time]. A trusted list
 * that sets a trust-anchor validity predicate trusts a certificate for the periods in which its
 * trust service had a status the predicate accepts, such as granted, so such a list naming a
 * certificate whose service it withdrew before [time] does not count. A list without one, as
 * OmniSign's lists are, trusts every certificate it names for good. Sources other than trusted
 * lists, the trust store among them, never count.
 *
 * @param sources The trusted certificate sources the validation ran with.
 * @param certificate The certificate to look up.
 * @param time The validation time.
 * @return True when a trusted list trusts [certificate] at [time].
 */
internal fun isTrustedByListAt(sources: List<CertificateSource>, certificate: CertificateToken, time: Date): Boolean =
	sources.any { it.certificateSourceType == CertificateSourceType.TRUSTED_LIST && it.isTrustedAtTime(certificate, time) }
