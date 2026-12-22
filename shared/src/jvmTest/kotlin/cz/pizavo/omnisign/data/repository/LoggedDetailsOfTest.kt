package cz.pizavo.omnisign.data.repository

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

/**
 * Verifies that [loggedDetailsOf] says what a JVM error is as well as what it says, and logs the error with its stack
 * trace, which is all a user's log then holds about it.
 */
class LoggedDetailsOfTest : FunSpec({

	test("names the error and its message, and logs the error itself") {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.repository.LoggedDetailsOf") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		val error = NoClassDefFoundError("jdk/net/Sockets")

		val details = try {
			loggedDetailsOf(error)
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}

		details shouldBe "java.lang.NoClassDefFoundError: jdk/net/Sockets"
		appender.list.shouldBeSingleton { event ->
			event.level shouldBe Level.ERROR
			event.formattedMessage shouldBe "A JVM error stopped the operation"
			event.throwableProxy.shouldBeInstanceOf<ThrowableProxy>().throwable shouldBe error
		}
	}
})
