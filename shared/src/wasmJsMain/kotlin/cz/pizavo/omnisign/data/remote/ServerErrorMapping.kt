package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.byteSizeText
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json

/** Tolerant reader for the server's [ApiError] error envelope. */
private val serverErrorJson = Json { ignoreUnknownKeys = true }

/**
 * The codes with which the server refuses an upload larger than it accepts: as a file, `FILE_TOO_LARGE`, or as a
 * whole request, `PAYLOAD_TOO_LARGE`, which a browser's upload meets first, as it declares its length.
 */
private val UPLOAD_TOO_LARGE_CODES = setOf("FILE_TOO_LARGE", "PAYLOAD_TOO_LARGE")

/**
 * The server's [ApiError.error] code from a failed request, or `null` when this is a network /
 * transport failure (there is no HTTP response) or the body is not a parseable [ApiError].
 *
 * Only the code is read; the server's `message` and `details` are deliberately discarded so that
 * neither the raw JSON envelope nor a low-level DSS reason ever reaches the user — those stay in the
 * server logs. Callers turn the code into a keyed, client-localized message via [serverErrorText], or
 * into the typed error their own operation reports for it, falling back to their own generic
 * remote-failure message for any other code.
 */
suspend fun Throwable.serverErrorCode(): String? {
    val response = (this as? ResponseException)?.response ?: return null
    val body = runCatching { response.bodyAsText() }.getOrNull() ?: return null
    return runCatching { serverErrorJson.decodeFromString<ApiError>(body).error }.getOrNull()
}

/**
 * A keyed, client-localized message for a server rejection [code] that has no local-operation
 * analogue and may meet any operation — the deliberate server-side gating rejections a user can act
 * on, a [profileName] the server has no profile for, an upload larger than the server accepts (as a
 * file, `FILE_TOO_LARGE`, or as a whole request, `PAYLOAD_TOO_LARGE`, which a browser's upload meets
 * first, as it declares its length), which names the [maxFileSize] the server accepts when it is
 * known, a document that would take up more of the server's memory than one may, a document that takes
 * the server too much computing time to check, the server's rate limit, its limits on how many documents
 * it takes at a time, from one client (`TOO_MANY_DOCUMENT_REQUESTS`) and in all (`SERVER_BUSY`), and an
 * upload it gave up as too slow — and for trusted certificates the server cannot read, which only its
 * administrator can put right. Returns `null` for every other code (operation-specific refusals,
 * unclassified server or DSS failures, transport errors), signalling the caller to map it itself or to
 * use its own generic remote-failure message; either way the server's free-form text is never surfaced.
 *
 * @param code The server's error code, as [serverErrorCode] reads it.
 * @param profileName The profile the failed request named, which a `PROFILE_NOT_FOUND` rejection
 *   is about, or `null` when it named none.
 * @param maxFileSize The most bytes the server accepts in a file, as [uploadLimitFor] reads it for
 *   [code], or `null` when it is not known, which leaves the limit unnamed.
 */
fun serverErrorText(code: String?, profileName: String? = null, maxFileSize: Long? = null): LocalizableText? =
    when (code) {
        "INVALID_CONFIGURATION" -> LocalizableText.of(MessageKey.SERVER_INVALID_CONFIGURATION)
        "TIMESTAMP_NOT_ALLOWED" -> LocalizableText.of(MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED)
        "CERTIFICATE_NOT_ALLOWED" -> LocalizableText.of(MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED)
        "OPERATION_DISABLED" -> LocalizableText.of(MessageKey.SERVER_OPERATION_DISABLED)
        in UPLOAD_TOO_LARGE_CODES -> maxFileSize
            ?.let { LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, byteSizeText(it)) }
            ?: LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
        "OVERSIZED_DOCUMENT" -> LocalizableText.of(MessageKey.DOCUMENT_UNPACKS_TOO_LARGE)
        "DOCUMENT_TOO_COSTLY" -> LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
        "RATE_LIMIT_EXCEEDED" -> LocalizableText.of(MessageKey.SERVER_RATE_LIMIT_EXCEEDED)
        "TOO_MANY_DOCUMENT_REQUESTS" -> LocalizableText.of(MessageKey.SERVER_TOO_MANY_DOCUMENTS)
        "SERVER_BUSY" -> LocalizableText.of(MessageKey.SERVER_BUSY)
        "UPLOAD_TOO_SLOW" -> LocalizableText.of(MessageKey.SERVER_UPLOAD_TOO_SLOW)
        "TRUST_STORE_FAILED" -> LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
        "PROFILE_NOT_FOUND" -> profileName?.let { LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, it) }
        else -> null
    }

/**
 * The most bytes the server accepts in a file, as its capabilities report it now, when [code] refuses
 * an upload as larger than that; `null` for any other code, and when the capabilities cannot be read,
 * so that [serverErrorText] then leaves the limit unnamed. The capabilities are read only for such a
 * refusal, after it, so that the limit named is the one the server holds at that moment.
 *
 * @param code The server's error code, as [serverErrorCode] reads it.
 */
suspend fun CapabilitiesRepository.uploadLimitFor(code: String?): Long? =
    if (code in UPLOAD_TOO_LARGE_CODES) get().getOrNull()?.maxFileSize else null
