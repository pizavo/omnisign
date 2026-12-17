package cz.pizavo.omnisign

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Verifies that [runBackgroundStep] reports the exception a step of a background job fails with and
 * carries on, but lets the job's cancellation, as the server's stopping brings, end the job without a
 * report and without running what follows the step.
 */
class BackgroundStepTest : FunSpec({

	test("a step that fails has its exception reported, and the job carries on after it") {
		val failure = IllegalStateException("the trusted list could not be read")
		val reported = mutableListOf<Exception>()
		var carriedOn = false

		runBlocking {
			runBackgroundStep(onFailure = { reported += it }) { throw failure }
			carriedOn = true
		}

		reported shouldContainExactly listOf(failure)
		carriedOn shouldBe true
	}

	test("a step that succeeds reports nothing") {
		val reported = mutableListOf<Exception>()
		var ran = false

		runBlocking { runBackgroundStep(onFailure = { reported += it }) { ran = true } }

		ran shouldBe true
		reported.shouldBeEmpty()
	}

	test("a step that the job's cancellation stops reports nothing, and the job ends there") {
		val reported = mutableListOf<Exception>()
		val started = CompletableDeferred<Unit>()
		var carriedOn = false

		runBlocking {
			val job = launch(start = CoroutineStart.UNDISPATCHED) {
				runBackgroundStep(onFailure = { reported += it }) {
					started.complete(Unit)
					awaitCancellation()
				}
				carriedOn = true
			}
			started.await()
			job.cancelAndJoin()

			job.isCancelled shouldBe true
		}

		reported.shouldBeEmpty()
		carriedOn shouldBe false
	}
})
