package cz.pizavo.omnisign.commands

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.api.model.responses.CreditsResponse
import cz.pizavo.omnisign.cli.BuildConfig
import cz.pizavo.omnisign.legal.ThirdPartyCreditsReader
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.module

/**
 * Behavioral tests for the [Credits] CLI command.
 *
 * The components fed to the mock are the ones really packaged, read once through a live
 * [ThirdPartyCreditsReader], so the rendering is exercised against the data that ships rather
 * than against a hand-written sample that could quietly diverge from it.
 *
 * The version the CLI was released as is a constant of the build, so [BuildConfig] is mocked to be a
 * release, or to be none, whichever build the specs run in.
 */
class CreditsTest : FunSpec({

	val packagedComponents = ThirdPartyCreditsReader().read("cli")
	val creditsReader: ThirdPartyCreditsReader = mockk()
	val json = Json { ignoreUnknownKeys = true }

	extension(
		KoinExtension(
			module { single { creditsReader } },
			mode = KoinLifecycleMode.Test
		)
	)

	beforeTest {
		mockkObject(BuildConfig)
		every { BuildConfig.RELEASE_VERSION } returns null
	}

	afterTest { unmockkObject(BuildConfig) }

	test("lists the packaged components grouped by licence") {
		every { creditsReader.read("cli") } returns packagedComponents

		val result = Omnisign().test(listOf("credits"))

		result.statusCode shouldBe 0
		result.output shouldContain "THIRD-PARTY COMPONENTS"
		result.output shouldContain "EU DSS (Digital Signature Services)"
		result.output shouldContain "GNU Lesser General Public License"
		result.output shouldContain "LGPL-2.1.txt"
		result.output shouldContain "THIRD-PARTY.md"
	}

	test("--json emits the same document the server's credits endpoint returns") {
		every { creditsReader.read("cli") } returns packagedComponents

		val result = Omnisign().test(listOf("--json", "credits"))

		result.statusCode shouldBe 0
		val body = json.decodeFromString<CreditsResponse>(result.output)
		body.components.shouldNotBeEmpty()
		body.components.map { it.name } shouldContain "EU DSS (Digital Signature Services)"
		body.license shouldBe "AGPL-3.0-or-later"
		body.source shouldBe "https://github.com/pizavo/omnisign"
		body.poweredBy shouldBe "OmniSign"
	}

	test("--json writes the licence, source, notices and product keys, though they hold their defaults") {
		every { creditsReader.read("cli") } returns packagedComponents

		val result = Omnisign().test(listOf("--json", "credits"))

		val body = Json.parseToJsonElement(result.stdout).jsonObject
		body.keys shouldBe setOf("components", "license", "source", "notices", "poweredBy")
		body.getValue("license").jsonPrimitive.content shouldBe "AGPL-3.0-or-later"
		body.getValue("poweredBy").jsonPrimitive.content shouldBe "OmniSign"
	}

	/** The source and the notices `credits` links to, as text and with `--json`, in a CLI released as [version]. */
	fun linksOf(version: String?): Pair<List<String>, List<String>> {
		every { creditsReader.read("cli") } returns packagedComponents
		every { BuildConfig.RELEASE_VERSION } returns version

		val text = Omnisign().test(listOf("credits")).stdout.lines().map { it.trim() }
		val document = json.decodeFromString<CreditsResponse>(Omnisign().test(listOf("--json", "credits")).stdout)
		return listOf("Source        : ", "Full notices  : ").map { label ->
			text.single { it.startsWith(label) }.removePrefix(label)
		} to listOf(document.source, document.notices)
	}

	test("a released CLI links to the source and the notices under its own tag") {
		val links = listOf(
			"https://github.com/pizavo/omnisign/tree/cli/v1.24.0",
			"https://github.com/pizavo/omnisign/blob/cli/v1.24.0/THIRD-PARTY.md",
		)

		linksOf("1.24.0") shouldBe (links to links)
	}

	test("a CLI built without a release version links to the main branch") {
		val links = listOf(
			"https://github.com/pizavo/omnisign",
			"https://github.com/pizavo/omnisign/blob/main/THIRD-PARTY.md",
		)

		linksOf(null) shouldBe (links to links)
	}

	test("a package assembled without its credits data fails loudly") {
		every { creditsReader.read("cli") } returns emptyList()

		val result = Omnisign().test(listOf("credits"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No credits data found"
	}
})
