package cz.pizavo.omnisign.ui.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.status.Status
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain

/**
 * Loads the desktop app's own `logback.xml` as Logback does when the app starts, with a folder of the spec for
 * the log, and checks that the console and the log file, which **Export logs** packs for support, get a line, and
 * the stack trace after it, without the credentials in their URLs.
 */
class DesktopLogbackTest : FunSpec({

	test("every appender of logback.xml starts and writes no credentials of a URL") {
		val folder = tempdir()
		val context = LoggerContext().apply {
			mdcAdapter = LogbackMDCAdapter()
			putProperty("omnisign.log.dir", folder.path)
		}
		JoranConfigurator().apply { this.context = context }
			.doConfigure(DesktopLogbackTest::class.java.getResource("/logback.xml").shouldNotBeNull())
		val failure = IllegalStateException("No answer from https://user:secret@tl.example.org/list.xml?key=secret")
		val message = "Cannot obtain data using '{}'"
		val url = "https://user:secret@tl.example.org/list.xml?key=secret"

		/** The event of a library that logs the URL and the failure. */
		fun event(): ILoggingEvent =
			LoggingEvent("", context.getLogger("a.library"), Level.WARN, message, failure, arrayOf(url))

		val appenders = context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders().asSequence().toList()
		val encoded = appenders.map { appender ->
			(appender as OutputStreamAppender<ILoggingEvent>).encoder.encode(event()).decodeToString()
		}
		appenders.single { it.name == "FILE" }.doAppend(event())
		val statuses = context.statusManager.copyOfStatusList
		val started = appenders.map { it.name to it.isStarted }
		context.stop()

		statuses.filter { it.level >= Status.WARN }.shouldBeEmpty()
		started shouldBe listOf("STDERR" to true, "FILE" to true)
		(encoded + folder.resolve("omnisign.log").readText()).forEach { text ->
			text.lines().first() shouldEndWith
				"WARN  a.library - Cannot obtain data using 'https://...@tl.example.org/list.xml?...'"
			text shouldContain "IllegalStateException: No answer from https://...@tl.example.org/list.xml?..."
			text shouldNotContain "secret"
		}
	}
})
