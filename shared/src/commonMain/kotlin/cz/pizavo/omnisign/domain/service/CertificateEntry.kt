package cz.pizavo.omnisign.domain.service

import kotlin.time.Instant

/**
 * Certificate entry from a token.
 *
 * @property alias Certificate alias identifier, which no other certificate listed with this one has.
 * @property subjectDN Distinguished name of the certificate subject, as RFC 2253 writes it
 *   (`X500Principal.getName()`), the form [alias] takes its common name from.
 * @property issuerDN Distinguished name of the certificate issuer, in the same form.
 * @property serialNumber Certificate serial number.
 * @property validFrom Start of the certificate validity period.
 * @property validTo End of the certificate validity period.
 * @property keyUsages List of key usage extension values.
 * @property tokenInfo Token from which this certificate was loaded.
 * @property isQualified Whether the certificate contains the QcCompliance statement
 *   (`id-etsi-qcs-QcCompliance`, OID `0.4.0.1862.1.1`), indicating it is a qualified
 *   certificate under eIDAS.  `null` when the QCStatements extension is absent or unreadable.
 * @property isQscd Whether the certificate contains the QcSSCD statement
 *   (`id-etsi-qcs-QcSSCD`, OID `0.4.0.1862.1.4`), indicating the private key is protected
 *   by a Qualified Signature/Seal Creation Device.  `null` when the QCStatements extension
 *   is absent or unreadable.
 * @property pkcs11SlotId For a PKCS#11 certificate, the slot the certificate object was
 *   discovered in.  A card may present more than one token-present slot (dual-interface
 *   readers, p11-kit-proxy aggregation, multiple on-card applications); because the
 *   certificate and its private key are co-located in the same slot, signing pins the
 *   token to this slot to reach the matching key rather than guessing from discovery order.
 *   `null` for non-PKCS#11 sources or when the slot is unknown.
 * @property keyAlgorithm Name of the algorithm of the certificate's key, such as `RSA` or `EC`, or
 *   `null` when it is unknown.
 * @property keySize Size of the certificate's key in bits, or `null` when it is unknown.
 * @property otherAliases Further aliases that name this certificate and no other one listed with it,
 *   such as one an earlier version listed it under.
 * @property sharedAliases Aliases that name this certificate and another one listed with it, so that
 *   neither can be chosen by them.
 * @property fingerprint The SHA-256 fingerprint of the certificate in lower-case hexadecimal digits, which tells
 *   it from any other one, or `null` when it is unknown.
 */
data class CertificateEntry(
    val alias: String,
    val subjectDN: String,
    val issuerDN: String,
    val serialNumber: String,
    val validFrom: Instant,
    val validTo: Instant,
    val keyUsages: List<String>,
    val tokenInfo: TokenInfo,
    val isQualified: Boolean? = null,
    val isQscd: Boolean? = null,
    val pkcs11SlotId: Long? = null,
    val keyAlgorithm: String? = null,
    val keySize: Int? = null,
    val otherAliases: Set<String> = emptySet(),
    val sharedAliases: Set<String> = emptySet(),
    val fingerprint: String? = null,
)
