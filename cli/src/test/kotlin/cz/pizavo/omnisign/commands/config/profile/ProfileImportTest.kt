package cz.pizavo.omnisign.commands.config.profile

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
 * Behavioral tests for the [ProfileImport] command which, like `config import`, first works out what
 * it was handed: a ZIP archive, recognized by its magic bytes, or a legacy text profile whose format
 * comes from `--format` or the file's extension.
 *
 * Every failure path, from an unreadable file to a format that cannot be inferred to an import that
 * fails, exits with status 1, so a provisioning script never goes on to sign with a profile that was
 * not imported.
 *
 * After an import, the profile's own timestamp server, reached over plain http with a username, is warned
 * of on stderr, as `config profile create` warns of one it saves.
 */
class ProfileImportTest : FunSpec({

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

	test("routes a ZIP archive to the archive importer, under the name given") {
		coEvery { archive.importProfile(any(), any()) } returns "renamed".right()

		val result = Omnisign().test(
			listOf("config", "profile", "import", fileWith("profile.zip", zipBytes), "--name", "renamed"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Profile 'renamed' imported"
		coVerify { archive.importProfile(any(), "renamed") }
		coVerify(exactly = 0) { exportImport.importProfile(any(), any(), any()) }
	}

	test("routes a legacy text file to the text importer with the inferred format") {
		coEvery { exportImport.importProfile(any(), any(), any()) } returns "qualified".right()

		val result = Omnisign().test(
			listOf("config", "profile", "import", fileWith("legacy.yaml", "name: qualified".encodeToByteArray())),
		)

		result.statusCode shouldBe 0
		coVerify { exportImport.importProfile("name: qualified", ConfigFormat.YAML, null) }
		coVerify(exactly = 0) { archive.importProfile(any(), any()) }
	}

	test("refuses a text file whose format cannot be inferred") {
		val result = Omnisign().test(
			listOf("config", "profile", "import", fileWith("profile.backup", "{}".encodeToByteArray())),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Cannot infer format"
		coVerify(exactly = 0) { exportImport.importProfile(any(), any(), any()) }
	}

	test("reports an unreadable file and exits non-zero") {
		val absent = File(tmpDir, "absent.zip").absolutePath

		val result = Omnisign().test(listOf("config", "profile", "import", absent))

		result.statusCode shouldBe 1
		result.stderr shouldBe "❌ Cannot read file '$absent': No such file or directory\n"
		coVerify(exactly = 0) { archive.importProfile(any(), any()) }
	}

	test("reports an import failure and exits non-zero") {
		coEvery { archive.importProfile(any(), any()) } returns
			ConfigurationError.loadFailed(details = "manifest entry missing").left()

		val result = Omnisign().test(listOf("config", "profile", "import", fileWith("broken.zip", zipBytes)))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Import failed"
		result.stderr shouldContain "manifest entry missing"
	}

	test("warns on stderr when the imported profile's own timestamp server is plain http with a username") {
		val overHttp = TimestampServerConfig(url = "http://tsa.example.com", username = "alice")
		coEvery { archive.importProfile(any(), any()) } returns "plain".right()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = GlobalConfig(timestampServer = overHttp.copy(username = "global-user")),
			profiles = mapOf(
				"plain" to ProfileConfig(name = "plain", timestampServer = overHttp),
				"secure" to ProfileConfig(
					name = "secure",
					timestampServer = overHttp.copy(url = "https://tsa.example.com"),
				),
			),
		)

		val plain = Omnisign().test(listOf("config", "profile", "import", fileWith("plain.zip", zipBytes)))
		coEvery { archive.importProfile(any(), any()) } returns "secure".right()
		val secure = Omnisign().test(listOf("config", "profile", "import", fileWith("secure.zip", zipBytes)))

		plain.statusCode shouldBe 0
		plain.stderr.lines().filter { "clear text" in it } shouldBe listOf(
			"⚠️ The timestamp server http://tsa.example.com (set in profile 'plain') is reached over plain http, " +
				"so the password of 'alice' goes over the network in clear text with every request. Use an https " +
				"URL if the server offers one.",
		)
		secure.statusCode shouldBe 0
		secure.stderr shouldNotContain "clear text"
	}

})
