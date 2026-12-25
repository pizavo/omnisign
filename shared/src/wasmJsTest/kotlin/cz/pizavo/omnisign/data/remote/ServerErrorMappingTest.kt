package cz.pizavo.omnisign.data.remote

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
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
 * reading the server's error code off a failed request, keying the codes a user can act on, and naming
 * the server's upload limit, read from its capabilities, when it refuses a document as larger than
 * that.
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

	test("serverErrorText keys a document that unpacks to more than the server reads from one") {
		serverErrorText("OVERSIZED_DOCUMENT") shouldBe LocalizableText.of(MessageKey.DOCUMENT_UNPACKS_TOO_LARGE)
	}

	test("serverErrorText keys a document that takes the server too much computing time") {
		serverErrorText("DOCUMENT_TOO_COSTLY") shouldBe LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
	}

	test("serverErrorText keys an upload larger than the server accepts, as a file or as a whole request") {
		serverErrorText("FILE_TOO_LARGE") shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
		serverErrorText("PAYLOAD_TOO_LARGE") shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
	}

	test("serverErrorText names the most the server accepts with an upload larger than that, when it is known") {
		serverErrorText("FILE_TOO_LARGE", maxFileSize = 50L shl 20) shouldBe
			LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, "50 MB")
		serverErrorText("PAYLOAD_TOO_LARGE", maxFileSize = 100L shl 20) shouldBe
			LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, "100 MB")
	}

	test("serverErrorText names no upload limit with a refusal of anything else") {
		serverErrorText("RATE_LIMIT_EXCEEDED", maxFileSize = 1024) shouldBe
			LocalizableText.of(MessageKey.SERVER_RATE_LIMIT_EXCEEDED)
		serverErrorText("SIGNING_FAILED", maxFileSize = 1024).shouldBeNull()
	}

	test("uploadLimitFor reads the server's capabilities for an upload larger than it accepts, and for nothing else") {
		var reads = 0
		val capabilities = object : CapabilitiesRepository {
			override suspend fun get(): OperationResult<CapabilitiesResponse> {
				reads++
				return CapabilitiesResponse(
					allowedOperations = listOf("VALIDATE"),
					profiles = emptyList(),
					maxFileSize = 50L shl 20,
					authEnabled = false,
				).right()
			}
		}

		capabilities.uploadLimitFor("FILE_TOO_LARGE") shouldBe (50L shl 20)
		capabilities.uploadLimitFor("PAYLOAD_TOO_LARGE") shouldBe (50L shl 20)
		capabilities.uploadLimitFor("RATE_LIMIT_EXCEEDED").shouldBeNull()
		capabilities.uploadLimitFor(null).shouldBeNull()
		reads shouldBe 2
	}

	test("uploadLimitFor leaves the limit unknown when the server's capabilities cannot be read") {
		val capabilities = object : CapabilitiesRepository {
			override suspend fun get(): OperationResult<CapabilitiesResponse> =
				ConfigurationError.loadFromServerFailed().left()
		}

		capabilities.uploadLimitFor("FILE_TOO_LARGE").shouldBeNull()
	}

	test("serverErrorText keys an operation the server no longer permits and a request over its rate limit") {
		serverErrorText("OPERATION_DISABLED") shouldBe LocalizableText.of(MessageKey.SERVER_OPERATION_DISABLED)
		serverErrorText("RATE_LIMIT_EXCEEDED") shouldBe LocalizableText.of(MessageKey.SERVER_RATE_LIMIT_EXCEEDED)
	}

	test("serverErrorText keys a document the server has no place for and an upload it gave up as too slow") {
		serverErrorText("TOO_MANY_DOCUMENT_REQUESTS") shouldBe LocalizableText.of(MessageKey.SERVER_TOO_MANY_DOCUMENTS)
		serverErrorText("SERVER_BUSY") shouldBe LocalizableText.of(MessageKey.SERVER_BUSY)
		serverErrorText("UPLOAD_TOO_SLOW") shouldBe LocalizableText.of(MessageKey.SERVER_UPLOAD_TOO_SLOW)
	}

	test("serverErrorText sends the user to the administrator when the server cannot read its trusted certificates") {
		serverErrorText("TRUST_STORE_FAILED") shouldBe LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
	}

	test("serverErrorText returns null for an unclassified code so the caller falls back to its own message") {
		serverErrorText("SIGNING_FAILED").shouldBeNull()
		serverErrorText("VALIDATION_FAILED").shouldBeNull()
		serverErrorText("EXTENSION_FAILED").shouldBeNull()
		serverErrorText("INTERNAL_ERROR").shouldBeNull()
		serverErrorText("").shouldBeNull()
		serverErrorText(null).shouldBeNull()
	}

	test("serverErrorText leaves a refusal only one operation meets to that operation's own error") {
		serverErrorText("ENCRYPTED_DOCUMENT").shouldBeNull()
		serverErrorText("TIMESTAMP_ERROR").shouldBeNull()
		serverErrorText("REVOCATION_INFO_ERROR").shouldBeNull()
		serverErrorText("CERTIFICATE_REVOKED").shouldBeNull()
		serverErrorText("TOKEN_ACCESS_ERROR").shouldBeNull()
		serverErrorText("INVALID_PARAMETERS").shouldBeNull()
		serverErrorText("INVALID_POLICY").shouldBeNull()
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
