package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies the count-thresholded semantics of [Pkcs11CrashBlacklist], whose window each crash
 * renews.
 *
 * Earlier revisions blacklisted a library after a single crash for the lifetime of the JVM,
 * which made one transient SafeNet `eTPKCS11.dll` SIGSEGV (a documented behaviour under
 * subprocess contention) silently disable the token until app restart.  The current model
 * accumulates crashes that each come within the window of the one before and prunes stale
 * records on read.
 */
class Pkcs11CrashBlacklistTest : FunSpec({

	/**
	 * Stepwise [Clock] backed by a mutable [Instant], so tests can advance virtual time
	 * without sleeping.
	 */
	class FakeClock(private var now: Instant) : Clock {
		override fun now(): Instant = now
		fun advanceBy(delta: kotlin.time.Duration) {
			now += delta
		}
	}

	test("isCrashed is false before any crash is recorded") {
		val blacklist = Pkcs11CrashBlacklist()
		blacklist.isCrashed("/lib.so").shouldBeFalse()
	}

	test("isCrashed stays false until the threshold count is reached inside the window") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(
			crashWindow = 5.minutes,
			crashThreshold = 3,
			clock = clock,
		)

		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeFalse()

		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeFalse()

		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeTrue()
	}

	test("isCrashed decays once the window elapses and accepts new probes") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(
			crashWindow = 5.minutes,
			crashThreshold = 1,
			clock = clock,
		)

		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeTrue()

		clock.advanceBy(5.minutes + 1.seconds)

		// Reading after the window prunes the stale record so the next probe runs fresh.
		blacklist.isCrashed("/lib.so").shouldBeFalse()
	}

	test("registerCrashed restarts the window when called after the previous record decayed") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(
			crashWindow = 5.minutes,
			crashThreshold = 2,
			clock = clock,
		)

		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(6.minutes)
		blacklist.registerCrashed("/lib.so")

		// Previous crash decayed; the new register opens a fresh window with count = 1.
		blacklist.isCrashed("/lib.so").shouldBeFalse()

		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeTrue()
	}

	test("records are tracked independently per library path") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(
			crashWindow = 5.minutes,
			crashThreshold = 2,
			clock = clock,
		)

		blacklist.registerCrashed("/lib-a.so")
		blacklist.registerCrashed("/lib-a.so")
		blacklist.registerCrashed("/lib-b.so")

		blacklist.isCrashed("/lib-a.so").shouldBeTrue()
		blacklist.isCrashed("/lib-b.so").shouldBeFalse()
	}

	test("a library suppressed by crashes late in the window stays suppressed for a window after the last") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(crashWindow = 5.minutes, crashThreshold = 3, clock = clock)

		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(4.minutes + 50.seconds)
		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(5.seconds)
		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeTrue()

		clock.advanceBy(4.minutes + 59.seconds)
		blacklist.isCrashed("/lib.so").shouldBeTrue()

		clock.advanceBy(2.seconds)
		blacklist.isCrashed("/lib.so").shouldBeFalse()
	}

	test("crashes each within the window of the one before add up after the first crash's window has passed") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(crashWindow = 5.minutes, crashThreshold = 3, clock = clock)

		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(4.minutes)
		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(2.minutes)
		blacklist.registerCrashed("/lib.so")

		blacklist.isCrashed("/lib.so").shouldBeTrue()
	}

	test("a crash more than a window after the one before starts the count again") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(crashWindow = 5.minutes, crashThreshold = 2, clock = clock)

		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(4.minutes)
		blacklist.registerCrashed("/lib.so")
		blacklist.isCrashed("/lib.so").shouldBeTrue()

		clock.advanceBy(5.minutes + 1.seconds)
		blacklist.registerCrashed("/lib.so")

		blacklist.isCrashed("/lib.so").shouldBeFalse()
	}

	test("a crash exactly a window after the one before counts with it, and its record lasts a full window") {
		val clock = FakeClock(Instant.fromEpochMilliseconds(0))
		val blacklist = Pkcs11CrashBlacklist(crashWindow = 5.minutes, crashThreshold = 2, clock = clock)

		blacklist.registerCrashed("/lib.so")
		clock.advanceBy(5.minutes)
		blacklist.registerCrashed("/lib.so")

		clock.advanceBy(5.minutes)
		blacklist.isCrashed("/lib.so").shouldBeTrue()

		clock.advanceBy(1.milliseconds)
		blacklist.isCrashed("/lib.so").shouldBeFalse()
	}
})
