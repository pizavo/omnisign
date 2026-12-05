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
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.CapturingSlot
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin

/**
 * Verifies that the signature level alone decides whether a signing request needs a timestamp: a
 * `PADES_BASELINE_B` signature is made without the TIMESTAMP operation, whether or not the request
 * sends `noTimestamp`, and `noTimestamp` at a level that carries a timestamp, requested or
 * configured, is refused with `400 LEVEL_REQUIRES_TIMESTAMP` before anything is signed.
 */
class SigningTimestampLevelTest : FunSpec({
	val json = Json { ignoreUnknownKeys = true }
	val signingRepository = mockk<SigningRepository>()

	beforeTest { clearMocks(signingRepository) }

	/**
	 * Run the server with the [allowed] operations over a configuration that names a timestamp
	 * server and signs at [configuredLevel] by default, post a small file with [fields] to the
	 * signing route, and hand the response to [check].
	 */
	fun sign(
		allowed: Set<AllowedOperation>,
		configuredLevel: SignatureLevel,
		fields: Map<String, String>,
		check: suspend (HttpResponse) -> Unit,
	) = testApplication {
		val config = AppConfig(
			global = GlobalConfig(
				defaultSignatureLevel = configuredLevel,
				timestampServer = TimestampServerConfig(url = "http://127.0.0.1:1/tsa"),
			),
		)
		application {
			module(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					operations = OperationsConfig(allowed = allowed),
					cors = CorsConfig(allowedOrigins = listOf("*")),
				),
			)
			getKoin().loadModules(
				listOf(
					module {
						single<ConfigRepository> { mockk { coEvery { getCurrentConfig() } returns config } }
						single { SignDocumentUseCase(signingRepository) }
					},
				),
			)
		}
		val response = client.post("/api/v1/sign") {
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

	/** Make signing succeed, and return the slot that captures what it was asked to sign with. */
	fun signsSuccessfully(): CapturingSlot<SigningParameters> = slot<SigningParameters>().also { captured ->
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = "%PDF-signed".encodeToByteArray(),
			outputName = "a.pdf",
			signatureId = "sig-1",
			signatureLevel = "PADES_BASELINE_B",
		).right()
	}

	test("a PADES_BASELINE_B signature is made without the TIMESTAMP operation, with or without noTimestamp") {
		listOf(
			SignatureLevel.PADES_BASELINE_B to emptyMap(),
			SignatureLevel.PADES_BASELINE_B to mapOf("noTimestamp" to "true"),
			SignatureLevel.PADES_BASELINE_LTA to mapOf("noTimestamp" to "true", "signatureLevel" to "PADES_BASELINE_B"),
		).forEach { (configuredLevel, fields) ->
			val captured = signsSuccessfully()
			sign(setOf(AllowedOperation.SIGN), configuredLevel, fields) { response ->
				withClue("$configuredLevel $fields") {
					response.status shouldBe HttpStatusCode.OK
					captured.captured.addTimestamp shouldBe ("noTimestamp" !in fields)
				}
			}
		}
	}

	test("noTimestamp at a level that carries a timestamp, requested or configured, is refused and nothing is signed") {
		listOf(
			SignatureLevel.PADES_BASELINE_B to mapOf("noTimestamp" to "true", "signatureLevel" to "PADES_BASELINE_LTA"),
			SignatureLevel.PADES_BASELINE_LT to mapOf("noTimestamp" to "true"),
		).forEach { (configuredLevel, fields) ->
			signsSuccessfully()
			val allowed = setOf(AllowedOperation.SIGN, AllowedOperation.TIMESTAMP)
			sign(allowed, configuredLevel, fields) { response ->
				withClue("$configuredLevel $fields") {
					response.status shouldBe HttpStatusCode.BadRequest
					val body = json.decodeFromString<ApiError>(response.bodyAsText())
					body.error shouldBe "LEVEL_REQUIRES_TIMESTAMP"
					body.message shouldContain (fields["signatureLevel"] ?: configuredLevel.name)
				}
			}
		}
		coVerify(exactly = 0) { signingRepository.signDocument(any()) }
	}
})
