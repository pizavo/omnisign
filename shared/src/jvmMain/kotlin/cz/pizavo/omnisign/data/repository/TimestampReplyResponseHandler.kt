package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.service.http.commons.CommonsHttpClientResponseHandler
import org.apache.hc.core5.http.ClassicHttpResponse
import org.apache.hc.core5.http.HttpStatus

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
 * the HTTP status in the message.
 */
class TimestampReplyResponseHandler : CommonsHttpClientResponseHandler() {

	/**
	 * Return the body of [classicHttpResponse] when its status is HTTP 200 or its content type is
	 * that of a timestamp reply, and fail as DSS's handler does otherwise.
	 */
	override fun handleResponse(classicHttpResponse: ClassicHttpResponse): ByteArray {
		if (classicHttpResponse.code == HttpStatus.SC_OK || !carriesTimestampReply(classicHttpResponse)) {
			return super.handleResponse(classicHttpResponse)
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

	companion object {
		/** The content types a timestamp server labels its reply with. */
		private val TIMESTAMP_REPLY_TYPES = listOf("application/timestamp-reply", "application/timestamp-response")
	}
}
