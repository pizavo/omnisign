package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.value.commonNameOf
import cz.pizavo.omnisign.domain.model.value.earlierCommonNameOf
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TokenInfo
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.X509Certificate

/**
 * Radix for rendering a certificate serial number in the deterministic alias.
 */
private const val RADIX_HEX = 16

/**
 * The hexadecimal digits of a certificate's SHA-256 fingerprint that its alias shows.
 */
private const val FINGERPRINT_DIGITS = 8

/**
 * Deterministic certificate alias: `<CN>-<serialHex>@<tokenInfo.id>`.
 *
 * `<CN>` is the subject's common name as [commonNameOf] reads it from the RFC 2253 form of the
 * subject, the form [cz.pizavo.omnisign.domain.service.CertificateEntry.subjectDN] holds too: the
 * name as the certificate holds it, its escapes read (`ACME, s.r.o.`, not `ACME\, s.r.o.`), or
 * `certificate` when the subject has no common name, or only a blank one.
 *
 * The leading `<CN>-<serialHex>` is derived purely from the certificate; the trailing
 * `@<tokenInfo.id>` records *which source* the certificate was read from.  [TokenInfo.id]
 * is stable for a given source — `pkcs11-<tokenSerial>` for a hardware token (the physical
 * token serial, never the transient slot), `windows-my` / `macos-keychain` for the OS stores,
 * `keystore-<file name>` for a PKCS#12 file — so the same physical certificate yields the
 * same alias whether it is enumerated by the no-login probe, the logged-in keystore, or the
 * signing token.
 *
 * Two certificates of one source can share this alias, as a serial number is unique only among
 * the certificates of one issuer.  [CertificateAliases] tells them apart, and is what both
 * [DssTokenService] (which builds [cz.pizavo.omnisign.domain.service.CertificateEntry]s) and
 * [cz.pizavo.omnisign.data.repository.selectSigningKeyByAlias] (which resolves the chosen alias
 * back to a signing key on a single keystore enumeration) use, so listing and signing always
 * agree on the alias of a given certificate.
 *
 * @param cert Certificate to derive the alias from.
 * @param tokenInfo Source the certificate was read from; contributes the stable `@<id>` suffix.
 * @return The deterministic alias for [cert] on [tokenInfo].
 */
internal fun pkcs11CertAlias(cert: X509Certificate, tokenInfo: TokenInfo): String =
	aliasOf(commonNameOf(cert.subjectX500Principal.name), cert.serialNumber, tokenInfo)

/**
 * The alias of [cert] on [tokenInfo] that tells it from another certificate with the same [pkcs11CertAlias]:
 * `<CN>-<serialHex>.<fingerprint>@<tokenInfo.id>`, where the fingerprint is the first eight digits of the SHA-256
 * fingerprint of the certificate.
 *
 * A serial number in hexadecimal digits holds no dot, so no certificate has such an alias for its [pkcs11CertAlias].
 */
internal fun fingerprintedPkcs11CertAlias(cert: X509Certificate, tokenInfo: TokenInfo): String = aliasOf(
	commonNameOf(cert.subjectX500Principal.name),
	cert.serialNumber,
	tokenInfo,
	".${fingerprintOf(cert).take(FINGERPRINT_DIGITS)}",
)

/**
 * The [fingerprintedPkcs11CertAlias] of [cert] on [tokenInfo] with all digits of the fingerprint, for the case that
 * another certificate of the token shares the first ones, which takes somebody who made both for it.
 */
internal fun wholeFingerprintPkcs11CertAlias(cert: X509Certificate, tokenInfo: TokenInfo): String =
	aliasOf(commonNameOf(cert.subjectX500Principal.name), cert.serialNumber, tokenInfo, ".${fingerprintOf(cert)}")

/**
 * The [fingerprintedPkcs11CertAlias] of the certificate this lists, or the alias it is listed under when its
 * fingerprint is unknown.
 */
internal fun CertificateEntry.fingerprintedAlias(): String = fingerprint?.let {
	aliasOf(commonNameOf(subjectDN), serialNumber.toBigInteger(), tokenInfo, ".${it.take(FINGERPRINT_DIGITS)}")
} ?: alias

/** The SHA-256 fingerprint of [cert], in lower-case hexadecimal digits. */
internal fun fingerprintOf(cert: X509Certificate): String =
	MessageDigest.getInstance("SHA-256").digest(cert.encoded).toHexString()

/**
 * The [pkcs11CertAlias] that earlier versions gave [cert] on [tokenInfo], which users may have saved: one made of the
 * common name as [earlierCommonNameOf] reads it. It differs only where that name is blank or stands in the `#hex` form.
 */
internal fun earlierPkcs11CertAlias(cert: X509Certificate, tokenInfo: TokenInfo): String =
	aliasOf(earlierCommonNameOf(cert.subjectX500Principal.name), cert.serialNumber, tokenInfo)

/**
 * The alias of the certificate with [serialNumber] on [tokenInfo] with the common name [commonName], or
 * `certificate` in its place, and with [distinction] after the serial number.
 */
private fun aliasOf(
	commonName: String?,
	serialNumber: BigInteger,
	tokenInfo: TokenInfo,
	distinction: String = "",
): String = "${commonName ?: "certificate"}-${serialNumber.toString(RADIX_HEX)}$distinction@${tokenInfo.id}"
