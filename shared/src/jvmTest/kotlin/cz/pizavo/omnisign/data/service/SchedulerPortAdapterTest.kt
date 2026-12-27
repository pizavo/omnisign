package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/**
 * Verifies that [SchedulerPortAdapter] passes on what it is asked to do and what the [OsSchedulerService] it wraps
 * tells.
 */
class SchedulerPortAdapterTest : FunSpec({

	test("install passes on the job and whether the user asked for it to be on") {
		listOf(true, false).forEach { switchOn ->
			val service = mockk<OsSchedulerService>(relaxed = true)

			SchedulerPortAdapter(service).install("/opt/omnisign", 3, 30, "/var/log/renew.log", switchOn)

			verify(exactly = 1) { service.install("/opt/omnisign", 3, 30, "/var/log/renew.log", switchOn) }
		}
	}

	test("status passes on what the OS scheduler has of the job") {
		val service = mockk<OsSchedulerService>()
		every { service.status() } returnsMany SchedulerStatus.entries
		val adapter = SchedulerPortAdapter(service)

		SchedulerStatus.entries.forEach { adapter.status() shouldBe it }
	}

	test("isAvailable passes on whether the OS scheduler can register the job") {
		val service = mockk<OsSchedulerService>()
		every { service.isAvailable() } returnsMany listOf(true, false)
		val adapter = SchedulerPortAdapter(service)

		adapter.isAvailable().shouldBeTrue()
		adapter.isAvailable().shouldBeFalse()
	}

	test("needsLingering passes on whether the job stops while the user is logged out") {
		val service = mockk<OsSchedulerService>()
		every { service.needsLingering() } returnsMany listOf(true, false)
		val adapter = SchedulerPortAdapter(service)

		adapter.needsLingering().shouldBeTrue()
		adapter.needsLingering().shouldBeFalse()
	}
})
