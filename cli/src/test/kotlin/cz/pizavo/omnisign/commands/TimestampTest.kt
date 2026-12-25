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
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import java.io.File
import kotlin.io.path.fileSize

/**
 * Behavioral tests for the [Timestamp] command verifying stdout/stderr output,
 * exit codes, and JSON mode. A plain http `--timestamp-url` given with a `--timestamp-username` is
 * warned of on stderr, since the password would go in clear text, and extended with all the same.
 * Either option sets the server the warning judges, the one the configuration resolves to; with neither,
 * no warning comes, whatever is stored.
 */
class TimestampTest : FunSpec({

	val tmpDir = tempdir()

	val archivingRepository: ArchivingRepository = mockk()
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

	extension(
		KoinExtension(
			module {
				single { ExtendDocumentUseCase(archivingRepository) }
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

	test("timestamp command name should be 'timestamp'") {
		Timestamp().commandName shouldBe "timestamp"
	}

	test("timestamp command registered options should include file and output") {
		val optionNames = Timestamp().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--file")
		optionNames.shouldContain("-f")
		optionNames.shouldContain("--output")
		optionNames.shouldContain("-o")
	}

	test("timestamp command registered options should include level and profile") {
		val optionNames = Timestamp().registeredOptions().flatMap { it.names }
		optionNames.shouldContain("--level")
		optionNames.shouldContain("-l")
		optionNames.shouldContain("--profile")
	}

	test("successful timestamp outputs result to stdout") {
		val input = tmpFile("input.pdf")
		val output = tmpFile("output.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.output shouldContain "TIMESTAMP RESULT"
		result.output shouldContain "PAdES-BASELINE-T"
		result.statusCode shouldBe 0
	}

	test("a document that is gone when it is read ends the command with status 1, its path and why, as JSON too") {
		val input = File(tmpDir, "gone.pdf")
		val output = File(tmpDir, "gone-extended.pdf")
		val message = "Cannot read file '${input.absolutePath}': No such file or directory"
		coEvery { configRepository.getCurrentConfig() } answers {
			input.delete()
			defaultConfig
		}
		val arguments = listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath)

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

	test("timestamp without --level extends to B-T") {
		val input = tmpFile("input-no-level.pdf")
		val output = tmpFile("output-no-level.pdf")
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 0
		captured.captured.targetLevel shouldBe SignatureLevel.PADES_BASELINE_T
	}

	test("timestamp error exits with code 1 and prints to stderr") {
		val input = tmpFile("input2.pdf")
		val output = tmpFile("output2.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
			text = LocalizableText.Literal("TSA unreachable"),
			details = "Connection refused",
		).left()

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Extension Error: TSA unreachable"
		result.stderr shouldContain "Details: Connection refused"
	}

	test("an unreadable trust store ends timestamp with status 1, its file and what to do, and writes nothing") {
		val input = tmpFile("store-input.pdf")
		val output = tmpFile("store-output.pdf").apply { delete() }
		val unreadable = TrustStoreError.indexUnreadable("/config/trusted-certs/contents.cbor")
		coEvery { archivingRepository.extendDocument(any()) } returns unreadable.left()

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "❌ Extension Error: ${unreadable.message}"
		output.exists() shouldBe false
	}

	test("timestamp with --json outputs JSON on success") {
		val input = tmpFile("input3.pdf")
		val output = tmpFile("output3.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-LTA",
		).right()

		val result = Omnisign().test(listOf("--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.output shouldContain "\"success\""
		result.output shouldContain "PAdES-BASELINE-LTA"
		result.statusCode shouldBe 0
	}

	test("timestamp with --json outputs JSON on error with exit code 1") {
		val input = tmpFile("input4.pdf")
		val output = tmpFile("output4.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.ExtensionFailed(
			text = LocalizableText.Literal("Extension not possible"),
		).left()

		val result = Omnisign().test(listOf("--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.output shouldContain "\"success\""
		result.output shouldContain "Extension not possible"
		result.statusCode shouldBe 1
	}

	test("timestamp --json writes every key, also the empty warning lists and the null error") {
		val input = tmpFile("input-keys.pdf")
		val output = tmpFile("output-keys.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-LTA",
		).right()

		val result = Omnisign().test(listOf("--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			put("outputFile", output.absolutePath)
			put("newLevel", "PAdES-BASELINE-LTA")
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			put("error", JsonNull)
		}
		result.statusCode shouldBe 0
	}

	test("timestamp --json writes every key of a failure, with null for the extended document's") {
		val input = tmpFile("input-keys-bad.pdf")
		val output = tmpFile("output-keys-bad.pdf")

		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.ExtensionFailed(
			text = LocalizableText.Literal("Extension not possible"),
		).left()

		val result = Omnisign().test(listOf("--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("newLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", "Extension not possible")
				put("details", JsonNull)
				put("cause", JsonNull)
			}
		}
		result.statusCode shouldBe 1
	}

	test("an extension without the revocation data its level needs is not written, and the command says why") {
		val notFound = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate")
		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = "extended".encodeToByteArray(), outputName = "short.pdf",
			newSignatureLevel = "PADES_BASELINE_T",
			annotatedWarnings = listOf(AnnotatedWarning(notFound)),
			revocationDataMissing = true,
		).right()
		val output = File(tmpDir, "short.pdf")
		val arguments = listOf(
			"timestamp", "-f", tmpFile("short-input.pdf").absolutePath, "-o", output.absolutePath,
			"-l", "PADES_BASELINE_LT",
		)

		val text = Omnisign().test(arguments)
		val json = Omnisign().test(listOf("--json") + arguments)

		text.statusCode shouldBe 1
		text.stderr.trimEnd() shouldBe listOf(
			"❌ Extension incomplete: Failed to obtain revocation information",
			"  • ${notFound.english()}",
			"Nothing was written; the document is not complete for the requested level.",
		).joinToString("\n")
		json.statusCode shouldBe 1
		Json.parseToJsonElement(json.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("newLevel", JsonNull)
			putJsonArray("warnings") {}
			putJsonArray("rawWarnings") {}
			putJsonObject("error") {
				put("message", "Failed to obtain revocation information")
				put("details", notFound.english())
				put("cause", JsonNull)
			}
		}
		output.exists() shouldBe false
	}

	test("an extension below its level is not written, whatever kept it there, and the command names both levels") {
		val shortfall = LocalizableText.of(
			MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LTA",
		)
		val other = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate")
		listOf(false, true).forEach { revocationDataMissing ->
			coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
				outputBytes = "extended".encodeToByteArray(), outputName = "below.pdf",
				newSignatureLevel = "PADES_BASELINE_T",
				annotatedWarnings = listOf(AnnotatedWarning(shortfall), AnnotatedWarning(other)),
				revocationDataMissing = revocationDataMissing,
				achievedLevel = SignatureLevel.PADES_BASELINE_T,
			).right()
			val output = File(tmpDir, "below.pdf")
			val arguments = listOf(
				"timestamp", "-f", tmpFile("below-input.pdf").absolutePath, "-o", output.absolutePath,
				"-l", "PADES_BASELINE_LTA",
			)

			val text = Omnisign().test(arguments)
			val json = Omnisign().test(listOf("--json") + arguments)

			text.statusCode shouldBe 1
			text.stderr.trimEnd() shouldBe listOf(
				"❌ Extension incomplete: ${shortfall.english()}",
				"  • ${other.english()}",
				"Nothing was written; the document is not complete for the requested level.",
			).joinToString("\n")
			text.stdout.shouldBeEmpty()
			json.statusCode shouldBe 1
			val error = Json.parseToJsonElement(json.stdout).jsonObject.getValue("error").jsonObject
			error.getValue("message").jsonPrimitive.content shouldBe shortfall.english()
			error.getValue("details").jsonPrimitive.content shouldBe other.english()
			output.exists() shouldBe false
		}
	}

	test("a document whose signatures have no baseline level is written when the extension reports no shortfall") {
		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = "extended".encodeToByteArray(), outputName = "pkcs7.pdf",
			newSignatureLevel = "PADES_BASELINE_LT",
			achievedLevel = null,
		).right()
		val output = File(tmpDir, "pkcs7.pdf")

		val result = Omnisign().test(
			listOf(
				"timestamp", "-f", tmpFile("pkcs7-input.pdf").absolutePath, "-o", output.absolutePath,
				"-l", "PADES_BASELINE_LT",
			),
		)

		result.statusCode shouldBe 0
		output.readText() shouldBe "extended"
	}

	test("timestamp reads the timestamp password from OMNISIGN_TIMESTAMP_PASSWORD") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", username = "tsa-user")
			)
		)
		val input = tmpFile("env-input.pdf")
		val output = tmpFile("env-output.pdf")
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(
			listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf("OMNISIGN_TIMESTAMP_PASSWORD" to "tsa-secret")
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.timestampServer?.runtimePassword?.value shouldBe "tsa-secret"
	}

	test("timestamp reads the timestamp password from the file OMNISIGN_TIMESTAMP_PASSWORD_FILE names") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "https://tsa.example.test", username = "tsa-user")
			)
		)
		val input = tmpFile("file-env-input.pdf")
		val output = tmpFile("file-env-output.pdf")
		val passwordFile = tmpFile("timestamp-password").also { it.writeText("tsa-file-secret\n") }
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(
			listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf("OMNISIGN_TIMESTAMP_PASSWORD_FILE" to passwordFile.absolutePath)
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.timestampServer?.runtimePassword?.value shouldBe "tsa-file-secret"
	}

	test("timestamp refuses a timestamp password set both in OMNISIGN_TIMESTAMP_PASSWORD and in a file") {
		val input = tmpFile("both-env-input.pdf")
		val output = tmpFile("both-env-output.pdf")
		val passwordFile = tmpFile("both-timestamp-password").also { it.writeText("tsa-file-secret") }

		val result = Omnisign().test(
			listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath),
			envvars = mapOf(
				"OMNISIGN_TIMESTAMP_PASSWORD" to "tsa-secret",
				"OMNISIGN_TIMESTAMP_PASSWORD_FILE" to passwordFile.absolutePath,
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Both OMNISIGN_TIMESTAMP_PASSWORD and " +
				"OMNISIGN_TIMESTAMP_PASSWORD_FILE are set. Set only one of them."
	}

	test("timestamp refuses a profile the configuration does not have before it asks for the timestamp password") {
		val input = tmpFile("unknown-profile-input.pdf")
		val output = tmpFile("unknown-profile-output.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(
			listOf(
				"timestamp", "-f", input.absolutePath, "-o", output.absolutePath, "--profile", "univeristy",
				"--timestamp-url", "https://tsa.example.test", "--timestamp-username", "tsa-user",
				"--timestamp-password", "-",
			)
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		captured.isCaptured shouldBe false
	}

	test("timestamp --profile extends under the profile it names") {
		val input = tmpFile("known-profile-input.pdf")
		val output = tmpFile("known-profile-output.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.copy(
			profiles = mapOf("university" to ProfileConfig(name = "university")),
		).right()
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(
			listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath, "--profile", "university")
		)

		result.statusCode shouldBe 0
		captured.captured.resolvedConfig?.profileName shouldBe "university"
	}

	test("timestamp refuses an active profile the configuration does not have, and extends nothing") {
		val input = tmpFile("removed-profile-input.pdf")
		val output = tmpFile("removed-profile-output.pdf")
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(activeProfile = "removed")
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Configuration Error: Profile 'removed' does not exist"
		captured.isCaptured shouldBe false
	}

	test("timestamp --json reports a profile the configuration does not have as JSON") {
		val input = tmpFile("unknown-profile-json-input.pdf")
		val output = tmpFile("unknown-profile-json-output.pdf")
		coEvery { configRepository.loadConfig() } returns defaultConfig.right()
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = output.name,
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		val result = Omnisign().test(
			listOf(
				"--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath,
				"--profile", "univeristy",
			)
		)

		result.statusCode shouldBe 1
		result.output shouldContain "\"success\":false"
		result.output shouldContain "Configuration Error: Profile 'univeristy' does not exist"
		captured.isCaptured shouldBe false
	}

	test("timestamp refuses -L, -H and -E, which only sign takes, rather than ignoring them") {
		val input = tmpFile("signing-overrides-input.pdf")
		val output = tmpFile("signing-overrides-output.pdf")

		listOf(
			"-L" to "PADES_BASELINE_LTA",
			"--signature-level" to "PADES_BASELINE_LTA",
			"-H" to "SHA512",
			"--hash-algorithm" to "SHA512",
			"-E" to "ECDSA",
			"--encryption-algorithm" to "ECDSA",
		).forEach { (option, value) ->
			val arguments = listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath, option, value)
			val result = Omnisign().test(arguments)

			result.statusCode shouldBe 1
			result.stderr shouldContain "no such option $option"
		}
		coVerify(exactly = 0) { archivingRepository.extendDocument(match { it.inputName == input.name }) }
	}

	test("timestamp leaves out the global custom trusted lists with --no-global-tls, and only then") {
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
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = "extended.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		/**
		 * Extend a document under the profile with the options [extra], and return the names of the custom
		 * trusted lists the extension was made with.
		 */
		fun trustedListsOfRun(vararg extra: String): List<String> {
			val input = tmpFile("trusted-lists-input.pdf")
			val output = tmpFile("trusted-lists-output.pdf")
			val arguments = listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath)
			val result = Omnisign().test(arguments + listOf("--profile", "university") + extra)
			result.statusCode shouldBe 0
			return captured.captured.resolvedConfig.shouldNotBeNull().validation.customTrustedLists.map { it.name }
		}

		trustedListsOfRun() shouldBe listOf("global-test-tl", "university-tl")
		trustedListsOfRun("--no-global-tls") shouldBe listOf("university-tl")
	}

	/** Make every extension succeed with a document that holds [text]. */
	fun extendsTo(text: String) {
		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = text.toByteArray(), outputName = "extended.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()
	}

	test("timestamp writes the extended document over its input when -o names the input") {
		val dir = File(tmpDir, "in-place").also { it.mkdirs() }
		val document = File(dir, "archive.pdf").also { it.writeText("original") }
		extendsTo("extended")

		val result = Omnisign().test(listOf("timestamp", "-f", document.absolutePath, "-o", document.absolutePath))

		result.statusCode shouldBe 0
		document.readText() shouldBe "extended"
		dir.list().orEmpty().toList() shouldBe listOf("archive.pdf")
	}

	test("timestamp reports an output file it cannot write, leaving its input as it was") {
		val input = tmpFile("unwritten-input.pdf").also { it.writeText("original") }
		val blocker = tmpFile("extended-blocker")
		val output = File(blocker, "extended.pdf")
		extendsTo("extended")

		val result = Omnisign().test(listOf("timestamp", "-f", input.absolutePath, "-o", output.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain
			"❌ Could not write ${output.absolutePath}: ${blocker.absolutePath} is not a directory"
		result.stderr shouldContain "Nothing was written there, and a file that was there is unchanged."
		input.readText() shouldBe "original"
	}

	test("timestamp --json reports an output file it cannot write as a failure with every key") {
		val input = tmpFile("json-unwritten-input.pdf")
		val blocker = tmpFile("json-extended-blocker")
		val output = File(blocker, "extended.pdf")
		extendsTo("extended")

		val result = Omnisign().test(
			listOf("--json", "timestamp", "-f", input.absolutePath, "-o", output.absolutePath)
		)

		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", false)
			put("outputFile", JsonNull)
			put("newLevel", JsonNull)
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

	test("timestamp warns on stderr that a plain http --timestamp-url sends the username's password in clear") {
		val captured = slot<ArchivingParameters>()
		coEvery { archivingRepository.extendDocument(capture(captured)) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = "clear-output.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()

		/** Extend with the timestamp server at [url], which tsa-user logs in to, and return what was printed. */
		fun extendWith(url: String) = Omnisign().test(
			listOf(
				"timestamp", "-f", tmpFile("clear-input.pdf").absolutePath,
				"-o", tmpFile("clear-output.pdf").absolutePath,
				"--timestamp-url", url, "--timestamp-username", "tsa-user",
			)
		)

		val overHttp = extendWith("HTTP://tsa.example.test")
		overHttp.statusCode shouldBe 0
		overHttp.stderr shouldContain "The timestamp server HTTP://tsa.example.test is reached over plain http, " +
				"so the password of 'tsa-user' goes over the network in clear text"
		captured.captured.resolvedConfig?.timestampServer?.url shouldBe "HTTP://tsa.example.test"

		val overHttps = extendWith("https://tsa.example.test")
		overHttps.statusCode shouldBe 0
		overHttps.stderr shouldNotContain "clear text"
	}


	test("timestamp judges the server it resolves to once a --timestamp-url or --timestamp-username is given") {
		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = ByteArray(0), outputName = "resolved-output.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig.copy(
			global = defaultConfig.global.copy(
				timestampServer = TimestampServerConfig(url = "http://tsa.example.test", username = "tsa-user")
			)
		)

		/** Extend with [options] added to the command, and return what was printed to stderr. */
		fun extendWith(vararg options: String): String {
			val result = Omnisign().test(
				listOf(
					"timestamp", "-f", tmpFile("resolved-input.pdf").absolutePath,
					"-o", tmpFile("resolved-output.pdf").absolutePath,
				) + options
			)
			result.statusCode shouldBe 0
			return result.stderr
		}

		extendWith("--timestamp-username", "alice") shouldContain
				"The timestamp server http://tsa.example.test is reached over plain http, so the password of " +
				"'alice' goes over the network in clear text"
		extendWith() shouldNotContain "clear text"
	}

})
