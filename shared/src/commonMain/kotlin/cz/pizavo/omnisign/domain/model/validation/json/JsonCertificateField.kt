package cz.pizavo.omnisign.domain.model.validation.json

import kotlinx.serialization.Serializable

/**
 * Serializable DTO for a single parsed certificate field.
 *
 * @property label Field name, or the dotted OID when the field is non-standard.
 * @property value Rendered field value; may span multiple lines.
 */
@Serializable
data class JsonCertificateField(
    val label: String,
    val value: String,
)
