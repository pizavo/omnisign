package cz.pizavo.omnisign.commands.config.tl.build

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module

/**
 * Behavioral tests for `tl build show`, the only place a user can see how far a draft still is from
 * compiling.
 *
 * A draft is normally inspected mid-authoring, so the interesting cases are the incomplete ones: an
 * absent address has to read as a missing requirement rather than as a blank line, or the user is
 * left to discover it from the compiler. So do the mandatory parts a partly filled address lacks,
 * and the service a provider without one needs. With `--json` the draft is a JSON object, which
 * names the parts an address lacks by their keys, and stdout holds nothing else.
 */
class TrustedListBuildShowTest : FunSpec({

	val manageTl: ManageTrustedListsUseCase = mockk()

	extension(
		KoinExtension(
			module { single { manageTl } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(manageTl) }

	/** Run `tl build show` against [draft] and return stdout. */
	suspend fun show(draft: CustomTrustedListDraft): String {
		coEvery { manageTl.getDraft(draft.name) } returns draft.right()
		return Omnisign().test(listOf("config", "tl", "build", "show", draft.name)).stdout
	}

	test("reports the scheme fields a complete draft carries") {
		val output = show(
			CustomTrustedListDraft(
				name = "internal",
				territory = "CZ",
				schemeOperatorName = "OmniSign Test Operator",
				schemeName = "Internal trust anchors",
				schemeInformationUri = "https://omnisign.test/tl",
				schemeOperatorAddress = TrustedListAddress(
					streetAddress = "Technicka 2",
					locality = "Praha",
					countryName = "CZ",
					stateOrProvince = "Hlavni mesto Praha",
					postalCode = "16000",
					electronicAddress = "mailto:tl@omnisign.test",
				),
			),
		)

		output shouldContain "Scheme name    : Internal trust anchors"
		output shouldContain "Scheme info URI: https://omnisign.test/tl"
		output shouldContain "Technicka 2"
		output shouldContain "16000"
		output shouldContain "mailto:tl@omnisign.test"
		output shouldContain "History period : 65535 day(s)"
		output shouldContain "StatusDetn/appropriate"
		output.lines() shouldContain
			"Operator addr. : Technicka 2, 16000, Praha, Hlavni mesto Praha, CZ, mailto:tl@omnisign.test"
		output shouldNotContain "missing"
	}

	test("spells out that a missing operator address blocks compilation") {
		val output = show(CustomTrustedListDraft(name = "bare"))

		output shouldContain "Operator addr. : (not set — required to compile)"
		output shouldContain "Scheme name    : (not set)"
		output shouldContain "Scheme info URI: (not set)"
	}

	test("spells out a missing provider address too") {
		val output = show(
			CustomTrustedListDraft(
				name = "partial",
				trustServiceProviders = listOf(
					TrustServiceProviderDraft(
						name = "Silent TSP",
						services = listOf(
							TrustServiceDraft(
								name = "CA",
								typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
								status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
								certificatePath = "/certs/ca.der",
							),
						),
					),
				),
			),
		)

		output shouldContain "● Silent TSP"
		output shouldContain "Address  : (not set — required to compile)"
		output shouldContain "Info URL : (not set)"
	}

	test("names the mandatory parts a partially filled address lacks after the parts it has") {
		val output = show(
			CustomTrustedListDraft(
				name = "partial",
				schemeOperatorAddress = TrustedListAddress(
					streetAddress = "",
					locality = "Praha",
					countryName = "",
					stateOrProvince = " ",
					postalCode = "16000",
					electronicAddress = "",
				),
			),
		)

		output.lines() shouldContain "Operator addr. : 16000, Praha (missing: street address, country, " +
			"electronic address — required to compile)"
	}

	test("names every mandatory part of an address left blank") {
		val output = show(
			CustomTrustedListDraft(
				name = "blank",
				schemeOperatorAddress = TrustedListAddress(
					streetAddress = " ",
					locality = "",
					countryName = "",
					electronicAddress = "",
				),
			),
		)

		output.lines() shouldContain "Operator addr. : (missing: street address, locality, country, electronic " +
			"address — required to compile)"
	}

	test("names only the street address when it is the one part missing") {
		val output = show(
			CustomTrustedListDraft(
				name = "streetless",
				schemeOperatorAddress = TrustedListAddress(
					streetAddress = "",
					locality = "Praha",
					countryName = "CZ",
					electronicAddress = "mailto:tl@omnisign.test",
				),
			),
		)

		output.lines() shouldContain
			"Operator addr. : Praha, CZ, mailto:tl@omnisign.test (missing: street address — required to compile)"
	}

	test("says that a provider without services needs one to compile") {
		val output = show(
			CustomTrustedListDraft(
				name = "serviceless",
				trustServiceProviders = listOf(TrustServiceProviderDraft(name = "Empty TSP")),
			),
		)

		output shouldContain "● Empty TSP"
		output.lines() shouldContain "    Services : (none — at least one required to compile)"
	}

	test("names a draft that does not exist and exits non-zero") {
		coEvery { manageTl.getDraft("ghost") } returns ConfigurationError.draftNotFound("ghost").left()

		val result = Omnisign().test(listOf("config", "tl", "build", "show", "ghost"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TL draft named 'ghost' found"
	}

	test("writes the draft as JSON with --json, naming the address parts it lacks by their keys") {
		val draft = CustomTrustedListDraft(
			name = "internal",
			territory = "CZ",
			schemeOperatorName = "OmniSign Test Operator",
			schemeOperatorAddress = TrustedListAddress(
				streetAddress = "",
				locality = "Praha",
				countryName = "CZ",
				postalCode = "16000",
				electronicAddress = "",
			),
			trustServiceProviders = listOf(
				TrustServiceProviderDraft(
					name = "OmniSign Test TSP",
					services = listOf(
						TrustServiceDraft(
							name = "Timestamping",
							typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/TSA/QTST",
							status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
							certificatePath = "/certs/tsa.pem",
						),
					),
				),
			),
		)
		coEvery { manageTl.getDraft("internal") } returns draft.right()

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "show", "internal"))

		result.statusCode shouldBe 0
		Json.parseToJsonElement(result.stdout) shouldBe buildJsonObject {
			put("success", true)
			putJsonObject("draft") {
				put("name", "internal")
				put("territory", "CZ")
				put("schemeName", "")
				put("schemeInformationUri", "")
				put("schemeOperatorName", "OmniSign Test Operator")
				putJsonObject("schemeOperatorAddress") {
					put("streetAddress", "")
					put("postalCode", "16000")
					put("locality", "Praha")
					put("stateOrProvince", null as String?)
					put("countryName", "CZ")
					put("electronicAddress", "")
					putJsonArray("missingFields") {
						add("streetAddress")
						add("electronicAddress")
					}
				}
				put("statusDeterminationApproach", "http://uri.etsi.org/TrstSvc/TrustedList/StatusDetn/appropriate")
				put("historicalInformationPeriod", 65535)
				putJsonArray("trustServiceProviders") {
					addJsonObject {
						put("name", "OmniSign Test TSP")
						put("tradeName", null as String?)
						put("infoUrl", "")
						put("address", null as String?)
						putJsonArray("services") {
							addJsonObject {
								put("name", "Timestamping")
								put("typeIdentifier", "http://uri.etsi.org/TrstSvc/Svctype/TSA/QTST")
								put("status", "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted")
								put("certificatePath", "/certs/tsa.pem")
							}
						}
					}
				}
			}
			put("error", null as String?)
		}
	}

	test("writes a draft with nothing filled in as JSON with --json, its lists empty") {
		coEvery { manageTl.getDraft("blank") } returns CustomTrustedListDraft(name = "blank").right()

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "show", "blank"))

		result.statusCode shouldBe 0
		val draft = Json.parseToJsonElement(result.stdout).jsonObject["draft"]!!.jsonObject
		draft["schemeOperatorAddress"] shouldBe JsonNull
		draft["trustServiceProviders"] shouldBe JsonArray(emptyList())
	}

	test("writes a draft that does not exist as a JSON error with --json and exits non-zero") {
		coEvery { manageTl.getDraft("ghost") } returns ConfigurationError.draftNotFound("ghost").left()

		val result = Omnisign().test(listOf("--json", "config", "tl", "build", "show", "ghost"))

		result.statusCode shouldBe 1
		val json = Json.parseToJsonElement(result.stdout).jsonObject
		json.keys shouldBe setOf("success", "draft", "error")
		json["success"] shouldBe JsonPrimitive(false)
		json["draft"] shouldBe JsonNull
		json["error"]!!.jsonObject["message"]!!.jsonPrimitive.content shouldContain "No TL draft named 'ghost' found"
	}
})
