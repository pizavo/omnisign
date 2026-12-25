package cz.pizavo.omnisign.commands.config

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ConfigArchiveUseCase
import cz.pizavo.omnisign.domain.usecase.ExportImportConfigUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.koin.dsl.module
import java.io.File

/**
 * Behavioral tests for the [ConfigImport] command, whose job before delegating is to work out what
 * it was handed: a ZIP archive, recognized by its magic bytes rather than its name, or a legacy
 * plain-text configuration whose format has to be inferred from the extension.
 *
 * Misreading that distinction is the failure worth guarding against — a ZIP fed to the text importer
 * would be decoded as mojibake, and a text file routed to the archive importer would be rejected for
 * the wrong reason. Every failure path is checked for a non-zero exit so a provisioning script never
 * proceeds on an import that silently did nothing.
 *
 * After an import, a timestamp server reached over plain http with a username, the global one and with
 * `--all` each profile's own, is warned of on stderr, as `config set` warns of one it saves.
 */
class ConfigImportTest : FunSpec({

	val archive: ConfigArchiveUseCase = mockk()
	val exportImport: ExportImportConfigUseCase = mockk()
	val configRepository: ConfigRepository = mockk()

	extension(
		KoinExtension(
			module {
				single { archive }
				single { exportImport }
				single { configRepository }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(archive, exportImport, configRepository)
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()
	}

	val tmpDir = tempdir()

	/** Write [content] to a fresh file named [fileName] and return its absolute path. */
	fun fileWith(fileName: String, content: ByteArray): String =
		File(tmpDir, fileName).also { it.writeBytes(content) }.absolutePath

	val zipBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)

	test("routes a ZIP archive to the archive importer") {
		coEvery { archive.importGlobal(any()) } returns Unit.right()

		val result = Omnisign().test(listOf("config", "import", fileWith("backup.zip", zipBytes)))

		result.statusCode shouldBe 0
		coVerify { archive.importGlobal(any()) }
		coVerify(exactly = 0) { exportImport.importGlobal(any(), any()) }
	}

	test("recognizes an archive by its magic bytes rather than its extension") {
		coEvery { archive.importGlobal(any()) } returns Unit.right()

		Omnisign().test(listOf("config", "import", fileWith("mislabelled.yaml", zipBytes)))

		coVerify { archive.importGlobal(any()) }
		coVerify(exactly = 0) { exportImport.importGlobal(any(), any()) }
	}

	test("routes a legacy text file to the text importer with the inferred format") {
		coEvery { exportImport.importGlobal(any(), any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "import", fileWith("legacy.yaml", "global: {}".encodeToByteArray())),
		)

		result.statusCode shouldBe 0
		coVerify { exportImport.importGlobal("global: {}", ConfigFormat.YAML) }
	}

	test("lets an explicit format override the extension for a text file") {
		coEvery { exportImport.importGlobal(any(), any()) } returns Unit.right()

		Omnisign().test(
			listOf(
				"config", "import",
				fileWith("legacy.txt", "{}".encodeToByteArray()),
				"--format", "JSON",
			),
		)

		coVerify { exportImport.importGlobal("{}", ConfigFormat.JSON) }
	}

	test("imports the whole application configuration on --all") {
		coEvery { archive.importApp(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "import", fileWith("full.zip", zipBytes), "--all"),
		)

		coVerify { archive.importApp(any()) }
		coVerify(exactly = 0) { archive.importGlobal(any()) }
		result.stdout shouldContain "full application"
	}

	test("refuses a text file whose format cannot be inferred") {
		val result = Omnisign().test(
			listOf("config", "import", fileWith("config.backup", "{}".encodeToByteArray())),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Cannot infer format"
		coVerify(exactly = 0) { exportImport.importGlobal(any(), any()) }
	}

	test("reports an unreadable file and exits non-zero") {
		val absent = File(tmpDir, "absent.zip").absolutePath

		val result = Omnisign().test(listOf("config", "import", absent))

		result.statusCode shouldBe 1
		result.stderr shouldBe "❌ Cannot read file '$absent': No such file or directory\n"
		coVerify(exactly = 0) { archive.importGlobal(any()) }
	}

	test("reports an import failure and exits non-zero") {
		coEvery { archive.importGlobal(any()) } returns
			ConfigurationError.loadFailed(details = "manifest entry missing").left()

		val result = Omnisign().test(listOf("config", "import", fileWith("broken.zip", zipBytes)))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Import failed"
		result.stderr shouldContain "manifest entry missing"
	}

	test("warns on stderr of each imported plain http timestamp server with a username, a shared one once") {
		val overHttp = TimestampServerConfig(url = "http://tsa.example.com", username = "alice")
		coEvery { archive.importApp(any()) } returns Unit.right()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(timestampServer = overHttp),
			profiles = mapOf(
				"same" to ProfileConfig(name = "same", timestampServer = overHttp),
				"other" to ProfileConfig(name = "other", timestampServer = overHttp.copy(username = "bob")),
				"secure" to ProfileConfig(
					name = "secure",
					timestampServer = overHttp.copy(url = "https://tsa.example.com"),
				),
			),
		)

		val result = Omnisign().test(listOf("config", "import", fileWith("plain.zip", zipBytes), "--all"))

		result.statusCode shouldBe 0
		result.stderr.lines().filter { "clear text" in it } shouldBe listOf(
			"⚠️ The timestamp server http://tsa.example.com (set in the global configuration, profile 'same') is " +
				"reached over plain http, so the password of 'alice' goes over the network in clear text with " +
				"every request. Use an https URL if the server offers one.",
			"⚠️ The timestamp server http://tsa.example.com (set in profile 'other') is reached over plain http, " +
				"so the password of 'bob' goes over the network in clear text with every request. Use an https " +
				"URL if the server offers one.",
		)
	}

	test("a global import warns of the global timestamp server only, and nothing after a failed import") {
		val overHttp = TimestampServerConfig(url = "http://tsa.example.com", username = "alice")
		coEvery { archive.importGlobal(any()) } returns Unit.right()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			profiles = mapOf("plain" to ProfileConfig(name = "plain", timestampServer = overHttp)),
		)

		val global = Omnisign().test(listOf("config", "import", fileWith("global.zip", zipBytes)))
		coEvery { configRepository.getCurrentConfig() } returns
			AppConfig(global = GlobalConfig(timestampServer = overHttp))
		coEvery { archive.importGlobal(any()) } returns ConfigurationError.loadFailed(details = "broken").left()
		val failed = Omnisign().test(listOf("config", "import", fileWith("failed.zip", zipBytes)))

		global.statusCode shouldBe 0
		global.stderr shouldNotContain "clear text"
		failed.statusCode shouldBe 1
		failed.stderr shouldNotContain "clear text"
	}

})
