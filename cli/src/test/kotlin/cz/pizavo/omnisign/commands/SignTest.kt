package cz.pizavo.omnisign.commands

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretFileFacts
import cz.pizavo.omnisign.data.secret.SecretFileReader
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.fileSize

/**
 * Behavioral tests for the [Sign] command verifying stdout/stderr output
 * and exit codes with mocked dependencies. A plain http `--timestamp-url` given with a
 * `--timestamp-username` is warned of on stderr, since the password would go in clear text, and
 * signed with all the same. Either option sets the server the warning judges, the one the configuration
 * resolves to, so a username given for a stored plain http server is warned of too; with neither, no
 * warning comes, whatever is stored.
 *
 * The secret reader accepts every file and acts as it does on Linux, so the tests of a password
 * kept in a file run on every operating system; the rules for such a file are tested with the
 * reader itself.
 */
class SignTest : FunSpec({

	val tmpDir = tempdir()

	val signingRepository: SigningRepository = mockk()
	val configRepository: ConfigRepository = mockk()
	val secretReader = EnvironmentSecretReader(
		SecretFileReader(
			probe = { SecretFileFacts(isRegularFile = true, size = it.fileSize(), ownerUid = 1000, mode = 0b110_000_000, fileSystemType = "tmpfs") },
			effectiveUid = { 1000 },
		),
		osName = "Linux",
	)

	val defaultConfig = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
		)
	)

	/** A new empty file named [name] in the spec's temporary directory. */
	fun tmpFile(name: String) = File(tmpDir, name).also { it.createNewFile() }

	/** Arguments that sign a new input with a new keystore file, both named after [name]. */
	fun keystoreSigning(name: String) = listOf(
		"sign", "-k", tmpFile("$name.p12").absolutePath,
		"-f", tmpFile("$name-input.pdf").absolutePath, "-o", tmpFile("$name-output.pdf").absolutePath,
	)

	/** Make signing succeed at the level it is asked for, and return the slot that captures what it was asked for. */
	fun signsSuccessfully(): CapturingSlot<SigningParameters> = slot<SigningParameters>().also { captured ->
		coEvery { signingRepository.signDocument(capture(captured)) } answers {
			SigningResult(
				outputBytes = ByteArray(0),
				outputName = "signed.pdf",
				signatureId = "sig-env",
				signatureLevel = captured.captured.signatureLevel!!.name,
			).right()
		}
	}

	/** Make signing return a document whose signature reached only the level named [level], with [warnings]. */
	fun signsAtOnly(level: String, vararg warnings: LocalizableText) {
		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = "signed".encodeToByteArray(),
			outputName = "signed.pdf",
			signatureId = "sig-short",
			signatureLevel = level,
			annotatedWarnings = warnings.map { AnnotatedWarning(it) },
			hasRevocationWarnings = true,
		).right()
	}

	val revocationMissing = LocalizableText.of(
		MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, "PADES_BASELINE_T", "PADES_BASELINE_LT",
	)
	val revocationNotFound = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate")

	extension(
		KoinExtension(
			module {
				single { SignDocumentUseCase(signingRepository) }
				single { configRepository }
				single<PasswordCallback> { mockk() }
				single { secretReader }
			},
			mode = KoinLifecycleMode.Test
		)
	)
	
	beforeTest {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig
	}
	

	test("sign command name should be 'sign'") {
		Sign().commandName shouldBe "sign"
	}
	
	test("sign command registered options should include required file and output") {
		val optionNames = Sign().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--file")
		optionNames.shouldContain("-f")
		optionNames.shouldContain("--output")
		optionNames.shouldContain("-o")
	}
	
	test("sign command registered options should include signature metadata options") {
		val optionNames = Sign().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--reason")
		optionNames.shouldContain("--location")
		optionNames.shouldContain("--contact")
		optionNames.shouldContain("--certificate")
	}
	
	test("sign command registered options should include timestamp and profile overrides") {
		val optionNames = Sign().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--no-timestamp")
		optionNames.shouldContain("--profile")
	}
	
	test("sign command registered options should include visible signature options") {
		val optionNames = Sign().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--visible")
		optionNames.shouldContain("--vis-page")
		optionNames.shouldContain("--vis-x")
		optionNames.shouldContain("--vis-y")
		optionNames.shouldContain("--vis-width")
		optionNames.shouldContain("--vis-height")
		optionNames.shouldContain("--vis-text")
		optionNames.shouldContain("--vis-image")
	}
	
	test("successful sign outputs result to stdout") {
		val input = tmpFile("input.pdf")
		val output = tmpFile("output.pdf")
		
		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-123",
			signatureLevel = "PADES_BASELINE_B",
		).right()
		
		val result = Omnisign().test(listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath))
		
		result.output shouldContain "SIGNING RESULT"
		result.output shouldContain "sig-123"
		result.output shouldContain "PADES_BASELINE_B"
		result.statusCode shouldBe 0
	}
	
	test("sign error exits with code 1 and prints to stderr") {
		val input = tmpFile("input2.pdf")
		val output = tmpFile("output2.pdf")
		
		coEvery { signingRepository.signDocument(any()) } returns SigningError.SigningFailed(
			text = LocalizableText.Literal("Token not found"),
			details = "No PKCS#11 token available",
		).left()
		
		val result = Omnisign().test(listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath))
		
		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Signing Error: Token not found"
		result.stderr shouldContain "Details: No PKCS#11 token available"
	}
	
	test("an unreadable trust store ends sign with status 1, its file and what to do, and writes nothing") {
		val input = tmpFile("store-input.pdf")
		val output = tmpFile("store-output.pdf").apply { delete() }
		val unreadable = TrustStoreError.indexUnreadable("/config/trusted-certs/contents.cbor")
		coEvery { signingRepository.signDocument(any()) } returns unreadable.left()
		val arguments = listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath)

		val text = Omnisign().test(arguments)
		val json = Omnisign().test(listOf("--json") + arguments)

		text.statusCode shouldBe 1
		text.stderr shouldContain "❌ Signing Error: ${unreadable.message}"
		json.statusCode shouldBe 1
		Json.parseToJsonElement(json.stdout).jsonObject.getValue("error").jsonObject.getValue("message") shouldBe
			JsonPrimitive(unreadable.message)
		output.exists() shouldBe false
	}

	test("a document that is gone when it is read ends the command with status 1, its path and why, as JSON too") {
		val input = File(tmpDir, "gone.pdf")
		val output = File(tmpDir, "gone-signed.pdf")
		val message = "Cannot read file '${input.absolutePath}': No such file or directory"
		coEvery { configRepository.getCurrentConfig() } answers {
			input.delete()
			defaultConfig
		}
		val arguments = listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath)

		input.createNewFile()
		val text = Omnisign().test(arguments)
		input.createNewFile()
		val json = Omnisign().test(listOf("--json") + arguments)

		text.statusCode shouldBe 1
		text.stdout shouldBe ""
		text.stderr shouldBe "❌ $message\n"
		json.statusCode shouldBe 1
		Json.parseToJsonElement(json.stdout).jsonObject.let { result ->
			result["success"] shouldBe JsonPrimitive(false)
			result.getValue("error").jsonObject["message"] shouldBe JsonPrimitive(message)
		}
		output.exists() shouldBe false
	}

	test("sign with --json outputs JSON on success") {
		val input = tmpFile("input3.pdf")
		val output = tmpFile("output3.pdf")
		
		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-json",
			signatureLevel = "PADES_BASELINE_T",
		).right()
		
		val result = Omnisign().test(listOf("--json", "sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath))
		
		result.output shouldContain "\"success\""
		result.output shouldContain "sig-json"
		result.statusCode shouldBe 0
	}
	
	test("sign with --json outputs JSON on error with exit code 1") {
		val input = tmpFile("input4.pdf")
		val output = tmpFile("output4.pdf")
		
		coEvery { signingRepository.signDocument(any()) } returns SigningError.SigningFailed(
			text = LocalizableText.Literal("Certificate expired"),
		).left()
		
		val result = Omnisign().test(listOf("--json", "sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath))
		
		result.output shouldContain "\"success\""
		result.output shouldContain "Certificate expired"
		result.statusCode shouldBe 1
	}

	test("sign --json writes every key, also the empty warning lists and the null error") {
		val input = tmpFile("input-keys.pdf")
		val output = tmpFile("output-keys.pdf")

		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-json",
			signatureLevel = "PADES_BASELINE_T",
		).right()

		val result = Omnisign().test(
			listOf("--json", "sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath),
		)

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("outputFile", output.absolutePath)
			put("signatureId", "sig-json")
			put("signatureLevel", "PADES_BASELINE_T")
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("sign --json writes every key of a failure, with null for the signed document's") {
		val input = tmpFile("input-keys-bad.pdf")
		val output = tmpFile("output-keys-bad.pdf")

		coEvery { signingRepository.signDocument(any()) } returns SigningError.SigningFailed(
			text = LocalizableText.Literal("Certificate expired"),
		).left()

		val result = Omnisign().test(
			listOf("--json", "sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath),
		)

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("signatureId", JsonNull)
			put("signatureLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", "Certificate expired")
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
		result.statusCode shouldBe 1
	}

	test("sign without --certificate or --keystore fails with a usage error") {
		val input = tmpFile("bare-input.pdf")
		val output = tmpFile("bare-output.pdf")

		val result = Omnisign().test(listOf("sign", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Specify the signing key"
	}

	test("sign refuses an output that names the keystore or the image, and leaves both as they were") {
		val captured = signsSuccessfully()
		val keystore = tmpFile("clash-signer.p12").apply { writeText("keystore") }
		val image = tmpFile("clash-logo.png").apply { writeText("image") }
		val input = tmpFile("clash-input.pdf")
		val signing = listOf("sign", "-k", keystore.absolutePath, "--vis-image", image.absolutePath)

		listOf(keystore to "--keystore", image to "--vis-image").forEach { (target, option) ->
			val result = Omnisign().test(signing + listOf("-f", input.absolutePath, "-o", target.absolutePath))

			result.statusCode shouldBe 1
			result.stderr shouldContain "--output names the same file as $option, so the signed PDF would overwrite it."
		}
		keystore.readText() shouldBe "keystore"
		image.readText() shouldBe "image"
		captured.isCaptured shouldBe false
	}

	test("sign --json reports an output that names the keystore as JSON, and leaves the keystore as it was") {
		val captured = signsSuccessfully()
		val keystore = tmpFile("clash-json.p12").apply { writeText("keystore") }
		val input = tmpFile("clash-json.pdf")

		val result = Omnisign().test(
			listOf("--json", "sign", "-k", keystore.absolutePath, "-f", input.absolutePath, "-o", keystore.absolutePath)
		)

		result.statusCode shouldBe 1
		result.stdout shouldContain "\"success\":false"
		result.stdout shouldContain "--output names the same file as --keystore, so the signed PDF would overwrite it."
		keystore.readText() shouldBe "keystore"
		captured.isCaptured shouldBe false
	}

	test("sign may write the signed PDF over its input") {
		val input = tmpFile("in-place.pdf").apply { writeText("unsigned") }
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = "signed".encodeToByteArray(),
			outputName = input.name,
			signatureId = "sig-in-place",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(
			listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", input.absolutePath)
		)

		result.statusCode shouldBe 0
		captured.captured.inputBytes.decodeToString() shouldBe "unsigned"
		input.readText() shouldBe "signed"
	}

	test("sign with --keystore passes the keystore file to the signer and needs no --certificate") {
		val input = tmpFile("ks-input.pdf")
		val output = tmpFile("ks-output.pdf")
		val keystore = tmpFile("ks-signer.p12")
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-ks",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(listOf("sign", "-k", keystore.absolutePath, "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 0
		captured.captured.keystoreFile.shouldNotBeNull()
		captured.captured.certificateAlias shouldBe null
	}

	test("sign reads the keystore password from OMNISIGN_KEYSTORE_PASSWORD") {
		val input = tmpFile("env-ks-input.pdf")
		val output = tmpFile("env-ks-output.pdf")
		val keystore = tmpFile("env-ks-signer.p12")
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-env-ks",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(
			listOf("sign", "-k", keystore.absolutePath, "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret")
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword?.value shouldBe "env-secret"
	}

	test("a --keystore-password on the command line wins over OMNISIGN_KEYSTORE_PASSWORD") {
		val input = tmpFile("cli-ks-input.pdf")
		val output = tmpFile("cli-ks-output.pdf")
		val keystore = tmpFile("cli-ks-signer.p12")
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-cli-ks",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(
			listOf(
				"sign", "-k", keystore.absolutePath, "--keystore-password", "cli-secret",
				"-f", input.absolutePath, "-o", output.absolutePath
			),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret")
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword?.value shouldBe "cli-secret"
	}

	test("sign reads the timestamp password from OMNISIGN_TIMESTAMP_PASSWORD") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", username = "tsa-user")
			)
		)
		val input = tmpFile("env-tsa-input.pdf")
		val output = tmpFile("env-tsa-output.pdf")
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-env-tsa",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(
			listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf("OMNISIGN_TIMESTAMP_PASSWORD" to "tsa-secret")
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.timestampServer?.runtimePassword?.value shouldBe "tsa-secret"
	}

	test("sign reads the timestamp password from the file OMNISIGN_TIMESTAMP_PASSWORD_FILE names") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", username = "tsa-user")
			)
		)
		val captured = signsSuccessfully()
		val passwordFile = tmpFile("timestamp-password").also { it.writeText("tsa-file-secret\n") }

		val result = Omnisign().test(
			listOf("sign", "-c", "my-cert", "-f", tmpFile("file-tsa-input.pdf").absolutePath, "-o", tmpFile("file-tsa-output.pdf").absolutePath),
			envvars = mapOf("OMNISIGN_TIMESTAMP_PASSWORD_FILE" to passwordFile.absolutePath)
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.timestampServer?.runtimePassword?.value shouldBe "tsa-file-secret"
	}

	test("sign keeps the stored timestamp timeout unless --timestamp-timeout gives one, the default value included") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", username = "tsa-user", timeout = 60000)
			)
		)
		val captured = signsSuccessfully()

		/** Sign with [options] added to the command and return the timestamp timeout the signer was given. */
		fun timeoutWith(vararg options: String): Int? {
			val result = Omnisign().test(
				listOf("sign", "-c", "my-cert", "-f", tmpFile("timeout-input.pdf").absolutePath, "-o", tmpFile("timeout-output.pdf").absolutePath) +
						options
			)
			result.statusCode shouldBe 0
			return captured.captured.resolvedConfig?.timestampServer?.timeout
		}

		timeoutWith("--timestamp-username", "other-user") shouldBe 60000
		timeoutWith("--timestamp-timeout", "30000") shouldBe 30000
		timeoutWith("--timestamp-timeout", "5000") shouldBe 5000
	}

	test("sign keeps the stored timestamp hash algorithm unless --timestamp-hash-algorithm gives one, the default included") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", hashAlgorithm = HashAlgorithm.SHA384)
			)
		)
		val captured = signsSuccessfully()

		/** Sign with [options] added to the command and return the timestamp hash algorithm the signer was given. */
		fun timestampHashWith(vararg options: String): HashAlgorithm? {
			val result = Omnisign().test(
				listOf("sign", "-c", "my-cert", "-f", tmpFile("tshash-input.pdf").absolutePath, "-o", tmpFile("tshash-output.pdf").absolutePath) +
						options
			)
			result.statusCode shouldBe 0
			return captured.captured.resolvedConfig?.timestampServer?.hashAlgorithm
		}

		timestampHashWith() shouldBe HashAlgorithm.SHA384
		timestampHashWith("--timestamp-timeout", "5000") shouldBe HashAlgorithm.SHA384
		timestampHashWith("--timestamp-hash-algorithm", "SHA512") shouldBe HashAlgorithm.SHA512
		timestampHashWith("--timestamp-hash-algorithm", "SHA256") shouldBe HashAlgorithm.SHA256
		timestampHashWith("--hash-algorithm", "SHA512") shouldBe HashAlgorithm.SHA384
	}

	test("sign reads the keystore password from the file OMNISIGN_KEYSTORE_PASSWORD_FILE names") {
		val captured = signsSuccessfully()
		val passwordFile = tmpFile("keystore-password").also { it.writeText("file-secret\n") }

		val result = Omnisign().test(
			keystoreSigning("file-ks"),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD_FILE" to passwordFile.absolutePath)
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword?.value shouldBe "file-secret"
	}

	test("sign refuses a keystore password set both in OMNISIGN_KEYSTORE_PASSWORD and in a file") {
		signsSuccessfully()
		val passwordFile = tmpFile("both-keystore-password").also { it.writeText("file-secret") }

		val result = Omnisign().test(
			keystoreSigning("both-ks"),
			envvars = mapOf(
				"OMNISIGN_KEYSTORE_PASSWORD" to "env-secret",
				"OMNISIGN_KEYSTORE_PASSWORD_FILE" to passwordFile.absolutePath,
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Both OMNISIGN_KEYSTORE_PASSWORD and " +
				"OMNISIGN_KEYSTORE_PASSWORD_FILE are set. Set only one of them."
	}

	test("a --keystore-password on the command line wins over a file in the environment, which is not read") {
		val captured = signsSuccessfully()
		val missing = File(tmpDir, "missing-keystore-password").absolutePath

		val result = Omnisign().test(
			keystoreSigning("cli-over-file-ks") + listOf("--keystore-password", "cli-secret"),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD_FILE" to missing)
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword?.value shouldBe "cli-secret"
	}

	test("sign takes '-' in OMNISIGN_KEYSTORE_PASSWORD as the password instead of prompting for one") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(keystoreSigning("dash-ks"), envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "-"))

		result.statusCode shouldBe 0
		captured.captured.keystorePassword?.value shouldBe "-"
	}

	test("sign reads no keystore password from the environment without --keystore") {
		val captured = signsSuccessfully()
		val missing = File(tmpDir, "unused-keystore-password").absolutePath

		val result = Omnisign().test(
			listOf("sign", "-c", "my-cert", "-f", tmpFile("token-input.pdf").absolutePath, "-o", tmpFile("token-output.pdf").absolutePath),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD_FILE" to missing)
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword shouldBe null
	}

	test("sign ignores a keystore password in the variable named after the command path") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("inferred-ks"),
			envvars = mapOf("OMNISIGN_SIGN_KEYSTORE_PASSWORD" to "inferred-secret")
		)

		result.statusCode shouldBe 0
		captured.captured.keystorePassword shouldBe null
	}

	test("sign with --json reports a refused keystore password file as JSON") {
		signsSuccessfully()
		val missing = File(tmpDir, "json-missing-keystore-password").absolutePath

		val result = Omnisign().test(
			listOf("--json") + keystoreSigning("json-ks"),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD_FILE" to missing)
		)

		result.statusCode shouldBe 1
		result.stdout shouldContain "\"success\""
		result.stdout shouldContain "named by OMNISIGN_KEYSTORE_PASSWORD_FILE does not exist."
	}

	test("sign infers the variable name of other options from the command path") {
		val input = tmpFile("env-url-input.pdf")
		val output = tmpFile("env-url-output.pdf")
		val captured = slot<SigningParameters>()
		coEvery { signingRepository.signDocument(capture(captured)) } returns SigningResult(
			outputBytes = ByteArray(0),
			outputName = output.name,
			signatureId = "sig-env-url",
			signatureLevel = "PADES_BASELINE_B",
		).right()

		val result = Omnisign().test(
			listOf("sign", "-c", "my-cert", "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf("OMNISIGN_SIGN_TIMESTAMP_URL" to "https://tsa.example.test")
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.timestampServer?.url shouldBe "https://tsa.example.test"
	}

	test("sign reads --allow-expired-certificate from OMNISIGN_SIGN_ALLOW_EXPIRED_CERTIFICATE, as the docs say") {
		val captured = signsSuccessfully()

		/** Sign with the variables [environment] set, and return whether the signer may use an expired certificate. */
		fun allowsExpiredWith(environment: Map<String, String>): Boolean {
			val result = Omnisign().test(keystoreSigning("expired-env"), envvars = environment)
			result.statusCode shouldBe 0
			return captured.captured.resolvedConfig?.validation?.allowExpiredCertificate == true
		}

		allowsExpiredWith(mapOf("OMNISIGN_SIGN_ALLOW_EXPIRED_CERTIFICATE" to "true")) shouldBe true
		allowsExpiredWith(emptyMap()) shouldBe false
	}

	test("sign --visible with the whole box passes its position and size to the signer, and no text") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("vis-box") +
					listOf("--visible", "--vis-x", "50", "--vis-y", "700", "--vis-width", "200", "--vis-height", "50")
		)

		result.statusCode shouldBe 0
		captured.captured.visibleSignature shouldBe
				VisibleSignatureParameters(page = 1, x = 50f, y = 700f, width = 200f, height = 50f)
	}

	test("sign --visible without the whole box fails, names what is missing, and signs nothing") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(keystoreSigning("vis-partial") + listOf("--visible", "--vis-x", "50", "--vis-y", "700"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "--visible needs the position and the size of the signature's box"
		result.stderr shouldContain "Missing: --vis-width, --vis-height."
		captured.isCaptured shouldBe false
	}

	test("sign --visible with --json reports the missing box as JSON") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			listOf("--json") + keystoreSigning("vis-json") + listOf("--visible", "--vis-width", "200", "--vis-height", "50")
		)

		result.statusCode shouldBe 1
		result.output shouldContain "\"success\":false"
		result.output shouldContain "Missing: --vis-x, --vis-y."
		captured.isCaptured shouldBe false
	}

	test("sign --visible without the whole box fails before it asks for the keystore password") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("vis-before-password") + listOf("--keystore-password", "-", "--visible", "--vis-x", "50")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Missing: --vis-y, --vis-width, --vis-height."
		captured.isCaptured shouldBe false
	}

	test("sign --profile naming a profile the configuration does not have fails and signs nothing") {
		val captured = signsSuccessfully()
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()

		val result = Omnisign().test(keystoreSigning("unknown-profile") + listOf("--profile", "univeristy"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		captured.isCaptured shouldBe false
	}

	test("sign --profile signs with the settings of the profile it names") {
		val captured = signsSuccessfully()
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			profiles = mapOf("university" to ProfileConfig(name = "university", hashAlgorithm = HashAlgorithm.SHA512)),
		).right()

		val result = Omnisign().test(keystoreSigning("known-profile") + listOf("--profile", "university"))

		result.statusCode shouldBe 0
		captured.captured.hashAlgorithm shouldBe HashAlgorithm.SHA512
	}

	test("sign refuses an active profile the configuration does not have, and says how to choose another") {
		val captured = signsSuccessfully()
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(activeProfile = "removed")

		val result = Omnisign().test(keystoreSigning("removed-profile"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'removed' does not exist"
		result.stderr shouldContain "Details: It is the active profile."
		captured.isCaptured shouldBe false
	}

	test("sign with --json reports a profile the configuration does not have as JSON") {
		val captured = signsSuccessfully()
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()

		val result = Omnisign().test(
			listOf("--json") + keystoreSigning("unknown-profile-json") + listOf("--profile", "univeristy")
		)

		result.statusCode shouldBe 1
		result.output shouldContain "\"success\":false"
		result.output shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		captured.isCaptured shouldBe false
	}

	/** The test configuration, signing at [level] by default with a timestamp server configured. */
	fun configuredAt(level: SignatureLevel) = defaultConfig.copy(
		global = defaultConfig.global.copy(
			defaultSignatureLevel = level,
			timestampServer = TimestampServerConfig(url = "http://127.0.0.1:1/tsa"),
		),
	)

	test("sign --no-timestamp signs at PADES_BASELINE_B, whatever level the configuration names") {
		val captured = signsSuccessfully()
		coEvery { configRepository.getCurrentConfig() } returns configuredAt(SignatureLevel.PADES_BASELINE_LTA)

		val result = Omnisign().test(keystoreSigning("no-timestamp-lta") + "--no-timestamp")

		result.statusCode shouldBe 0
		captured.captured.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
		captured.captured.addTimestamp shouldBe false
	}

	test("sign without --no-timestamp signs at the level the configuration names, with a timestamp") {
		val captured = signsSuccessfully()
		coEvery { configRepository.getCurrentConfig() } returns configuredAt(SignatureLevel.PADES_BASELINE_LTA)

		val result = Omnisign().test(keystoreSigning("timestamp-lta"))

		result.statusCode shouldBe 0
		captured.captured.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		captured.captured.addTimestamp shouldBe true
	}

	test("sign --no-timestamp with --signature-level PADES_BASELINE_B signs at PADES_BASELINE_B") {
		val captured = signsSuccessfully()
		coEvery { configRepository.getCurrentConfig() } returns configuredAt(SignatureLevel.PADES_BASELINE_LTA)

		val result = Omnisign().test(
			keystoreSigning("no-timestamp-b") + listOf("--signature-level", "PADES_BASELINE_B", "--no-timestamp")
		)

		result.statusCode shouldBe 0
		captured.captured.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
		captured.captured.addTimestamp shouldBe false
	}

	test("sign refuses --no-timestamp with a --signature-level that carries a timestamp, and signs nothing") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("no-timestamp-explicit-lta") +
					listOf("--signature-level", "PADES_BASELINE_LTA", "--no-timestamp")
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "--no-timestamp signs at PADES_BASELINE_B"
		result.stderr shouldContain "cannot be combined with --signature-level PADES_BASELINE_LTA"
		captured.isCaptured shouldBe false
	}

	test("sign --json reports --no-timestamp with a --signature-level that carries a timestamp as JSON") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			listOf("--json") + keystoreSigning("no-timestamp-explicit-t-json") +
					listOf("--signature-level", "PADES_BASELINE_T", "--no-timestamp")
		)

		result.statusCode shouldBe 1
		result.output shouldContain "\"success\":false"
		result.output shouldContain "cannot be combined with --signature-level PADES_BASELINE_T"
		captured.isCaptured shouldBe false
	}

	test("a signature below the level asked for is not written, and the command says why and which level to ask for") {
		val output = File(tmpDir, "short.pdf")
		signsAtOnly("PADES_BASELINE_T", revocationMissing, revocationNotFound)

		val result = Omnisign().test(
			listOf(
				"sign", "-c", "my-cert", "-f", tmpFile("short-input.pdf").absolutePath, "-o", output.absolutePath,
				"--signature-level", "PADES_BASELINE_LT",
			)
		)

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
		result.stderr.trimEnd() shouldBe listOf(
			"❌ Signature incomplete: ${revocationMissing.english()}",
			"  • ${revocationNotFound.english()}",
			"Nothing was written; the document is not complete for the requested level.",
		).joinToString("\n")
		result.stderr shouldContain "or settle for PADES_BASELINE_T."
		output.exists() shouldBe false
	}

	test("sign --json reports a signature below the level a profile asks for as a failure with every key") {
		val output = File(tmpDir, "short-json.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			profiles = mapOf(
				"archive" to ProfileConfig(name = "archive", signatureLevel = SignatureLevel.PADES_BASELINE_LT),
			),
		).right()
		signsAtOnly("PADES_BASELINE_T", revocationMissing, revocationNotFound)

		val result = Omnisign().test(
			listOf(
				"--json", "sign", "-c", "my-cert", "-f", tmpFile("short-json-input.pdf").absolutePath,
				"-o", output.absolutePath, "--profile", "archive",
			)
		)

		result.statusCode shouldBe 1
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("signatureId", JsonNull)
			put("signatureLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", revocationMissing.english())
				put("details", revocationNotFound.english())
				put("cause", JsonNull)
			}
		}
		output.exists() shouldBe false
	}

	test("a signature whose level is not known is not written, whichever level was asked for and whatever is said") {
		val output = File(tmpDir, "unknown.pdf")
		signsAtOnly(SigningResult.UNKNOWN_LEVEL)

		val result = Omnisign().test(
			listOf(
				"sign", "-c", "my-cert", "-f", tmpFile("unknown-input.pdf").absolutePath, "-o", output.absolutePath,
				"--no-timestamp",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Signature incomplete: " +
			LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, "PADES_BASELINE_B").english()
		output.exists() shouldBe false
	}

	test("a signature above the level asked for is written") {
		val output = File(tmpDir, "above.pdf")
		signsAtOnly("PADES_BASELINE_LT")

		val result = Omnisign().test(
			listOf(
				"sign", "-c", "my-cert", "-f", tmpFile("above-input.pdf").absolutePath, "-o", output.absolutePath,
				"--signature-level", "PADES_BASELINE_T",
			)
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Signature level: PADES_BASELINE_LT"
		output.readText() shouldBe "signed"
	}

	test("sign hands -H, -E and -L to the signature it makes") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("signing-overrides") + listOf("-H", "SHA512", "-E", "ECDSA", "-L", "PADES_BASELINE_LT"),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
		)

		result.statusCode shouldBe 0
		val resolved = captured.captured.resolvedConfig.shouldNotBeNull()
		resolved.hashAlgorithm shouldBe HashAlgorithm.SHA512
		resolved.encryptionAlgorithm shouldBe EncryptionAlgorithm.ECDSA
		resolved.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT
		captured.captured.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT
	}

	test("sign lists -H, -E and -L in its help as signing overrides, with the values each takes") {
		val help = Omnisign().test(listOf("sign", "--help")).stdout.replace(Regex("\\s+"), " ")

		help shouldContain "Signing overrides"
		help shouldContain "Hash algorithm override (${HashAlgorithm.entries.joinToString { it.name }})"
		help shouldContain "Encryption algorithm override (${EncryptionAlgorithm.entries.joinToString { it.name }})"
		help shouldContain "Signature level override (${SignatureLevel.entries.joinToString { it.name }})"
	}

	test("sign leaves out the global custom trusted lists with --no-global-tls, and only then") {
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					customTrustedLists = listOf(
						CustomTrustedListConfig(name = "global-test-tl", source = "https://tl.example/global.xml"),
					),
				),
			),
			profiles = mapOf(
				"university" to ProfileConfig(
					name = "university",
					validation = ValidationConfig(
						customTrustedLists = listOf(
							CustomTrustedListConfig(name = "university-tl", source = "https://tl.example/uni.xml"),
						),
					),
				),
			),
		).right()
		val captured = signsSuccessfully()

		/**
		 * Sign under the profile with the options [extra], and return the names of the custom trusted lists
		 * the signature was made with.
		 */
		fun trustedListsOfRun(vararg extra: String): List<String> {
			val result = Omnisign().test(
				keystoreSigning("trusted-lists") + listOf("--profile", "university") + extra,
				envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
			)
			result.statusCode shouldBe 0
			return captured.captured.resolvedConfig.shouldNotBeNull().validation.customTrustedLists.map { it.name }
		}

		trustedListsOfRun() shouldBe listOf("global-test-tl", "university-tl")
		trustedListsOfRun("--no-global-tls") shouldBe listOf("university-tl")
	}

	test("sign leaves out every custom trusted list with --no-global-tls when it runs under no profile") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				validation = ValidationConfig(
					customTrustedLists = listOf(
						CustomTrustedListConfig(name = "global-test-tl", source = "https://tl.example/global.xml"),
					),
				),
			),
		)
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("no-profile-trusted-lists") + "--no-global-tls",
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig.shouldNotBeNull().validation.customTrustedLists.shouldBeEmpty()
	}

	test("sign reports an output file it cannot write, leaving what is in its way as it was") {
		signsSuccessfully()
		val blocker = tmpFile("signed-blocker").also { it.writeText("kept") }
		val output = File(blocker, "signed.pdf")

		val result = Omnisign().test(
			listOf(
				"sign", "-k", tmpFile("blocked.p12").absolutePath,
				"-f", tmpFile("blocked-input.pdf").absolutePath, "-o", output.absolutePath,
			),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain
			"❌ Could not write ${output.absolutePath}: ${blocker.absolutePath} is not a directory"
		result.stderr shouldContain "Nothing was written there, and a file that was there is unchanged."
		blocker.readText() shouldBe "kept"
	}

	test("sign --json reports an output file it cannot write as a failure with every key") {
		signsSuccessfully()
		val blocker = tmpFile("json-signed-blocker")
		val output = File(blocker, "signed.pdf")

		val result = Omnisign().test(
			listOf(
				"--json", "sign", "-k", tmpFile("json-blocked.p12").absolutePath,
				"-f", tmpFile("json-blocked-input.pdf").absolutePath, "-o", output.absolutePath,
			),
			envvars = mapOf("OMNISIGN_KEYSTORE_PASSWORD" to "env-secret"),
		)

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("signatureId", JsonNull)
			put("signatureLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", "Could not write ${output.absolutePath}: ${blocker.absolutePath} is not a directory")
				put("details", "Nothing was written there, and a file that was there is unchanged.")
				put("cause", JsonNull)
			}
		}
		result.statusCode shouldBe 1
	}

	test("sign says a write in place that failed part way may have left the file incomplete, in text and JSON").config(
		enabledIf = { System.getProperty("user.name") != "root" && File("/dev/full").exists() },
	) {
		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = "signed".encodeToByteArray(),
			outputName = "full.pdf",
			signatureId = "sig-full",
			signatureLevel = "PADES_BASELINE_B",
		).right()
		val signing = listOf("sign", "-c", "my-cert", "-f", tmpFile("full-input.pdf").absolutePath, "-o", "/dev/full")

		val text = Omnisign().test(signing)
		val json = Omnisign().test(listOf("--json") + signing)

		text.statusCode shouldBe 1
		text.stderr shouldContain "❌ Could not write /dev/full: No space left on device"
		text.stderr shouldContain "It was being written in place, so what is there now may be incomplete."
		json.statusCode shouldBe 1
		Json.parseToJsonElement(json.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("signatureId", JsonNull)
			put("signatureLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", "Could not write /dev/full: No space left on device")
				put("details", "It was being written in place, so what is there now may be incomplete.")
				put("cause", JsonNull)
			}
		}
	}

	test("sign warns on stderr that a plain http --timestamp-url sends the --timestamp-username's password in clear") {
		val captured = signsSuccessfully()

		val result = Omnisign().test(
			keystoreSigning("clear-tsa") + listOf(
				"--keystore-password", "pass",
				"--timestamp-url", "http://tsa.example.test/tsr", "--timestamp-username", "tsa-user",
			)
		)

		result.statusCode shouldBe 0
		result.stderr shouldContain "The timestamp server http://tsa.example.test/tsr is reached over plain http, " +
				"so the password of 'tsa-user' goes over the network in clear text"
		captured.captured.resolvedConfig?.timestampServer?.url shouldBe "http://tsa.example.test/tsr"
	}

	test("sign gives no clear-text warning for an https --timestamp-url or a --timestamp-url without a username") {
		signsSuccessfully()

		val overHttps = Omnisign().test(
			keystoreSigning("https-tsa") + listOf(
				"--keystore-password", "pass",
				"--timestamp-url", "https://tsa.example.test/tsr", "--timestamp-username", "tsa-user",
			)
		)
		val withoutUser = Omnisign().test(
			keystoreSigning("anonymous-tsa") +
					listOf("--keystore-password", "pass", "--timestamp-url", "http://tsa.example.test")
		)

		overHttps.statusCode shouldBe 0
		overHttps.stderr shouldNotContain "clear text"
		withoutUser.statusCode shouldBe 0
		withoutUser.stderr shouldNotContain "clear text"
	}


	test("sign judges the timestamp server it resolves to once a --timestamp-url or --timestamp-username is given") {
		/** Sign with a stored timestamp server of [stored] and [options] added, and return what was printed. */
		fun signWith(stored: TimestampServerConfig, vararg options: String): String {
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
				global = defaultConfig.global.copy(timestampServer = stored)
			)
			signsSuccessfully()
			val result = Omnisign().test(
				keystoreSigning("resolved-tsa") + listOf("--keystore-password", "pass") + options
			)
			result.statusCode shouldBe 0
			return result.stderr
		}
		val storedHttp = TimestampServerConfig(url = "http://tsa.example.test/tsr")
		val storedUser = TimestampServerConfig(url = "http://tsa.example.test/tsr", username = "tsa-user")

		signWith(storedHttp, "--timestamp-username", "alice") shouldContain
				"The timestamp server http://tsa.example.test/tsr is reached over plain http, so the password of " +
				"'alice' goes over the network in clear text"
		signWith(storedUser, "--timestamp-url", "http://tsa.example.test/other") shouldContain
				"the password of 'tsa-user' goes over the network in clear text"
		signWith(storedUser) shouldNotContain "clear text"
		signWith(storedUser, "--timestamp-url", "https://tsa.example.test/tsr") shouldNotContain "clear text"
	}

})
