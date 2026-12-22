package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain

/**
 * Verifies the timer that [SystemdSchedulerService] registers, without starting a process, so these tests run on
 * every platform. The tests that run a stand-in for `systemctl` are in [SystemdSchedulerServiceTest].
 */
class SystemdTimerTest : FunSpec({

	test("the timer and the crontab line's text give the time in ASCII digits whatever the regional format") {
		val service = SystemdSchedulerService()

		withArabicDigits { service.renderTimerUnit(3, 5) } shouldContain "\nOnCalendar=*-*-* 03:05:00\n"
		withArabicDigits { service.noSystemdMessage("/usr/bin/omnisign", 13, 30, null) } shouldContain
			"runs daily at 13:30:\n"
	}
})
