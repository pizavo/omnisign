package cz.pizavo.omnisign.data.remote

import arrow.core.Either
import arrow.core.left
import cz.pizavo.omnisign.api.model.responses.TimestampResultMeta
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json

/**
 * Web-target [ArchivingRepository] implementation that delegates PAdES extension (timestamp /
 * archival) to the OmniSign server.
 *
 * The server owns the TSA configuration; the web client uploads the signed PDF together with
 * the target level and receives the extended PDF back. The renewal-batch surface
 * ([needsArchivalRenewal]) is a desktop/CLI-only filesystem operation with no server route, so
 * it returns an [ArchivingError.ExtensionFailed] "not supported on web" failure.
 *
 * Wire layout:
 * - `POST /api/v1/timestamp` returns the extended PDF as `application/pdf` in the body and a
 *   JSON [TimestampResultMeta] in the `X-OmniSign-Result` header.
 * - `POST /api/v1/timestamp/inspect` returns a serialized [DocumentTimestampInfo].
 *
 * The injected [HttpClient] is expected to have `expectSuccess = true` so non-2xx responses
 * surface as `ResponseException` for the `Either.catch` block to map.
 *
 * @param client Pre-configured Ktor client with kotlinx-serialization content negotiation
 *   installed and a default request URL pointing at the OmniSign server.
 * @param capabilities The server's capabilities, read for the upload limit when the server refuses a
 *   document as larger than it accepts; by default read through [client].
 */
class RemoteArchivingRepository(
    private val client: HttpClient,
    private val capabilities: CapabilitiesRepository = RemoteCapabilitiesRepository(client),
) : ArchivingRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun extendDocument(parameters: ArchivingParameters): OperationResult<ArchivingResult> =
        Either.catch {
            val response = client.submitFormWithBinaryData(
                url = "api/v1/timestamp",
                formData = formData {
                    append(
                        key = "file",
                        value = parameters.inputBytes,
                        headers = Headers.build {
                            append(HttpHeaders.ContentType, "application/pdf")
                            append(HttpHeaders.ContentDisposition, "filename=\"${parameters.inputName}\"")
                        },
                    )
                    append("targetLevel", parameters.targetLevel.name)
                    parameters.profileName?.let { append("profile", it) }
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
            )
            val metaHeader = response.headers["X-OmniSign-Result"]
                ?: error("Server did not return the X-OmniSign-Result header")
            val meta: TimestampResultMeta = json.decodeFromString(metaHeader)
            ArchivingResult(
                outputBytes = response.bodyAsBytes(),
                outputName = parameters.inputName,
                newSignatureLevel = meta.newLevel,
                annotatedWarnings = meta.annotatedWarnings,
                rawWarnings = meta.annotatedWarnings.map { it.summary.english() },
                revocationDataMissing = meta.revocationDataMissing,
                achievedLevel = if (meta.achievedLevelUnknown) {
                    null
                } else {
                    SignatureLevel.entries.firstOrNull { it.name == meta.newLevel }
                },
                revocationNotRefreshed = meta.revocationNotRefreshed,
            )
        }.mapLeft { exception ->
            requestError(exception, parameters.profileName, ::extensionError)
        }

    override suspend fun needsArchivalRenewal(
        filePath: String,
        renewalBufferDays: Int,
        resolvedConfig: ResolvedConfig?,
    ): OperationResult<RenewalAssessment> =
        ArchivingError.webRenewalUnsupported(
            details = "Renewal jobs scan the local filesystem; the web client has no filesystem access",
        ).left()

    /**
     * Ask the server to inspect [inputBytes], naming [resolvedConfig]'s profile so that the server
     * judges the level under the trust anchors the extension will run with. Only the name is sent:
     * the server resolves the profile from its own configuration, as it does for [extendDocument].
     * A server rejection the user can act on keeps its keyed message, and an encrypted or malformed
     * document is reported as such, as they are there.
     */
    override suspend fun getDocumentTimestampInfo(
        inputBytes: ByteArray,
        resolvedConfig: ResolvedConfig?,
    ): OperationResult<DocumentTimestampInfo> =
        Either.catch {
            client.submitFormWithBinaryData(
                url = "api/v1/timestamp/inspect",
                formData = formData {
                    append(
                        key = "file",
                        value = inputBytes,
                        headers = Headers.build {
                            append(HttpHeaders.ContentType, "application/pdf")
                            append(HttpHeaders.ContentDisposition, "filename=\"document.pdf\"")
                        },
                    )
                    resolvedConfig?.profileName?.let { append("profile", it) }
                },
            ).body<DocumentTimestampInfo>()
        }.mapLeft { exception ->
            requestError(exception, resolvedConfig?.profileName) { code, cause ->
                documentError(code, cause) ?: ArchivingError.remoteInspectFailed(cause = cause)
            }
        }

    /**
     * Map a failed request to a localizable [ArchivingError]: a keyed message for a rejection
     * [serverErrorText] recognizes or for a [profileName] the server has no profile for, which names
     * the server's upload limit for a document larger than it accepts when [capabilities] can be read,
     * otherwise the error [fallback] makes of the server's error code, or of none. The server's raw
     * text is never propagated (no `details`), so no JSON or DSS reason reaches the user.
     *
     * The inspection and the extension share the mapping because the timestamp dialog sends the
     * inspection first: a rejection the user can act on, such as an invalid server configuration,
     * must read the same whichever of the two requests meets it.
     */
    private suspend fun requestError(
        exception: Throwable,
        profileName: String?,
        fallback: (code: String?, cause: Throwable) -> ArchivingError,
    ): ArchivingError {
        val code = exception.serverErrorCode()
        return serverErrorText(code, profileName, capabilities.uploadLimitFor(code))
            ?.let { ArchivingError.ExtensionFailed(text = it, cause = exception) }
            ?: fallback(code, exception)
    }

    /**
     * The error of an extension the server refused with [code], one [serverErrorText] keys no message
     * for: its revocation failure (`REVOCATION_INFO_ERROR`) as a local extension reports it, so that
     * the timestamp dialog offers to continue at B-T, or says why the revocation data could not be
     * refreshed, as on the desktop; an encrypted or malformed document as [documentError] does; a
     * document whose signatures are all above the level asked for, one of which would lose its long-term
     * validation data or none of which verifies, as a local extension reports it; a timestamp the server could
     * not obtain as a keyed [ArchivingError.TimestampFailed]; and any other code as the generic remote failure.
     */
    private fun extensionError(code: String?, cause: Throwable): ArchivingError =
        when (code) {
            "REVOCATION_INFO_ERROR" -> ArchivingError.revocationInfoFailed(cause = cause)
            "TARGET_LEVEL_NOT_HIGHER" -> ArchivingError.signaturesAboveTarget(cause = cause)
            "LONG_TERM_DATA_LOST" -> ArchivingError.longTermDataLost(cause = cause)
            "SIGNATURES_BROKEN" -> ArchivingError.signaturesBroken(cause = cause)
            "TIMESTAMP_FAILED" -> ArchivingError.remoteTimestampFailed(cause = cause)
            else -> documentError(code, cause) ?: ArchivingError.remoteExtensionFailed(cause = cause)
        }

    /**
     * The error of a document the server refused with [code] for being encrypted or malformed, as a
     * local extension or inspection reports it, or `null` when [code] says neither.
     */
    private fun documentError(code: String?, cause: Throwable): ArchivingError? =
        when (code) {
            "ENCRYPTED_DOCUMENT" -> ArchivingError.pdfEncrypted(cause = cause)
            "MALFORMED_DOCUMENT" -> ArchivingError.malformedPdf(cause = cause)
            else -> null
        }
}
