package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin

/**
 * Verifies that `signatureLevel` and `hashAlgorithm` of `POST /api/v1/sign` and `targetLevel` of
 * `POST /api/v1/timestamp` refuse a name they do not know with `400` and the valid names, instead of
 * running at the default, and that a blank field still leaves the choice to the default.
 *
 * The repositories are mocks, so no test signs or timestamps anything.
 */
class UnknownFieldValueTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }
	val signed = mutableListOf<SigningParameters>()
	val extended = mutableListOf<ArchivingParameters>()

	val signingRepository = mockk<SigningRepository> {
		coEvery { signDocument(capture(signed)) } returns SigningResult(
			outputBytes = "%PDF-signed".encodeToByteArray(),
			outputName = "a.pdf",
			signatureId = "sig-1",
			signatureLevel = "PADES_BASELINE_T",
		).right()
	}
	val archivingRepository = mockk<ArchivingRepository> {
		coEvery { extendDocument(capture(extended)) } returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "a.pdf",
			newSignatureLevel = "PADES_BASELINE_LTA",
		).right()
	}

	beforeTest {
		signed.clear()
		extended.clear()
	}

	/**
	 * Post a file with [fields] to [path] of a server that signs at `PADES_BASELINE_T` with SHA-384
	 * by default, and hand the response to [check].
	 */
	fun post(path: String, vararg fields: Pair<String, String>, check: suspend (HttpResponse) -> Unit) =
		testApplication {
			val config = AppConfig(
				global = GlobalConfig(
					defaultHashAlgorithm = HashAlgorithm.SHA384,
					defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T,
					timestampServer = TimestampServerConfig(url = "http://127.0.0.1:1/tsa"),
				),
			)
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(
							allowed = setOf(AllowedOperation.SIGN, AllowedOperation.TIMESTAMP),
						),
						cors = CorsConfig(allowedOrigins = listOf("*")),
					),
				)
				getKoin().loadModules(
					listOf(
						module {
							single<ConfigRepository> { mockk { coEvery { getCurrentConfig() } returns config } }
							single { SignDocumentUseCase(signingRepository) }
							single { ExtendDocumentUseCase(archivingRepository) }
						},
					),
				)
			}
			val response = client.post(path) {
				setBody(
					MultiPartFormDataContent(
						formData {
							append("file", ByteArray(64), Headers.build {
								append(HttpHeaders.ContentDisposition, "filename=\"a.pdf\"")
								append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
							})
							fields.forEach { (name, value) -> append(name, value) }
						},
					),
				)
			}
			check(response)
		}

	/** Check that [response] is a `400` that carries [error]. */
	suspend fun shouldRefuse(response: HttpResponse, error: ApiError) {
		response.status shouldBe HttpStatusCode.BadRequest
		json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe error
	}

	test("signing refuses a signature level it does not know, names the valid ones and signs nothing") {
		post("/api/v1/sign", "signatureLevel" to "PADES_B_LTA") { response ->
			shouldRefuse(
				response,
				ApiError(
					error = "INVALID_SIGNATURE_LEVEL",
					message = "Unknown value for field 'signatureLevel': PADES_B_LTA. Valid values: " +
						"PADES_BASELINE_B, PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA.",
				),
			)
		}

		signed.shouldBeEmpty()
	}

	test("signing refuses a hash algorithm it does not know, names the valid ones and signs nothing") {
		post("/api/v1/sign", "hashAlgorithm" to "SHA-512") { response ->
			shouldRefuse(
				response,
				ApiError(
					error = "INVALID_ALGORITHM",
					message = "Unknown value for field 'hashAlgorithm': SHA-512. Valid values: " +
						"${HashAlgorithm.entries.joinToString { it.name }}.",
				),
			)
		}

		signed.shouldBeEmpty()
	}

	test("timestamping refuses a target level it does not know, names the valid ones and extends nothing") {
		post("/api/v1/timestamp", "targetLevel" to "LT") { response ->
			shouldRefuse(
				response,
				ApiError(
					error = "INVALID_SIGNATURE_LEVEL",
					message = "Unknown value for field 'targetLevel': LT. Valid values: " +
						"PADES_BASELINE_B, PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA.",
				),
			)
		}

		extended.shouldBeEmpty()
	}

	test("a blank field leaves the choice to the default, as a missing one does") {
		listOf("", "  ").forEach { blank ->
			withClue("'$blank'") {
				post("/api/v1/sign", "signatureLevel" to blank, "hashAlgorithm" to blank) { response ->
					response.status shouldBe HttpStatusCode.OK
				}
				post("/api/v1/timestamp", "targetLevel" to blank) { response ->
					response.status shouldBe HttpStatusCode.OK
				}
			}
		}

		signed shouldHaveSize 2
		signed.forEach {
			it.signatureLevel.shouldBeNull()
			it.hashAlgorithm shouldBe HashAlgorithm.SHA384
		}
		extended.map { it.targetLevel } shouldBe List(2) { SignatureLevel.PADES_BASELINE_LTA }
	}

	test("a known name is used in any case, spaces around it aside") {
		post("/api/v1/sign", "signatureLevel" to " pades_baseline_lt ", "hashAlgorithm" to "sha512 ") { response ->
			response.status shouldBe HttpStatusCode.OK
		}
		post("/api/v1/timestamp", "targetLevel" to " Pades_Baseline_LT") { response ->
			response.status shouldBe HttpStatusCode.OK
		}

		signed.map { it.signatureLevel to it.hashAlgorithm } shouldBe
			listOf(SignatureLevel.PADES_BASELINE_LT to HashAlgorithm.SHA512)
		extended.map { it.targetLevel } shouldBe listOf(SignatureLevel.PADES_BASELINE_LT)
	}
})
