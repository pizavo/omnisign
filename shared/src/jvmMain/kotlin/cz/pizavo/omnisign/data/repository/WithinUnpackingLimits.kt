package cz.pizavo.omnisign.data.repository

import arrow.core.left
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import eu.europa.esig.dss.model.InMemoryDocument

/**
 * Run [operation] on a document of [size] bytes with the memory it takes up held to [UnpackingLimits.forDocument].
 *
 * When it goes over them, the result is [refusal], whatever [operation] returned: DSS goes on without a stream it
 * cannot read, so a signature would otherwise be judged without a part of the document, such as the certificates and
 * the revocation data in it.
 *
 * @param openedDirectly The document, if [operation] opens it with PDFBox before DSS does, which has its objects
 *   counted. They are counted here then, before [operation], and [refusal] is also the result when that fails, as
 *   for objects nested too deep to be read.
 * @throws DocumentTooCostlyError when counting them takes more computing time than [withinWorkLimits] allows.
 */
internal suspend fun <T> withinUnpackingLimits(
	size: Long,
	refusal: OperationError,
	openedDirectly: ByteArray? = null,
	operation: suspend () -> OperationResult<T>,
): OperationResult<T> {
	val budget = UnpackingBudget(UnpackingLimits.forDocument(size))
	val result = budget.during {
		if (openedDirectly == null || budget.allows(openedDirectly)) operation() else refusal.left()
	}
	return if (budget.exceeded) refusal.left() else result
}

/** Whether the objects of [document] could be counted and take no more than they may. */
private fun UnpackingBudget.allows(document: ByteArray): Boolean =
	runCatching { countObjects(InMemoryDocument(document)) }
		.onFailure { if (it is DocumentTooCostlyError) throw it }
		.isSuccess
