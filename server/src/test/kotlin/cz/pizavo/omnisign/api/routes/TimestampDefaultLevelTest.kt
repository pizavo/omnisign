package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin

/**
 * Verifies that `POST /api/v1/timestamp` extends a document to `PADES_BASELINE_LTA` when the request
 * names no `targetLevel`, the default the API description promises its clients.
 */
class TimestampDefaultLevelTest : FunSpec({

	test("a timestamp request without a target level extends to B-LTA") {
		val captured = slot<ArchivingParameters>()
		val archivingRepository = mockk<ArchivingRepository> {
			coEvery { extendDocument(capture(captured)) } returns ArchivingResult(
				outputBytes = "%PDF-extended".encodeToByteArray(),
				outputName = "a.pdf",
				newSignatureLevel = "PAdES-BASELINE-LTA",
			).right()
		}

		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(allowed = setOf(AllowedOperation.TIMESTAMP)),
						cors = CorsConfig(allowedOrigins = listOf("*")),
					),
				)
				getKoin().loadModules(
					listOf(
						module {
							single<ConfigRepository> {
								mockk { coEvery { getCurrentConfig() } returns AppConfig(global = GlobalConfig()) }
							}
							single { ExtendDocumentUseCase(archivingRepository) }
						},
					),
				)
			}
			val response = client.post("/api/v1/timestamp") {
				setBody(
					MultiPartFormDataContent(
						formData {
							append("file", ByteArray(64), Headers.build {
								append(HttpHeaders.ContentDisposition, "filename=\"a.pdf\"")
								append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
							})
						},
					),
				)
			}

			response.status shouldBe HttpStatusCode.OK
		}

		captured.captured.targetLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}
})
