package cz.pizavo.omnisign.cli

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import kotlin.io.path.createFile
import kotlin.io.path.readText

/**
 * Verifies [attachLogFileAppender]: it writes the root log to the requested
 * file (creating parent directories) at the root level the verbosity flags set,
 * and reports failure for an unusable path, always cleaning the appender off the
 * global root logger afterwards.
 */
class CliFileLoggingTest : FunSpec({

    /** Take the log file's appender off the root logger and stop it, if one is attached. */
    fun detachAppender() {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
        val appender = root.getAppender(CliLogFileAppenderName)
        root.detachAppender(CliLogFileAppenderName)
        appender?.stop()
    }

    test("writes the root log to the given file, creating parent directories") {
        val target = tempdir().toPath().resolve("nested").resolve("run.log")
        val marker = "cli-log-file-marker-${System.nanoTime()}"
        try {
            attachLogFileAppender(target.toString()) shouldBe true

            LoggerFactory.getLogger("cz.pizavo.omnisign.cli.CliFileLoggingTest").warn(marker)
            detachAppender()

            target.readText() shouldContain marker
        } finally {
            detachAppender()
        }
    }

    test("captures INFO but not DEBUG at the levels --verbose sets, and DEBUG at those --debug sets") {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
        val configuredLevel = root.level
        val target = tempdir().toPath().resolve("levels.log")
        val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.cli.CliFileLoggingTest")

        /** Apply the levels of the flags, log an INFO and a DEBUG line naming [run], and return the file's text. */
        fun logWith(run: String, verbose: Boolean, debug: Boolean): String {
            applyLogLevels(context, verbose = verbose, debug = debug, extended = false)
            attachLogFileAppender(target.toString()) shouldBe true
            logger.info("info-$run")
            logger.debug("debug-$run")
            detachAppender()
            return target.readText()
        }

        try {
            val verbose = logWith("verbose", verbose = true, debug = false)
            verbose shouldContain "info-verbose"
            verbose shouldNotContain "debug-verbose"
            logWith("debug", verbose = false, debug = true) shouldContain "debug-debug"
        } finally {
            root.level = configuredLevel
            detachAppender()
        }
    }

    test("writes a URL, and one in a stack trace, without the credentials it holds") {
        val target = tempdir().toPath().resolve("urls.log")
        val url = "https://user:secret@tl.example.org/list.xml?key=secret"
        try {
            attachLogFileAppender(target.toString()) shouldBe true

            LoggerFactory.getLogger("cz.pizavo.omnisign.cli.CliFileLoggingTest")
                .warn("Loading {} failed", url, IllegalStateException("No answer from $url"))
            detachAppender()

            val written = target.readText()
            written shouldContain "Loading https://...@tl.example.org/list.xml?... failed"
            written shouldContain "No answer from https://...@tl.example.org/list.xml?..."
            written shouldNotContain "secret"
        } finally {
            detachAppender()
        }
    }

    test("returns false for a text that is no path, rather than failing") {
        try {
            attachLogFileAppender("bad${Char(0)}name.log") shouldBe false
        } finally {
            detachAppender()
        }
    }

    test("returns false when the path cannot be opened") {
        val fileAsParent = tempdir().toPath().resolve("not-a-dir").createFile()
        val impossible = fileAsParent.resolve("sub").resolve("run.log")
        try {
            attachLogFileAppender(impossible.toString()) shouldBe false
        } finally {
            detachAppender()
        }
    }
})
