package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.exception.FileTooLargeException
import cz.pizavo.omnisign.api.exception.FormFieldsTooLargeException
import cz.pizavo.omnisign.api.exception.MalformedMultipartException
import cz.pizavo.omnisign.api.exception.MultipleFilePartsException
import cz.pizavo.omnisign.api.exception.OperationException
import cz.pizavo.omnisign.api.exception.RequestTooSlowException
import cz.pizavo.omnisign.api.exception.ServerBusyException
import cz.pizavo.omnisign.api.exception.TooManyDocumentRequestsException
import cz.pizavo.omnisign.api.exception.TooManyPartsException
import cz.pizavo.omnisign.api.exception.UploadTooSlowException
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.domain.model.error.*
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*

private val logger = KotlinLogging.logger {}

/**
 * The message a [ValidationError.InvalidPolicy] is answered with, in place of its own, which names
 * the server's policy file.
 */
internal const val SERVER_POLICY_UNUSABLE =
	"The server's validation policy cannot be used. The server's log says which file it is and why."

/**
 * The details that an error about an expired signing certificate is answered with, as its message names no setting.
 */
internal const val SERVER_EXPIRED_CERTIFICATE_SETTING =
	"The server signs with an expired certificate only when its signing.yml sets validation.allowExpiredCertificate " +
		"to true, globally or in the profile. Such a signature fails validation."

/**
 * The message an error about a missing signing keystore is answered with, in place of its own, which
 * gives the path of the server's keystore.
 */
internal const val SERVER_KEYSTORE_MISSING =
	"The server's signing keystore does not exist. The server's log says which file it is."

/**
 * The message an error about an unreadable trust store is answered with, in place of its own, which
 * gives the path of the store's index and tells whoever runs the server how to repair it.
 */
internal const val SERVER_TRUST_STORE_UNREADABLE =
	"The server's trust store cannot be read. The server's log says which file it is and how to repair it."

/**
 * The message an error about trusted certificates that cannot be read is answered with, in place of its own,
 * which names them and says to remove them and add them again: only whoever runs the server can do that.
 */
internal const val SERVER_TRUSTED_CERTIFICATE_UNREADABLE =
	"The server cannot read one or more of its trusted certificates. The server's log says which and why."

/**
 * The message a request is answered with whose URL holds a `%` that begins no escape, in place of
 * Ktor's, whose words differ between the engines and may quote the URL: at `/auth/callback` the query
 * holds an authorization code and a `state`.
 */
internal const val MALFORMED_URL =
	"The URL of the request is not encoded correctly: each % in it has to be followed by two hexadecimal digits"

/**
 * After how many seconds `Retry-After` tells a client to send a document again that the server had no
 * place for. Most documents are answered within seconds, and each answer frees a place.
 */
internal const val DOCUMENT_RETRY_AFTER_SECONDS = 10

/**
 * Install Ktor [StatusPages] plugin that maps domain [OperationError] subtypes and
 * common exceptions to structured JSON error responses with appropriate HTTP status codes.
 *
 * In addition to exception handlers, a status-code handler for [HttpStatusCode.TooManyRequests]
 * ensures that responses produced by the [io.ktor.server.plugins.ratelimit.RateLimit] plugin
 * also carry a JSON [ApiError] body consistent with the rest of the API. The standard
 * `Retry-After` and `X-RateLimit-*` headers set by the rate limiter are preserved. Ktor calls no such
 * handler for the answer to an exception, so the 429 of a [TooManyDocumentRequestsException] keeps its
 * own code and message.
 *
 * Ktor's own request exceptions — [BadRequestException], [NotFoundException],
 * [UnsupportedMediaTypeException], [CannotTransformContentToTypeException], and
 * [PayloadTooLargeException] — are answered with the 4xx status Ktor's engine gives them when
 * no handler claims them (see [io.ktor.server.engine.defaultExceptionStatusCode]). Without
 * handlers of their own, the catch-all [Throwable] handler would answer them with 500, for
 * instance a request to an upload route whose body is not `multipart/form-data`. A route that
 * finds a field of the request wrong answers it itself or throws [BadRequestException]: any other
 * exception, an [IllegalArgumentException] included, counts as a fault of the server. So does a bare
 * [URLDecodeException], which comes from text the server decodes itself, such as an identity
 * provider's answer: Ktor wraps the one about the request's URL in a [BadRequestException].
 *
 * @param development When `true`, an answer with a 5xx status carries the reason of the fault in
 *   its `details` field, easing local debugging: the exception's message, or the details of the
 *   [OperationError]. When `false` (production / non-development deployments) the field is `null`
 *   there, to avoid leaking internal exception messages (file paths, token names, library
 *   internals, etc.) to clients. The server's log has the reason and the cause regardless of this
 *   flag, of an unhandled exception at ERROR level and of an [OperationError] at WARN level.
 */
fun Application.configureStatusPages(development: Boolean = false) {
	install(StatusPages) {
		status(HttpStatusCode.TooManyRequests) { call, status ->
			call.respond(
				status,
				ApiError(
					error = "RATE_LIMIT_EXCEEDED",
					message = "Too many requests — please slow down and try again later.",
				),
			)
		}
		exception<OperationException> { call, cause ->
			call.respondOperationError(cause.operationError, development)
		}
		exception<FileTooLargeException> { call, cause ->
			logger.warn { "File too large: ${cause.message}" }
			call.respond(
				HttpStatusCode.PayloadTooLarge,
				ApiError(
					error = "FILE_TOO_LARGE",
					message = cause.message ?: "Uploaded file exceeds the maximum allowed size",
				),
			)
		}
		exception<MultipleFilePartsException> { call, cause ->
			logger.warn { "Rejected multipart request with multiple file parts" }
			call.respond(
				HttpStatusCode.BadRequest,
				ApiError(
					error = "TOO_MANY_FILES",
					message = cause.message ?: "Exactly one file part is expected",
				),
			)
		}
		exception<TooManyPartsException> { call, cause ->
			logger.warn { "Rejected multipart request with more than ${cause.maxParts} parts" }
			call.respond(
				HttpStatusCode.BadRequest,
				ApiError(
					error = "TOO_MANY_PARTS",
					message = cause.message ?: "The request carries too many multipart parts",
				),
			)
		}
		exception<FormFieldsTooLargeException> { call, cause ->
			logger.warn { "Rejected multipart request whose form fields exceed ${cause.maxBytes} bytes" }
			call.respond(
				HttpStatusCode.PayloadTooLarge,
				ApiError(
					error = "FORM_FIELDS_TOO_LARGE",
					message = cause.message ?: "The form fields of the request are too large",
				),
			)
		}
		exception<MalformedMultipartException> { call, cause ->
			logger.warn { "Rejected malformed multipart request: ${cause.message}" }
			call.respond(
				HttpStatusCode.BadRequest,
				ApiError(
					error = "MALFORMED_MULTIPART",
					message = cause.message ?: "The multipart body is malformed",
				),
			)
		}
		exception<TooManyDocumentRequestsException> { call, cause ->
			call.response.header(HttpHeaders.RetryAfter, DOCUMENT_RETRY_AFTER_SECONDS)
			call.respondRequestError(HttpStatusCode.TooManyRequests, "TOO_MANY_DOCUMENT_REQUESTS", cause)
		}
		exception<ServerBusyException> { call, cause ->
			call.response.header(HttpHeaders.RetryAfter, DOCUMENT_RETRY_AFTER_SECONDS)
			call.respondRequestError(HttpStatusCode.ServiceUnavailable, "SERVER_BUSY", cause)
		}
		exception<UploadTooSlowException> { call, cause ->
			call.respondRequestError(HttpStatusCode.RequestTimeout, "UPLOAD_TOO_SLOW", cause)
		}
		exception<RequestTooSlowException> { call, cause ->
			call.respondRequestError(HttpStatusCode.RequestTimeout, "REQUEST_TOO_SLOW", cause)
		}
		exception<BadRequestException> { call, cause ->
			call.respondRequestError(HttpStatusCode.BadRequest, "BAD_REQUEST", cause)
		}
		exception<NotFoundException> { call, cause ->
			call.respondRequestError(HttpStatusCode.NotFound, "NOT_FOUND", cause)
		}
		exception<UnsupportedMediaTypeException> { call, cause ->
			call.respondRequestError(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE", cause)
		}
		exception<CannotTransformContentToTypeException> { call, cause ->
			call.respondRequestError(HttpStatusCode.UnsupportedMediaType, "UNSUPPORTED_MEDIA_TYPE", cause)
		}
		exception<PayloadTooLargeException> { call, cause ->
			call.respondRequestError(HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE", cause)
		}
		exception<Throwable> { call, cause ->
			logger.error(cause) { "Unhandled exception" }
			call.respond(
				HttpStatusCode.InternalServerError,
				ApiError(
					error = "INTERNAL_ERROR",
					message = "An unexpected error occurred",
					details = if (development) cause.message else null,
				),
			)
		}
	}
}

/**
 * Answer a request that Ktor or the server itself rejected with [cause] with [status] and an [ApiError]
 * carrying [errorCode] and the cause's message, which Ktor itself would send as the response body, or
 * [MALFORMED_URL] when [status] is `400` and the request's URL cannot be decoded. That is read off the
 * URL, since Ktor's exceptions about it have no type in common. The log gets one line with the same words.
 */
private suspend fun ApplicationCall.respondRequestError(status: HttpStatusCode, errorCode: String, cause: Throwable) {
	val malformedUrl = status == HttpStatusCode.BadRequest && runCatching { request.uri.decodeURLPart() }.isFailure
	val message = if (malformedUrl) MALFORMED_URL else cause.message ?: status.description
	logger.warn { "$errorCode: $message" }
	respond(status, ApiError(error = errorCode, message = message))
}

/**
 * Map a domain [OperationError] to the appropriate HTTP status code and [ApiError] body.
 *
 * The details of an error with a 4xx status tell the caller what to change, so the answer carries
 * them. Those of an error with a 5xx status are often the message of an exception that names the
 * server's files, tokens or libraries, and no caller can act on them. They are logged at WARN level
 * with the error and its cause, and sent only in [development] mode.
 *
 * A [ValidationError.InvalidPolicy] can only be about the policy file that the server's own
 * `signing.yml` names, since no request can name one, so no caller can do anything about it. It is
 * answered with 500 and [SERVER_POLICY_UNUSABLE] alone, without DSS's reason, and logged at ERROR
 * level with the file, the reason and the cause, for the operator who has to fix the file. Nor can a
 * request name the keystore the server signs with or its trust store. An error that says that the keystore
 * is missing, or that the store's index or some of its certificates cannot be read, is therefore answered
 * with [SERVER_KEYSTORE_MISSING], [SERVER_TRUST_STORE_UNREADABLE] or [SERVER_TRUSTED_CERTIFICATE_UNREADABLE],
 * while the log gives the error's own message ([messageForCaller]).
 */
private suspend fun ApplicationCall.respondOperationError(error: OperationError, development: Boolean) {
	val (status, errorType) = when (error) {
		is SigningError.InvalidParameters -> HttpStatusCode.BadRequest to "INVALID_PARAMETERS"
		is SigningError.TokenAccessError -> HttpStatusCode.ServiceUnavailable to "TOKEN_ACCESS_ERROR"
		is SigningError.TimestampError -> HttpStatusCode.BadGateway to "TIMESTAMP_ERROR"
		is SigningError.ExpiredAlgorithm -> HttpStatusCode.UnprocessableEntity to "EXPIRED_ALGORITHM"
		is SigningError.ExpiredKey -> HttpStatusCode.UnprocessableEntity to "EXPIRED_KEY"
		is SigningError.ExpiredCertificate -> HttpStatusCode.UnprocessableEntity to "CERTIFICATE_EXPIRED"
		is SigningError.CertificateNotYetValid -> HttpStatusCode.UnprocessableEntity to "CERTIFICATE_NOT_YET_VALID"
		is SigningError.CertificateRevoked -> HttpStatusCode.UnprocessableEntity to "CERTIFICATE_REVOKED"
		is SigningError.EarlierCertificateExpired ->
			HttpStatusCode.UnprocessableEntity to "EARLIER_CERTIFICATE_EXPIRED"
		is SigningError.SigningFailed -> HttpStatusCode.InternalServerError to "SIGNING_FAILED"
		is SigningError.EncryptedDocument -> HttpStatusCode.UnprocessableEntity to "ENCRYPTED_DOCUMENT"
		is SigningError.LockedDocument -> HttpStatusCode.UnprocessableEntity to "LOCKED_DOCUMENT"
		is SigningError.MalformedDocument -> HttpStatusCode.BadRequest to "MALFORMED_DOCUMENT"
		is SigningError.OversizedDocument -> HttpStatusCode.UnprocessableEntity to "OVERSIZED_DOCUMENT"
		is SigningError.DocumentTooCostly -> HttpStatusCode.UnprocessableEntity to "DOCUMENT_TOO_COSTLY"

		is ValidationError.InvalidDocument -> HttpStatusCode.BadRequest to "INVALID_DOCUMENT"
		is ValidationError.OversizedDocument -> HttpStatusCode.UnprocessableEntity to "OVERSIZED_DOCUMENT"
		is ValidationError.DocumentTooCostly -> HttpStatusCode.UnprocessableEntity to "DOCUMENT_TOO_COSTLY"
		is ValidationError.InvalidPolicy -> HttpStatusCode.InternalServerError to "INVALID_POLICY"
		is ValidationError.ValidationFailed -> HttpStatusCode.InternalServerError to "VALIDATION_FAILED"

		is ArchivingError.RevocationInfoError -> HttpStatusCode.BadGateway to "REVOCATION_INFO_ERROR"
		is ArchivingError.ExtensionFailed -> HttpStatusCode.InternalServerError to "EXTENSION_FAILED"
		is ArchivingError.TargetLevelNotHigher -> HttpStatusCode.UnprocessableEntity to "TARGET_LEVEL_NOT_HIGHER"
		is ArchivingError.LongTermDataLost -> HttpStatusCode.UnprocessableEntity to "LONG_TERM_DATA_LOST"
		is ArchivingError.SignaturesBroken -> HttpStatusCode.UnprocessableEntity to "SIGNATURES_BROKEN"
		is ArchivingError.TimestampFailed -> HttpStatusCode.BadGateway to "TIMESTAMP_FAILED"
		is ArchivingError.RenewalStatusUndeterminable -> HttpStatusCode.UnprocessableEntity to "RENEWAL_STATUS_UNDETERMINABLE"
		is ArchivingError.EncryptedDocument -> HttpStatusCode.UnprocessableEntity to "ENCRYPTED_DOCUMENT"
		is ArchivingError.MalformedDocument -> HttpStatusCode.BadRequest to "MALFORMED_DOCUMENT"
		is ArchivingError.OversizedDocument -> HttpStatusCode.UnprocessableEntity to "OVERSIZED_DOCUMENT"
		is ArchivingError.DocumentTooCostly -> HttpStatusCode.UnprocessableEntity to "DOCUMENT_TOO_COSTLY"

		is ConfigurationError.LoadFailed -> HttpStatusCode.InternalServerError to "CONFIG_LOAD_FAILED"
		is ConfigurationError.SaveFailed -> HttpStatusCode.InternalServerError to "CONFIG_SAVE_FAILED"
		is ConfigurationError.InvalidConfiguration -> HttpStatusCode.UnprocessableEntity to "INVALID_CONFIGURATION"

		is TrustStoreError.NotFound -> HttpStatusCode.NotFound to "TRUST_CERT_NOT_FOUND"
		is TrustStoreError.ParseFailed -> HttpStatusCode.BadRequest to "INVALID_CERTIFICATE"
		is TrustStoreError.StorageFailed -> HttpStatusCode.InternalServerError to "TRUST_STORE_FAILED"
	}

	val explained = "$errorType: ${error.message}${error.details?.let { ": $it" }.orEmpty()}"
	if (error is ValidationError.InvalidPolicy) {
		logger.error(error.cause) { explained }
		respond(status, ApiError(error = errorType, message = SERVER_POLICY_UNUSABLE))
		return
	}
	val serverFault = status.value >= HttpStatusCode.InternalServerError.value
	if (serverFault) {
		logger.warn(error.cause) { explained }
	} else {
		logger.warn { "$errorType: ${error.message}" }
	}
	respond(
		status,
		ApiError(
			error = errorType,
			message = error.messageForCaller() ?: error.message,
			details = error.detailsForCaller().takeIf { development || !serverFault },
		),
	)
}

/** The details to answer with: this error's own, or for an expired certificate the server's setting that allows it. */
private fun OperationError.detailsForCaller(): String? =
	if (this is SigningError.ExpiredCertificate) SERVER_EXPIRED_CERTIFICATE_SETTING else details

/**
 * The message to answer with in place of this error's own when that one gives the path of a file of the
 * server or says what only whoever runs the server can do, or `null` when it does neither.
 */
private fun OperationError.messageForCaller(): String? =
	when (((this as? LocalizableError)?.text as? LocalizableText.Keyed)?.key) {
		MessageKey.SIGNING_FILE_NOT_FOUND -> SERVER_KEYSTORE_MISSING
		MessageKey.TRUSTSTORE_INDEX_UNREADABLE -> SERVER_TRUST_STORE_UNREADABLE
		MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE -> SERVER_TRUSTED_CERTIFICATE_UNREADABLE
		else -> null
	}
