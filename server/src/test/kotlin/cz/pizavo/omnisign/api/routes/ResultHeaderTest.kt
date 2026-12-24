package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.SigningResultMeta
import cz.pizavo.omnisign.api.model.responses.TimestampResultMeta
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse

/**
 * Verifies that the `X-OmniSign-Result` header of a signed or timestamped document carries the
 * names and texts outside ASCII as `\uXXXX` escapes, which Netty sends unchanged, and that a JSON
 * parser reads the header back as the result's metadata, letters such as ř and š included. A keyed
 * warning carries its English beside its key, so a web app built without that key can show it, and
 * a timestamped document's header says whether its revocation data could not be refreshed and
 * whether the level it reached could not be read back.
 *
 * The first five tests run the routes on Ktor's test engine, which passes a header on as a string.
 * The last signs on Netty, which writes a header one byte per character and turns each character
 * above U+00FF into `?`, and reads the answer with the JDK's HTTP client.
 */
class ResultHeaderTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }

	val serverConfig = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		operations = OperationsConfig(allowed = setOf(AllowedOperation.SIGN, AllowedOperation.TIMESTAMP)),
		cors = CorsConfig(allowedOrigins = listOf("*")),
	)

	val keyedSummary = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "Jiří Dvořák")

	val warnings = listOf(
		AnnotatedWarning(
			summary = LocalizableText.Literal("Certifikát Jiřího Dvořáka brzy vyprší"),
			affectedIds = listOf("C-1"),
			idNames = mapOf("C-1" to "Jiří Dvořák"),
		),
		AnnotatedWarning(
			summary = keyedSummary,
			affectedIds = listOf("C-1"),
			idNames = mapOf("C-1" to "Jiří Dvořák"),
		),
	)

	val signingRepository = mockk<SigningRepository> {
		coEvery { signDocument(any()) } returns SigningResult(
			outputBytes = "%PDF-signed".encodeToByteArray(),
			outputName = "přihláška.pdf",
			signatureId = "sig-přihláška",
			signatureLevel = "PAdES-BASELINE-B",
			annotatedWarnings = warnings,
		).right()
	}
	val archivingRepository = mockk<ArchivingRepository> {
		coEvery { extendDocument(any()) } returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "přihláška.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
			annotatedWarnings = warnings,
			achievedLevel = SignatureLevel.PADES_BASELINE_T,
		).right()
	}

	/**
	 * Run the server over the repository mocks, post a small file with [fields] to [path], and hand
	 * the response to [check].
	 */
	fun post(path: String, fields: Map<String, String>, check: suspend (HttpResponse) -> Unit) = testApplication {
		application {
			module(serverConfig)
			getKoin().loadModules(
				listOf(
					module {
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
							append(HttpHeaders.ContentDisposition, "filename=\"prihlaska.pdf\"")
							append(HttpHeaders.ContentType, ContentType.Application.Pdf.toString())
						})
						fields.forEach { (name, value) -> append(name, value) }
					},
				),
			)
		}
		check(response)
	}

	/** The `X-OmniSign-Result` header of [response], checked to be printable ASCII throughout. */
	fun asciiResultHeader(response: HttpResponse): String {
		val header = response.headers["X-OmniSign-Result"].shouldNotBeNull()
		header.all { it.code in 0x20..0x7E } shouldBe true
		return header
	}

	test("a signed document's result header escapes the letters outside ASCII and reads back as its metadata") {
		post("/api/v1/sign", mapOf("signatureLevel" to "PADES_BASELINE_B", "noTimestamp" to "true")) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<SigningResultMeta>(asciiResultHeader(response)) shouldBe SigningResultMeta(
				signatureId = "sig-přihláška",
				signatureLevel = "PAdES-BASELINE-B",
				annotatedWarnings = warnings,
			)
		}
	}

	test("a signature below the level asked for is returned with that level, the reason and the flag in the header") {
		val shortfall = AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LT",
			),
			affectedIds = listOf("C-1"),
		)
		coEvery {
			signingRepository.signDocument(match { it.signatureLevel == SignatureLevel.PADES_BASELINE_LT })
		} returns SigningResult(
			outputBytes = "%PDF-short".encodeToByteArray(),
			outputName = "prihlaska.pdf",
			signatureId = "sig-short",
			signatureLevel = "PADES_BASELINE_T",
			annotatedWarnings = listOf(shortfall),
			hasRevocationWarnings = true,
		).right()

		post("/api/v1/sign", mapOf("signatureLevel" to "PADES_BASELINE_LT")) { response ->
			response.status shouldBe HttpStatusCode.OK
			response.bodyAsText() shouldBe "%PDF-short"
			json.decodeFromString<SigningResultMeta>(asciiResultHeader(response)) shouldBe SigningResultMeta(
				signatureId = "sig-short",
				signatureLevel = "PADES_BASELINE_T",
				annotatedWarnings = listOf(shortfall),
				hasRevocationWarnings = true,
			)
		}
	}

	test("a timestamped document's result header escapes the letters outside ASCII and reads back as its metadata") {
		post("/api/v1/timestamp", mapOf("targetLevel" to "PADES_BASELINE_T")) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<TimestampResultMeta>(asciiResultHeader(response)) shouldBe TimestampResultMeta(
				newLevel = "PAdES-BASELINE-T",
				annotatedWarnings = warnings,
			)
		}
	}

	test("a timestamped document's result header says when its revocation data could not be refreshed") {
		coEvery {
			archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT })
		} returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "prihlaska.pdf",
			newSignatureLevel = "PADES_BASELINE_LT",
			achievedLevel = SignatureLevel.PADES_BASELINE_LT,
			revocationNotRefreshed = true,
		).right()

		post("/api/v1/timestamp", mapOf("targetLevel" to "PADES_BASELINE_LT")) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<TimestampResultMeta>(asciiResultHeader(response)) shouldBe TimestampResultMeta(
				newLevel = "PADES_BASELINE_LT",
				revocationNotRefreshed = true,
			)
		}
	}

	test("a timestamped document's result header says when the level it reached could not be read back") {
		coEvery {
			archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
		} returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "prihlaska.pdf",
			newSignatureLevel = "PADES_BASELINE_LTA",
			achievedLevel = null,
		).right()

		post("/api/v1/timestamp", mapOf("targetLevel" to "PADES_BASELINE_LTA")) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<TimestampResultMeta>(asciiResultHeader(response)) shouldBe TimestampResultMeta(
				newLevel = "PADES_BASELINE_LTA",
				achievedLevelUnknown = true,
			)
		}
	}

	test("a document extended below the level asked for is sent with the level it reached, the reason and the flag") {
		val shortfall = AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LTA",
			),
		)
		coEvery {
			archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
		} returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "prihlaska.pdf",
			newSignatureLevel = "PADES_BASELINE_T",
			annotatedWarnings = listOf(shortfall),
			achievedLevel = SignatureLevel.PADES_BASELINE_T,
		).right()

		post("/api/v1/timestamp", mapOf("targetLevel" to "PADES_BASELINE_LTA")) { response ->
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<TimestampResultMeta>(asciiResultHeader(response)) shouldBe TimestampResultMeta(
				newLevel = "PADES_BASELINE_T",
				annotatedWarnings = listOf(shortfall),
				revocationDataMissing = true,
			)
		}
	}

	test("a keyed warning's result header carries its English beside its key, escaped like the rest") {
		post("/api/v1/sign", mapOf("signatureLevel" to "PADES_BASELINE_B", "noTimestamp" to "true")) { response ->
			response.status shouldBe HttpStatusCode.OK
			val summary = Json.parseToJsonElement(asciiResultHeader(response)).jsonObject
				.getValue("annotatedWarnings").jsonArray[1].jsonObject
				.getValue("summary").jsonObject

			summary.getValue("key").jsonPrimitive.content shouldBe "WARNING_REVOCATION_NOT_FOUND"
			summary.getValue("english").jsonPrimitive.content shouldBe keyedSummary.english()
			keyedSummary.english() shouldContain "Jiří Dvořák"
		}
	}

	test("on Netty, a signed document's result header reaches the client with the names whole") {
		val server = embeddedServer(Netty, configure = {
			connector {
				host = "127.0.0.1"
				port = 0
			}
		}) {
			module(serverConfig)
			getKoin().loadModules(listOf(module { single { SignDocumentUseCase(signingRepository) } }))
		}.start(wait = false)
		try {
			val port = server.engine.resolvedConnectors().first().port
			JdkHttpClient.newBuilder().version(JdkHttpClient.Version.HTTP_1_1).build().use { client ->
				val response = client.send(signingRequest(port), JdkHttpResponse.BodyHandlers.discarding())

				response.statusCode() shouldBe HttpStatusCode.OK.value
				val header = response.headers().firstValue("X-OmniSign-Result").orElseThrow()
				json.decodeFromString<SigningResultMeta>(header) shouldBe SigningResultMeta(
					signatureId = "sig-přihláška",
					signatureLevel = "PAdES-BASELINE-B",
					annotatedWarnings = warnings,
				)
			}
		} finally {
			server.stop(gracePeriodMillis = 100, timeoutMillis = 1000)
		}
	}
}) {
	companion object {

		/** How long the JDK's client waits for the server on Netty to answer. */
		private val TIMEOUT = 30.seconds

		/** Boundary of the multipart signing request sent to the server on Netty. */
		private const val BOUNDARY = "omnisign-result-header-test"

		/**
		 * A `POST /api/v1/sign` request to the server on [port], carrying a small file and asking for
		 * PAdES BASELINE-B without a timestamp, so that no timestamp server is needed.
		 */
		private fun signingRequest(port: Int): JdkHttpRequest {
			val body = buildString {
				append("--$BOUNDARY\r\n")
				append("Content-Disposition: form-data; name=\"file\"; filename=\"prihlaska.pdf\"\r\n")
				append("Content-Type: application/pdf\r\n\r\n")
				append("%PDF-1.7\r\n")
				for ((name, value) in listOf("signatureLevel" to "PADES_BASELINE_B", "noTimestamp" to "true")) {
					append("--$BOUNDARY\r\n")
					append("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
					append("$value\r\n")
				}
				append("--$BOUNDARY--\r\n")
			}
			return JdkHttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/sign"))
				.timeout(TIMEOUT.toJavaDuration())
				.header(HttpHeaders.ContentType, "multipart/form-data; boundary=$BOUNDARY")
				.POST(JdkHttpRequest.BodyPublishers.ofString(body))
				.build()
		}
	}
}
