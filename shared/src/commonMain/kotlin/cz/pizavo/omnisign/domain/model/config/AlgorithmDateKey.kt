package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm

/**
 * The entry of a validation policy that a key of [AlgorithmConstraintsConfig.expirationDateOverrides] stands for: an
 * algorithm, and the key size from which its date counts.
 *
 * Several spellings stand for one entry, as DSS reads `RSASSA_PSS` as `RSASSA-PSS` and `EC` as `ECDSA`, and as a
 * [HashAlgorithm] may be named by its constant ([AlgorithmConstraintsConfig.withPolicyAlgorithmNames]). Whatever
 * spelling [of] and [parse] are given, the keys they return for one entry are equal.
 *
 * @property algorithm The algorithm, by the name DSS gives it.
 * @property keySize The key size in bits, or `null` for a key that names none.
 */
@ConsistentCopyVisibility
data class AlgorithmDateKey private constructor(val algorithm: String, val keySize: Int?) {

	/** This key as [AlgorithmConstraintsConfig.expirationDateOverrides] writes it: `NAME`, or `NAME:SIZE`. */
	val text: String
		get() = if (keySize == null) algorithm else "$algorithm:$keySize"

	companion object {

		/** The name DSS gives an encryption algorithm, by each other name it reads as the same one. */
		private val ENCRYPTION_ALGORITHM_ALIASES = mapOf(
			"EC" to "ECDSA",
			"ECC" to "ECDSA",
			"PLAIN_ECDSA" to "PLAIN-ECDSA",
			"RSASSA_PSS" to "RSASSA-PSS",
			"EDDSA" to "EdDSA",
			"Ed25519" to "EdDSA",
			"Ed448" to "EdDSA",
		)

		/** The key for [algorithm], given by any of its names, from [keySize] bits, or without a key size. */
		fun of(algorithm: String, keySize: Int?): AlgorithmDateKey = AlgorithmDateKey(
			algorithm = ENCRYPTION_ALGORITHM_ALIASES[algorithm]
				?: HashAlgorithm.entries.firstOrNull { it.name == algorithm }?.dssName
				?: algorithm,
			keySize = keySize,
		)

		/**
		 * The key [text] writes, a key of [AlgorithmConstraintsConfig.expirationDateOverrides], or `null` for one the
		 * validation policy passes over, because what stands behind its colon is not a positive number.
		 */
		fun parse(text: String): AlgorithmDateKey? {
			if (':' !in text) return of(text, keySize = null)
			val keySize = text.substringAfter(':').toIntOrNull()?.takeIf { it > 0 } ?: return null
			return of(text.substringBefore(':'), keySize)
		}
	}
}
