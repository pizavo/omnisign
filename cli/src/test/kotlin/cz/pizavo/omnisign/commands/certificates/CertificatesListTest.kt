package cz.pizavo.omnisign.commands.certificates

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import kotlin.time.Instant

/**
 * Behavioral tests for the [CertificatesList] CLI command.
 */
class CertificatesListTest : FunSpec({

	val signingRepository: SigningRepository = mockk()

	fun cert(alias: String) = AvailableCertificateInfo(
		alias = alias,
		subjectDN = "CN=$alias",
		issuerDN = "CN=CA",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"),
		validTo = Instant.parse("2027-01-01T00:00:00Z"),
		tokenType = "FILE",
		keyUsages = listOf("digitalSignature"),
	)

	extension(
		KoinExtension(
			module {
				single { ListCertificatesUseCase(signingRepository) }
				single<PasswordCallback> { mockk() }
			},
			mode = KoinLifecycleMode.Test
		)
	)

	test("lists certificates on success") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = listOf(cert("my-cert")),
		).right()

		val result = Omnisign().test(listOf("certificates", "list"))

		result.output shouldContain "AVAILABLE CERTIFICATES"
		result.output shouldContain "my-cert"
		result.statusCode shouldBe 0
	}

	test("an empty list points to sign --keystore for a PKCS#12 file and to config pkcs11 add for a token") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = emptyList(),
		).right()

		val result = Omnisign().test(listOf("certificates", "list"))

		result.stdout shouldContain "No certificates found"
		result.stdout shouldContain "'sign --keystore <file>'"
		result.stdout shouldContain "'config pkcs11 add'"
		result.stdout shouldNotContain "config set"
		result.statusCode shouldBe 0
	}

	test("an empty list after token warnings counts the tokens and points to sign --keystore") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = emptyList(),
			tokenWarnings = listOf(
				TokenDiscoveryWarning("t1", "Smart Card", LocalizableText.Literal("Access denied")),
			),
		).right()

		val result = Omnisign().test(listOf("certificates", "list"))

		result.stdout shouldContain "No signing-capable certificates found. 1 token(s) could not be accessed"
		result.stdout shouldContain "'sign --keystore <file>'"
		result.stdout shouldNotContain "config set"
		result.statusCode shouldBe 0
	}

	test("token warnings show the text of their message on stderr, and their details where there are some") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = listOf(cert("ok")),
			tokenWarnings = listOf(
				TokenDiscoveryWarning("t1", "Smart Card", LocalizableText.Literal("Access denied")),
				TokenDiscoveryWarning(
					"t2",
					"eToken",
					LocalizableText.Keyed(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, listOf("eToken")),
					"CKR_TOKEN_NOT_PRESENT",
				),
			),
		).right()

		val result = Omnisign().test(listOf("certificates", "list"))

		val warnings = result.stderr.lines()
			.filter { "Could not read token " in it || "└─" in it }
			.map { it.substringAfter("Could not read token ").trim() }
		warnings shouldContainExactly listOf(
			"'Smart Card': Access denied",
			"'eToken': Failed to load certificates from token 'eToken'",
			"└─ CKR_TOKEN_NOT_PRESENT",
		)
		result.statusCode shouldBe 0
	}

	test("error exits with code 1") {
		coEvery { signingRepository.listAvailableCertificates() } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Discovery failed")).left()

		val result = Omnisign().test(listOf("certificates", "list"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Failed to list certificates: Discovery failed"
	}

	test("--json outputs structured JSON on success") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = listOf(cert("json-cert")),
		).right()

		val result = Omnisign().test(listOf("--json", "certificates", "list"))

		result.output shouldContain "\"success\""
		result.output shouldContain "json-cert"
		result.statusCode shouldBe 0
	}

	test("--json outputs JSON error with exit code 1") {
		coEvery { signingRepository.listAvailableCertificates() } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Token error")).left()

		val result = Omnisign().test(listOf("--json", "certificates", "list"))

		result.output shouldContain "\"success\""
		result.output shouldContain "Token error"
		result.statusCode shouldBe 1
	}

	test("--json writes every key, with null for what a certificate or a token warning does not state") {
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = listOf(cert("json-cert")),
			tokenWarnings = listOf(
				TokenDiscoveryWarning("t1", "Smart Card", LocalizableText.Literal("Access denied")),
			),
			lockedTokens = listOf(LockedTokenInfo("t2", "Signing Card", "PKCS11")),
		).right()

		val result = Omnisign().test(listOf("--json", "certificates", "list"))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			putJsonArray("certificates") {
				addJsonObject {
					put("alias", "json-cert")
					put("subjectDN", "CN=json-cert")
					put("issuerDN", "CN=CA")
					put("validFrom", "2024-01-01T00:00:00Z")
					put("validTo", "2027-01-01T00:00:00Z")
					put("tokenType", "FILE")
					putJsonArray("keyUsages") { add("digitalSignature") }
					put("isQualified", JsonNull)
					put("isQscd", JsonNull)
				}
			}
			putJsonArray("tokenWarnings") {
				addJsonObject {
					put("tokenId", "t1")
					put("tokenName", "Smart Card")
					put("message", "Access denied")
					put("details", JsonNull)
				}
			}
			putJsonArray("lockedTokens") {
				addJsonObject {
					put("tokenId", "t2")
					put("tokenName", "Signing Card")
					put("tokenType", "PKCS11")
				}
			}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("--json --no-prompt lists the tokens it could not unlock, which the text output lists on stderr") {
		coEvery { signingRepository.listAvailableCertificates(false) } returns CertificateDiscoveryResult(
			certificates = emptyList(),
			lockedTokens = listOf(LockedTokenInfo("t2", "Signing Card", "PKCS11")),
		).right()

		val json = Omnisign().test(listOf("--json", "certificates", "list", "--no-prompt"))
		val text = Omnisign().test(listOf("certificates", "list", "--no-prompt"))

		Json.parseToJsonElement(json.stdout).jsonObject["lockedTokens"] shouldBe buildJsonArray {
			addJsonObject {
				put("tokenId", "t2")
				put("tokenName", "Signing Card")
				put("tokenType", "PKCS11")
			}
		}
		text.stderr shouldContain "Signing Card (PKCS11)"
		json.statusCode shouldBe 0
		coVerify { signingRepository.listAvailableCertificates(false) }
	}

	test("--json writes every key of a failure, with empty lists and null for the error's empty parts") {
		coEvery { signingRepository.listAvailableCertificates() } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Token error")).left()

		val result = Omnisign().test(listOf("--json", "certificates", "list"))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			putJsonArray("certificates") {}
			putJsonArray("tokenWarnings") {}
			putJsonArray("lockedTokens") {}
			putJsonObject("error") {
				put("message", "Token error")
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
		result.statusCode shouldBe 1
	}
})

