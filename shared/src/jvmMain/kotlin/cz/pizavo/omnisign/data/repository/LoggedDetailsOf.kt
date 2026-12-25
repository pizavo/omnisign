package cz.pizavo.omnisign.data.repository

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Log [error], a JVM [Error] that stopped an operation, with its stack trace, and return the details to give the
 * operation's own error: what [error] is and what it says, as its message alone may be no more than the name of a
 * missing class.
 *
 * Such an [Error] comes from the installation or the machine: a class the packaged Java runtime lacks, or a heap too
 * small for an oversized PDF. An operation has to return it like any other failure, since it would otherwise end only
 * the coroutine the operation runs in, and a dialog that waits for the result would wait forever.
 *
 * A [DocumentTooCostlyError] is not such an [Error]: [DocumentWork] has logged why it ended the operation, and
 * [withinWorkLimits] takes no notice of what the operation returns.
 */
internal fun loggedDetailsOf(error: Error): String {
	if (error !is DocumentTooCostlyError) logger.error(error) { "A JVM error stopped the operation" }
	return error.toString()
}
