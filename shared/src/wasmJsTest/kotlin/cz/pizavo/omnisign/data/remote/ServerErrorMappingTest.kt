package cz.pizavo.omnisign.data.remote

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.testing.mockApiClient
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

/**
 * Verifies the shared server-error plumbing every `Remote*Repository` maps its failures through:
 * reading the server's error code off a failed request, keying the codes a user can act on, and
 * the suspending `mapLeft` the mapping needs because reading a response body suspends.
 */
class ServerErrorMappingTest : FunSpec({

	test("serverErrorCode reads the code out of the server's ApiError envelope") {
		val exception = requestFailure(
			HttpStatusCode.BadRequest,
			"""{"error":"INVALID_CONFIGURATION","message":"Profile 'qualified' is not configured"}""",
		)

		exception.serverErrorCode() shouldBe "INVALID_CONFIGURATION"
	}

	test("serverErrorCode tolerates unknown fields in the envelope") {
		val exception = requestFailure(
			HttpStatusCode.Forbidden,
			"""{"error":"TIMESTAMP_NOT_ALLOWED","message":"denied","traceId":"abc","extra":{"nested":1}}""",
		)

		exception.serverErrorCode() shouldBe "TIMESTAMP_NOT_ALLOWED"
	}

	test("serverErrorCode returns null for a transport failure that has no response") {
		RuntimeException("connection refused").serverErrorCode().shouldBeNull()
	}

	test("serverErrorCode returns null when the body is not an ApiError envelope") {
		val exception = requestFailure(HttpStatusCode.BadGateway, "<html>502 Bad Gateway</html>")

		exception.serverErrorCode().shouldBeNull()
	}

	test("serverErrorText names the profile a request named that the server does not have") {
		serverErrorText("PROFILE_NOT_FOUND", "qualifed") shouldBe
			LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, "qualifed")
	}

	test("serverErrorText leaves a missing profile to the caller's own message when the request named none") {
		serverErrorText("PROFILE_NOT_FOUND").shouldBeNull()
	}

	test("serverErrorText keys the three server rejections a user can act on") {
		serverErrorText("INVALID_CONFIGURATION") shouldBe
			LocalizableText.of(MessageKey.SERVER_INVALID_CONFIGURATION)
		serverErrorText("TIMESTAMP_NOT_ALLOWED") shouldBe
			LocalizableText.of(MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED)
		serverErrorText("CERTIFICATE_NOT_ALLOWED") shouldBe
			LocalizableText.of(MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED)
	}

	test("serverErrorText keys an upload larger than the server accepts, as a file or as a whole request") {
		serverErrorText("FILE_TOO_LARGE") shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
		serverErrorText("PAYLOAD_TOO_LARGE") shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
	}

	test("serverErrorText keys an operation the server no longer permits and a request over its rate limit") {
		serverErrorText("OPERATION_DISABLED") shouldBe LocalizableText.of(MessageKey.SERVER_OPERATION_DISABLED)
		serverErrorText("RATE_LIMIT_EXCEEDED") shouldBe LocalizableText.of(MessageKey.SERVER_RATE_LIMIT_EXCEEDED)
	}

	test("serverErrorText returns null for an unclassified code so the caller falls back to its own message") {
		serverErrorText("SIGNING_FAILED").shouldBeNull()
		serverErrorText("").shouldBeNull()
		serverErrorText(null).shouldBeNull()
	}

	test("serverErrorText leaves a refusal only one operation meets to that operation's own error") {
		serverErrorText("ENCRYPTED_DOCUMENT").shouldBeNull()
		serverErrorText("TIMESTAMP_ERROR").shouldBeNull()
		serverErrorText("REVOCATION_INFO_ERROR").shouldBeNull()
	}

	test("mapLeftSuspend transforms a Left through a suspending transform") {
		"boom".left().mapLeftSuspend { it.length } shouldBe 4.left()
	}

	test("mapLeftSuspend passes a Right through untouched") {
		42.right().mapLeftSuspend { "unused" } shouldBe 42.right()
	}
})

/**
 * Issue a request against a mock engine answering [status] with [body], and return the
 * `ResponseException` the `expectSuccess = true` client raises for it — the exact input
 * [serverErrorCode] is handed in production.
 */
private suspend fun requestFailure(status: HttpStatusCode, body: String): Throwable =
	runCatching {
		mockApiClient {
			respond(
				content = body,
				status = status,
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
			)
		}.get("https://omnisign.test/api/v1/anything")
	}.exceptionOrNull() ?: error("expected a non-2xx response to raise a ResponseException")
