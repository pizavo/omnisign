package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a custom trusted list of `config tl list`.
 *
 * @property source The URL the list is read from, a `file:` URL for a local file.
 * @property signingCertPath The path of the certificate the list's signature must verify against,
 *   or `null` when its signature is not verified.
 */
@Serializable
data class JsonTrustedList(
	val name: String,
	val source: String,
	val signingCertPath: String? = null,
)
