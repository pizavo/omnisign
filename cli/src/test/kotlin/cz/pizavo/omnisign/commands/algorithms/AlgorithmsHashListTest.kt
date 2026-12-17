package cz.pizavo.omnisign.commands.algorithms

import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * Behavioral tests for `algorithms hash list`, which shows each hash algorithm's expiration date as
 * signing and validation hold it.
 *
 * An `--algo-expiry-override` of the global configuration or of the profile, the active one or the
 * one `--profile` names, replaces the date of the default validation policy, as it does before
 * signing, and is marked as an override. An algorithm whose date has passed is marked expired and is
 * not recommended; one an override gives a later date is no longer marked.
 */
class AlgorithmsHashListTest : FunSpec({

	val configRepository: ConfigRepository = mockk()

	extension(
		KoinExtension(
			module {
				single { configRepository }
				single { AlgorithmExpirationChecker() }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(configRepository) }

	/** A validation configuration whose expiration date overrides are [overrides]. */
	fun overriding(vararg overrides: Pair<String, String>) =
		ValidationConfig(algorithmConstraints = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf(*overrides)))

	/** Run `algorithms hash list` with [arguments] against [config] and return stdout's lines. */
	suspend fun list(config: AppConfig, vararg arguments: String): List<String> {
		coEvery { configRepository.getCurrentConfig() } returns config
		coEvery { configRepository.loadConfig() } returns config.right()
		val result = Omnisign().test(listOf("algorithms", "hash", "list") + arguments)
		result.statusCode shouldBe 0
		return result.stdout.lines()
	}

	test("shows the dates of the default validation policy when no override is set") {
		val lines = list(AppConfig())

		lines shouldContain "  RIPEMD160 ❌ EXPIRED"
		lines shouldContain "    Expired: 2014-08-01 (ETSI TS 119 312)"
		lines shouldContain "  WHIRLPOOL ❌ EXPIRED"
		lines shouldContain "  SHA256"
		lines shouldContain "  Recommended: SHA256, SHA384, SHA512, SHA3_256, SHA3_512"
	}

	test("marks an algorithm an override has expired, and no longer recommends it") {
		val lines = list(AppConfig(global = GlobalConfig(validation = overriding("SHA256" to "2020-01-01"))))

		lines shouldContain "  SHA256 ❌ EXPIRED"
		lines shouldContain "    Expired: 2020-01-01 (expiration date override)"
		lines shouldContain "  Recommended: SHA384, SHA512, SHA3_256, SHA3_512"
	}

	test("gives an algorithm the later date an override sets, and no longer marks it expired") {
		val lines = list(AppConfig(global = GlobalConfig(validation = overriding("RIPEMD160" to "2999-01-01"))))

		lines shouldContain "  RIPEMD160"
		lines shouldNotContain "  RIPEMD160 ❌ EXPIRED"
		lines shouldContain "    Expires: 2999-01-01 (expiration date override)"
		lines shouldContain "  WHIRLPOOL ❌ EXPIRED"
	}

	test("does not mark an algorithm expired on its expiration day, as signing does not") {
		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())

		val lines = list(AppConfig(global = GlobalConfig(validation = overriding("SHA384" to today.toString()))))

		lines shouldContain "  SHA384"
		lines shouldContain "    Expires: $today (expiration date override)"
	}

	test("takes the overrides of the active profile") {
		val config = AppConfig(
			profiles = mapOf(
				"archive" to ProfileConfig(name = "archive", validation = overriding("WHIRLPOOL" to "2999-01-01")),
			),
			activeProfile = "archive",
		)

		val lines = list(config)

		lines shouldContain "  WHIRLPOOL"
		lines shouldContain "    Expires: 2999-01-01 (expiration date override)"
	}

	test("takes the overrides of the profile --profile names instead of the active one's") {
		val config = AppConfig(
			global = GlobalConfig(validation = overriding("SHA3-256" to "2020-01-01")),
			profiles = mapOf(
				"archive" to ProfileConfig(name = "archive", validation = overriding("SHA512" to "2020-01-01")),
				"daily" to ProfileConfig(name = "daily"),
			),
			activeProfile = "daily",
		)

		val lines = list(config, "--profile", "archive")

		lines shouldContain "  ${HashAlgorithm.SHA512.name} ❌ EXPIRED"
		lines shouldContain "  SHA3_256 ❌ EXPIRED"
		lines shouldContain "  Recommended: SHA256, SHA384, SHA3_512"
	}

	test("names a profile that does not exist and exits non-zero") {
		coEvery { configRepository.loadConfig() } returns AppConfig().right()

		val result = Omnisign().test(listOf("algorithms", "hash", "list", "--profile", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Profile 'ghost' does not exist"
	}
})
