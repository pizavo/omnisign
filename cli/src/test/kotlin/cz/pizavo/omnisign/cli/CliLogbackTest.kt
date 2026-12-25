package cz.pizavo.omnisign.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.status.Status
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain

/**
 * Loads the CLI's own `logback.xml` as Logback does at the start of a run, and checks that every appender it
 * sets up writes a line, and the stack trace after it, without the credentials in their URLs.
 */
class CliLogbackTest : FunSpec({

	test("every appender of logback.xml starts and writes no credentials of a URL") {
		val context = LoggerContext()
		JoranConfigurator().apply { this.context = context }
			.doConfigure(CliLogbackTest::class.java.getResource("/logback.xml").shouldNotBeNull())
		val failure = IllegalStateException("No answer from https://user:secret@tl.example.org/list.xml?key=secret")
		val message = "Cannot obtain data using '{}'"
		val url = "https://user:secret@tl.example.org/list.xml?key=secret"

		val appenders = context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders().asSequence().toList()
		val written = appenders.map { appender ->
			val event = LoggingEvent("", context.getLogger("a.library"), Level.WARN, message, failure, arrayOf(url))
			(appender as OutputStreamAppender<ILoggingEvent>).encoder.encode(event).decodeToString()
		}

		context.statusManager.copyOfStatusList.filter { it.level >= Status.WARN }.shouldBeEmpty()
		appenders.map { it.name to it.isStarted } shouldBe listOf("STDERR" to true)
		written.forEach { text ->
			text.lines().first() shouldEndWith
				"WARN  a.library - Cannot obtain data using 'https://...@tl.example.org/list.xml?...'"
			text shouldContain "IllegalStateException: No answer from https://...@tl.example.org/list.xml?..."
			text shouldNotContain "secret"
		}
		context.stop()
	}
})
