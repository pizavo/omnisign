package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.io.path.writeText
import kotlin.time.Instant

/**
 * Verifies that no answer of the server holds the credentials written into a URL of its signing
 * policy, by reading each answer as text, while the URLs that hold none are answered as they are.
 *
 * Every secret of the policy holds the text `s3cret`. No URL of the policy is opened: the validation
 * is a mock, and the server loads no trusted list in the background under test.
 */
class UrlCredentialsTest : FunSpec({

	val globalList = "https://user:s3cret@tl.example.org/global-list.xml"
	val queryList = "https://tl.example.org/query-list.xml?user=me&token=s3cret"
	val signingFile = tempdir().toPath().resolve("signing.yml")
	signingFile.writeText(
		"""
		global:
		  timestampServer:
		    url: https://user:s3cret@tsa.example.org/global-tsa
		  validation:
		    customTrustedLists:
		      - name: userinfo
		        source: $globalList
		      - name: query
		        source: $queryList
		      - name: unusable
		        source: https:/user:s3cret@tl.example.org/unusable-list.xml
		      - name: slash
		        source: https://AAAA/s3cret==@tl.example.org/slash-list.xml
		      - name: plain
		        source: https://tl.example.org:8443/lists/@2026/plain-list.xml
		profiles:
		  inline:
		    - name: archival
		      timestampServer:
		        url: https://tsa.example.org/profile-tsa?key=s3cret
		      validation:
		        customTrustedLists:
		          - name: own
		            source: https://s3cret@[2001:db8::1]:8443/own-list.xml
		""".trimIndent(),
	)

	/** Run [block] against a server with the policy above, whose validation answers with [report]. */
	fun withServer(report: ValidationReport? = null, block: suspend ApplicationTestBuilder.() -> Unit) {
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
						cors = CorsConfig(allowedOrigins = listOf("*")),
						signingConfigFile = signingFile.toString(),
						trustStoreDir = tempdir().toString(),
					),
				)
				val repository = mockk<ValidationRepository>()
				if (report != null) coEvery { repository.validateDocument(any()) } returns report.right()
				getKoin().loadModules(listOf(module { single { ValidateDocumentUseCase(repository) } }))
			}
			block()
		}
	}

	val plainList = "\"https://tl.example.org:8443/lists/@2026/plain-list.xml\""
	val globalLists = listOf(
		"\"https://...@tl.example.org/global-list.xml\"",
		"\"https://tl.example.org/query-list.xml?...\"",
		plainList,
	)
	val globalServer = "\"https://...@tsa.example.org/global-tsa\""
	val ownList = "\"https://...@[2001:db8::1]:8443/own-list.xml\""
	val ownServer = "\"https://tsa.example.org/profile-tsa?...\""

	test("no config endpoint answers with the credentials of a URL, and each still tells which list is meant") {
		withServer {
			mapOf(
				"global" to globalLists + globalServer,
				"profiles" to listOf(ownList, ownServer),
				"profiles/archival" to listOf(ownList, ownServer),
				"resolved" to globalLists + globalServer,
				"resolved?profile=archival" to globalLists + ownList + ownServer,
			).forEach { (path, urls) ->
				withClue(path) {
					val response = client.get("/api/v1/config/$path")
					response.status shouldBe HttpStatusCode.OK
					val body = response.bodyAsText()
					body shouldNotContain "s3cret"
					urls.forEach { body shouldContain it }
				}
			}
		}
	}

	test("no file of the exported configuration holds the credentials of a URL") {
		withServer {
			val response = client.get("/api/v1/config/export")
			response.status shouldBe HttpStatusCode.OK
			val files = mutableMapOf<String, String>()
			ZipInputStream(ByteArrayInputStream(response.readRawBytes())).use { zip ->
				generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().decodeToString() }
			}
			files.keys shouldContain "config.json"
			files.forEach { (name, text) -> withClue(name) { text shouldNotContain "s3cret" } }
			val config = files.getValue("config.json")
			listOf("global-list", "query-list", "unusable-list", "AAAA", "own-list")
				.forEach { config shouldNotContain it }
			listOf(plainList, globalServer, ownServer).forEach { config shouldContain it }
		}
	}

	test("the raw reports of a validation hold no credentials of a trusted list's URL") {
		val report = ValidationReport(
			documentName = "contract.pdf",
			validationTime = Instant.parse("2026-01-01T00:00:00Z"),
			overallResult = ValidationResult.NO_SIGNATURES,
			signatures = emptyList(),
			rawReports = mapOf(
				RawReportFormat.XML_DIAGNOSTIC to "<Url>$globalList</Url><Url>${queryList.replace("&", "&amp;")}</Url>",
			),
		)
		withServer(report) {
			val response = client.post("/api/v1/validate") {
				setBody(
					MultiPartFormDataContent(
						formData {
							append("formats", "XML_DIAGNOSTIC")
							append(
								"file",
								"%PDF-1.7".encodeToByteArray(),
								Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"contract.pdf\"") },
							)
						},
					),
				)
			}
			response.status shouldBe HttpStatusCode.OK
			val body = response.bodyAsText()
			body shouldNotContain "s3cret"
			body shouldContain "https://...@tl.example.org/global-list.xml"
			body shouldContain "https://tl.example.org/query-list.xml?..."
		}
	}
})
