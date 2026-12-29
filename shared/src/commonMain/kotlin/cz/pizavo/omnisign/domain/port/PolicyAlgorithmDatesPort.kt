package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.result.OperationResult

/**
 * Platform-agnostic port for reading which algorithms a validation policy lets expire, and when, so that an app can
 * show the dates and let the user set others.
 *
 * On JVM the implementation reads them from the policy DSS validates with. Other platforms leave the port
 * unregistered: the web app does not hold the policy, and only shows the settings of its server.
 */
interface PolicyAlgorithmDatesPort {

	/**
	 * Read the algorithms that the policy of [policyType] accepts until a date after the policy's own update date,
	 * in the order the policy lists them. Those that had expired by then, such as MD5 and SHA-1, are left out, and so
	 * are those that never expire. The dates are the policy's own: nothing the user has set is mixed into them.
	 *
	 * This reads the policy each time, so do not call it on the thread that draws the app.
	 *
	 * @param policyType Which policy to read.
	 * @param customPolicyPath Path of the policy file, read only for [ValidationPolicyType.CUSTOM_FILE].
	 * @return The algorithms, none for a policy without expiration dates, or the
	 *   [cz.pizavo.omnisign.domain.model.error.OperationError] that validation gives for a policy file that is not
	 *   set, cannot be read or holds no validation policy.
	 */
	fun expiringAlgorithms(
		policyType: ValidationPolicyType,
		customPolicyPath: String?,
	): OperationResult<List<ExpiringAlgorithm>>
}
