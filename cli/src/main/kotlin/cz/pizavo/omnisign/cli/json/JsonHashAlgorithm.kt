package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for a hash algorithm of `algorithms hash list`.
 *
 * @property name The algorithm's name, the value `--hash-algorithm` takes.
 * @property notes Usage caveats, or `null` when none apply.
 * @property expirationDate The ISO-8601 date the algorithm expires under the configuration, or
 *   `null` when it has none.
 * @property expirationDateSource Where [expirationDate] comes from, or `null` when there is none.
 * @property expired Whether the algorithm has expired, which it has from the start of
 *   [expirationDate] in UTC on.
 */
@Serializable
data class JsonHashAlgorithm(
	val name: String,
	val description: String,
	val notes: String? = null,
	val expirationDate: String? = null,
	val expirationDateSource: JsonExpirationDateSource? = null,
	val expired: Boolean = false,
)
