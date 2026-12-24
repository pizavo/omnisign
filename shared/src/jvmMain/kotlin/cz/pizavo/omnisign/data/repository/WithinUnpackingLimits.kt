package cz.pizavo.omnisign.data.repository

import arrow.core.left
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.result.OperationResult

/**
 * Run [operation] on a document of [size] bytes with the data its streams unpack to held to
 * [UnpackingLimits.forDocument].
 *
 * When a stream goes over them, the result is [refusal], whatever [operation] returned: DSS goes on without a stream
 * it cannot read, so a signature would otherwise be judged without a part of the document, such as the certificates
 * and the revocation data in it.
 */
internal suspend fun <T> withinUnpackingLimits(
	size: Long,
	refusal: OperationError,
	operation: suspend () -> OperationResult<T>,
): OperationResult<T> {
	val budget = UnpackingBudget(UnpackingLimits.forDocument(size))
	val result = budget.during(operation)
	return if (budget.exceeded) refusal.left() else result
}
