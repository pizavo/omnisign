package cz.pizavo.omnisign.ui.toast

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Verifies [ToastService]: a toast leaves once its time is up unless another took its place, whose own time then
 * counts, and neither a timer that runs out nor a toast shown on another thread clears a toast that is newer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ToastServiceTest : FunSpec({

	val short = ToastMessage(ToastText.Raw("Logs exported."))
	val indefinite = ToastMessage(ToastText.Raw("Refresh failed."), duration = ToastDuration.Indefinite)

	/** A service whose timers run on a clock of its own, which moves only when a test advances it. */
	class Clocked(val scheduler: TestCoroutineScheduler = TestCoroutineScheduler()) {
		val service = ToastService(CoroutineScope(StandardTestDispatcher(scheduler)))
	}

	/**
	 * Run [first] and [second] on each of [services] from two threads, which meet before each service, so that both
	 * start on it at the same moment, and wait for both threads.
	 */
	fun atOnce(services: List<Clocked>, first: Clocked.() -> Unit, second: Clocked.() -> Unit) {
		val arrivals = AtomicInteger()

		/** Run [action] on each service once the other thread has reached it too. */
		fun walk(action: Clocked.() -> Unit) = services.forEachIndexed { index, clocked ->
			arrivals.incrementAndGet()
			while (arrivals.get() < 2 * (index + 1)) Thread.onSpinWait()
			clocked.action()
		}

		val other = thread { walk(first) }
		walk(second)
		other.join()
	}

	test("a toast leaves once its time is up, and an indefinite one stays") {
		runTest {
			val service = ToastService(backgroundScope)

			service.show(short)
			advanceTimeBy(3_999)
			service.active.value?.message shouldBe short
			advanceTimeBy(2)
			service.active.value.shouldBeNull()

			service.show(indefinite)
			advanceTimeBy(60_000)
			service.active.value?.message shouldBe indefinite
		}
	}

	test("the same message shown again is a new toast with its full time") {
		runTest {
			val service = ToastService(backgroundScope)

			service.show(short)
			val first = service.active.value
			advanceTimeBy(3_000)
			service.show(short)
			val second = service.active.value
			second shouldNotBe first

			advanceTimeBy(3_000)
			service.active.value shouldBe second
			advanceTimeBy(1_001)
			service.active.value.shouldBeNull()
		}
	}

	test("the action runs once its toast is gone, so a toast the action shows stays") {
		runTest {
			val service = ToastService(backgroundScope)
			val seen = mutableListOf<ActiveToast?>()
			service.show(
				short.copy(
					actionLabel = ToastText.Raw("Retry"),
					onAction = {
						seen += service.active.value
						service.show(indefinite)
					},
				)
			)

			service.performAction()

			seen shouldContainExactly listOf(null)
			service.active.value?.message shouldBe indefinite
		}
	}

	test("a dismissed toast leaves without its action, and no action runs when nothing is showing") {
		runTest {
			val service = ToastService(backgroundScope)
			val runs = mutableListOf<String>()
			service.show(short.copy(actionLabel = ToastText.Raw("Retry"), onAction = { runs += "retry" }))

			service.dismiss()
			service.active.value.shouldBeNull()
			service.performAction()

			runs.shouldBeEmpty()
		}
	}

	test("a timer that runs out just as another thread shows a toast never clears that toast") {
		val services = List(100_000) { Clocked().apply { service.show(short) } }

		atOnce(services, { scheduler.advanceTimeBy(4_001) }, { service.show(indefinite) })

		services.count { it.service.active.value?.message != indefinite } shouldBe 0
	}

	test("two toasts shown at the same moment are told apart, so the time of one never ends the other") {
		val services = List(100_000) { Clocked() }

		atOnce(services, { service.show(short) }, { service.show(indefinite) })

		services.count { clocked ->
			val last = clocked.service.active.value
			clocked.scheduler.advanceTimeBy(4_001)
			clocked.service.active.value != last.takeIf { it?.message == indefinite }
		} shouldBe 0
	}
})
