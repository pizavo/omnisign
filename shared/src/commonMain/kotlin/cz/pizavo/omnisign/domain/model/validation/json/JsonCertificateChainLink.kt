package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for one certificate in a chain — its display identity, trust sources, and full
 * parsed detail. Mirrors [cz.pizavo.omnisign.domain.model.signature.CertificateChainLink] minus the
 * raw DER bytes, which the report does not surface.
 *
 * @property commonName Subject common name, or `null` when the subject carries none.
 * @property subjectDN Full subject distinguished name.
 * @property selfSigned Whether subject and issuer match (a self-issued root).
 * @property trustedVia Trust sources vouching for this certificate under the validation environment;
 *   empty when it is not trusted there.
 * @property details Complete parsed dump grouped into titled sections.
 */
@Serializable
data class JsonCertificateChainLink(
    val commonName: String?,
    val subjectDN: String,
    val selfSigned: Boolean,
    val trustedVia: List<JsonTrustSource>,
    val details: List<JsonCertificateDetailSection>,
)
