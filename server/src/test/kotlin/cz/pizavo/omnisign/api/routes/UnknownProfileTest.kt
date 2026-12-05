package cz.pizavo.omnisign.api.routes

import arrow.core.left
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.GetDocumentTimestampInfoUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin

/**
 * Verifies that the operation routes refuse a profile the server does not have with
 * `404 PROFILE_NOT_FOUND`, as `GET /api/v1/config/resolved` does, instead of running on the global
 * defaults, and that an operation still runs under a profile the server has.
 */
class UnknownProfileTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }

	val serverConfig = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		operations = OperationsConfig(
			allowed = setOf(AllowedOperation.SIGN, AllowedOperation.VALIDATE, AllowedOperation.TIMESTAMP),
		),
		cors = CorsConfig(allowedOrigins = listOf("*")),
	)

	val signingConfig = AppConfig(
		global = GlobalConfig(),
		profiles = mapOf("qualified" to ProfileConfig(name = "qualified")),
	)

	val signingRepository = mockk<SigningRepository>()
	val validationRepository = mockk<ValidationRepository>()
	val archivingRepository = mockk<ArchivingRepository>()

	beforeTest { clearMocks(signingRepository, validationRepository, archivingRepository) }

	/**
	 * Run the server over the repository mocks and [signingConfig], post a small file to [path] with
	 * [profile] as its `profile` field when given, and hand the response to [check].
	 */
	fun post(path: String, profile: String?, check: suspend (HttpResponse) -> Unit) = testApplication {
		application {
			module(serverConfig)
			getKoin().loadModules(
				listOf(
					module {
						single<ConfigRepository> { mockk { coEvery { getCurrentConfig() } returns signingConfig } }
						single { SignDocumentUseCase(signingRepository) }
						single { ValidateDocumentUseCase(validationRepository) }
						single { ExtendDocumentUseCase(archivingRepository) }
						single { GetDocumentTimestampInfoUseCase(archivingRepository) }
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
						profile?.let { append("profile", it) }
					},
				),
			)
		}
		check(response)
	}

	/** Check that [response] refuses [profile] as a profile the server does not have. */
	suspend fun shouldRefuseProfile(response: HttpResponse, profile: String) {
		response.status shouldBe HttpStatusCode.NotFound
		json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe
			ApiError(error = "PROFILE_NOT_FOUND", message = "Profile '$profile' does not exist")
	}

	test("signing refuses a profile the server does not have, and signs nothing") {
		post("/api/v1/sign", profile = "qualifed") { shouldRefuseProfile(it, "qualifed") }

		coVerify(exactly = 0) { signingRepository.signDocument(any()) }
	}

	test("validation refuses a profile the server does not have, and validates nothing") {
		post("/api/v1/validate", profile = "qualifed") { shouldRefuseProfile(it, "qualifed") }

		coVerify(exactly = 0) { validationRepository.validateDocument(any()) }
	}

	test("timestamping refuses a profile the server does not have, and extends nothing") {
		post("/api/v1/timestamp", profile = "qualifed") { shouldRefuseProfile(it, "qualifed") }

		coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
	}

	test("the timestamp inspection refuses a profile the server does not have, and inspects nothing") {
		post("/api/v1/timestamp/inspect", profile = "qualifed") { shouldRefuseProfile(it, "qualifed") }

		coVerify(exactly = 0) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
	}

	test("an empty profile field names no profile the server has either") {
		post("/api/v1/validate", profile = "") { shouldRefuseProfile(it, "") }

		coVerify(exactly = 0) { validationRepository.validateDocument(any()) }
	}

	test("validation still runs under a profile the server has") {
		coEvery { validationRepository.validateDocument(any()) } returns ValidationError.validationFailed().left()

		post("/api/v1/validate", profile = "qualified") { response ->
			response.status shouldNotBe HttpStatusCode.NotFound
		}

		coVerify(exactly = 1) {
			validationRepository.validateDocument(match { it.resolvedConfig?.profileName == "qualified" })
		}
	}
})
