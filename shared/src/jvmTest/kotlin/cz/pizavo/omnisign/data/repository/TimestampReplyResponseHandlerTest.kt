package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import java.io.IOException

/**
 * Verifies that [TimestampReplyResponseHandler] hands DSS the body of a timestamp server's answer
 * whenever that body is a timestamp reply, whatever the HTTP status, and fails as DSS's own handler
 * does for any other answer that is not HTTP 200.
 */
class TimestampReplyResponseHandlerTest : FunSpec({

	val body = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x02)

	/**
	 * An answer with [status], labelled with [contentType] unless it is `null`, whose body is [body]
	 * unless [withBody] is `false`.
	 */
	fun response(status: Int, contentType: String?, withBody: Boolean = true) =
		BasicClassicHttpResponse(status).apply {
			contentType?.let { setHeader("Content-Type", it) }
			if (withBody) entity = ByteArrayEntity(body, null)
		}

	val handler = TimestampReplyResponseHandler()

	test("an HTTP 200 answer is passed on whatever its content type") {
		handler.handleResponse(response(200, "application/timestamp-reply")) shouldBe body
		handler.handleResponse(response(200, "application/octet-stream")) shouldBe body
		handler.handleResponse(response(200, null)) shouldBe body
	}

	test("a timestamp reply sent with an HTTP error status is passed on, so DSS can read the refusal") {
		for (status in listOf(400, 403, 500, 503)) {
			handler.handleResponse(response(status, "application/timestamp-reply")) shouldBe body
		}
	}

	test("the content type is matched without regard to case or parameters, and the draft name counts too") {
		handler.handleResponse(response(400, "Application/Timestamp-Reply; charset=binary")) shouldBe body
		handler.handleResponse(response(400, "application/timestamp-response")) shouldBe body
	}

	test("an error answer that is not a timestamp reply fails with its HTTP status, as DSS's own handler does") {
		for (contentType in listOf("text/html; charset=utf-8", "application/octet-stream", null, "not a type;;")) {
			shouldThrow<IOException> { handler.handleResponse(response(400, contentType)) }
				.message shouldContain "HTTP status code : 400"
		}
	}

	test("an error answer labelled a timestamp reply without a body fails with its HTTP status") {
		shouldThrow<IOException> { handler.handleResponse(response(502, "application/timestamp-reply", withBody = false)) }
			.message shouldContain "HTTP status code : 502"
	}
})
