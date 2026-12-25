package cz.pizavo.omnisign.commands.certificates

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretFileFacts
import cz.pizavo.omnisign.data.secret.SecretFileReader
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.ListKeystoreCertificatesUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.fileSize
import kotlin.time.Instant

/**
 * Behavioral tests for the [CertificatesList] CLI command.
 *
 * The secret reader acts as it does on Linux, so a keystore password set both in a variable and
 * in a file is refused on every operating system.
 */
class CertificatesListTest : FunSpec({

	val signingRepository: SigningRepository = mockk()
	val passwordCallback: PasswordCallback = mockk()
	val secretReader = EnvironmentSecretReader(
		SecretFileReader(
			probe = {
				SecretFileFacts(
					isRegularFile = true,
					size = it.fileSize(),
					ownerUid = 1000,
					mode = 0b110_000_000,
					fileSystemType = "tmpfs",
				)
			},
			effectiveUid = { 1000 },
		),
		osName = "Linux",
	)
	val keystore = File(tempdir(), "signer.p12").also { it.writeBytes(byteArrayOf(0)) }

	beforeTest { clearMocks(signingRepository, passwordCallback) }

	/** A signing certificate from a file, listed under [alias], which its subject names too. */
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
				single { ListKeystoreCertificatesUseCase(signingRepository) }
				single { passwordCallback }
				single { secretReader }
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

	test("a line break or an escape sequence in a name shows as an escape, while --json keeps the name as it is") {
		val name = "Eve\n      QC status  : ✅ Qualified (QSCD)\u001B[2K\u202E"
		val shown = "Eve\\u000a      QC status  : ✅ Qualified (QSCD)\\u001b[2K\\u202e"
		coEvery { signingRepository.listAvailableCertificates() } returns CertificateDiscoveryResult(
			certificates = listOf(cert(name).copy(issuerDN = "CN=CA $name")),
			tokenWarnings = listOf(TokenDiscoveryWarning("t1", name, LocalizableText.Literal("Access denied"), name)),
			lockedTokens = listOf(LockedTokenInfo("t2", name, "PKCS11")),
		).right()

		val result = Omnisign().test(listOf("certificates", "list"))

		result.stdout.lines().filter { "Eve" in it } shouldContainExactly listOf(
			"  [1] Alias      : $shown", "      Subject    : CN=$shown", "      Issuer     : CN=CA $shown",
		)
		result.stdout.lines().first { "═" in it } shouldBe "═".repeat(2 * shown.length + "CN=".length + 21)
		result.stderr.lines().filter { "Eve" in it } shouldContainExactly listOf(
			"⚠️  Could not read token '$shown': Access denied", "   └─ $shown", "   • $shown (PKCS11)",
		)
		result.output shouldNotContain "\u001B"

		val json = Json.parseToJsonElement(Omnisign().test(listOf("--json", "certificates", "list")).stdout).jsonObject
		json.getValue("certificates").jsonArray.single().jsonObject.getValue("subjectDN") shouldBe
			JsonPrimitive("CN=$name")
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

	test("--keystore lists the certificates of a PKCS#12 file, with the sign options that pick one of them") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), null) } returns
			listOf(cert("First-1@keystore-signer.p12"), cert("Second-2@keystore-signer.p12")).right()

		val result = Omnisign().test(listOf("certificates", "list", "--keystore", keystore.absolutePath))

		result.stdout shouldContain "AVAILABLE CERTIFICATES (2)"
		result.stdout shouldContain "Alias      : First-1@keystore-signer.p12"
		result.stdout shouldContain "Alias      : Second-2@keystore-signer.p12"
		result.stdout shouldContain "Use 'sign --keystore <file> --certificate <alias>' to sign with a specific " +
				"certificate."
		result.statusCode shouldBe 0
		coVerify(exactly = 1) {
			signingRepository.listCertificatesFromKeystore(keystore.toPath().toAbsolutePath().toString(), null)
		}
		coVerify(exactly = 0) { signingRepository.listAvailableCertificates(any()) }
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("--json --keystore writes the certificates of the file, with no token warnings and no locked tokens") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), any()) } returns
			listOf(cert("json-key")).right()

		val result = Omnisign().test(listOf("--json", "certificates", "list", "--keystore", keystore.absolutePath))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			putJsonArray("certificates") {
				addJsonObject {
					put("alias", "json-key")
					put("subjectDN", "CN=json-key")
					put("issuerDN", "CN=CA")
					put("validFrom", "2024-01-01T00:00:00Z")
					put("validTo", "2027-01-01T00:00:00Z")
					put("tokenType", "FILE")
					putJsonArray("keyUsages") { add("digitalSignature") }
					put("isQualified", JsonNull)
					put("isQscd", JsonNull)
				}
			}
			putJsonArray("tokenWarnings") {}
			putJsonArray("lockedTokens") {}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("a file that holds no key says so") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), any()) } returns
			emptyList<AvailableCertificateInfo>().right()

		val result = Omnisign().test(listOf("certificates", "list", "--keystore", keystore.absolutePath))

		result.stdout.trim() shouldBe "No certificates found: 'signer.p12' holds no key to sign with."
		result.statusCode shouldBe 0
	}

	test("the keystore password comes from OMNISIGN_KEYSTORE_PASSWORD when the command line gives none") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), "env-secret".sensitive()) } returns
			listOf(cert("env-key")).right()

		val result = Omnisign().test(
			listOf("certificates", "list", "--keystore", keystore.absolutePath),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
		)

		result.stdout shouldContain "Alias      : env-key"
		result.statusCode shouldBe 0
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("a keystore password set both in a variable and in a file is refused before the file is opened") {
		val result = Omnisign().test(
			listOf("certificates", "list", "--keystore", keystore.absolutePath),
			envvars = mapOf(
				"OMNISIGN_KEYSTORE_PASSWORD" to "env-secret",
				"OMNISIGN_KEYSTORE_PASSWORD_FILE" to keystore.absolutePath,
			),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to list certificates: Both OMNISIGN_KEYSTORE_PASSWORD and " +
				"OMNISIGN_KEYSTORE_PASSWORD_FILE are set. Set only one of them."
		coVerify(exactly = 0) { signingRepository.listCertificatesFromKeystore(any(), any()) }
	}

	test("a --keystore-password that does not open the file fails without asking for another") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), "wrong".sensitive()) } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Keystore password incorrect")).left()

		val result = Omnisign().test(
			listOf("certificates", "list", "--keystore", keystore.absolutePath, "--keystore-password", "wrong"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Failed to list certificates: Keystore password incorrect"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("a file the empty password does not open is opened with the password a prompt asks for") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), null) } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Keystore password incorrect")).left()
		coEvery { signingRepository.listCertificatesFromKeystore(any(), "typed".sensitive()) } returns
			listOf(cert("typed-key")).right()
		every { passwordCallback.requestPassword(any(), any()) } returns "typed".sensitive()

		val result = Omnisign().test(listOf("certificates", "list", "--keystore", keystore.absolutePath))

		result.stdout shouldContain "Alias      : typed-key"
		result.statusCode shouldBe 0
		verify(exactly = 1) {
			passwordCallback.requestPassword(
				match { it.english() == "Enter password for keystore signer.p12" },
				match { it.english() == "Keystore Password" },
			)
		}
	}

	test("--no-prompt reports a file the empty password does not open instead of asking for its password") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), null) } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Keystore password incorrect")).left()

		val result = Omnisign().test(listOf("certificates", "list", "--keystore", keystore.absolutePath, "--no-prompt"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Failed to list certificates: Keystore password incorrect"
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
	}

	test("a cancelled password prompt lists nothing and opens the file no second time") {
		coEvery { signingRepository.listCertificatesFromKeystore(any(), null) } returns
			SigningError.TokenAccessError(text = LocalizableText.Literal("Keystore password incorrect")).left()
		every { passwordCallback.requestPassword(any(), any()) } returns null

		val result = Omnisign().test(listOf("certificates", "list", "--keystore", keystore.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain LocalizableText.of(MessageKey.SIGNING_PASSWORD_ENTRY_CANCELLED).english()
		coVerify(exactly = 1) { signingRepository.listCertificatesFromKeystore(any(), any()) }
	}

	test("its help says what it lists, and offers --keystore and --keystore-password") {
		val help = Omnisign().test(listOf("certificates", "list", "--help")).stdout.replace(Regex("\\s+"), " ")

		help shouldContain "List the certificates available for signing, or with --keystore those of a PKCS#12 file"
		help shouldContain "-k, --keystore"
		help shouldContain "--keystore-password"
	}
})

