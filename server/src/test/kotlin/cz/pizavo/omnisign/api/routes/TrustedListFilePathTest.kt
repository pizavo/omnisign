package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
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
import kotlin.io.path.writeText
import kotlin.time.Instant

/**
 * Verifies that the server answers a validation, a signature and an extension without the directory that
 * holds the signing certificate of a trusted list it could not read, while the answer still names the file.
 *
 * The signing policy names a certificate with a Linux path and one with a Windows path. Neither is opened:
 * the operations are mocks, and the server loads no trusted list in the background under test.
 */
class TrustedListFilePathTest : FunSpec({

	val linuxPath = "/srv/institution/certs/linux-tl.pem"
	val windowsPath = """C:\institution\certs\windows-tl.pem"""
	val signingFile = tempdir().toPath().resolve("signing.yml")
	signingFile.writeText(
		"""
		global:
		  validation:
		    customTrustedLists:
		      - name: linux
		        source: https://tl.example.org/linux.xml
		        signingCertPath: $linuxPath
		      - name: windows
		        source: https://tl.example.org/windows.xml
		        signingCertPath: '$windowsPath'
		""".trimIndent(),
	)

	val warnings = listOf("linux" to linuxPath, "windows" to windowsPath).map { (name, path) ->
		LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_SIGNING_CERTIFICATE_UNREADABLE, name, path)
	}
	val worded = warnings.map { AnnotatedWarning(LocalizableText.Literal(it.english())) }

	val validationRepository = mockk<ValidationRepository> {
		coEvery { validateDocument(any()) } returns ValidationReport(
			documentName = "contract.pdf",
			validationTime = Instant.parse("2026-01-01T00:00:00Z"),
			overallResult = ValidationResult.NO_SIGNATURES,
			signatures = emptyList(),
			tlWarnings = warnings,
			notices = warnings,
		).right()
	}
	val signingRepository = mockk<SigningRepository> {
		coEvery { signDocument(any()) } returns SigningResult(
			outputBytes = "%PDF-signed".encodeToByteArray(),
			outputName = "contract.pdf",
			signatureId = "S-1",
			signatureLevel = "PAdES-BASELINE-B",
			annotatedWarnings = worded,
		).right()
	}
	val archivingRepository = mockk<ArchivingRepository> {
		coEvery { extendDocument(any()) } returns ArchivingResult(
			outputBytes = "%PDF-extended".encodeToByteArray(),
			outputName = "contract.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
			annotatedWarnings = worded,
		).right()
	}

	/**
	 * Post a small file with [fields] to [path] of a server with the policy above, and check the text that
	 * [answerOf] reads from the response: it names both files and neither directory.
	 */
	fun checkAnswer(path: String, fields: Map<String, String>, answerOf: suspend (HttpResponse) -> String?) =
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(allowed = AllowedOperation.entries.toSet()),
						cors = CorsConfig(allowedOrigins = listOf("*")),
						signingConfigFile = signingFile.toString(),
						trustStoreDir = tempdir().toString(),
					),
				)
				getKoin().loadModules(
					listOf(
						module {
							single { ValidateDocumentUseCase(validationRepository) }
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
							append(
								"file",
								"%PDF-1.7".encodeToByteArray(),
								Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"contract.pdf\"") },
							)
							fields.forEach { (name, value) -> append(name, value) }
						},
					),
				)
			}
			response.status shouldBe HttpStatusCode.OK
			val answer = answerOf(response).shouldNotBeNull()
			listOf("srv", "institution", "certs").forEach { withClue(it) { answer shouldNotContain it } }
			listOf("linux-tl.pem", "windows-tl.pem").forEach {
				answer shouldContain "signing certificate $it cannot be read"
			}
		}

	test("the report of a validation names the files without their directories") {
		checkAnswer("/api/v1/validate", emptyMap()) { it.bodyAsText() }
	}

	test("the result header of a signed document names the files without their directories") {
		checkAnswer("/api/v1/sign", mapOf("signatureLevel" to "PADES_BASELINE_B", "noTimestamp" to "true")) {
			it.headers["X-OmniSign-Result"]
		}
	}

	test("the result header of an extended document names the files without their directories") {
		checkAnswer("/api/v1/timestamp", mapOf("targetLevel" to "PADES_BASELINE_T")) {
			it.headers["X-OmniSign-Result"]
		}
	}
})
