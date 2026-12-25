package cz.pizavo.omnisign.ui.platform

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.preferences.saveFormatPreferences
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.slf4j.LoggerFactory
import java.io.IOException

/**
 * Verifies that the desktop's [writeFormatPreference] hands the date format to the shared store and,
 * when the store cannot save it, logs a warning and goes on, as the desktop does for its other
 * preferences, rather than failing the Settings save.
 *
 * The store is stubbed in every test, so that nothing writes the real `preferences/format.json`.
 */
class FormatPreferenceWriteTest : FunSpec({

	beforeTest { mockkStatic(::saveFormatPreferences) }

	afterTest { unmockkStatic(::saveFormatPreferences) }

	/** Run [block] and return the warnings logged meanwhile, each with the exception it carries. */
	fun warningsDuring(block: () -> Unit): List<Pair<String, Throwable?>> {
		val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			root.addAppender(it)
		}
		try {
			block()
		} finally {
			root.detachAppender(appender)
			appender.stop()
		}
		return appender.list
			.filter { it.level == Level.WARN }
			.map { event -> event.formattedMessage to (event.throwableProxy as? ThrowableProxy)?.throwable }
	}

	test("hands the date format to the shared store, logging nothing when it is saved") {
		every { saveFormatPreferences(any()) } returns Unit.right()

		val warnings = warningsDuring { writeFormatPreference(DateFormat.DMY_DOT) shouldBe true }

		verify(exactly = 1) { saveFormatPreferences(FormatPreferences(DateFormat.DMY_DOT)) }
		warnings.shouldBeEmpty()
	}

	test("logs a warning with the cause when the store cannot save the date format, and says so") {
		val cause = IOException("disk full")
		every { saveFormatPreferences(any()) } returns ConfigurationError.SaveFailed(
			text = LocalizableText.Literal("Could not save the format preferences to /config/preferences/format.json"),
			details = "IOException",
			cause = cause,
		).left()

		val warnings = warningsDuring { writeFormatPreference(DateFormat.DMY_DOT) shouldBe false }

		warnings shouldContainExactly listOf(
			"Could not save the format preferences to /config/preferences/format.json" to cause,
		)
	}
})
