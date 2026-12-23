package cz.pizavo.omnisign.legal

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Specs for the links to OmniSign's source and to its full third-party notices: a released package gets those of its
 * own release, under the tag its release workflow creates, and any other build those of the `main` branch.
 */
class LicenseReferencesTest : FunSpec({

	val repository = "https://github.com/pizavo/omnisign"

	/** The source and the notices [surface] links to when it was released as [version]. */
	fun linksOf(surface: String, version: String?) =
		omniSignSourceUrl(surface, version) to thirdPartyNoticesUrl(surface, version)

	test("a released package links to its source and its notices under the tag of its release") {
		val tags = mapOf(
			"cli" to "cli/v1.24.0",
			"desktop" to "desktop/v1.24.0",
			"server" to "server/v1.24.0",
			"web" to "web/v1.24.0",
		)

		tags.forEach { (surface, tag) ->
			withClue(surface) {
				linksOf(surface, "1.24.0") shouldBe
					("$repository/tree/$tag" to "$repository/blob/$tag/THIRD-PARTY.md")
			}
		}
	}

	test("a pre-release links to its own tag too") {
		linksOf("web", "1.10.0-pre.2") shouldBe
			("$repository/tree/web/v1.10.0-pre.2" to "$repository/blob/web/v1.10.0-pre.2/THIRD-PARTY.md")
	}

	test("a build without a release version links to the main branch, whatever its surface") {
		listOf("cli", "desktop", "server", "web").forEach { surface ->
			withClue(surface) {
				linksOf(surface, null) shouldBe (repository to "$repository/blob/main/THIRD-PARTY.md")
			}
		}
	}
})
