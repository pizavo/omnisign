package cz.pizavo.omnisign.data.remote

import arrow.core.Either
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders

/**
 * Web-target [ValidationRepository] implementation that delegates validation to
 * the OmniSign server's `POST /api/v1/validate` endpoint.
 *
 * Posts a `multipart/form-data` request whose `file` part carries
 * [ValidationParameters.inputBytes] under the original [ValidationParameters.inputName]
 * file name, and forwards [ValidationParameters.profileName] plus any per-request
 * algorithm overrides as plain-text form fields so the server can resolve its own
 * configuration against them — `ValidationParameters.resolvedConfig` is therefore
 * ignored here. [ValidationParameters.rawReportFormats] is sent as the `formats`
 * field so the response carries the corresponding raw DSS XML reports for client-side
 * export.
 *
 * The server's `ValidationReport` JSON response is deserialized directly via Ktor's
 * content negotiation: the [HttpClient] supplied by the Koin module installs
 * kotlinx-serialization and `expectSuccess = true`, so a non-2xx response surfaces
 * as a thrown `ResponseException` which this implementation maps to
 * [ValidationError.InvalidDocument] when the server could not read the document, to
 * [ValidationError.InvalidPolicy] when its validation policy cannot be used, otherwise to
 * [ValidationError.ValidationFailed]. Configuration of the HTTP client (base URL,
 * JSON settings, success-expectation) belongs in
 * [cz.pizavo.omnisign.di.webDataModule], not here.
 *
 * @param client Pre-configured Ktor client with kotlinx-serialization content
 *   negotiation installed and a default request URL pointing at the OmniSign server.
 * @param capabilities The server's capabilities, read for the upload limit when the server refuses a
 *   document as larger than it accepts; by default read through [client].
 */
class RemoteValidationRepository(
    private val client: HttpClient,
    private val capabilities: CapabilitiesRepository = RemoteCapabilitiesRepository(client),
) : ValidationRepository {

    override suspend fun validateDocument(parameters: ValidationParameters): OperationResult<ValidationReport> =
        Either.catch {
            client.submitFormWithBinaryData(
                url = "api/v1/validate",
                formData = formData {
                    append(
                        key = "file",
                        value = parameters.inputBytes,
                        headers = Headers.build {
                            append(HttpHeaders.ContentType, "application/pdf")
                            append(HttpHeaders.ContentDisposition, "filename=\"${parameters.inputName}\"")
                        },
                    )
                    parameters.profileName?.let { append("profile", it) }
                    if (parameters.rawReportFormats.isNotEmpty()) {
                        append("formats", parameters.rawReportFormats.joinToString(",") { it.name })
                    }
                    if (parameters.disabledHashAlgorithms.isNotEmpty()) {
                        append(
                            "disableHashAlgorithm",
                            parameters.disabledHashAlgorithms.joinToString(",") { it.name },
                        )
                    }
                    if (parameters.disabledEncryptionAlgorithms.isNotEmpty()) {
                        append(
                            "disableEncryptionAlgorithm",
                            parameters.disabledEncryptionAlgorithms.joinToString(",") { it.name },
                        )
                    }
                },
            ).body<ValidationReport>()
        }.mapLeft { exception -> validationError(exception, parameters.profileName) }

    /**
     * Map a failed [validateDocument] request to a localizable [ValidationError]: a keyed message for a
     * rejection [serverErrorText] recognizes or for a [profileName] the server has no profile for,
     * which names the server's upload limit for a document larger than it accepts when [capabilities]
     * can be read; the error a local validation reports for a document that is not a PDF or cannot be
     * read; a keyed [ValidationError.InvalidPolicy] when the policy set on the server cannot be used,
     * which only its administrator can put right; otherwise the generic remote-validation message. The
     * server's raw text is never propagated (no `details`), so no JSON or DSS reason reaches the user.
     */
    private suspend fun validationError(exception: Throwable, profileName: String?): ValidationError {
        val code = exception.serverErrorCode()
        return serverErrorText(code, profileName, capabilities.uploadLimitFor(code))
            ?.let { ValidationError.ValidationFailed(text = it, cause = exception) }
            ?: when (code) {
                "INVALID_DOCUMENT" -> ValidationError.invalidDocument(cause = exception)
                "INVALID_POLICY" -> ValidationError.remotePolicyInvalid(cause = exception)
                else -> ValidationError.remoteValidationFailed(cause = exception)
            }
    }
}
