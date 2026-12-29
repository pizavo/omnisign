package cz.pizavo.omnisign.ades.policy

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.repository.loggedDetailsOf
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort

/**
 * JVM adapter that reads the expiration dates from the validation policy [AdESPolicy] loads: the default one, or the
 * user's file, found as validation finds it ([validationPolicyFile]).
 *
 * A policy that cannot be loaded is returned as the error that validation returns for it ([policyLoadError]), and so
 * is a JVM [Error] (see [loggedDetailsOf]), so that calling code never needs to handle an exception.
 *
 * @param adesPolicy Loads the policy and reads its dates.
 */
class DssPolicyAlgorithmDatesAdapter(
	private val adesPolicy: AdESPolicy = AdESPolicy(),
) : PolicyAlgorithmDatesPort {

	/** @inheritDoc */
	override fun expiringAlgorithms(
		policyType: ValidationPolicyType,
		customPolicyPath: String?,
	): OperationResult<List<ExpiringAlgorithm>> {
		val policyPath = customPolicyPath.orEmpty().takeIf { policyType == ValidationPolicyType.CUSTOM_FILE }
		val policyFile = policyPath?.let { path -> validationPolicyFile(path).getOrElse { return it.left() } }
		return try {
			adesPolicy.expiringAlgorithms(policyFile).right()
		} catch (e: Exception) {
			policyLoadError(policyPath, e).left()
		} catch (e: Error) {
			ValidationError.validationFailed(loggedDetailsOf(e), e).left()
		}
	}
}
