package cz.pizavo.omnisign.commands.config.tl.build

import arrow.core.left
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module

/**
 * Behavioral tests for the [TrustedListBuildList] command verifying stdout output
 * and exit codes with mocked dependencies, as text and, with `--json`, as a JSON object.
 */
class TrustedListBuildListTest : FunSpec({

	val configRepository: ConfigRepository = mockk()

	fun draft(name: String, territory: String = "CZ", operator: String = "Test Org", tsps: Int = 0) =
		CustomTrustedListDraft(
			name = name,
			territory = territory,
			schemeOperatorName = operator,
			trustServiceProviders = List(tsps) { TrustServiceProviderDraft(name = "TSP-$it") }
		)

	extension(
		KoinExtension(
			module {
				single { ManageTrustedListsUseCase(configRepository) }
				single { configRepository }
				single<PasswordCallback> { mockk() }
			},
			mode = KoinLifecycleMode.Test
		)
	)

	test("list command should be instantiable") {
		TrustedListBuildList().shouldNotBeNull()
	}

	test("list command name should be 'list'") {
		TrustedListBuildList().commandName shouldBe "list"
	}

	test("list prints empty-state hint when no drafts exist") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()

		val result = Omnisign().test(listOf("config", "tl", "build", "list"))

		result.output shouldContain "No TL builder drafts found"
		result.output shouldContain "config tl build create"
		result.statusCode shouldBe 0
	}

	test("list prints each draft name, territory and scheme operator") {
		val config = AppConfig(
			tlDrafts = mapOf(
				"my-tl" to draft("my-tl", territory = "CZ", operator = "CTU Prague", tsps = 2),
				"empty-tl" to draft("empty-tl", territory = "SK", operator = "")
			)
		)
		coEvery { configRepository.getCurrentConfig() } returns config

		val result = Omnisign().test(listOf("config", "tl", "build", "list"))

		result.output shouldContain "my-tl"
		result.output shouldContain "[CZ]"
		result.output shouldContain "CTU Prague"
		result.output shouldContain "TSPs           : 2"
		result.output shouldContain "empty-tl"
		result.output shouldContain "[SK]"
		result.output shouldContain "(not set)"
		result.statusCode shouldBe 0
	}

	test("list writes the drafts as JSON with --json, and nothing else on stdout") {
		val config = AppConfig(
			tlDrafts = mapOf(
				"my-tl" to draft("my-tl", territory = "CZ", operator = "CTU Prague", tsps = 2),
				"empty-tl" to draft("empty-tl", territory = "SK", operator = ""),
			)
		)
		coEvery { configRepository.getCurrentConfig() } returns config

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "list"))

		result.statusCode shouldBe 0
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			putJsonArray("drafts") {
				addJsonObject {
					put("name", "my-tl")
					put("territory", "CZ")
					put("schemeOperatorName", "CTU Prague")
					put("trustServiceProviderCount", 2)
				}
				addJsonObject {
					put("name", "empty-tl")
					put("territory", "SK")
					put("schemeOperatorName", "")
					put("trustServiceProviderCount", 0)
				}
			}
			put("error", null as String?)
		}
	}

	test("list writes an empty JSON list with --json when there is no draft") {
		coEvery { configRepository.getCurrentConfig() } returns AppConfig()

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "list"))

		result.statusCode shouldBe 0
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			putJsonArray("drafts") {}
			put("error", null as String?)
		}
	}

	test("list writes a failure as a JSON error with --json, with an empty list, and exits non-zero") {
		val failing: ManageTrustedListsUseCase = mockk()
		coEvery { failing.listDrafts() } returns ConfigurationError.loadFailed(details = "unreadable").left()
		loadKoinModules(module { single { failing } })

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "list"))

		result.statusCode shouldBe 1
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "drafts", "error")
		json["success"] shouldBe JsonPrimitive(false)
		json["drafts"] shouldBe JsonArray(emptyList())
		json["error"]!!.jsonObject["details"]!!.jsonPrimitive.content shouldBe "unreadable"
	}

	test("list prints draft count in header") {
		val config = AppConfig(
			tlDrafts = mapOf(
				"a" to draft("a"),
				"b" to draft("b")
			)
		)
		coEvery { configRepository.getCurrentConfig() } returns config

		val result = Omnisign().test(listOf("config", "tl", "build", "list"))

		result.output shouldContain "TL builder drafts (2)"
		result.statusCode shouldBe 0
	}
})


