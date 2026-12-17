package cz.pizavo.omnisign.cli.json

import kotlinx.serialization.Serializable

/**
 * JSON-serializable DTO for an encryption (signing key) algorithm of `algorithms encryption list`.
 *
 * @property name The algorithm's name, the value `--encryption-algorithm` takes.
 * @property notes Usage caveats, or `null` when none apply.
 * @property hasFixedHashAlgorithm Whether the algorithm fixes its own hash algorithm, so that
 *   `--hash-algorithm` does not apply to it.
 * @property compatibleHashAlgorithms The names of the hash algorithms it signs with, empty when
 *   [hasFixedHashAlgorithm] is set.
 */
@Serializable
data class JsonEncryptionAlgorithm(
	val name: String,
	val description: String,
	val notes: String? = null,
	val hasFixedHashAlgorithm: Boolean = false,
	val compatibleHashAlgorithms: List<String> = emptyList(),
)
