package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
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
 * Verifies [RemoteSigningRepository] uploads the document for server-side signing, reconstructs the
 * [cz.pizavo.omnisign.domain.model.result.SigningResult] from the PDF body plus the `X-OmniSign-Result`
 * metadata header, and refuses — without touching the network — the client-side key material
 * operations that only exist for desktop hardware tokens.
 */
class RemoteSigningRepositoryTest : FunSpec({

	val meta = """{"signatureId":"sig-1","signatureLevel":"PADES_BASELINE_T","hasRevocationWarnings":false}"""

	/**
	 * A repository whose server refuses every request with [status] and an `ApiError` of [code], whose
	 * message is wording of the server's own that must not reach the user.
	 */
	fun refusedBy(code: String, status: HttpStatusCode): RemoteSigningRepository =
		RemoteSigningRepository(
			mockApiClient {
				respond(
					content = """{"error":"$code","message":"the server's own wording"}""",
					status = status,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

	/** The error a signature maps to when the server refuses it with [status] and an `ApiError` of [code]. */
	suspend fun refusal(code: String, status: HttpStatusCode): SigningError =
		refusedBy(code, status)
			.signDocument(SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf"))
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError>()

	/** The error the certificate list maps to when the server refuses it with [status] and an `ApiError` of [code]. */
	suspend fun listingRefusal(code: String, status: HttpStatusCode): SigningError =
		refusedBy(code, status)
			.listAvailableCertificates(promptForLocked = false)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError>()

	test("uploads the document and its overrides, then rebuilds the result from body and metadata header") {
		val signedPdf = "%PDF-signed".encodeToByteArray()
		var url = ""
		var body = ""
		val repository = RemoteSigningRepository(
			mockApiClient { request ->
				url = request.url.toString()
				body = request.body.bodyText()
				respond(
					content = signedPdf,
					headers = headersOf("X-OmniSign-Result", meta),
				)
			},
		)

		val result = repository.signDocument(
			SigningParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(),
				inputName = "contract.pdf",
				certificateAlias = "signing-key",
				hashAlgorithm = HashAlgorithm.SHA256,
				signatureLevel = SignatureLevel.PADES_BASELINE_T,
				reason = "Approval",
				location = "Prague",
				contactInfo = "pizavo@gmail.com",
				profileName = "qualified",
			),
		).shouldBeRight()

		url shouldContain "api/v1/sign"
		body shouldContain "filename=\"contract.pdf\""
		body shouldContain "signing-key"
		body shouldContain "SHA256"
		body shouldContain "PADES_BASELINE_T"
		body shouldContain "Approval"
		body shouldContain "Prague"
		body shouldContain "qualified"
		result.outputBytes.decodeToString() shouldBe "%PDF-signed"
		result.outputName shouldBe "contract.pdf"
		result.signatureId shouldBe "sig-1"
		result.signatureLevel shouldBe "PADES_BASELINE_T"
		result.hasRevocationWarnings shouldBe false
	}

	test("reads back the letters the server writes as escapes in the metadata header") {
		val warning = AnnotatedWarning(
			summary = LocalizableText.Literal("Certifikát Jiřího Dvořáka brzy vyprší"),
			affectedIds = listOf("C-1"),
			idNames = mapOf("C-1" to "Jiří Dvořák"),
		)
		val header = Json.encodeToString(
			SigningResultMeta(
				signatureId = "sig-přihláška",
				signatureLevel = "PADES_BASELINE_B",
				annotatedWarnings = listOf(warning),
			),
		).replace("ř", "\\u0159").replace("á", "\\u00e1").replace("š", "\\u0161").replace("í", "\\u00ed")
		header.all { it.code < 0x7F } shouldBe true
		val repository = RemoteSigningRepository(
			mockApiClient {
				respond(content = "%PDF-signed".encodeToByteArray(), headers = headersOf("X-OmniSign-Result", header))
			},
		)

		val result = repository.signDocument(
			SigningParameters(inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "přihláška.pdf"),
		).shouldBeRight()

		result.signatureId shouldBe "sig-přihláška"
		result.annotatedWarnings shouldBe listOf(warning)
	}

	test("keeps the signed document, and shows the server's English, for a warning key this app lacks") {
		val header = """{"signatureId":"sig-1","signatureLevel":"PADES_BASELINE_LT","annotatedWarnings":[""" +
			"""{"summary":{"type":"cz.pizavo.omnisign.domain.model.text.LocalizableText.Keyed",""" +
			""""key":"WARNING_FROM_A_NEWER_SERVER","args":["2 certificates"],""" +
			""""english":"2 certificates name no revocation source"},"affectedIds":["C-1"]}],""" +
			""""hasRevocationWarnings":true}"""
		val repository = RemoteSigningRepository(
			mockApiClient {
				respond(content = "%PDF-signed".encodeToByteArray(), headers = headersOf("X-OmniSign-Result", header))
			},
		)

		val result = repository.signDocument(
			SigningParameters(inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "contract.pdf"),
		).shouldBeRight()

		result.outputBytes.decodeToString() shouldBe "%PDF-signed"
		result.annotatedWarnings.map { it.summary } shouldBe
			listOf(LocalizableText.Literal("2 certificates name no revocation source"))
		result.hasRevocationWarnings shouldBe true
	}

	test("a signature the server could not bring to the level asked for is rebuilt with its level and the reason") {
		val shortfall = LocalizableText.of(
			MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, "PADES_BASELINE_T", "PADES_BASELINE_LT",
		)
		for ((level, reached) in listOf("PADES_BASELINE_T" to SignatureLevel.PADES_BASELINE_T, "UNKNOWN" to null)) {
			val header = Json.encodeToString(
				SigningResultMeta(
					signatureId = "sig-1",
					signatureLevel = level,
					annotatedWarnings = listOf(AnnotatedWarning(shortfall)),
					hasRevocationWarnings = true,
				),
			)
			val repository = RemoteSigningRepository(
				mockApiClient {
					respond(content = byteArrayOf(1), headers = headersOf("X-OmniSign-Result", header))
				},
			)

			val result = repository.signDocument(
				SigningParameters(
					inputBytes = "%PDF-1.7".encodeToByteArray(),
					inputName = "contract.pdf",
					signatureLevel = SignatureLevel.PADES_BASELINE_LT,
				),
			).shouldBeRight()

			result.achievedLevel shouldBe reached
			result.fallsShortOf(SignatureLevel.PADES_BASELINE_LT) shouldBe true
			result.levelShortfall shouldBe shortfall
			result.hasRevocationWarnings shouldBe true
		}
	}

	test("sends noTimestamp only when the caller opted out") {
		var body = ""
		val repository = RemoteSigningRepository(
			mockApiClient { request ->
				body = request.body.bodyText()
				respond(content = byteArrayOf(1), headers = headersOf("X-OmniSign-Result", meta))
			},
		)

		repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf", addTimestamp = true),
		).shouldBeRight()
		body shouldNotContain "noTimestamp"

		repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf", addTimestamp = false),
		).shouldBeRight()
		body shouldContain "noTimestamp"
	}

	test("fails when the server omits the result metadata header") {
		val repository = RemoteSigningRepository(
			mockApiClient { respond(content = byteArrayOf(1)) },
		)

		repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf"),
		).shouldBeLeft()
	}

	test("keys a recognized server rejection so the user reads an actionable message") {
		val repository = RemoteSigningRepository(
			mockApiClient {
				respond(
					content = """{"error":"CERTIFICATE_NOT_ALLOWED","message":"alias 'x' is not permitted"}""",
					status = HttpStatusCode.Forbidden,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf"),
		).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_CERTIFICATE_NOT_ALLOWED)
		error.details shouldBe null
	}

	test("names the profile the server does not have, so the user can choose another") {
		val repository = RemoteSigningRepository(
			mockApiClient {
				respond(
					content = """{"error":"PROFILE_NOT_FOUND","message":"Profile 'qualifed' does not exist"}""",
					status = HttpStatusCode.NotFound,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf", profileName = "qualifed"),
		).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_PROFILE_NOT_FOUND, "qualifed")
		error.details shouldBe null
	}

	test("falls back to the generic remote message for an unclassified failure") {
		val repository = RemoteSigningRepository(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.InternalServerError) },
		)

		val error = repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf"),
		).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe SigningError.remoteSigningFailed().text
	}

	test("reads an encrypted, locked or malformed document as the error a local signature reports for it") {
		val encrypted = refusal("ENCRYPTED_DOCUMENT", HttpStatusCode.UnprocessableEntity)
		val locked = refusal("LOCKED_DOCUMENT", HttpStatusCode.UnprocessableEntity)
		val malformed = refusal("MALFORMED_DOCUMENT", HttpStatusCode.BadRequest)

		encrypted.shouldBeInstanceOf<SigningError.EncryptedDocument>()
		encrypted.text shouldBe SigningError.pdfEncrypted().text
		locked.shouldBeInstanceOf<SigningError.LockedDocument>()
		locked.text shouldBe SigningError.pdfLocked().text
		malformed.shouldBeInstanceOf<SigningError.MalformedDocument>()
		malformed.text shouldBe SigningError.malformedDocument().text
		listOf(encrypted, locked, malformed).map { it.details } shouldBe listOf(null, null, null)
	}

	test("says the server could not obtain a timestamp, without naming its timestamp server") {
		val error = refusal("TIMESTAMP_ERROR", HttpStatusCode.BadGateway)

		error.shouldBeInstanceOf<SigningError.TimestampError>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TIMESTAMP_FAILED)
		error.details shouldBe null
	}

	test("says that the server cannot read its trusted certificates, which only its administrator can correct") {
		val error = refusal("TRUST_STORE_FAILED", HttpStatusCode.InternalServerError)

		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
		error.details shouldBe null
	}

	test("asks for another hash algorithm when the server refuses an expired one") {
		val error = refusal("EXPIRED_ALGORITHM", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<SigningError.ExpiredAlgorithm>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_ALGORITHM_EXPIRED)
		error.details shouldBe null
	}

	test("asks for another certificate when the server refuses an expired key") {
		val error = refusal("EXPIRED_KEY", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<SigningError.ExpiredKey>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_KEY_EXPIRED)
		error.details shouldBe null
	}

	test("asks for another certificate when the server refuses an expired one or one that is not valid yet") {
		val expired = refusal("CERTIFICATE_EXPIRED", HttpStatusCode.UnprocessableEntity)
		val notYetValid = refusal("CERTIFICATE_NOT_YET_VALID", HttpStatusCode.UnprocessableEntity)

		expired.shouldBeInstanceOf<SigningError.ExpiredCertificate>()
		expired.text shouldBe LocalizableText.of(MessageKey.SERVER_CERTIFICATE_EXPIRED)
		expired.details shouldBe null
		notYetValid.shouldBeInstanceOf<SigningError.CertificateNotYetValid>()
		notYetValid.text shouldBe LocalizableText.of(MessageKey.SERVER_CERTIFICATE_NOT_YET_VALID)
		notYetValid.details shouldBe null
	}

	test("names the levels that still sign when an earlier certificate has expired, but not its holder") {
		val error = refusal("EARLIER_CERTIFICATE_EXPIRED", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<SigningError.EarlierCertificateExpired>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_EARLIER_CERTIFICATE_EXPIRED)
		error.details shouldBe null
	}

	test("asks for another certificate when the server refuses a revoked one, without naming it") {
		val error = refusal("CERTIFICATE_REVOKED", HttpStatusCode.UnprocessableEntity)

		error.shouldBeInstanceOf<SigningError.CertificateRevoked>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_CERTIFICATE_REVOKED)
		error.details shouldBe null
	}

	test("sends the user to the administrator when the server cannot access its certificates") {
		val error = refusal("TOKEN_ACCESS_ERROR", HttpStatusCode.ServiceUnavailable)

		error.shouldBeInstanceOf<SigningError.TokenAccessError>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TOKEN_ACCESS_FAILED)
		error.details shouldBe null
	}

	test("asks for another certificate or hash algorithm when the server cannot sign with the two together") {
		val error = refusal("INVALID_PARAMETERS", HttpStatusCode.BadRequest)

		error.shouldBeInstanceOf<SigningError.InvalidParameters>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_INVALID_PARAMETERS)
		error.details shouldBe null
	}

	test("a signature the server failed at for a reason it withholds gets the generic remote message") {
		val error = refusal("SIGNING_FAILED", HttpStatusCode.InternalServerError)

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe SigningError.remoteSigningFailed().text
		error.details shouldBe null
	}

	test("says the document is larger than the server accepts when it refuses it, naming no limit it cannot read") {
		val error = refusal("PAYLOAD_TOO_LARGE", HttpStatusCode.PayloadTooLarge)

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE)
		error.details shouldBe null
	}

	test("names the most the server accepts when it refuses a document as larger, as its capabilities report it") {
		val error = RemoteSigningRepository(tooLargeUploadClient(maxFileSize = 50L shl 20))
			.signDocument(SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf"))
			.shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.SigningFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_FILE_TOO_LARGE_AT_MOST, "50 MB")
		error.details shouldBe null
	}

	test("lists the server's signing certificates") {
		var url = ""
		val repository = RemoteSigningRepository(
			mockApiClient { request ->
				url = request.url.toString()
				respond(
					content = Json.encodeToString(CertificateDiscoveryResult(certificates = emptyList())),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val discovered = repository.listAvailableCertificates(promptForLocked = true).shouldBeRight()

		url shouldContain "api/v1/certificates"
		discovered.certificates shouldBe emptyList()
	}

	test("maps a certificate listing that failed for no reason the user can act on to the generic message") {
		val repository = RemoteSigningRepository(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.Unauthorized) },
		)

		val error = repository.listAvailableCertificates(promptForLocked = false).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.TokenAccessError>()
		error.text shouldBe LocalizableText.of(MessageKey.SIGNING_LIST_CERTS_FROM_SERVER_FAILED)
		error.details shouldBe null
	}

	test("says why the server refused to list its certificates, where the user or the administrator can act on it") {
		val refusals = listOf(
			listingRefusal("TOKEN_ACCESS_ERROR", HttpStatusCode.ServiceUnavailable),
			listingRefusal("RATE_LIMIT_EXCEEDED", HttpStatusCode.TooManyRequests),
			listingRefusal("OPERATION_DISABLED", HttpStatusCode.Forbidden),
		)

		refusals.map { it.text } shouldBe listOf(
			LocalizableText.of(MessageKey.SERVER_TOKEN_ACCESS_FAILED),
			LocalizableText.of(MessageKey.SERVER_RATE_LIMIT_EXCEEDED),
			LocalizableText.of(MessageKey.SERVER_OPERATION_DISABLED),
		)
		refusals.forEach { it.shouldBeInstanceOf<SigningError.TokenAccessError>() }
		refusals.map { it.details } shouldBe listOf(null, null, null)
	}

	test("refuses every client-side key material operation without touching the network") {
		var requests = 0
		val repository = RemoteSigningRepository(
			mockApiClient {
				requests++
				error("no client-side key operation may reach the network")
			},
		)

		val keystoreSigning = repository.signDocument(
			SigningParameters(inputBytes = byteArrayOf(1), inputName = "a.pdf", keystoreFile = "/keys/id.p12"),
		).shouldBeLeft()
		val unlock = repository.unlockToken("token-1").shouldBeLeft()
		val fileLoad = repository.loadCertificatesFromFile("/keys/id.p12").shouldBeLeft()
		val keystoreListing = repository.listCertificatesFromKeystore("/keys/id.p12", Sensitive("secret")).shouldBeLeft()

		requests shouldBe 0
		keystoreSigning.shouldBeInstanceOf<SigningError.TokenAccessError>()
		keystoreSigning.text shouldBe LocalizableText.of(MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB)
		unlock.shouldBeInstanceOf<SigningError.TokenAccessError>()
		unlock.text shouldBe LocalizableText.of(MessageKey.SIGNING_UNLOCK_NOT_SUPPORTED_WEB)
		fileLoad.shouldBeInstanceOf<SigningError.TokenAccessError>()
		fileLoad.text shouldBe LocalizableText.of(MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB)
		keystoreListing.shouldBeInstanceOf<SigningError.TokenAccessError>()
		keystoreListing.text shouldBe LocalizableText.of(MessageKey.SIGNING_LOAD_FILE_NOT_SUPPORTED_WEB)
	}
})
