package cz.pizavo.omnisign.ui.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeSingleton
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import kotlin.concurrent.thread

/**
 * Verifies that [logUncaughtErrors] puts an error that ends a thread into the log, with the thread's name and its stack
 * trace.
 *
 * It uses a plain thread because `kotlinx-coroutines-test` takes the errors that end coroutines in this JVM for itself
 * and fails the next `runTest` with them. In the app they reach the same handler.
 */
class LogUncaughtErrorsTest : FunSpec({

	test("logs an error that nothing catches, with its thread and stack trace") {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.ui.platform.LogUncaughtErrors") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		val previous = Thread.getDefaultUncaughtExceptionHandler()
		val error = NoClassDefFoundError("jdk/net/Sockets")

		try {
			logUncaughtErrors()
			thread(name = "worker") { throw error }.join()
		} finally {
			Thread.setDefaultUncaughtExceptionHandler(previous)
			logger.detachAppender(appender)
			appender.stop()
		}

		appender.list.shouldBeSingleton { event ->
			event.level shouldBe Level.ERROR
			event.formattedMessage shouldBe "Nothing caught this error on thread worker"
			event.throwableProxy.shouldBeInstanceOf<ThrowableProxy>().throwable shouldBe error
		}
	}
})
