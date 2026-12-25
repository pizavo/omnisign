package cz.pizavo.omnisign.commands.algorithms

import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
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
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * Behavioral tests for `algorithms hash list`, which shows each hash algorithm's expiration date as
 * signing and validation hold it.
 *
 * An `--algo-expiry-override` of the global configuration or of the profile, the active one or the
 * one `--profile` names, replaces the date of the default validation policy, as it does before
 * signing, and is marked as an override. An algorithm whose date has come is marked expired and is
 * not recommended, also under a severity that lets it sign without a word; one an override gives a later
 * date is no longer marked. With `--json` the same
 * listing is a JSON object, and stdout holds nothing else, a failure included.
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

	test("prints each algorithm's description and notes, and how to select one") {
		val lines = list(AppConfig())

		lines shouldContain "  SUPPORTED HASH ALGORITHMS (${HashAlgorithm.entries.size})"
		lines shouldContain "    ${HashAlgorithm.SHA256.description}"
		lines shouldContain "    ⚠️  ${HashAlgorithm.SHA3_256.notes}"
		lines shouldContain "  Use --hash-algorithm <NAME> to select an algorithm."
	}

	test("marks an algorithm an override has expired, and no longer recommends it") {
		val lines = list(AppConfig(global = GlobalConfig(validation = overriding("SHA256" to "2020-01-01"))))

		lines shouldContain "  SHA256 ❌ EXPIRED"
		lines shouldContain "    Expired: 2020-01-01 (expiration date override)"
		lines shouldContain "  Recommended: SHA384, SHA512, SHA3_256, SHA3_512"
	}

	test("marks an expired algorithm also under a severity that lets it sign without a word") {
		for (level in listOf(AlgorithmConstraintLevel.INFORM, AlgorithmConstraintLevel.IGNORE)) {
			val constraints = AlgorithmConstraintsConfig(
				expirationLevel = level,
				expirationDateOverrides = mapOf("SHA256" to "2020-01-01"),
			)
			val validation = ValidationConfig(algorithmConstraints = constraints)

			val lines = list(AppConfig(global = GlobalConfig(validation = validation)))

			lines shouldContain "  SHA256 ❌ EXPIRED"
			lines shouldContain "  RIPEMD160 ❌ EXPIRED"
			lines shouldContain "  Recommended: SHA384, SHA512, SHA3_256, SHA3_512"
		}
	}

	test("gives an algorithm the later date an override sets, and no longer marks it expired") {
		val lines = list(AppConfig(global = GlobalConfig(validation = overriding("RIPEMD160" to "2999-01-01"))))

		lines shouldContain "  RIPEMD160"
		lines shouldNotContain "  RIPEMD160 ❌ EXPIRED"
		lines shouldContain "    Expires: 2999-01-01 (expiration date override)"
		lines shouldContain "  WHIRLPOOL ❌ EXPIRED"
	}

	test("marks an algorithm expired from its expiration day in UTC on, as signing refuses it, and not the day before") {
		val today = Clock.System.todayIn(TimeZone.UTC)
		val tomorrow = today + DatePeriod(days = 1)

		val lines = list(
			AppConfig(
				global = GlobalConfig(
					validation = overriding("SHA384" to today.toString(), "SHA512" to tomorrow.toString()),
				),
			),
		)

		lines shouldContain "  SHA384 ❌ EXPIRED"
		lines shouldContain "    Expired: $today (expiration date override)"
		lines shouldContain "  SHA512"
		lines shouldContain "    Expires: $tomorrow (expiration date override)"
		lines shouldContain "  Recommended: SHA256, SHA512, SHA3_256, SHA3_512"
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

	test("writes the listing as JSON with --json, each date as it applies and where it comes from") {
		val config = AppConfig(global = GlobalConfig(validation = overriding("SHA256" to "2020-01-01")))
		coEvery { configRepository.getCurrentConfig() } returns config

		val result = Omnisign().test(listOf("--json", "algorithms", "hash", "list"))

		result.statusCode shouldBe 0
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "algorithms", "recommended", "error")
		json["success"] shouldBe JsonPrimitive(true)
		json["error"] shouldBe JsonNull
		json["recommended"] shouldBe buildJsonArray {
			listOf("SHA384", "SHA512", "SHA3_256", "SHA3_512").forEach { add(it) }
		}
		val algorithms = json["algorithms"]!!.jsonArray.associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }
		algorithms.keys shouldBe HashAlgorithm.entries.map { it.name }.toSet()
		algorithms["SHA256"] shouldBe buildJsonObject {
			put("name", "SHA256")
			put("description", HashAlgorithm.SHA256.description)
			put("notes", HashAlgorithm.SHA256.notes)
			put("expirationDate", "2020-01-01")
			put("expirationDateSource", "OVERRIDE")
			put("expired", true)
		}
		algorithms["RIPEMD160"]!!.jsonObject["expirationDate"] shouldBe JsonPrimitive("2014-08-01")
		algorithms["RIPEMD160"]!!.jsonObject["expirationDateSource"] shouldBe JsonPrimitive("BUNDLED")
		algorithms["SHA384"] shouldBe buildJsonObject {
			put("name", "SHA384")
			put("description", HashAlgorithm.SHA384.description)
			put("notes", HashAlgorithm.SHA384.notes)
			put("expirationDate", null as String?)
			put("expirationDateSource", null as String?)
			put("expired", false)
		}
	}

	test("writes a profile that does not exist as a JSON error with --json, with empty lists, and exits non-zero") {
		coEvery { configRepository.loadConfig() } returns AppConfig().right()

		val result = Omnisign().test(listOf("--json", "algorithms", "hash", "list", "--profile", "ghost"))

		result.statusCode shouldBe 1
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "algorithms", "recommended", "error")
		json["success"] shouldBe JsonPrimitive(false)
		json["algorithms"] shouldBe JsonArray(emptyList())
		json["recommended"] shouldBe JsonArray(emptyList())
		json["error"]!!.jsonObject["message"]!!.jsonPrimitive.content shouldContain "Profile 'ghost' does not exist"
	}

	test("names a profile that does not exist and exits non-zero") {
		coEvery { configRepository.loadConfig() } returns AppConfig().right()

		val result = Omnisign().test(listOf("algorithms", "hash", "list", "--profile", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Profile 'ghost' does not exist"
	}
})
