package cz.pizavo.omnisign.domain.service

import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel

/**
 * Outcome of an algorithm expiration check for a signing operation.
 */
enum class AlgorithmStatus {
	/** The algorithm is within its validity period. */
	VALID,

	/**
	 * The algorithm's expiration date has come but the effective severity is not
	 * [AlgorithmConstraintLevel.FAIL].  Signing may proceed; a warning should be shown.
	 */
	EXPIRED_WARN,

	/**
	 * The algorithm's expiration date has come and the effective severity is
	 * [AlgorithmConstraintLevel.FAIL].  Signing must be blocked.
	 */
	EXPIRED_FAIL,
}
