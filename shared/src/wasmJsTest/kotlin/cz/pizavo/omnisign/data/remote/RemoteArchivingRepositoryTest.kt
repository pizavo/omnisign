package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.api.model.responses.TimestampResultMeta
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.testing.bodyText
import cz.pizavo.omnisign.testing.mockApiClient
import cz.pizavo.omnisign.testing.tooLargeUploadClient
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json

/**
 * Verifies [RemoteArchivingRepository] delegates PAdES extension and timestamp inspection to the
 * server, rebuilding the result from the PDF body plus the `X-OmniSign-Result` metadata header, and
 * refuses the renewal scan that only a filesystem-backed target can perform.
 */
class RemoteArchivingRepositoryTest : FunSpec({

	val meta = """{"newLevel":"PADES_BASELINE_LTA","annotatedWarnings":[]}"""

	/** A request to extend a one-byte document to B-LTA, for the tests in which the extension fails. */
	val smallRequest = ArchivingParameters(
		inputBytes = byteArrayOf(1),
		inputName = "a.pdf",
		targetLevel = SignatureLevel.PADES_BASELINE_LTA,
	)

	/**
	 * A repository whose server refuses every request with [status] and an `ApiError` of [code], whose
	 * message is wording of the server's own that must not reach the user.
	 */
	fun refusingRepository(code: String, status: HttpStatusCode) = RemoteArchivingRepository(
		mockApiClient {
			respond(
				content = """{"error":"$code","message":"the server's own wording"}""",
				status = status,
				headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
			)
		},
	)

	/**
	 * The error an extension maps to when the server refuses it with [status] and an `ApiError` of
	 * [code].
	 */
	suspend fun extensionRefusal(code: String, status: HttpStatusCode): ArchivingError =
		refusingRepository(code, status).extendDocument(smallRequest)
			.shouldBeLeft().shouldBeInstanceOf<ArchivingError>()

	test("uploads the document with its target level and rebuilds the extended result") {
		val extended = "%PDF-extended".encodeToByteArray()
		var url = ""
		var body = ""
		val repository = RemoteArchivingRepository(
			mockApiClient { request ->
				url = request.url.toString()
				body = request.body.bodyText()
				respond(content = extended, headers = headersOf("X-OmniSign-Result", meta))
			},
		)

		val result = repository.extendDocument(
			ArchivingParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(),
				inputName = "signed.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LTA,
				profileName = "qualified",
			),
		).shouldBeRight()

		url shouldContain "api/v1/timestamp"
		body shouldContain "filename=\"signed.pdf\""
		body shouldContain "PADES_BASELINE_LTA"
		body shouldContain "qualified"
		result.outputBytes.decodeToString() shouldBe "%PDF-extended"
		result.outputName shouldBe "signed.pdf"
		result.newSignatureLevel shouldBe "PADES_BASELINE_LTA"
		result.achievedLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("reads back the letters the server writes as escapes in the metadata header") {
		val warning = AnnotatedWarning(
			summary = LocalizableText.Literal("Certifikát Jiřího Dvořáka brzy vyprší"),
			affectedIds = listOf("C-1"),
			idNames = mapOf("C-1" to "Jiří Dvořák"),
		)
		val header = Json.encodeToString(
			TimestampResultMeta(newLevel = "PADES_BASELINE_T", annotatedWarnings = listOf(warning)),
		).replace("ř", "\\u0159").replace("á", "\\u00e1").replace("š", "\\u0161").replace("í", "\\u00ed")
		header.all { it.code < 0x7F } shouldBe true
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(content = "%PDF-extended".encodeToByteArray(), headers = headersOf("X-OmniSign-Result", header))
			},
		)

		val result = repository.extendDocument(
			ArchivingParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(),
				inputName = "přihláška.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
			),
		).shouldBeRight()

		result.annotatedWarnings shouldBe listOf(warning)
	}

	test("a document the server extended below the level asked for keeps the level it reached and the reason") {
		val shortfall = AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LTA",
			),
		)
		val header = Json.encodeToString(
			TimestampResultMeta(
				newLevel = "PADES_BASELINE_T",
				annotatedWarnings = listOf(shortfall),
				revocationDataMissing = true,
			),
		)
		val repository = RemoteArchivingRepository(
			mockApiClient { respond(content = byteArrayOf(1), headers = headersOf("X-OmniSign-Result", header)) },
		)

		val result = repository.extendDocument(smallRequest).shouldBeRight()

		result.achievedLevel shouldBe SignatureLevel.PADES_BASELINE_T
		result.levelShortfall shouldBe shortfall.summary
		result.fallsShortOf(SignatureLevel.PADES_BASELINE_LTA) shouldBe true
	}

	test("a document whose level the server could not tell falls short only when the server says so") {
		val unconfirmed = AnnotatedWarning(
			LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, "PADES_BASELINE_LTA"),
		)
		listOf(emptyList(), listOf(unconfirmed)).forEach { warnings ->
			val header = Json.encodeToString(
				TimestampResultMeta(
					newLevel = "PADES_BASELINE_LTA",
					annotatedWarnings = warnings,
					achievedLevelUnknown = true,
				),
			)
			val repository = RemoteArchivingRepository(
				mockApiClient { respond(content = byteArrayOf(1), headers = headersOf("X-OmniSign-Result", header)) },
			)

			val result = repository.extendDocument(smallRequest).shouldBeRight()

			result.achievedLevel shouldBe null
			result.fallsShortOf(SignatureLevel.PADES_BASELINE_LTA) shouldBe warnings.isNotEmpty()
		}
	}

	test("fails when the server omits the result metadata header") {
		val repository = RemoteArchivingRepository(mockApiClient { respond(content = byteArrayOf(1)) })

		repository.extendDocument(smallRequest).shouldBeLeft()
	}

	test("keys a recognized server rejection so the user reads an actionable message") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = """{"error":"TIMESTAMP_NOT_ALLOWED","message":"timestamping is disabled here"}""",
					status = HttpStatusCode.Forbidden,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.extendDocument(smallRequest).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TIMESTAMP_NOT_ALLOWED)
		error.details shouldBe null
	}

	test("names the profile the server does not have, so the user can choose another") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = """{"error":"PROFILE_NOT_FOUND","message":"Profile 'qualifed' does not exist"}""",
					status = HttpStatusCode.NotFound,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.extendDocument(smallRequest.copy(profileName = "qualifed")).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, "qualifed")
		error.details shouldBe null
	}

	test("falls back to the generic remote message for an unclassified failure") {
		val repository = RemoteArchivingRepository(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.InternalServerError) },
		)

		val error = repository.extendDocument(smallRequest).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe ArchivingError.remoteExtensionFailed().text
	}

	test("reads whether the extension could not refresh the revocation data, so the dialog can say so") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = byteArrayOf(1),
					headers = headersOf(
						"X-OmniSign-Result",
						"""{"newLevel":"PADES_BASELINE_LT","revocationNotRefreshed":true}""",
					),
				)
			},
		)

		val result = repository.extendDocument(
			ArchivingParameters(
				inputBytes = byteArrayOf(1),
				inputName = "a.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LT,
			),
		).shouldBeRight()

		result.revocationNotRefreshed shouldBe true
		result.revocationDataMissing shouldBe false
	}

	test("leaves the level reached unknown when the server could not read it back from the document") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = byteArrayOf(1),
					headers = headersOf(
						"X-OmniSign-Result",
						"""{"newLevel":"PADES_BASELINE_LTA","achievedLevelUnknown":true}""",
					),
				)
			},
		)

		val result = repository.extendDocument(
			ArchivingParameters(
				inputBytes = byteArrayOf(1),
				inputName = "a.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LTA,
			),
		).shouldBeRight()

		result.newSignatureLevel shouldBe "PADES_BASELINE_LTA"
		result.achievedLevel shouldBe null
	}

	test("reads the server's revocation failure as the error the dialog offers to continue at B-T after") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = """{"error":"REVOCATION_INFO_ERROR","message":"CRL fetch failed"}""",
					status = HttpStatusCode.BadGateway,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.extendDocument(
			ArchivingParameters(
				inputBytes = byteArrayOf(1),
				inputName = "a.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_LT,
			),
		).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.RevocationInfoError>()
		error.text shouldBe ArchivingError.revocationInfoFailed().text
		error.details shouldBe null
	}

	test("reads an encrypted or malformed document as the error a local extension reports for it") {
		val encrypted = extensionRefusal("ENCRYPTED_DOCUMENT", HttpStatusCode.UnprocessableEntity)
		val malformed = extensionRefusal("MALFORMED_DOCUMENT", HttpStatusCode.BadRequest)

		encrypted.shouldBeInstanceOf<ArchivingError.EncryptedDocument>()
		encrypted.text shouldBe ArchivingError.pdfEncrypted().text
		malformed.shouldBeInstanceOf<ArchivingError.MalformedDocument>()
		malformed.text shouldBe ArchivingError.malformedPdf().text
		listOf(encrypted, malformed).map { it.details } shouldBe listOf(null, null)
	}

	test("says that every signature is above the level asked for when the server refuses the extension for that") {
		val error = extensionRefusal("TARGET_LEVEL_NOT_HIGHER", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<ArchivingError.TargetLevelNotHigher>()
		error.text shouldBe LocalizableText.of(MessageKey.ARCHIVING_SIGNATURES_ABOVE_TARGET)
		error.details shouldBe null
	}

	test("says that a signature would lose its long-term data when the server refuses the extension for that") {
		val error = extensionRefusal("LONG_TERM_DATA_LOST", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<ArchivingError.LongTermDataLost>()
		error.text shouldBe LocalizableText.of(MessageKey.ARCHIVING_LONG_TERM_DATA_LOST)
		error.details shouldBe null
	}

	test("says that no signature verifies when the server refuses the extension for that") {
		val error = extensionRefusal("SIGNATURES_BROKEN", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<ArchivingError.SignaturesBroken>()
		error.text shouldBe LocalizableText.of(MessageKey.ARCHIVING_SIGNATURES_BROKEN)
		error.details shouldBe null
	}

	test("says that the server cannot read its trusted certificates when it extends no document for that") {
		val error = extensionRefusal("TRUST_STORE_FAILED", HttpStatusCode.InternalServerError)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
		error.details shouldBe null
	}

	test("says the server could not obtain a timestamp for the extension, without naming its timestamp server") {
		val error = extensionRefusal("TIMESTAMP_FAILED", HttpStatusCode.BadGateway)

		error.shouldBeInstanceOf<ArchivingError.TimestampFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED)
		error.details shouldBe null
	}

	test("says the document is larger than the server accepts when it refuses the inspection, naming no unread limit") {
		val error = refusingRepository("PAYLOAD_TOO_LARGE", HttpStatusCode.PayloadTooLarge)
			.getDocumentTimestampInfo(byteArrayOf(1))
			.shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
		error.details shouldBe null
	}

	test("names the most the server accepts when it refuses a document to extend as larger, as it reports it") {
		val error = RemoteArchivingRepository(tooLargeUploadClient(maxFileSize = 20L shl 20))
			.extendDocument(smallRequest)
			.shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, "20 MB")
		error.details shouldBe null
	}

	test("inspects a document's timestamps through the dedicated route") {
		var url = ""
		val repository = RemoteArchivingRepository(
			mockApiClient { request ->
				url = request.url.toString()
				respond(
					content = Json.encodeToString(
						DocumentTimestampInfo(
							hasDocumentTimestamp = true,
							containsLtData = true,
							hasSignatureTimestamp = true,
						),
					),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val info = repository.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeRight()

		url shouldContain "api/v1/timestamp/inspect"
		info.hasDocumentTimestamp shouldBe true
		info.containsLtData shouldBe true
		info.hasSignatureTimestamp shouldBe true
	}

	test("names the profile the extension runs with, so the server judges the level under its anchors") {
		var body = ""
		val repository = RemoteArchivingRepository(
			mockApiClient { request ->
				body = request.body.bodyText()
				respond(
					content = Json.encodeToString(DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false)),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)
		val config = ResolvedConfig.resolve(GlobalConfig(), ProfileConfig(name = "qualified"), null).getOrNull()!!

		repository.getDocumentTimestampInfo(byteArrayOf(1), config).shouldBeRight()

		body shouldContain "profile"
		body shouldContain "qualified"
	}

	test("names no profile when the extension runs with the global configuration") {
		var body = ""
		val repository = RemoteArchivingRepository(
			mockApiClient { request ->
				body = request.body.bodyText()
				respond(
					content = Json.encodeToString(DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false)),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)
		val config = ResolvedConfig.resolve(GlobalConfig(), null, null).getOrNull()!!

		repository.getDocumentTimestampInfo(byteArrayOf(1), config).shouldBeRight()

		body shouldNotContain "profile"
	}

	test("keys a recognized server rejection of the inspection, as it does for the extension") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = """{"error":"INVALID_CONFIGURATION","message":"the profile disables its own hash"}""",
					status = HttpStatusCode.UnprocessableEntity,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_INVALID_CONFIGURATION)
		error.details shouldBe null
	}

	test("names the profile the server does not have when it refuses the inspection, as it does for the extension") {
		val repository = RemoteArchivingRepository(
			mockApiClient {
				respond(
					content = """{"error":"PROFILE_NOT_FOUND","message":"Profile 'qualifed' does not exist"}""",
					status = HttpStatusCode.NotFound,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)
		val config = ResolvedConfig.resolve(GlobalConfig(), ProfileConfig(name = "qualifed"), null).getOrNull()!!

		val error = repository.getDocumentTimestampInfo(byteArrayOf(1), config).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, "qualifed")
		error.details shouldBe null
	}

	test("reads an encrypted or malformed document as the error a local inspection reports for it") {
		val encrypted = refusingRepository("ENCRYPTED_DOCUMENT", HttpStatusCode.UnprocessableEntity)
			.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeLeft()
		val malformed = refusingRepository("MALFORMED_DOCUMENT", HttpStatusCode.BadRequest)
			.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeLeft()

		encrypted.shouldBeInstanceOf<ArchivingError.EncryptedDocument>()
		encrypted.text shouldBe ArchivingError.pdfEncrypted().text
		malformed.shouldBeInstanceOf<ArchivingError.MalformedDocument>()
		malformed.text shouldBe ArchivingError.malformedPdf().text
		listOf(encrypted, malformed).map { it.details } shouldBe listOf(null, null)
	}

	test("reads a failure of the server's own inspection as the generic one, not as an extension's") {
		val error = refusingRepository("EXTENSION_FAILED", HttpStatusCode.InternalServerError)
			.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe ArchivingError.remoteInspectFailed().text
		error.details shouldBe null
	}

	test("falls back to the generic remote-inspection message for an unclassified inspection failure") {
		val repository = RemoteArchivingRepository(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.BadRequest) },
		)

		val error = repository.getDocumentTimestampInfo(byteArrayOf(1)).shouldBeLeft()

		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe ArchivingError.remoteInspectFailed().text
	}

	test("refuses the renewal scan because the web client has no filesystem") {
		var requests = 0
		val repository = RemoteArchivingRepository(
			mockApiClient {
				requests++
				error("the renewal scan must not reach the network")
			},
		)

		val error = repository.needsArchivalRenewal("/documents/a.pdf", renewalBufferDays = 30).shouldBeLeft()

		requests shouldBe 0
		error.shouldBeInstanceOf<ArchivingError.ExtensionFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.ARCHIVING_WEB_RENEWAL_UNSUPPORTED)
	}
})
