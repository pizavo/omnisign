package cz.pizavo.omnisign.data.repository

import arrow.core.left
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.result.OperationResult

/**
 * Run [operation], which is all that is done with one document, with its computing time held to [limits] (see
 * [DocumentWork]).
 *
 * When it needs more, the result is what [refusal] makes of the error that ended it, whatever [operation] returned.
 */
internal suspend fun <T> withinWorkLimits(
	limits: DocumentWorkLimits,
	refusal: (DocumentTooCostlyError) -> OperationError,
	operation: suspend () -> OperationResult<T>,
): OperationResult<T> =
	try {
		DocumentWork(limits).during(operation)
	} catch (e: DocumentTooCostlyError) {
		refusal(e).left()
	}
