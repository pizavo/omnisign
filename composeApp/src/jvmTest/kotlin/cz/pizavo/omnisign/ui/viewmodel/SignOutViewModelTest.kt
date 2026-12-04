package cz.pizavo.omnisign.ui.viewmodel

import cz.pizavo.omnisign.ui.model.SignOutStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unit tests for [SignOutViewModel]: it reports a sign-out as under way until the server answers, and
 * one the server did not confirm as failed until the user tries again or dismisses it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SignOutViewModelTest : FunSpec({

	val testDispatcher = StandardTestDispatcher()

	beforeEach { Dispatchers.setMain(testDispatcher) }
	afterEach { Dispatchers.resetMain() }

	test("starts idle, without signing out") {
		var calls = 0
		val vm = SignOutViewModel({
			calls++
			true
		}, testDispatcher)

		vm.status.value shouldBe SignOutStatus.IDLE
		calls shouldBe 0
	}

	test("reports the sign-out under way until the server answers, and idle once it confirms") {
		runTest(testDispatcher) {
			val answer = CompletableDeferred<Boolean>()
			val vm = SignOutViewModel({ answer.await() }, testDispatcher)

			vm.start()
			advanceUntilIdle()
			vm.status.value shouldBe SignOutStatus.SIGNING_OUT

			answer.complete(true)
			advanceUntilIdle()
			vm.status.value shouldBe SignOutStatus.IDLE
		}
	}

	test("reports a sign-out the server did not confirm as failed") {
		runTest(testDispatcher) {
			val vm = SignOutViewModel({ false }, testDispatcher)

			vm.start()
			advanceUntilIdle()

			vm.status.value shouldBe SignOutStatus.FAILED
		}
	}

	test("reports a sign-out that threw as failed") {
		runTest(testDispatcher) {
			val vm = SignOutViewModel({ throw IllegalStateException("unreachable") }, testDispatcher)

			vm.start()
			advanceUntilIdle()

			vm.status.value shouldBe SignOutStatus.FAILED
		}
	}

	test("does not report a cancelled sign-out as failed") {
		runTest(testDispatcher) {
			val vm = SignOutViewModel({ throw CancellationException("cleared") }, testDispatcher)

			vm.start()
			advanceUntilIdle()

			vm.status.value shouldBe SignOutStatus.SIGNING_OUT
		}
	}

	test("does not start a second sign-out while one is under way") {
		runTest(testDispatcher) {
			val answer = CompletableDeferred<Boolean>()
			var calls = 0
			val vm = SignOutViewModel({
				calls++
				answer.await()
			}, testDispatcher)

			vm.start()
			advanceUntilIdle()
			vm.start()
			advanceUntilIdle()
			answer.complete(true)
			advanceUntilIdle()

			calls shouldBe 1
			vm.status.value shouldBe SignOutStatus.IDLE
		}
	}

	test("signs out again when started after a failure") {
		runTest(testDispatcher) {
			val answers = ArrayDeque(listOf(false, true))
			var calls = 0
			val vm = SignOutViewModel({
				calls++
				answers.removeFirst()
			}, testDispatcher)

			vm.start()
			advanceUntilIdle()
			vm.status.value shouldBe SignOutStatus.FAILED
			vm.start()
			advanceUntilIdle()

			calls shouldBe 2
			vm.status.value shouldBe SignOutStatus.IDLE
		}
	}

	test("dismissing a failure returns to idle without signing out again") {
		runTest(testDispatcher) {
			var calls = 0
			val vm = SignOutViewModel({
				calls++
				false
			}, testDispatcher)

			vm.start()
			advanceUntilIdle()
			vm.dismiss()
			advanceUntilIdle()

			vm.status.value shouldBe SignOutStatus.IDLE
			calls shouldBe 1
		}
	}

	test("dismissing does nothing while a sign-out is under way") {
		runTest(testDispatcher) {
			val answer = CompletableDeferred<Boolean>()
			val vm = SignOutViewModel({ answer.await() }, testDispatcher)

			vm.start()
			advanceUntilIdle()
			vm.dismiss()
			vm.status.value shouldBe SignOutStatus.SIGNING_OUT

			answer.complete(false)
			advanceUntilIdle()
			vm.status.value shouldBe SignOutStatus.FAILED
		}
	}
})
