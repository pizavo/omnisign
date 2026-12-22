package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.slf4j.LoggerFactory

/**
 * Verifies that [exitDesktopApp], the desktop app's last step once its window has closed, stops Koin before it ends
 * the process with status 0, and that it ends the process all the same, logging why, when Koin fails to stop.
 *
 * Stopping Koin closes the session cache of the JVM Koin module, which logs out the PKCS#11 tokens the app still
 * holds unlocked; `JvmSessionCacheBindingTest` in the shared module checks that link. Here both steps are the
 * spec's own: `stopKoin` and `exitProcess` record that they ran, so neither Koin nor the process is stopped.
 */
class ExitDesktopAppTest : FunSpec({

	test("Koin is stopped before the process ends with status 0") {
		val events = mutableListOf<String>()

		exitDesktopApp(stopKoin = { events += "stop Koin" }, exitProcess = { events += "exit $it" })

		events shouldBe listOf("stop Koin", "exit 0")
	}

	listOf(
		"an exception" to IllegalStateException("Koin is gone"),
		"a JVM error" to NoClassDefFoundError("org/koin/core/Koin"),
	).forEach { (kind, failure) ->
		test("a stop that fails with $kind is logged, and the process ends with status 0 all the same") {
			val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.ExitDesktopApp") as Logger
			val appender = ListAppender<ILoggingEvent>().also {
				it.start()
				logger.addAppender(it)
			}
			logger.isAdditive = false
			val statuses = mutableListOf<Int>()

			try {
				exitDesktopApp(stopKoin = { throw failure }, exitProcess = { statuses += it })
			} finally {
				logger.detachAppender(appender)
				logger.isAdditive = true
			}

			statuses shouldBe listOf(0)
			val warning = appender.list.single()
			warning.level shouldBe Level.WARN
			warning.formattedMessage shouldContain "unlocked PKCS#11 tokens may stay logged in"
			warning.throwableProxy.message shouldBe failure.message
		}
	}
})
