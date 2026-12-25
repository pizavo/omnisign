package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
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
 * Verifies how `POST /api/v1/timestamp/inspect` answers for a document it cannot inspect, with the
 * inspection the server really runs: a PDF that needs a password and a file that is no PDF, or a damaged
 * one, are the request's fault and answered as the extension answers them, not as a fault of the server.
 * For a damaged one that answer of `POST /api/v1/timestamp` is verified here too.
 */
class TimestampInspectDocumentTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }

	/** The text of a one-page PDF with its cross-reference table, whose trailer names [encryption] as well. */
	fun pdf(encryption: String = ""): String {
		val objects = listOf(
			"1 0 obj <</Type /Catalog /Pages 2 0 R>> endobj\n",
			"2 0 obj <</Type /Pages /Kids [3 0 R] /Count 1>> endobj\n",
			"3 0 obj <</Type /Page /Parent 2 0 R /MediaBox [0 0 200 200]>> endobj\n",
		)
		val offsets = objects.runningFold("%PDF-1.4\n".length) { offset, written -> offset + written.length }
		return buildString {
			append("%PDF-1.4\n")
			objects.forEach(::append)
			append("xref\n0 4\n0000000000 65535 f \n")
			offsets.dropLast(1).forEach { append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
			append("trailer <</Root 1 0 R /Size 4 $encryption>>\nstartxref\n${offsets.last()}\n%%EOF\n")
		}
	}

	/** An encryption whose keys no password yields, so that the empty one does not open the document. */
	val passwordNeeded = "/ID [<00> <00>] /Encrypt " +
		"<</Filter /Standard /V 1 /R 2 /P -4 /O <${"11".repeat(32)}> /U <${"22".repeat(32)}>>>"

	/**
	 * Run the server, which reaches no trusted list, post [document] to [route], the inspection's unless another
	 * is given, and hand the answer to [check]. The timestamp server of its configuration is one nobody runs.
	 */
	fun inspect(
		document: String,
		route: String = "/api/v1/timestamp/inspect",
		check: suspend (HttpResponse) -> Unit,
	) = testApplication {
		application {
			module(
				ServerConfig(
					listen = ListenConfig(host = "127.0.0.1"),
					operations = OperationsConfig(allowed = setOf(AllowedOperation.TIMESTAMP)),
					cors = CorsConfig(allowedOrigins = listOf("*")),
					trustStoreDir = tempdir().path,
				),
			)
			getKoin().loadModules(
				listOf(
					module {
						single<ConfigRepository> {
							mockk {
								coEvery { getCurrentConfig() } returns AppConfig(
									global = GlobalConfig(
										timestampServer = TimestampServerConfig(url = "http://127.0.0.1:9/"),
										validation = ValidationConfig(useEuLotl = false),
									),
								)
							}
						}
					},
				),
			)
		}
		val response = client.post(route) {
			setBody(
				MultiPartFormDataContent(
					formData {
						append("file", document.encodeToByteArray(), Headers.build {
							append(HttpHeaders.ContentDisposition, "filename=\"a.pdf\"")
							append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
						})
					},
				),
			)
		}
		check(response)
	}

	test("a PDF that needs a password is answered with 422 ENCRYPTED_DOCUMENT") {
		inspect(pdf(passwordNeeded)) { response ->
			response.status shouldBe HttpStatusCode.UnprocessableEntity
			json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe ApiError(
				error = "ENCRYPTED_DOCUMENT",
				message = ArchivingError.pdfEncrypted().message,
				details = "Cannot decrypt PDF, the password is incorrect",
			)
		}
	}

	test("a file that is no PDF is answered with 400 MALFORMED_DOCUMENT") {
		inspect("this is not a PDF") { response ->
			response.status shouldBe HttpStatusCode.BadRequest
			json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe ApiError(
				error = "MALFORMED_DOCUMENT",
				message = ArchivingError.malformedPdf().message,
				details = "input has no %PDF- header",
			)
		}
	}

	test("a PDF cut short is answered with 400 MALFORMED_DOCUMENT and what the parser misses") {
		inspect(pdf().substringBefore("2 0 obj")) { response ->
			response.status shouldBe HttpStatusCode.BadRequest
			json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe ApiError(
				error = "MALFORMED_DOCUMENT",
				message = ArchivingError.malformedPdf().message,
				details = "Page tree root must be a dictionary",
			)
		}
	}

	test("a PDF cut short is answered with 400 MALFORMED_DOCUMENT when it is to be extended too") {
		inspect(pdf().substringBefore("2 0 obj"), route = "/api/v1/timestamp") { response ->
			response.status shouldBe HttpStatusCode.BadRequest
			val error = json.decodeFromString<ApiError>(response.bodyAsText())
			error.error shouldBe "MALFORMED_DOCUMENT"
			error.message shouldBe ArchivingError.malformedPdf().message
		}
	}

	test("a PDF that opens is inspected") {
		inspect(pdf()) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<DocumentTimestampInfo>(response.bodyAsText()) shouldBe
				DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false)
		}
	}
})
