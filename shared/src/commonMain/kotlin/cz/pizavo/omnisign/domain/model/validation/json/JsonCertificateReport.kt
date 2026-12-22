package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for certificate information.
 *
 * @property subjectDN Certificate subject distinguished name.
 * @property issuerDN Certificate issuer distinguished name.
 * @property serialNumber Certificate serial number (hex).
 * @property validFrom ISO-8601 start of validity, or `null` when it is unknown.
 * @property validTo ISO-8601 end of validity, or `null` when it is unknown.
 * @property keyUsages Key usage extension values.
 * @property isQualified Whether the certificate is qualified under eIDAS.
 * @property publicKeyAlgorithm Public key algorithm name.
 * @property sha256Fingerprint Colon-separated hex SHA-256 fingerprint.
 * @property chain The certificate's full chain (leaf-first), each entry parsed into titled detail
 *   sections; empty when the chain was not available.
 */
@Serializable
data class JsonCertificateReport(
    val subjectDN: String,
    val issuerDN: String,
    val serialNumber: String,
    val validFrom: String?,
    val validTo: String?,
    val keyUsages: List<String>,
    val isQualified: Boolean,
    val publicKeyAlgorithm: String?,
    val sha256Fingerprint: String?,
    val chain: List<JsonCertificateChainLink>,
)
