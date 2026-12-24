package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.commons.CommonsHttpClientResponseHandler
import org.apache.hc.client5.http.utils.DateUtils
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpHeaders
import org.apache.hc.core5.http.HttpStatus
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * The response handler of the data loader that requests timestamps: it hands DSS the body of a
 * timestamp server's answer whatever its HTTP status, as long as the body is a timestamp reply.
 *
 * RFC 3161 has a server refuse a request inside its reply, with a status and a failure code such as
 * `badAlg`, but some servers send that reply with an HTTP error status; the Portuguese Cartão de
 * Cidadão server answers an algorithm it does not support with HTTP 400. DSS's own handler drops
 * the body of every answer but HTTP 200, so the user learnt only the status. Passing the reply on
 * lets DSS read the server's refusal and report its failure code, which [TspErrorDetector] turns
 * into a message.
 *
 * An answer whose body is not a timestamp reply, an error page say, fails as it did before, with
 * the HTTP status in the message. A status that says the server has no time for the request, `429` or
 * `503`, fails with a [TimestampServerBusyException], which also holds the time after which the server wants to
 * be asked again.
 */
class TimestampReplyResponseHandler : CommonsHttpClientResponseHandler() {

	/**
	 * Return the body of [classicHttpResponse] when its status is HTTP 200 or its content type is
	 * that of a timestamp reply, and fail as DSS's handler does otherwise.
	 *
	 * @throws TimestampServerBusyException When the server has no time for the request.
	 */
	override fun handleResponse(classicHttpResponse: ClassicHttpResponse): ByteArray {
		if (classicHttpResponse.code == HttpStatus.SC_OK || !carriesTimestampReply(classicHttpResponse)) {
			return try {
				super.handleResponse(classicHttpResponse)
			} catch (e: IOException) {
				throw if (classicHttpResponse.code in BUSY) {
					TimestampServerBusyException(e, askAgainAt(classicHttpResponse))
				} else {
					e
				}
			}
		}
		try {
			val entity = classicHttpResponse.entity ?: return super.handleResponse(classicHttpResponse)
			return getContent(entity)
		} finally {
			closeQuietly(classicHttpResponse)
		}
	}

	/**
	 * Whether [response] declares a timestamp reply as its content: `application/timestamp-reply`,
	 * or `application/timestamp-response`, which drafts of RFC 3161 used and some servers still send,
	 * in any case and whatever parameters follow it.
	 */
	private fun carriesTimestampReply(response: ClassicHttpResponse): Boolean {
		val mimeType = response.getFirstHeader("Content-Type")?.value?.substringBefore(';')?.trim() ?: return false
		return TIMESTAMP_REPLY_TYPES.any { it.equals(mimeType, ignoreCase = true) }
	}

	/**
	 * When the server that sent [response] wants to be asked again, which its `Retry-After` header gives as a
	 * number of seconds or as a date. It is `null` without the header, and for a time that is past or further away
	 * than [LONGEST_WAIT], which is no answer to go by.
	 */
	private fun askAgainAt(response: ClassicHttpResponse): Instant? {
		val value = response.getFirstHeader(HttpHeaders.RETRY_AFTER)?.value ?: return null
		val now = Clock.System.now()
		val time = value.toLongOrNull()?.let { now + it.seconds }
			?: DateUtils.parseStandardDate(value)?.toKotlinInstant()
		return time?.takeIf { it > now && it <= now + LONGEST_WAIT }
	}

	companion object {
		/** The HTTP statuses with which a server says that it has no time for a request. */
		private val BUSY = setOf(HttpStatus.SC_TOO_MANY_REQUESTS, HttpStatus.SC_SERVICE_UNAVAILABLE)

		/** The longest wait a message passes on to the user. */
		private val LONGEST_WAIT = 365.days

		/** The content types a timestamp server labels its reply with. */
		private val TIMESTAMP_REPLY_TYPES = listOf("application/timestamp-reply", "application/timestamp-response")
	}
}
