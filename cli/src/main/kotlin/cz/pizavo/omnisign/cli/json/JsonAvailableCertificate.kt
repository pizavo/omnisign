package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for an available certificate from a token.
 */
@Serializable
data class JsonAvailableCertificate(
	val alias: String,
	val subjectDN: String,
	val issuerDN: String,
	val validFrom: String,
	val validTo: String,
	val tokenType: String,
	val keyUsages: List<String> = emptyList(),
	val isQualified: Boolean? = null,
	val isQscd: Boolean? = null,
)
