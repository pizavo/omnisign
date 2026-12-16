package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for certificate listing output.
 *
 * @property lockedTokens The PIN-protected tokens that the listing could not unlock, whose certificates are therefore
 * missing from [certificates].
 */
@Serializable
data class JsonCertificateList(
	val success: Boolean,
	val certificates: List<JsonAvailableCertificate> = emptyList(),
	val tokenWarnings: List<JsonTokenWarning> = emptyList(),
	val lockedTokens: List<JsonLockedToken> = emptyList(),
	val error: JsonError? = null,
)
