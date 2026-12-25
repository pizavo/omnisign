package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [withinWorkLimits] gives an operation its [DocumentWork], and makes an error of its family of the one
 * that ends it.
 */
class WithinWorkLimitsTest : FunSpec({

	/** What [operation] ends with when it may take [maxTime]. */
	suspend fun result(maxTime: Duration, operation: suspend () -> OperationResult<String>) = withinWorkLimits(
		DocumentWorkLimits(maxTime),
		{ ValidationError.documentTooCostly(details = it.message, cause = it) },
		operation,
	)

	test("an operation that takes less than the limit gives its own result") {
		val failure = ValidationError.unpacksTooLarge()

		result(1.minutes) {
			DocumentWork.current().shouldNotBeNull().check()
			"report".right()
		} shouldBe "report".right()
		result(1.minutes) { failure.left() } shouldBe failure.left()
		DocumentWork.current().shouldBeNull()
	}

	test("an operation that takes more gives the refusal, also when it made something else of it") {
		var refusal: Throwable? = null

		val error = result(Duration.ZERO) {
			refusal = runCatching { DocumentWork.current()?.check() }.exceptionOrNull()
			"report".right()
		}.shouldBeLeft().shouldBeInstanceOf<ValidationError.DocumentTooCostly>()

		error.cause.shouldNotBeNull() shouldBeSameInstanceAs refusal
	}

	test("any other error of the operation passes") {
		shouldThrow<IllegalStateException> { result(1.minutes) { error("broken") } }
	}
})
