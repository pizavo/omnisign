package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for a titled group of certificate fields within a [JsonCertificateChainLink].
 *
 * @property title Section heading (e.g. "Subject", "Validity", "Extensions").
 * @property fields Ordered fields in the section.
 */
@Serializable
data class JsonCertificateDetailSection(
    val title: String,
    val fields: List<JsonCertificateField>,
)
