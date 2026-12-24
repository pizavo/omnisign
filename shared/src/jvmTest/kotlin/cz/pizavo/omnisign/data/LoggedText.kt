package cz.pizavo.omnisign.data

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import kotlin.reflect.KClass

/**
 * What the logger of [source] writes while [block] runs, as a log file holds it: the message of each
 * event, with the stack trace of its exception, which repeats the message of that and of every cause.
 */
internal inline fun loggedText(source: KClass<*>, block: () -> Unit): String {
	val logger = LoggerFactory.getLogger(source.java) as Logger
	val appender = ListAppender<ILoggingEvent>().also {
		it.start()
		logger.addAppender(it)
	}
	try {
		block()
	} finally {
		logger.detachAppender(appender)
		appender.stop()
	}
	return appender.list.joinToString("\n") { event ->
		"${event.formattedMessage}\n${ThrowableProxyUtil.asString(event.throwableProxy)}"
	}
}
