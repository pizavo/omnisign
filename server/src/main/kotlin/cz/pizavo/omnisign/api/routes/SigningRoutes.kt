package cz.pizavo.omnisign.api.routes

import arrow.core.getOrElse
import cz.pizavo.omnisign.api.DocumentOperationLimiter
import cz.pizavo.omnisign.api.asciiJson
import cz.pizavo.omnisign.api.clientKey
import cz.pizavo.omnisign.api.deleteFileParts
import cz.pizavo.omnisign.api.documentPost
import cz.pizavo.omnisign.api.exception.OperationException
import cz.pizavo.omnisign.api.extractTextField
import cz.pizavo.omnisign.api.model.FilePartData
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import cz.pizavo.omnisign.api.parseBooleanField
import cz.pizavo.omnisign.api.parseEnumField
import cz.pizavo.omnisign.api.parseEnumSetField
import cz.pizavo.omnisign.api.receiveParts
import cz.pizavo.omnisign.api.requireKnownProfile
import cz.pizavo.omnisign.api.withTrustedListFileNames
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.config.OperationConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.plugins.serverJson
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.koin.ktor.ext.inject

/**
 * Mount signing API routes under `/api/v1/sign`.
 *
 * `POST /api/v1/sign` accepts a `multipart/form-data` request with:
 * - `file` — the PDF to sign (required).
 * - `certificateAlias` — alias of the certificate to use (optional, except when the server allows
 *   several aliases; see below).
 * - `hashAlgorithm` — hash algorithm name (optional, e.g. `SHA256`). Resolved through
 *   [OperationConfig] like the CLI's `--hash`, so the request is rejected with
 *   `422 INVALID_CONFIGURATION` when `signing.yml`, the profile or `disableHashAlgorithm`
 *   disables it. A name [HashAlgorithm] does not have is refused with `400 INVALID_ALGORITHM`.
 * - `signatureLevel` — PAdES level (optional, e.g. `PADES_BASELINE_T`). A name [SignatureLevel] does
 *   not have is refused with `400 INVALID_SIGNATURE_LEVEL`.
 * - `reason`, `location`, `contactInfo` — optional signature metadata.
 * - `noTimestamp` — set to `true` to sign without an RFC 3161 timestamp, which only
 *   `PADES_BASELINE_B` does. A value other than `true` and `false` is refused with
 *   `400 INVALID_BOOLEAN`. Refused with `400 LEVEL_REQUIRES_TIMESTAMP` when the effective level,
 *   requested or configured, carries a timestamp: the server signs no lower than that level unless
 *   `signatureLevel` asks for `PADES_BASELINE_B`.
 * - `profile` — named configuration profile to use (optional). When omitted, global
 *   defaults apply. No server-side active profile is used as a fallback. A name the server has
 *   no profile for is refused with `404 PROFILE_NOT_FOUND`. The profile is taken from this field
 *   only: a `profile` query parameter is refused with `400 PROFILE_IN_QUERY` before the body is
 *   read.
 * - `disableHashAlgorithm` — comma-separated list of [HashAlgorithm] names to additionally
 *   disable for this request (optional). Union-merged with the global and profile disabled
 *   sets via [OperationConfig]; the request is rejected with `422` if the resolved hash
 *   algorithm ends up in the disabled set. Strictly tightening — cannot re-enable an
 *   algorithm a higher layer has disabled.
 * - `disableEncryptionAlgorithm` — comma-separated list of [EncryptionAlgorithm] names to
 *   additionally disable for this request (optional). Same semantics as `disableHashAlgorithm`.
 *
 * The per-request override surface is intentionally limited to these two strictly-tightening
 * fields plus `hashAlgorithm`, which [ResolvedConfig.resolve] checks against every disabled set:
 * the institution stands the service up to enforce *its* rules, so loosening fields (alternate
 * TSAs, custom validation policies) are not exposed even though they exist in [OperationConfig].
 * The [OperationConfig] passed to [ResolvedConfig.resolve] is assembled here with only these three
 * fields populated, so a future expansion of the override pipeline cannot accidentally widen the
 * API surface.
 *
 * This operation is disabled by default and must be explicitly enabled in
 * [OperationsConfig.allowed][cz.pizavo.omnisign.config.OperationsConfig.allowed].
 * When [OperationsConfig.certificateAliases][cz.pizavo.omnisign.config.OperationsConfig.certificateAliases]
 * is set, only those aliases may be used. A request naming any other alias is rejected with
 * `403 CERTIFICATE_NOT_ALLOWED`. A request naming none signs with the only allowed alias, or is
 * rejected with `400 MISSING_CERTIFICATE_ALIAS` when several are allowed, so the server never falls
 * back to whichever key it happens to find first. Without the list, a request naming no alias signs
 * with the first key of a discovered token, or with the only key of the signing keystore, and is
 * rejected with `400 INVALID_PARAMETERS` when that keystore holds several.
 * When [OperationsConfig.signingKeystorePath][cz.pizavo.omnisign.config.OperationsConfig.signingKeystorePath]
 * is set, the server signs from that file PKCS#12 keystore (its password sourced from
 * `OMNISIGN_SIGNING_KEYSTORE_PASSWORD`) instead of a discovered PKCS#11 token; `certificateAlias`
 * then selects the entry within it.
 *
 * A request whose effective signature level embeds an RFC 3161 timestamp (any level above
 * `PADES_BASELINE_B`) is rejected with `422 TIMESTAMP_NOT_ALLOWED` when [AllowedOperation.TIMESTAMP]
 * is not enabled; a `PADES_BASELINE_B` signature contacts no timestamp server and is not. This keeps a
 * timestamping-disabled provider from handing callers the opaque "no timestamp server configured"
 * failure deeper in the signing pipeline when no TSA was set up alongside the disabled operation.
 *
 * The file is read and signed through the [DocumentOperationLimiter], off the engine's call threads, when it is the
 * turn of the client that sent it ([clientKey]). A request that comes while the client or the server already has as
 * many documents here as it may is refused before its body is read ([documentPost]).
 *
 * On success the response is the signed PDF with `application/pdf` content type. A signature below the
 * effective level, for want of revocation data for example, is still a success: the header then carries
 * the level it reached, a message that names both levels and the reason, and
 * [SigningResultMeta.hasRevocationWarnings], and the client decides whether to keep the document.
 * A `X-OmniSign-Result` header carries [SigningResultMeta] as JSON, with the characters outside ASCII
 * written as `\uXXXX` escapes ([asciiJson]), which a JSON parser reads back. Its warnings name the files of
 * trusted lists without their directories ([withTrustedListFileNames]).
 */
fun Route.signingRoutes() {
	val signUseCase by inject<SignDocumentUseCase>()
	val configRepository by inject<ConfigRepository>()
	val serverConfig by inject<ServerConfig>()
	val secrets by inject<ServerSecrets>()
	val operationLimiter by inject<DocumentOperationLimiter>()

	documentPost("/api/v1/sign", AllowedOperation.SIGN) post@{
		val parts = call.receiveParts(serverConfig.maxFileSize)

		try {
			val filePart = parts.filterIsInstance<FilePartData>().firstOrNull { it.name == "file" }
			if (filePart == null) {
				call.respond(
					HttpStatusCode.BadRequest,
					ApiError(error = "MISSING_FILE", message = "Multipart field 'file' is required"),
				)
				return@post
			}

			val disabledHashAlgorithms = call.parseEnumSetField(
				parts, "disableHashAlgorithm", HashAlgorithm.entries, "INVALID_ALGORITHM",
			) ?: return@post
			val disabledEncryptionAlgorithms = call.parseEnumSetField(
				parts, "disableEncryptionAlgorithm", EncryptionAlgorithm.entries, "INVALID_ALGORITHM",
			) ?: return@post
			val hashAlgorithm = parseEnumField(parts, "hashAlgorithm", HashAlgorithm.entries, "INVALID_ALGORITHM")
				.getOrElse { error ->
					call.respond(HttpStatusCode.BadRequest, error)
					return@post
				}
			val signatureLevel = parseEnumField(
				parts, "signatureLevel", SignatureLevel.entries, "INVALID_SIGNATURE_LEVEL",
			).getOrElse { error ->
				call.respond(HttpStatusCode.BadRequest, error)
				return@post
			}

			val noTimestamp = parseBooleanField(parts, "noTimestamp", "INVALID_BOOLEAN").getOrElse { error ->
				call.respond(HttpStatusCode.BadRequest, error)
				return@post
			} == true

			val profileName = extractTextField(parts, "profile")
			val appConfig = configRepository.getCurrentConfig()
			if (!call.requireKnownProfile(profileName, appConfig)) return@post
			val profileConfig = profileName?.let { appConfig.profiles[it] }

			val operationOverrides = OperationConfig(
				hashAlgorithm = hashAlgorithm,
				disabledHashAlgorithms = disabledHashAlgorithms,
				disabledEncryptionAlgorithms = disabledEncryptionAlgorithms,
			).takeIf {
				hashAlgorithm != null || disabledHashAlgorithms.isNotEmpty() || disabledEncryptionAlgorithms.isNotEmpty()
			}

			val resolvedConfig = ResolvedConfig.resolve(appConfig.global, profileConfig, operationOverrides)
				.fold(
					ifLeft = { error ->
						call.respond(
							HttpStatusCode.UnprocessableEntity,
							ApiError(error = "INVALID_CONFIGURATION", message = error.message),
						)
						return@post
					},
					ifRight = { it },
				)

			val effectiveLevel = signatureLevel ?: resolvedConfig.signatureLevel
			if (noTimestamp && effectiveLevel != SignatureLevel.PADES_BASELINE_B) {
				call.respond(
					HttpStatusCode.BadRequest,
					ApiError(
						error = "LEVEL_REQUIRES_TIMESTAMP",
						message = "Signing at $effectiveLevel embeds an RFC 3161 timestamp, which noTimestamp " +
							"asks to leave out. Request PADES_BASELINE_B to sign without a timestamp, " +
							"or drop noTimestamp.",
					),
				)
				return@post
			}

			val requestedAlias = extractTextField(parts, "certificateAlias")
			val allowedAliases = serverConfig.operations.certificateAliases
			val certificateAlias = when {
				allowedAliases == null -> requestedAlias
				requestedAlias == null -> allowedAliases.distinct().singleOrNull() ?: run {
					call.respond(
						HttpStatusCode.BadRequest,
						ApiError(
							error = "MISSING_CERTIFICATE_ALIAS",
							message = "Multipart field 'certificateAlias' is required: this server signs only with " +
								"the certificates on its allowed list, which GET /api/v1/certificates returns",
						),
					)
					return@post
				}
				requestedAlias in allowedAliases -> requestedAlias
				else -> {
					call.respond(
						HttpStatusCode.Forbidden,
						ApiError(
							error = "CERTIFICATE_NOT_ALLOWED",
							message = "Certificate alias '$requestedAlias' is not in the server's allowed list",
						),
					)
					return@post
				}
			}

			val requiresTimestamp = effectiveLevel != SignatureLevel.PADES_BASELINE_B
			if (requiresTimestamp && AllowedOperation.TIMESTAMP !in serverConfig.operations.allowed) {
				call.respond(
					HttpStatusCode.UnprocessableEntity,
					ApiError(
						error = "TIMESTAMP_NOT_ALLOWED",
						message = "Signing at $effectiveLevel embeds an RFC 3161 timestamp, but the TIMESTAMP " +
							"operation is not enabled on this server. Request PADES_BASELINE_B, " +
							"or ask the administrator to enable TIMESTAMP.",
					),
				)
				return@post
			}

			val signingKeystorePath = serverConfig.operations.signingKeystorePath
			val outcome = operationLimiter.execute(call.clientKey()) {
				signUseCase(
					SigningParameters(
						inputBytes = filePart.file.readBytes(),
						inputName = filePart.originalFileName ?: filePart.file.name,
						certificateAlias = certificateAlias,
						keystoreFile = signingKeystorePath,
						keystorePassword = signingKeystorePath?.let { secrets.signingKeystorePassword },
						hashAlgorithm = resolvedConfig.hashAlgorithm,
						signatureLevel = signatureLevel,
						reason = extractTextField(parts, "reason"),
						location = extractTextField(parts, "location"),
						contactInfo = extractTextField(parts, "contactInfo"),
						addTimestamp = !noTimestamp,
						resolvedConfig = resolvedConfig,
					),
				)
			}

			outcome.fold(
				ifLeft = { error ->
					throw OperationException(error)
				},
				ifRight = { result ->
					val meta = SigningResultMeta(
						signatureId = result.signatureId,
						signatureLevel = result.signatureLevel,
						annotatedWarnings = result.annotatedWarnings.withTrustedListFileNames(resolvedConfig),
						hasRevocationWarnings = result.hasRevocationWarnings,
					)
					call.response.header("X-OmniSign-Result", asciiJson(serverJson.encodeToString(meta)))
					call.respondBytes(result.outputBytes, ContentType.Application.Pdf)
				},
			)
		} finally {
			parts.deleteFileParts()
		}
	}
}






