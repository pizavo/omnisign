package cz.pizavo.omnisign.plugins

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.api.exception.OperationException
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.UnreadableTrustedCertificate
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.plugins.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Verifies which of an error's words [configureStatusPages] sends to the client and which it only
 * logs: a fault of the server is explained in the server's log, a fault of the request in the answer.
 */
class StatusPagesDetailsTest : FunSpec({

	val text = LocalizableText.Literal("It failed")
	val details = "/etc/omnisign/seal.p12 (Permission denied)"
	val cause = IllegalStateException("the cause")

	val serverFaults = mapOf(
		SigningError.TokenAccessError(text, details, cause) to HttpStatusCode.ServiceUnavailable,
		SigningError.TimestampError(text, details, cause) to HttpStatusCode.BadGateway,
		SigningError.SigningFailed(text, details, cause) to HttpStatusCode.InternalServerError,
		ValidationError.ValidationFailed(text, details, cause) to HttpStatusCode.InternalServerError,
		ArchivingError.RevocationInfoError(text, details, cause) to HttpStatusCode.BadGateway,
		ArchivingError.ExtensionFailed(text, details, cause) to HttpStatusCode.InternalServerError,
		ArchivingError.TimestampFailed(text, details, cause) to HttpStatusCode.BadGateway,
		ConfigurationError.LoadFailed(text, details, cause) to HttpStatusCode.InternalServerError,
		ConfigurationError.SaveFailed(text, details, cause) to HttpStatusCode.InternalServerError,
		TrustStoreError.StorageFailed(text, details, cause) to HttpStatusCode.InternalServerError,
	)

	/** The answer to a request that fails with [failure], and what the server logs of it meanwhile. */
	suspend fun answerTo(failure: Throwable, development: Boolean = false): Pair<HttpResponse, List<ILoggingEvent>> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val plugins = LoggerFactory.getLogger("cz.pizavo.omnisign.plugins") as Logger
		lateinit var response: HttpResponse
		plugins.addAppender(appender)
		try {
			testApplication {
				application {
					configureSerialization()
					configureStatusPages(development = development)
					routing { get("/test") { throw failure } }
				}
				response = client.get("/test")
				response.bodyAsText()
			}
		} finally {
			plugins.detachAppender(appender)
		}
		return response to appender.list.toList()
	}

	/** The error this answer carries. */
	suspend fun HttpResponse.error(): ApiError = Json.decodeFromString(bodyAsText())

	test("a fault of the server is sent without its details, which the log gives with the error and its cause") {
		serverFaults.forEach { (error, status) ->
			withClue(error::class.simpleName) {
				val (response, logged) = answerTo(OperationException(error))

				response.status shouldBe status
				response.bodyAsText() shouldNotContain "seal.p12"
				response.error().message shouldBe "It failed"
				response.error().details.shouldBeNull()
				val line = logged.single { it.formattedMessage.startsWith(response.error().error) }
				line.level shouldBe Level.WARN
				line.formattedMessage shouldContain "It failed"
				line.formattedMessage shouldContain details
				line.throwableProxy.shouldNotBeNull().message shouldBe "the cause"
			}
		}
	}

	test("a fault of the server without details is logged by its message alone") {
		val (response, logged) = answerTo(OperationException(SigningError.SigningFailed(text)))

		response.error().details.shouldBeNull()
		logged.map { it.formattedMessage } shouldBe listOf("SIGNING_FAILED: It failed")
	}

	test("a missing keystore is reported without its path, which the log gives") {
		val missing = SigningError.fileNotFound("/etc/omnisign/seal.p12")

		listOf(false, true).forEach { development ->
			withClue("development = $development") {
				val (response, logged) = answerTo(OperationException(missing), development)

				response.status shouldBe HttpStatusCode.ServiceUnavailable
				response.error() shouldBe ApiError(error = "TOKEN_ACCESS_ERROR", message = SERVER_KEYSTORE_MISSING)
				logged.single().formattedMessage shouldContain "/etc/omnisign/seal.p12"
			}
		}
	}

	test("an unreadable trust store is reported without its path, which the log gives with the remedy") {
		val unreadable = TrustStoreError.indexUnreadable("/srv/trusted-certs/contents.cbor")

		listOf(false, true).forEach { development ->
			withClue("development = $development") {
				val (response, logged) = answerTo(OperationException(unreadable), development)

				response.status shouldBe HttpStatusCode.InternalServerError
				response.error() shouldBe ApiError(error = "TRUST_STORE_FAILED", message = SERVER_TRUST_STORE_UNREADABLE)
				val line = logged.single().formattedMessage
				line shouldContain "/srv/trusted-certs/contents.cbor"
				line shouldContain "restore the file from a backup"
			}
		}
	}

	test("an unreadable trusted certificate is reported without its name, which the log gives with its file") {
		val unreadable = TrustStoreError.certificatesUnreadable(
			listOf(UnreadableTrustedCertificate("sha256:ab", "CN=Internal Root", "/srv/trusted-certs/ab.der: damaged")),
		)

		val (response, logged) = answerTo(OperationException(unreadable))

		response.status shouldBe HttpStatusCode.InternalServerError
		response.error() shouldBe
			ApiError(error = "TRUST_STORE_FAILED", message = SERVER_TRUSTED_CERTIFICATE_UNREADABLE)
		val line = logged.single().formattedMessage
		line shouldContain "CN=Internal Root"
		line shouldContain "/srv/trusted-certs/ab.der: damaged"
	}

	test("development mode sends the details of a fault of the server") {
		serverFaults.keys.forEach { error: OperationError ->
			withClue(error::class.simpleName) {
				answerTo(OperationException(error), development = true).first.error().details shouldBe details
			}
		}
	}

	test("a fault of the request is sent with its details, which tell the caller what to change") {
		listOf(
			SigningError.ExpiredAlgorithm(text, "Choose another hash algorithm"),
			SigningError.ExpiredKey(text, "Choose another hash algorithm"),
			SigningError.EncryptedDocument(text, "Choose another hash algorithm"),
			ConfigurationError.InvalidConfiguration(text, "Choose another hash algorithm"),
		).forEach { error ->
			withClue(error::class.simpleName) {
				val (response, logged) = answerTo(OperationException(error))

				response.error().details shouldBe "Choose another hash algorithm"
				val line = logged.single()
				line.level shouldBe Level.WARN
				line.formattedMessage shouldBe "${response.error().error}: It failed"
			}
		}
	}

	test("an expired signing key is a request that cannot be processed, with a code of its own") {
		val expired = SigningError.expiredKey("RSA", 1024, "2019-10-01", "Sign with another certificate")

		val (response, _) = answerTo(OperationException(expired))

		response.status shouldBe HttpStatusCode.UnprocessableEntity
		response.error() shouldBe
			ApiError(error = "EXPIRED_KEY", message = expired.message, details = "Sign with another certificate")
	}

	test("a certificate outside its dates cannot be signed with, and an expired one names the setting that allows it") {
		val expired = SigningError.certificateExpired("Example Seal", "2026-10-01, 10:00:00 (+02:00)")
		val notYetValid = SigningError.certificateNotYetValid("Example Seal", "2027-10-01, 10:00:00 (+02:00)")

		val (response, logged) = answerTo(OperationException(expired))
		val (tooEarly, _) = answerTo(OperationException(notYetValid))

		response.status shouldBe HttpStatusCode.UnprocessableEntity
		response.error() shouldBe ApiError(
			error = "CERTIFICATE_EXPIRED", message = expired.message, details = SERVER_EXPIRED_CERTIFICATE_SETTING,
		)
		logged.single().formattedMessage shouldBe "CERTIFICATE_EXPIRED: ${expired.message}"
		tooEarly.status shouldBe HttpStatusCode.UnprocessableEntity
		tooEarly.error() shouldBe ApiError(error = "CERTIFICATE_NOT_YET_VALID", message = notYetValid.message)
	}

	test("a level that would add nothing to the document is refused as unprocessable, with a code of its own") {
		listOf(ArchivingError.signaturesAboveTarget(), ArchivingError.targetLevelNotHigher()).forEach { refusal ->
			val (response, _) = answerTo(OperationException(refusal))

			response.status shouldBe HttpStatusCode.UnprocessableEntity
			response.error() shouldBe ApiError(error = "TARGET_LEVEL_NOT_HIGHER", message = refusal.message)
		}
	}

	test("a timestamp that would take long-term data away is refused as unprocessable, with a code of its own") {
		val refusal = ArchivingError.longTermDataLost()

		val (response, _) = answerTo(OperationException(refusal))

		response.status shouldBe HttpStatusCode.UnprocessableEntity
		response.error() shouldBe ApiError(error = "LONG_TERM_DATA_LOST", message = refusal.message)
	}

	test("a document whose signatures stand in the way is refused as unprocessable, with a code of its own") {
		mapOf(
			ArchivingError.signaturesBroken(details = "Jane") to
				ApiError("SIGNATURES_BROKEN", ArchivingError.signaturesBroken().message, details = "Jane"),
			SigningError.earlierCertificateExpired("Jane", "2026-05-01").let {
				it to ApiError(error = "EARLIER_CERTIFICATE_EXPIRED", message = it.message)
			},
		).forEach { (refusal, answer) ->
			val (response, _) = answerTo(OperationException(refusal))

			response.status shouldBe HttpStatusCode.UnprocessableEntity
			response.error() shouldBe answer
		}
	}

	test("an illegal argument in the server's own code is an error of the server, logged and not sent") {
		val fault = IllegalArgumentException("Illegal char <:> at index 2: C:\\omnisign\\seal.p12")

		val (response, logged) = answerTo(fault)

		response.status shouldBe HttpStatusCode.InternalServerError
		response.bodyAsText() shouldNotContain "seal.p12"
		response.error().error shouldBe "INTERNAL_ERROR"
		val line = logged.single()
		line.level shouldBe Level.ERROR
		line.throwableProxy.shouldNotBeNull().message shouldBe fault.message
	}

	test("a bad request is answered with the reason and logged as no error of the server") {
		val (response, logged) = answerTo(BadRequestException("The page is not a number"))

		response.status shouldBe HttpStatusCode.BadRequest
		response.error().message shouldBe "The page is not a number"
		logged.filter { it.level == Level.ERROR }.shouldBeEmpty()
	}
})
