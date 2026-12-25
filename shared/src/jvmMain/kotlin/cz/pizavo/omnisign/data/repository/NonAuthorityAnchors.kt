package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.enumerations.ExtendedKeyUsage
import eu.europa.esig.dss.enumerations.KeyUsageBit
import eu.europa.esig.dss.model.x509.CertificateToken

/**
 * The entity keys of the [trusted] certificates that are no certificate authority, and so vouch for what
 * they signed themselves but for no certificate they issued.
 *
 * DSS stops a chain at its first trusted certificate and checks nothing about that one, not even whether it
 * may issue certificates. It also trusts every certificate that shares the public key and the name, the
 * entity, of a trusted one. An entity therefore counts by the certificates the user trusts and not by the
 * one in the document, which its holder can write anything into, and it is an authority when any of them is.
 */
internal fun nonAuthoritiesAmong(trusted: List<CertificateToken>): Set<String> =
	trusted.groupBy { it.entityKey.asXmlId() }.filterValues { same -> same.none { it.mayIssueCertificates() } }.keys

/**
 * Whether this certificate, which the user trusts, belongs to a certificate authority. One of version 1 or 2
 * has no extension that could say so, so whoever trusts it decides (RFC 5280, 6.1.4 (k)).
 */
internal fun CertificateToken.mayIssueCertificates(): Boolean =
	certificate.version < FIRST_VERSION_WITH_EXTENSIONS || isMarkedAsAuthority()

/**
 * Whether this certificate says that it belongs to a certificate authority: in its basic constraints, and in
 * its key usage, when it has one, which then allows signing certificates.
 */
internal fun CertificateToken.isMarkedAsAuthority(): Boolean =
	isCA && (certificate.keyUsage == null || checkKeyUsage(KeyUsageBit.KEY_CERT_SIGN))

/** Whether this certificate says that its holder may use the key for [usage]; an unreadable extension says nothing. */
internal fun CertificateToken.isMarkedFor(usage: ExtendedKeyUsage): Boolean =
	runCatching { certificate.extendedKeyUsage }.getOrNull().orEmpty().contains(usage.oid)

/**
 * The identifiers of the signatures, the timestamps and the revocation data that are trusted only because
 * one of the [nonAuthorities] issued their signing certificate, or a certificate above it. What a
 * certificate of theirs signed itself is not among them, and neither is what a trusted list vouches for.
 *
 * @param trustedByList Whether a trusted list trusts a certificate at the validation time.
 */
internal fun DiagnosticData.vouchedForByNonAuthority(
	nonAuthorities: Set<String>,
	trustedByList: (CertificateWrapper) -> Boolean,
): Set<String> = (signatures + timestampList + allRevocationData)
	.filter { token ->
		DocumentWork.current()?.step()
		token.signingCertificate?.takeUnless { it.isTrusted }
			?.certificateChain?.firstOrNull { it.isTrusted }
			?.let { anchor -> anchor.entityKey in nonAuthorities && !trustedByList(anchor) } == true
	}
	.map { it.id }.toSet()

/** The version of an X.509 certificate that brought extensions. */
private const val FIRST_VERSION_WITH_EXTENSIONS = 3
