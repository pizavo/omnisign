package cz.pizavo.omnisign

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.ajalt.clikt.core.ProgramResult
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory

/**
 * Verifies that [exitStatusOf] turns what the root command does into the status the process exits with, and
 * reports a failure nothing reported in one line, as JSON when the arguments ask for it, rather than leaving the
 * JVM to print a stack trace and perhaps stay up.
 */
class ExitStatusOfTest : FunSpec({

	/**
	 * Run [command] through [exitStatusOf] with the arguments [args], and return the status, the lines printed on
	 * standard output and those printed on standard error.
	 */
	fun exitOf(vararg args: String, command: () -> Unit): Triple<Int, List<String>, List<String>> {
		val out = mutableListOf<String>()
		val err = mutableListOf<String>()
		val status = exitStatusOf(arrayOf(*args), out = { out += it }, err = { err += it }, command = command)
		return Triple(status, out, err)
	}

	test("exits with 0 when the command returns, printing nothing") {
		exitOf("validate", "-f", "in.pdf") {} shouldBe Triple(0, emptyList(), emptyList())
	}

	test("exits with the status of a ProgramResult the command throws, printing nothing") {
		exitOf("sign") { throw ProgramResult(3) } shouldBe Triple(3, emptyList(), emptyList())
	}

	test("reports anything else the command throws in one line on stderr, and exits with 1") {
		exitOf("sign", "-o", "out.pdf") { throw IllegalStateException("the disk is gone") } shouldBe Triple(
			1,
			emptyList(),
			listOf(
				"❌ Unexpected error: the disk is gone",
				"Run the command again with --debug to see where it failed.",
			),
		)
	}

	test("reports it as a JSON failure on stdout when --json comes before the subcommand") {
		val (status, out, err) = exitOf("--json", "sign") { throw IllegalStateException("the disk is gone") }

		status shouldBe 1
		err.shouldBeEmpty()
		Json.parseToJsonElement(out.single()) shouldBe buildJsonObject {
			put("success", false)
			putJsonObject("error") {
				put("message", "Unexpected error: the disk is gone")
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
	}

	test("names the type of a failure without a message, an error included") {
		exitOf("renew") { throw StackOverflowError() }.third.first() shouldBe
			"❌ Unexpected error: java.lang.StackOverflowError"
	}

	test("logs the failure with its stack trace at debug level") {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.Cli") as Logger
		val previousLevel = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.DEBUG
		try {
			exitOf("sign") { throw IllegalStateException("the disk is gone") }
		} finally {
			logger.level = previousLevel
			logger.detachAppender(appender)
			appender.stop()
		}

		val event = appender.list.single()
		event.level shouldBe Level.DEBUG
		event.formattedMessage shouldBe "The command failed, and nothing reported the failure"
		event.throwableProxy.message shouldBe "the disk is gone"
	}
})
