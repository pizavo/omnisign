package cz.pizavo.omnisign.ui.platform

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Log every exception and error that no code catches, on any thread and in any coroutine, with its stack trace.
 *
 * The JVM prints them to the standard error stream only, which nobody sees in an installed app, so the log a user
 * sends in would not say why something stopped working.
 */
fun logUncaughtErrors() {
	Thread.setDefaultUncaughtExceptionHandler { thread, error ->
		logger.error(error) { "Nothing caught this error on thread ${thread.name}" }
	}
}
