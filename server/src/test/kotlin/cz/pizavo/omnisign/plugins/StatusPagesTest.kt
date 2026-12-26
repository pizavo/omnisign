package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.exception.OperationException
import cz.pizavo.omnisign.api.exception.RequestTooSlowException
import cz.pizavo.omnisign.api.exception.ServerBusyException
import cz.pizavo.omnisign.api.exception.TooManyDocumentRequestsException
import cz.pizavo.omnisign.api.exception.UploadTooSlowException
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.plugins.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import kotlin.reflect.typeOf

/**
 * Verifies [io.ktor.server.plugins.statuspages.StatusPages] error mapping for domain errors, Ktor's
 * own request exceptions, and generic exceptions.
 */
class StatusPagesTest : FunSpec({

	/** Install the error mapping, in [development] mode or not, in front of a route `/test` that runs [handler]. */
	fun ApplicationTestBuilder.configureTestApp(
		development: Boolean = false,
		handler: suspend RoutingContext.() -> Unit,
	) {
		application {
			configureSerialization()
			configureStatusPages(development = development)
			routing {
				get("/test") { handler() }
			}
		}
	}

	/** What the plugins log while [block] runs in a test application. */
	suspend fun logOf(block: suspend ApplicationTestBuilder.() -> Unit): List<ILoggingEvent> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		plugins.addAppender(appender)
		try {
			testApplication { block() }
		} finally {
			plugins.detachAppender(appender)
		}
		return appender.list.toList()
	}

	test("OperationException with SigningError.InvalidParameters returns 400") {
		testApplication {
			configureTestApp {
				throw OperationException(
					SigningError.InvalidParameters(text = LocalizableText.Literal("bad input"), details = "detail")
				)
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.BadRequest
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "INVALID_PARAMETERS"
			body.message shouldBe "bad input"
			body.details shouldBe "detail"
		}
	}

	test("OperationException with SigningError.CertificateRevoked returns 422 CERTIFICATE_REVOKED") {
		testApplication {
			configureTestApp {
				throw OperationException(SigningError.certificateRevoked("Jan Novák", details = "serial number: 42"))
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.UnprocessableEntity
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "CERTIFICATE_REVOKED"
			body.message shouldBe "The certificate issued to Jan Novák has been revoked or suspended, so the document " +
					"was not signed: the signature would not validate. Sign with another certificate"
			body.details shouldBe "serial number: 42"
		}
	}

	test("OperationException with SigningError.LockedDocument returns 422 LOCKED_DOCUMENT") {
		testApplication {
			configureTestApp {
				throw OperationException(SigningError.pdfLocked(details = "Reason : DocMDP dictionary"))
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.UnprocessableEntity
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "LOCKED_DOCUMENT"
			body.message shouldBe "The PDF does not accept further signatures: it was certified with no changes " +
					"allowed, or an earlier signature locked it. Ask its author for a copy without this restriction"
			body.details shouldBe "Reason : DocMDP dictionary"
		}
	}

	test("a document that takes up too much memory is refused with 422 OVERSIZED_DOCUMENT, whatever the operation") {
		listOf(SigningError.unpacksTooLarge(), ValidationError.unpacksTooLarge(), ArchivingError.unpacksTooLarge())
			.forEach { error ->
				testApplication {
					configureTestApp { throw OperationException(error) }
					val response = client.get("/test")
					response.status shouldBe HttpStatusCode.UnprocessableEntity
					val body = Json.decodeFromString<ApiError>(response.bodyAsText())
					body.error shouldBe "OVERSIZED_DOCUMENT"
					body.message shouldBe "The document would take up too much memory, so it was not processed"
				}
			}
	}

	test("OperationException with ValidationError.ValidationFailed returns 500") {
		testApplication {
			configureTestApp {
				throw OperationException(
					ValidationError.ValidationFailed(text = LocalizableText.Literal("engine error"))
				)
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.InternalServerError
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "VALIDATION_FAILED"
		}
	}

	test("OperationException with ValidationError.InvalidDocument returns 400 INVALID_DOCUMENT with the reason") {
		testApplication {
			configureTestApp {
				throw OperationException(
					ValidationError.invalidDocument(details = "Document format not recognized/handled")
				)
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.BadRequest
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "INVALID_DOCUMENT"
			body.message shouldBe "The file could not be read: it is not a valid PDF, it is damaged, or it needs a " +
					"password to open"
			body.details shouldBe "Document format not recognized/handled"
		}
	}

	test("OperationException with a document that takes too much computing time returns 422 DOCUMENT_TOO_COSTLY") {
		val details = "It takes more than 1m of computing time to check this document."
		listOf(
			ValidationError.documentTooCostly(details),
			ArchivingError.documentTooCostly(details),
			SigningError.documentTooCostly(details),
		).forEach { error ->
			testApplication {
				configureTestApp { throw OperationException(error) }
				val response = client.get("/test")
				response.status shouldBe HttpStatusCode.UnprocessableEntity
				val body = Json.decodeFromString<ApiError>(response.bodyAsText())
				body.error shouldBe "DOCUMENT_TOO_COSTLY"
				body.message shouldBe "The document takes too much computing time to check"
				body.details shouldBe details
			}
		}
	}

	test("OperationException with ValidationError.InvalidPolicy returns 500 and sends neither the server's policy file nor the reason") {
		val path = "/etc/omnisign/policies/strict-policy.xml"
		val reason = "cvc-elt.1.a: Cannot find the declaration of element 'NotAPolicy'."

		for (error in listOf(
			ValidationError.policyFileNotSet(),
			ValidationError.policyFileUnreadable(path),
			ValidationError.policyFileInvalid(path, reason),
		)) {
			testApplication {
				configureTestApp { throw OperationException(error) }
				val response = client.get("/test")
				response.status shouldBe HttpStatusCode.InternalServerError
				val text = response.bodyAsText()
				text shouldNotContain "strict-policy"
				text shouldNotContain "NotAPolicy"
				val body = Json.decodeFromString<ApiError>(text)
				body.error shouldBe "INVALID_POLICY"
				body.message shouldBe SERVER_POLICY_UNUSABLE
				body.details shouldBe null
			}
		}
	}

	test("OperationException with ValidationError.InvalidPolicy logs the policy file, the reason and the cause as an error") {
		val path = "/etc/omnisign/policies/strict-policy.xml"
		val reason = "cvc-elt.1.a: Cannot find the declaration of element 'NotAPolicy'."
		val cause = IllegalStateException("unmarshalling failed")
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		plugins.addAppender(appender)
		try {
			testApplication {
				configureTestApp { throw OperationException(ValidationError.policyFileInvalid(path, reason, cause)) }
				client.get("/test").status shouldBe HttpStatusCode.InternalServerError
			}
		} finally {
			plugins.detachAppender(appender)
		}

		val logged = appender.list.single { it.formattedMessage.startsWith("INVALID_POLICY") }
		logged.level shouldBe Level.ERROR
		logged.formattedMessage shouldContain path
		logged.formattedMessage shouldContain reason
		logged.throwableProxy.shouldNotBeNull().message shouldBe "unmarshalling failed"
	}

	test("BadRequestException returns 400") {
		testApplication {
			configureTestApp {
				throw MissingRequestParameterException("profile")
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.BadRequest
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "BAD_REQUEST"
			body.message shouldBe "Request parameter profile is missing"
		}
	}

	test("a request that Ktor refuses for another mistake is answered and logged in Ktor's words, not the cause's") {
		val cause = NumberFormatException("For input string: \"abc\"")
		val logged = logOf {
			configureTestApp { throw BadRequestException("Request parameter page could not be converted", cause) }
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.BadRequest
			Json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe
				ApiError(error = "BAD_REQUEST", message = "Request parameter page could not be converted")
		}

		logged.map { it.formattedMessage } shouldBe listOf("BAD_REQUEST: Request parameter page could not be converted")
		logged.single().throwableProxy.shouldBeNull()
	}

	test("text the server itself cannot decode, such as an identity provider's answer, stays a fault of the server") {
		val cause = URLDecodeException("Wrong HEX escape: %zz, in access_token=%zz, at 13")
		val logged = logOf {
			configureTestApp { throw cause }
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.InternalServerError
			Json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe
				ApiError(error = "INTERNAL_ERROR", message = "An unexpected error occurred")
		}

		logged.single().level shouldBe Level.ERROR
		logged.single().throwableProxy.shouldNotBeNull().message shouldBe cause.message
	}

	test("NotFoundException returns 404") {
		testApplication {
			configureTestApp {
				throw NotFoundException()
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.NotFound
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "NOT_FOUND"
			body.message shouldBe "Resource not found"
		}
	}

	test("UnsupportedMediaTypeException returns 415") {
		testApplication {
			configureTestApp {
				throw UnsupportedMediaTypeException(ContentType.Text.Plain)
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.UnsupportedMediaType
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "UNSUPPORTED_MEDIA_TYPE"
			body.message shouldBe "Content type text/plain is not supported"
		}
	}

	test("CannotTransformContentToTypeException returns 415") {
		testApplication {
			configureTestApp {
				throw CannotTransformContentToTypeException(typeOf<ApiError>())
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.UnsupportedMediaType
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "UNSUPPORTED_MEDIA_TYPE"
		}
	}

	test("PayloadTooLargeException returns 413") {
		testApplication {
			configureTestApp {
				throw PayloadTooLargeException(1024)
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.PayloadTooLarge
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "PAYLOAD_TOO_LARGE"
			body.message shouldBe "Request is larger than the limit of 1024 bytes"
		}
	}

	test("generic exception returns 500") {
		testApplication {
			configureTestApp {
				throw RuntimeException("unexpected")
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.InternalServerError
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "INTERNAL_ERROR"
		}
	}

	test("generic exception omits details in non-development mode") {
		testApplication {
			configureTestApp(development = false) {
				throw RuntimeException("internal-detail-should-not-leak")
			}
			val response = client.get("/test")
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.details shouldBe null
		}
	}

	test("generic exception includes details in development mode") {
		testApplication {
			configureTestApp(development = true) {
				throw RuntimeException("dev-mode-debug-detail")
			}
			val response = client.get("/test")
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.details shouldBe "dev-mode-debug-detail"
		}
	}

	test("429 TooManyRequests status returns RATE_LIMIT_EXCEEDED JSON body") {
		testApplication {
			application {
				configureSerialization()
				configureStatusPages()
				routing {
					get("/test") {
						call.respond(HttpStatusCode.TooManyRequests)
					}
				}
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.TooManyRequests
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "RATE_LIMIT_EXCEEDED"
		}
	}

	test("a document of a client that has as many here as it may returns 429 with a code of its own and Retry-After") {
		testApplication {
			configureTestApp { throw TooManyDocumentRequestsException(limit = 7) }

			val response = client.get("/test")

			response.status shouldBe HttpStatusCode.TooManyRequests
			response.headers.getAll(HttpHeaders.RetryAfter) shouldBe listOf("10")
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "TOO_MANY_DOCUMENT_REQUESTS"
			body.message shouldContain "at most 7 documents from one client at a time"
			body.message shouldContain "Send this one again"
		}
	}

	test("a document the server has no place for returns 503 SERVER_BUSY and Retry-After") {
		testApplication {
			configureTestApp { throw ServerBusyException() }

			val response = client.get("/test")

			response.status shouldBe HttpStatusCode.ServiceUnavailable
			response.headers.getAll(HttpHeaders.RetryAfter) shouldBe listOf("10")
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "SERVER_BUSY"
			body.message shouldContain "Send this one again"
		}
	}

	test("an upload that stopped or was too slow returns 408 UPLOAD_TOO_SLOW") {
		testApplication {
			configureTestApp { throw UploadTooSlowException() }

			val response = client.get("/test")

			response.status shouldBe HttpStatusCode.RequestTimeout
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "UPLOAD_TOO_SLOW"
			body.message shouldContain "send the document again"
		}
	}

	test("a request without an upload that did not arrive in time returns 408 REQUEST_TOO_SLOW") {
		testApplication {
			configureTestApp { throw RequestTooSlowException() }

			val response = client.get("/test")

			response.status shouldBe HttpStatusCode.RequestTimeout
			val body = Json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "REQUEST_TOO_SLOW"
			body.message shouldContain "send it again"
		}
	}
})

