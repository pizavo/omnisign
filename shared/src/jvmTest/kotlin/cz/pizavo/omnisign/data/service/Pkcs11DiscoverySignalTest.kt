package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Verifies that [Pkcs11DiscoverySignal] reports a discovery running from the moment its
 * [Pkcs11DiscoverySignal.beginDiscovery] returns until its [Pkcs11DiscoverySignal.endDiscovery],
 * however the cycles of several producers overlap.
 */
class Pkcs11DiscoverySignalTest : FunSpec({

	test("a discovery is reported running while it runs, though others begin and end on other threads") {
		val signal = Pkcs11DiscoverySignal()
		val producers = 4
		val start = CyclicBarrier(producers)
		val unreported = AtomicInteger()

		(1..producers).map {
			thread(name = "discovery-producer-$it") {
				start.await()
				repeat(CYCLES_PER_PRODUCER) {
					signal.beginDiscovery()
					if (!signal.discoveryRunning.value) unreported.incrementAndGet()
					signal.endDiscovery()
				}
			}
		}.forEach { it.join() }

		unreported.get() shouldBe 0
		signal.discoveryRunning.value.shouldBeFalse()
	}
}) {
	private companion object {
		/** How many discovery cycles each producer thread begins and ends. */
		const val CYCLES_PER_PRODUCER = 200_000
	}
}
