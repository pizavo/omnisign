package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a trust service of a provider of `config tl build show`.
 *
 * @property typeIdentifier The ETSI service type URI.
 * @property status The ETSI service status URI.
 * @property certificatePath The path of the certificate that is the service's digital identity.
 */
@Serializable
data class JsonTrustService(
	val name: String,
	val typeIdentifier: String,
	val status: String,
	val certificatePath: String,
)
