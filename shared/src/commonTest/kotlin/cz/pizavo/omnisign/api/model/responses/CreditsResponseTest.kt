package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.legal.ThirdPartyComponent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Specs for [creditsResponse]: the document names the package's own components and OmniSign's licence, and links to
 * the source and the notices of the release the package is.
 */
class CreditsResponseTest : FunSpec({

	val components = listOf(
		ThirdPartyComponent(
			name = "Clikt",
			licenseId = "Apache-2.0",
			licenseName = "Apache License, Version 2.0",
			licenseText = "Apache-2.0.txt",
			surfaces = listOf("cli"),
			artifacts = 2,
		),
	)

	test("the credits of a release link to its source and its notices") {
		val credits = creditsResponse("cli", "1.24.0", components)

		credits.components shouldBe components
		credits.license shouldBe "AGPL-3.0-or-later"
		credits.source shouldBe "https://github.com/pizavo/omnisign/tree/cli/v1.24.0"
		credits.notices shouldBe "https://github.com/pizavo/omnisign/blob/cli/v1.24.0/THIRD-PARTY.md"
		credits.poweredBy shouldBe "OmniSign"
	}
})
