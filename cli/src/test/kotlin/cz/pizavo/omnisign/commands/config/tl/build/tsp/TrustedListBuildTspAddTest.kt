package cz.pizavo.omnisign.commands.config.tl.build.tsp

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.CliktCommandTestResult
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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import org.koin.dsl.module

/**
 * Behavioral tests for the non-interactive `tl build tsp add` command: how it assembles the address options
 * ETSI TS 119612 requires of every provider, and how it completes a provider the draft already has.
 *
 * A draft is routinely built up across several invocations, so supplying no address at all, or only empty values
 * for one, must leave the field genuinely unset rather than storing a hollow one — otherwise the compiler's
 * "which fields are missing" report would describe an address that exists but says nothing. For the same reason,
 * running the command again for a stored provider must keep its services and every field whose option is left out.
 * With `--quiet` the command prints nothing when it succeeds.
 */
class TrustedListBuildTspAddTest : FunSpec({

	val manageTl: ManageTrustedListsUseCase = mockk()

	val storedAddress = TrustedListAddress(
		streetAddress = "Technicka 2",
		locality = "Praha",
		countryName = "CZ",
		stateOrProvince = "Praha",
		postalCode = "16000",
		electronicAddress = "mailto:tl@omnisign.test",
	)

	val storedServices = listOf(
		TrustServiceDraft(
			name = "Root CA",
			typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
			status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
			certificatePath = "/certs/root.pem",
		),
		TrustServiceDraft(
			name = "TSA",
			typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/TSA/QTST",
			status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
			certificatePath = "/certs/tsa.pem",
		),
	)

	val stored = TrustServiceProviderDraft(
		name = "TSP",
		tradeName = "Trading As",
		address = storedAddress,
		infoUrl = "https://tsp.omnisign.test",
		services = storedServices,
	)

	extension(
		KoinExtension(
			module { single { manageTl } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(manageTl) }

	/** Run `tl build tsp add` with [args] against a draft named `draft` that holds [providers]. */
	fun runAdd(providers: List<TrustServiceProviderDraft>, vararg args: String): CliktCommandTestResult {
		coEvery { manageTl.getDraft("draft") } returns
			CustomTrustedListDraft(name = "draft", trustServiceProviders = providers).right()
		return Omnisign().test(listOf("config", "tl", "build", "tsp", "add", "draft", *args))
	}

	/**
	 * Run `tl build tsp add` with [args] against a draft that holds [providers], and return the TSP it would persist.
	 */
	fun addTsp(
		vararg args: String,
		providers: List<TrustServiceProviderDraft> = emptyList(),
	): TrustServiceProviderDraft {
		val tsp = slot<TrustServiceProviderDraft>()
		coEvery { manageTl.upsertTsp("draft", capture(tsp)) } returns Unit.right()

		val result = runAdd(providers, *args)

		result.statusCode shouldBe 0
		return tsp.captured
	}

	test("leaves out its confirmation and the note on the provider's services with --quiet") {
		coEvery { manageTl.upsertTsp("draft", any()) } returns Unit.right()
		coEvery { manageTl.getDraft("draft") } returns CustomTrustedListDraft(name = "draft").right()

		val quiet = Omnisign().test(listOf("--quiet", "config", "tl", "build", "tsp", "add", "draft", "--name", "TSP"))
		val plain = Omnisign().test(listOf("config", "tl", "build", "tsp", "add", "draft", "--name", "TSP"))

		quiet.statusCode shouldBe 0
		quiet.stdout shouldBe ""
		plain.stdout shouldContain "TSP 'TSP' added to draft 'draft'."
		plain.stdout shouldContain "Add services with: config tl build service add draft"
	}

	test("carries the name, trade name and information URL") {
		val tsp = addTsp(
			"--name", "OmniSign Test TSP",
			"--trade-name", "Trading As",
			"--info-url", "https://tsp.omnisign.test",
		)

		tsp.name shouldBe "OmniSign Test TSP"
		tsp.tradeName shouldBe "Trading As"
		tsp.infoUrl shouldBe "https://tsp.omnisign.test"
	}

	test("leaves the address unset when no address option is given") {
		val tsp = addTsp("--name", "TSP")

		tsp.address shouldBe null
	}

	test("assembles the address from the supplied options") {
		val tsp = addTsp(
			"--name", "TSP",
			"--street", "Technicka 2",
			"--locality", "Praha",
			"--country", "CZ",
			"--state", "Praha",
			"--postal-code", "16000",
			"--electronic-address", "mailto:tl@omnisign.test",
		)

		val address = tsp.address.shouldNotBeNull()
		address.streetAddress shouldBe "Technicka 2"
		address.locality shouldBe "Praha"
		address.countryName shouldBe "CZ"
		address.stateOrProvince shouldBe "Praha"
		address.postalCode shouldBe "16000"
		address.electronicAddress shouldBe "mailto:tl@omnisign.test"
	}

	test("keeps a partially supplied address so the compiler can name what is still missing") {
		val tsp = addTsp("--name", "TSP", "--street", "Technicka 2")

		val address = tsp.address.shouldNotBeNull()
		address.streetAddress shouldBe "Technicka 2"
		address.locality shouldBe ""
		address.countryName shouldBe ""
		address.electronicAddress shouldBe ""
	}

	test("leaves the optional address parts unset when they are not given") {
		val tsp = addTsp(
			"--name", "TSP",
			"--street", "Technicka 2",
			"--locality", "Praha",
			"--country", "CZ",
			"--electronic-address", "mailto:tl@omnisign.test",
		)

		val address = tsp.address.shouldNotBeNull()
		address.stateOrProvince shouldBe null
		address.postalCode shouldBe null
	}

	test("completes a stored provider, keeping its services and every field whose option is left out") {
		val tsp = addTsp("--name", "TSP", "--info-url", "https://tsp.omnisign.test/new", providers = listOf(stored))

		tsp shouldBe stored.copy(infoUrl = "https://tsp.omnisign.test/new")
	}

	test("replaces only the address parts that are given") {
		val tsp = addTsp(
			"--name", "TSP",
			"--locality", "Brno",
			"--postal-code", "60200",
			providers = listOf(stored),
		)

		tsp shouldBe stored.copy(address = storedAddress.copy(locality = "Brno", postalCode = "60200"))
	}

	test("replaces the trade name and adds an address to a stored provider that has none") {
		val tsp = addTsp(
			"--name", "TSP",
			"--trade-name", "New Brand",
			"--street", "Technicka 2",
			providers = listOf(stored.copy(address = null)),
		)

		tsp shouldBe stored.copy(
			tradeName = "New Brand",
			address = TrustedListAddress(
				streetAddress = "Technicka 2",
				locality = "",
				countryName = "",
				electronicAddress = "",
			),
		)
	}

	test("clears the optional fields given an empty value and keeps the rest") {
		val tsp = addTsp(
			"--name", "TSP",
			"--trade-name", "",
			"--state", "",
			"--postal-code", "",
			providers = listOf(stored),
		)

		tsp shouldBe stored.copy(
			tradeName = null,
			address = storedAddress.copy(stateOrProvince = null, postalCode = null),
		)
	}

	test("adds no address when the only address options given are empty, since there is nothing to clear") {
		addTsp("--name", "TSP", "--state", "", "--postal-code", "").address shouldBe null

		val tsp = addTsp("--name", "TSP", "--state", "", providers = listOf(stored.copy(address = null)))

		tsp shouldBe stored.copy(address = null)
	}

	test("drops a stored address once the options given empty every part of it, rather than keep a hollow one") {
		val streetOnly = TrustedListAddress(
			streetAddress = "Technicka 2",
			locality = "",
			countryName = "",
			electronicAddress = "",
		)

		val tsp = addTsp("--name", "TSP", "--street", "", providers = listOf(stored.copy(address = streetOnly)))

		tsp.address shouldBe null

		val emptied = addTsp(
			"--name", "TSP",
			"--street", "",
			"--locality", "",
			"--country", "",
			"--state", "",
			"--postal-code", "",
			"--electronic-address", "",
			providers = listOf(stored),
		)

		emptied shouldBe stored.copy(address = null)
	}

	test("says in its help that it also updates a provider the draft already has") {
		val result = Omnisign().test(listOf("config", "tl", "build", "tsp", "add", "--help"))

		result.stdout.replace(Regex("\\s+"), " ") shouldContain
			"or update the one of that name; options left out keep their values"
	}

	test("says whether the provider was added or updated, and how many services an updated one keeps") {
		coEvery { manageTl.upsertTsp(any(), any()) } returns Unit.right()

		val added = runAdd(emptyList(), "--name", "TSP")
		added.statusCode shouldBe 0
		added.stdout shouldContain "TSP 'TSP' added to draft 'draft'."
		added.stdout shouldContain "Add services with"

		val updated = runAdd(listOf(stored), "--name", "TSP")
		updated.statusCode shouldBe 0
		updated.stdout shouldContain "TSP 'TSP' updated in draft 'draft'."
		updated.stdout shouldContain "Its 2 services are kept."
		updated.stdout shouldNotContain "Add services with"

		val one = runAdd(listOf(stored.copy(services = storedServices.take(1))), "--name", "TSP")
		one.stdout shouldContain "Its service is kept."
	}

	test("reports a missing draft on stderr and stores nothing") {
		coEvery { manageTl.getDraft("draft") } returns ConfigurationError.draftNotFound("draft").left()

		val result = Omnisign().test(listOf("config", "tl", "build", "tsp", "add", "draft", "--name", "TSP"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TL draft named 'draft' found"
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
	}

	test("reports a failure on stderr and exits non-zero") {
		coEvery { manageTl.upsertTsp(any(), any()) } returns
			ConfigurationError.loadFailed(details = "no draft 'draft'").left()

		val result = runAdd(emptyList(), "--name", "TSP")

		result.statusCode shouldBe 1
		result.stderr shouldContain "Details: no draft 'draft'"
	}
})
