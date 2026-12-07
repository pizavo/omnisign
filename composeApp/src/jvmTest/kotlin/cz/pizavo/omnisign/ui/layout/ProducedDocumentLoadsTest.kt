package cz.pizavo.omnisign.ui.layout

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import java.io.IOException

/**
 * Tests for [ProducedDocumentLoads]: a load holds from the call until it ends, however it ends, and the hold lasts
 * until the last of several loads has ended.
 */
class ProducedDocumentLoadsTest : FunSpec({

	test("a load holds from the call, before it starts, until it ends") {
		val dispatcher = StandardTestDispatcher()
		val loads = ProducedDocumentLoads(CoroutineScope(dispatcher))
		val done = CompletableDeferred<Unit>()

		loads.load { done.await() }
		loads.loading shouldBe true
		dispatcher.scheduler.runCurrent()
		loads.loading shouldBe true

		done.complete(Unit)
		dispatcher.scheduler.runCurrent()
		loads.loading shouldBe false
	}

	test("of two loads, the hold lasts until the last one has ended") {
		val dispatcher = StandardTestDispatcher()
		val loads = ProducedDocumentLoads(CoroutineScope(dispatcher))
		val first = CompletableDeferred<Unit>()
		val second = CompletableDeferred<Unit>()

		loads.load { first.await() }
		loads.load { second.await() }
		dispatcher.scheduler.runCurrent()
		first.complete(Unit)
		dispatcher.scheduler.runCurrent()
		loads.loading shouldBe true

		second.complete(Unit)
		dispatcher.scheduler.runCurrent()
		loads.loading shouldBe false
	}

	test("a load that fails lifts the hold") {
		val dispatcher = StandardTestDispatcher()
		val failures = CoroutineExceptionHandler { _, _ -> }
		val loads = ProducedDocumentLoads(CoroutineScope(dispatcher + SupervisorJob() + failures))

		loads.load { throw IOException("The produced document cannot be read.") }
		dispatcher.scheduler.runCurrent()

		loads.loading shouldBe false
	}

	test("loads cancelled with their scope lift the hold, one cancelled before it started too") {
		val dispatcher = StandardTestDispatcher()
		val scope = CoroutineScope(dispatcher)
		val loads = ProducedDocumentLoads(scope)

		loads.load { awaitCancellation() }
		dispatcher.scheduler.runCurrent()
		loads.load { awaitCancellation() }
		scope.cancel()
		dispatcher.scheduler.runCurrent()

		loads.loading shouldBe false
	}
})
