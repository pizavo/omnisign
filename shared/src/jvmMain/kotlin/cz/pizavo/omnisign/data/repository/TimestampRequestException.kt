package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.shownUrl
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException

/**
 * A request to a timestamp server whose URL holds what a log or a message must not show failed. It stands
 * in for the exception DSS or the JDK raised, whose message, or that of a cause, holds the whole URL: an
 * error keeps the exception as its cause, whose message the CLI prints and whose stack trace the server
 * logs, with the message of every cause of its own.
 *
 * @param message The message of that exception with the URL as [shownUrl] shows it
 *   ([TspErrorDetector.details]).
 * @property transportFailure What that exception says kept the request from the server
 *   ([Throwable.transportFailure]), which this one has no causes to tell, or `null` when the server answered.
 * @property busyServer The answer of a server that had no time for the request ([Throwable.busyServer]), or
 *   `null` when that is not why the request failed.
 */
class TimestampRequestException(
	message: String?,
	val transportFailure: TransportFailure?,
	val busyServer: TimestampServerBusyException?,
) : DSSExternalResourceException(message)

/**
 * The result of [request], which needs the URL [url] of a timestamp server. An exception it throws is
 * thrown on as it is when [shownUrl] shows the whole of [url], and as a [TimestampRequestException]
 * otherwise.
 */
internal inline fun <T> hidingTimestampUrl(url: String, request: () -> T): T = try {
	request()
} catch (e: Exception) {
	throw if (shownUrl(url) == url) e
	else TimestampRequestException(TspErrorDetector().details(e, url), e.transportFailure(), e.busyServer())
}
