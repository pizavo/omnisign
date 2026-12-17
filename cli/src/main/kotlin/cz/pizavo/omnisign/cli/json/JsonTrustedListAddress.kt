package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for the address of a scheme operator or a trust service provider of
 * `config tl build show`.
 *
 * @property missingFields The keys of the parts ETSI TS 119612 requires that the address leaves
 *   blank, in the order of this class, so that the draft does not compile until they are filled in.
 */
@Serializable
data class JsonTrustedListAddress(
	val streetAddress: String,
	val postalCode: String? = null,
	val locality: String,
	val stateOrProvince: String? = null,
	val countryName: String,
	val electronicAddress: String,
	val missingFields: List<String> = emptyList(),
)
