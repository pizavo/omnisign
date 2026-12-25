package cz.pizavo.omnisign.commands.config.trust

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.FormatPreferences
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.koin.dsl.module
import java.io.File
import kotlin.time.Instant

/**
 * Behavioral tests for how the `config trust` subcommands report a failure, and for the fingerprint
 * prefix `remove` has to resolve before it removes anything.
 *
 * A prefix that matches no certificate, or more than one, removes nothing and exits with status 1,
 * as does every failure of the store itself. So does a prefix with no hex digit, such as the empty
 * argument an unset shell variable gives, before the store is read: it would match every certificate.
 * A prefix may be in upper case and leave out `sha256-`. A store that cannot be read is reported as
 * such, not as a prefix that matched nothing, which would send the user looking for a typo. A
 * `--profile` that names no profile is refused before the store is touched, so a mistyped name never
 * leaves certificates that a profile created later under it would trust; so is one given while the
 * configuration cannot be read, with the error that names the file. A certificate file that `add` finds gone
 * when it reads it is named with the reason. `list` prints expiry dates in the
 * format set with `config date-format`, which the spec stubs rather than reading the real preference.
 */
class ConfigTrustTest : FunSpec({

	val trustStore: TrustStore = mockk()
	val configRepository: ConfigRepository = mockk()

	extension(
		KoinExtension(
			module {
				single { trustStore }
				single { configRepository }
				single { ManageProfileUseCase(get(), get()) }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(trustStore, configRepository) }

	val certificateFile = tempfile(suffix = ".pem")

	/** A trusted CA certificate stored under [fingerprint]. */
	fun trusted(fingerprint: String) = TrustedCertificate(
		fingerprint = fingerprint,
		subjectDN = "CN=OmniSign Test CA",
		notBefore = Instant.parse("2026-01-01T00:00:00Z"),
		notAfter = Instant.parse("2036-01-01T00:00:00Z"),
		type = TrustedCertificateType.CA,
	)

	test("add reports a file that is not a certificate and exits non-zero") {
		coEvery { trustStore.add(TrustScope.Global, any(), TrustedCertificateType.ANY, any()) } returns
			TrustStoreError.parseFailed(details = "not an X.509 certificate").left()

		val result = Omnisign().test(listOf("config", "trust", "add", "--cert", certificateFile.absolutePath))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Could not parse the certificate"
		result.stderr shouldContain "Details: not an X.509 certificate"
	}

	test("add names a certificate file that is gone by the time it is read, says why, and leaves the store alone") {
		val gone = File(tempdir(), "gone.pem").apply { createNewFile() }
		coEvery { configRepository.loadConfig() } answers {
			gone.delete()
			AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()
		}

		val result = Omnisign().test(
			listOf("config", "trust", "add", "--cert", gone.absolutePath, "--profile", "work"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldBe "❌ Cannot read file '${gone.absolutePath}': No such file or directory\n"
		coVerify(exactly = 0) { trustStore.add(any(), any(), any(), any()) }
	}

	test("list prints each expiry in the date format set with config date-format") {
		val certificate = trusted("sha256-1a2b3c").copy(notAfter = Instant.parse("2036-01-15T12:00:00Z"))
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(certificate).right()
		mockkStatic(::loadFormatPreferences)
		every { loadFormatPreferences() } returns FormatPreferences(DateFormat.DMY_DOT)

		val result = try {
			Omnisign().test(listOf("config", "trust", "list"))
		} finally {
			unmockkStatic(::loadFormatPreferences)
		}

		result.statusCode shouldBe 0
		result.stdout.lines() shouldContain "  expires 15.01.2036"
	}

	test("add and list show a line break or an escape sequence in a certificate's subject as an escape") {
		val certificate = trusted("sha256-1a2b3c").copy(subjectDN = "CN=Eve\n● CN=Root [CA]\u001B[2K")
		coEvery { trustStore.add(TrustScope.Global, any(), any(), any()) } returns certificate.right()
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(certificate).right()

		val added = Omnisign().test(listOf("config", "trust", "add", "--cert", certificateFile.absolutePath))
		added.stdout.lines() shouldContain "Subject: CN=Eve\\u000a● CN=Root [CA]\\u001b[2K"
		val listed = Omnisign().test(listOf("config", "trust", "list"))
		listed.stdout.lines() shouldContain "● CN=Eve\\u000a● CN=Root [CA]\\u001b[2K [CA]"
	}

	test("list reports a store it cannot read and exits non-zero") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			TrustStoreError.operationFailed(details = "index unreadable").left()

		val result = Omnisign().test(listOf("config", "trust", "list"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Details: index unreadable"
	}

	test("remove removes the one certificate a prefix matches") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			listOf(trusted("sha256-1a2b3c"), trusted("sha256-ffee00")).right()
		coEvery { trustStore.remove(TrustScope.Global, "sha256-1a2b3c") } returns Unit.right()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-1a"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "sha256-1a2b3c removed"
	}

	test("remove refuses a fingerprint with no hex digit, or anything else, and leaves even a lone certificate") {
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(trusted("sha256-1a2b3c")).right()

		for (argument in listOf("", "sha256-", "SHA256-", "sha256-1a:2b", "1g", "zz")) {
			val result = Omnisign().test(listOf("config", "trust", "remove", argument))

			result.statusCode shouldBe 1
			result.stderr shouldContain "'$argument' is not the start of a certificate fingerprint"
		}
		coVerify(exactly = 0) { trustStore.list(any()) }
		coVerify(exactly = 0) { trustStore.remove(any(), any()) }
	}

	test("remove takes a prefix in upper case, or without sha256-") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			listOf(trusted("sha256-1a2b3c"), trusted("sha256-ffee00")).right()
		coEvery { trustStore.remove(TrustScope.Global, "sha256-1a2b3c") } returns Unit.right()

		for (argument in listOf("SHA256-1A2B", "1a2b", "1A")) {
			val result = Omnisign().test(listOf("config", "trust", "remove", argument))

			result.statusCode shouldBe 0
			result.stdout shouldContain "sha256-1a2b3c removed"
		}
		coVerify(exactly = 3) { trustStore.remove(TrustScope.Global, "sha256-1a2b3c") }
	}

	test("remove takes a prefix of hex digits from either end of their ranges") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			listOf(trusted("sha256-09af1a"), trusted("sha256-1a2b3c")).right()
		coEvery { trustStore.remove(TrustScope.Global, "sha256-09af1a") } returns Unit.right()

		val result = Omnisign().test(listOf("config", "trust", "remove", "09AF"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "sha256-09af1a removed"
	}

	test("remove refuses a prefix that matches no certificate") {
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(trusted("sha256-1a2b3c")).right()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-ff"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No trusted certificate matching 'sha256-ff'"
		coVerify(exactly = 0) { trustStore.remove(any(), any()) }
	}

	test("remove refuses a prefix that matches more than one certificate") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			listOf(trusted("sha256-1a2b3c"), trusted("sha256-1a9f00")).right()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-1a"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "is ambiguous (2 matches)"
		coVerify(exactly = 0) { trustStore.remove(any(), any()) }
	}

	test("remove reports a store it cannot read, rather than a prefix that matched nothing") {
		coEvery { trustStore.list(TrustScope.Global) } returns
			TrustStoreError.operationFailed(details = "index unreadable").left()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-1a"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Details: index unreadable"
		result.stderr shouldNotContain "No trusted certificate matching"
	}

	test("remove reports a removal the store fails, and exits non-zero") {
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(trusted("sha256-1a2b3c")).right()
		coEvery { trustStore.remove(TrustScope.Global, "sha256-1a2b3c") } returns
			TrustStoreError.storageFailed(details = "disk full").left()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-1a"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Details: disk full"
	}

	test("add, list and remove refuse a --profile that names no profile, and leave the store alone") {
		coEvery { configRepository.loadConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()

		val results = listOf(
			listOf("config", "trust", "add", "--cert", certificateFile.absolutePath, "--profile", "wrok"),
			listOf("config", "trust", "list", "--profile", "wrok"),
			listOf("config", "trust", "remove", "sha256-1a", "--profile", "wrok"),
		).map { Omnisign().test(it) }

		for (result in results) {
			result.statusCode shouldBe 1
			result.stderr shouldContain "Profile 'wrok' does not exist"
		}
		coVerify(exactly = 0) { trustStore.add(any(), any(), any(), any()) }
		coVerify(exactly = 0) { trustStore.list(any()) }
		coVerify(exactly = 0) { trustStore.remove(any(), any()) }
	}

	test("add, list and remove with a --profile stop with the error naming the configuration file when it cannot be read, and leave the store alone") {
		val path = "/home/user/.config/omnisign/config.json"
		coEvery { configRepository.loadConfig() } returns
			ConfigurationError.unreadable(path, details = "Unexpected JSON token at offset 0").left()
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()

		val results = listOf(
			listOf("config", "trust", "add", "--cert", certificateFile.absolutePath, "--profile", "work"),
			listOf("config", "trust", "list", "--profile", "work"),
			listOf("config", "trust", "remove", "sha256-1a", "--profile", "work"),
		).map { Omnisign().test(it) }

		for (result in results) {
			result.statusCode shouldBe 1
			result.stderr shouldContain "The configuration file $path cannot be read"
			result.stderr shouldNotContain "does not exist"
		}
		coVerify(exactly = 0) { trustStore.add(any(), any(), any(), any()) }
		coVerify(exactly = 0) { trustStore.list(any()) }
		coVerify(exactly = 0) { trustStore.remove(any(), any()) }
	}

	test("add stores a certificate in the scope of a profile that exists") {
		coEvery { configRepository.loadConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()
		coEvery { trustStore.add(TrustScope.Profile("work"), any(), TrustedCertificateType.ANY, any()) } returns
			trusted("sha256-1a2b3c").right()

		val result = Omnisign().test(
			listOf("config", "trust", "add", "--cert", certificateFile.absolutePath, "--profile", "work"),
		)

		result.statusCode shouldBe 0
		result.output shouldContain "profile 'work'"
	}

	test("list shows the certificates in the scope of a profile that exists") {
		coEvery { configRepository.loadConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()
		coEvery { trustStore.list(TrustScope.Profile("work")) } returns listOf(trusted("sha256-1a2b3c")).right()

		val result = Omnisign().test(listOf("config", "trust", "list", "--profile", "work"))

		result.statusCode shouldBe 0
		result.output shouldContain "sha256-1a2b3c"
		coVerify(exactly = 0) { trustStore.list(TrustScope.Global) }
	}

	test("remove removes a certificate from the scope of a profile that exists") {
		coEvery { configRepository.loadConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "work"))).right()
		coEvery { trustStore.list(TrustScope.Profile("work")) } returns listOf(trusted("sha256-1a2b3c")).right()
		coEvery { trustStore.remove(TrustScope.Profile("work"), "sha256-1a2b3c") } returns Unit.right()

		val result = Omnisign().test(listOf("config", "trust", "remove", "sha256-1a", "--profile", "work"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "sha256-1a2b3c removed"
		coVerify(exactly = 1) { trustStore.remove(TrustScope.Profile("work"), "sha256-1a2b3c") }
	}
})
