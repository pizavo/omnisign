package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.*
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.savingConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.slot

/**
 * Verifies [ManageTrustedListsUseCase] TL source CRUD, draft CRUD,
 * TSP management, service management, and profile-scoped operations.
 */
class ManageTrustedListsUseCaseTest : FunSpec({

	val configRepository = savingConfigRepository()
	val useCase = ManageTrustedListsUseCase(configRepository)

	val baseConfig = AppConfig()

	fun tl(name: String) = CustomTrustedListConfig(name = name, source = "https://example.com/$name.xml")

	fun draft(name: String, tsps: List<TrustServiceProviderDraft> = emptyList()) =
		CustomTrustedListDraft(name = name, trustServiceProviders = tsps)

	fun tsp(name: String, services: List<TrustServiceDraft> = emptyList()) =
		TrustServiceProviderDraft(name = name, services = services)

	fun service(name: String) = TrustServiceDraft(
		name = name,
		typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
		status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
		certificatePath = "/certs/$name.pem"
	)

	test("addTrustedList stores a global TL source") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.addTrustedList(tl("my-tl")).shouldBeRight()

		saved.captured.global.validation.customTrustedLists.shouldHaveSize(1)
		saved.captured.global.validation.customTrustedLists.first().name shouldBe "my-tl"
	}

	test("addTrustedList replaces existing entry with same name") {
		val existing = baseConfig.copy(
			global = baseConfig.global.copy(
				validation = baseConfig.global.validation.copy(
					customTrustedLists = listOf(tl("my-tl"))
				)
			)
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		val updated = CustomTrustedListConfig(name = "my-tl", source = "https://new-url.com/tl.xml")
		useCase.addTrustedList(updated).shouldBeRight()

		saved.captured.global.validation.customTrustedLists.shouldHaveSize(1)
		saved.captured.global.validation.customTrustedLists.first().source shouldBe "https://new-url.com/tl.xml"
	}

	test("addTrustedList stores a profile-scoped TL source") {
		val config = baseConfig.copy(
			profiles = mapOf("p1" to ProfileConfig(name = "p1"))
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.addTrustedList(tl("profile-tl"), profileName = "p1").shouldBeRight()

		saved.captured.profiles["p1"]?.validation?.customTrustedLists?.shouldHaveSize(1)
	}

	test("addTrustedList gives a profile without validation settings only the list, so it inherits the rest") {
		val config = baseConfig.copy(
			profiles = mapOf("p1" to ProfileConfig(name = "p1"))
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.addTrustedList(tl("profile-tl"), profileName = "p1").shouldBeRight()

		saved.captured.profiles["p1"]?.validation shouldBe ValidationConfig(customTrustedLists = listOf(tl("profile-tl")))
	}

	test("addTrustedList replaces a profile's list of the same name and keeps its others") {
		val validation = ValidationConfig(customTrustedLists = listOf(tl("other"), tl("profile-tl")))
		val config = baseConfig.copy(profiles = mapOf("p1" to ProfileConfig(name = "p1", validation = validation)))
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		val updated = CustomTrustedListConfig(name = "profile-tl", source = "https://new-url.com/tl.xml")
		useCase.addTrustedList(updated, profileName = "p1").shouldBeRight()

		saved.captured.profiles["p1"]?.validation?.customTrustedLists shouldBe listOf(tl("other"), updated)
	}

	test("addTrustedList returns error for unknown profile") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.addTrustedList(tl("tl"), profileName = "ghost")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
			.message shouldContain "ghost"
	}

	test("removeTrustedList removes a global TL source") {
		val existing = baseConfig.copy(
			global = baseConfig.global.copy(
				validation = baseConfig.global.validation.copy(
					customTrustedLists = listOf(tl("a"), tl("b"))
				)
			)
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.removeTrustedList("a").shouldBeRight()

		saved.captured.global.validation.customTrustedLists.shouldHaveSize(1)
		saved.captured.global.validation.customTrustedLists.first().name shouldBe "b"
	}

	test("removeTrustedList returns error for unknown global TL name") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.removeTrustedList("nonexistent")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("removeTrustedList returns error for unknown profile") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.removeTrustedList("tl", profileName = "ghost")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("removeTrustedList returns error for unknown TL name in profile") {
		val config = baseConfig.copy(
			profiles = mapOf("p1" to ProfileConfig(name = "p1"))
		)
		coEvery { configRepository.loadConfig() } returns config.right()

		useCase.removeTrustedList("nonexistent", profileName = "p1")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("removeTrustedList drops a profile's validation section once its last list is removed") {
		val config = baseConfig.copy(
			profiles = mapOf(
				"p1" to ProfileConfig(name = "p1", validation = ValidationConfig(customTrustedLists = listOf(tl("only")))),
			)
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.removeTrustedList("only", profileName = "p1").shouldBeRight()

		saved.captured.profiles.getValue("p1").validation shouldBe null
	}

	test("removeTrustedList keeps a profile's other validation settings after its last list is removed") {
		val config = baseConfig.copy(
			profiles = mapOf(
				"p1" to ProfileConfig(
					name = "p1",
					validation = ValidationConfig(useEuLotl = false, customTrustedLists = listOf(tl("only"))),
				),
			)
		)
		coEvery { configRepository.loadConfig() } returns config.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.removeTrustedList("only", profileName = "p1").shouldBeRight()

		saved.captured.profiles.getValue("p1").validation shouldBe ValidationConfig(useEuLotl = false)
	}

	test("listTrustedLists returns global list") {
		val existing = baseConfig.copy(
			global = baseConfig.global.copy(
				validation = baseConfig.global.validation.copy(
					customTrustedLists = listOf(tl("a"), tl("b"))
				)
			)
		)
		coEvery { configRepository.loadConfig() } returns existing.right()

		val result = useCase.listTrustedLists().shouldBeRight()
		result.shouldHaveSize(2)
	}

	test("listTrustedLists returns empty list when none configured") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.listTrustedLists().shouldBeRight().shouldBeEmpty()
	}

	test("listTrustedLists returns profile-scoped list") {
		val config = baseConfig.copy(
			profiles = mapOf(
				"p1" to ProfileConfig(
					name = "p1",
					validation = ValidationConfig(customTrustedLists = listOf(tl("profile-tl")))
				)
			)
		)
		coEvery { configRepository.loadConfig() } returns config.right()

		useCase.listTrustedLists(profileName = "p1").shouldBeRight().shouldHaveSize(1)
	}

	test("listTrustedLists returns error for unknown profile") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.listTrustedLists(profileName = "ghost")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("createDraft stores a new draft") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.createDraft(draft("d1")).shouldBeRight() shouldBe true

		saved.captured.tlDrafts.shouldContainKey("d1")
	}

	test("createDraft leaves a draft of that name as it is, and says so") {
		val existing = baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("old")))))
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.createDraft(draft("d1", listOf(tsp("new")))).shouldBeRight() shouldBe false

		saved.captured shouldBe existing
	}

	test("keepStatusStarts puts the starts of a compiled draft into the stored one and keeps what changed meanwhile") {
		val start = TrustServiceStatusStart(
			service("s1").typeIdentifier,
			identity = "CN=s1",
			status = service("s1").status,
			since = "2026-01-01T00:00:00Z",
		)
		val compiled = draft(
			"d1",
			listOf(tsp("p1", listOf(service("s1"), service("s2"))), tsp("gone", listOf(service("s")))),
		)
		val dated = compiled.copy(
			trustServiceProviders = compiled.trustServiceProviders.map { provider ->
				provider.copy(services = provider.services.map { it.copy(statusStart = start) })
			},
		)
		val changed = service("s2").copy(certificatePath = "/certs/renewed.pem")
		val stored = draft(
			"d1",
			listOf(tsp("p1", listOf(service("s1"), changed, service("s3"))), tsp("p2", listOf(service("s1")))),
		).copy(territory = "SK")
		coEvery { configRepository.loadConfig() } returns baseConfig.copy(tlDrafts = mapOf("d1" to stored)).right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.keepStatusStarts(dated).shouldBeRight()

		saved.captured.tlDrafts shouldBe mapOf(
			"d1" to stored.copy(
				trustServiceProviders = listOf(
					tsp("p1", listOf(service("s1").copy(statusStart = start), changed, service("s3"))),
					tsp("p2", listOf(service("s1"))),
				),
			),
		)
	}

	test("keepStatusStarts saves nothing for a draft that is gone by then") {
		val repository = savingConfigRepository { coEvery { loadConfig() } returns baseConfig.right() }
		val lists = ManageTrustedListsUseCase(repository)

		lists.keepStatusStarts(draft("gone")).shouldBeLeft() shouldBe lists.getDraft("gone").shouldBeLeft()

		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("getDraft returns existing draft") {
		val existing = baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1")))
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.getDraft("d1").shouldBeRight().name shouldBe "d1"
	}

	test("getDraft returns error for unknown draft") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.getDraft("missing")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("listDrafts returns all drafts") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("a" to draft("a"), "b" to draft("b"))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.listDrafts().shouldBeRight().shouldHaveSize(2)
	}

	test("listDrafts returns empty map when none stored") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.listDrafts().shouldBeRight().shouldBeEmpty()
	}

	test("deleteDraft removes existing draft") {
		val existing = baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1")))
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.deleteDraft("d1").shouldBeRight()
		saved.captured.tlDrafts.shouldBeEmpty()
	}

	test("deleteDraft returns error for unknown draft") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.deleteDraft("ghost")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("upsertTsp adds a TSP to an existing draft") {
		val existing = baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1")))
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsertTsp("d1", tsp("tsp-a")).shouldBeRight()

		saved.captured.tlDrafts["d1"]?.trustServiceProviders?.shouldHaveSize(1)
	}

	test("upsertTsp replaces TSP with same name") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a", listOf(service("s1"))))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsertTsp("d1", tsp("tsp-a")).shouldBeRight()

		saved.captured.tlDrafts["d1"]?.trustServiceProviders?.first()?.services?.shouldBeEmpty()
	}

	test("upsertTsp replaces a TSP in its place among the draft's providers and adds a new one after them") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a"), tsp("tsp-b"), tsp("tsp-c"))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsertTsp("d1", tsp("tsp-b", listOf(service("s1")))).shouldBeRight()
		saved.captured.tlDrafts["d1"]?.trustServiceProviders shouldBe
				listOf(tsp("tsp-a"), tsp("tsp-b", listOf(service("s1"))), tsp("tsp-c"))

		useCase.upsertTsp("d1", tsp("tsp-a", listOf(service("s1")))).shouldBeRight()
		saved.captured.tlDrafts["d1"]?.trustServiceProviders shouldBe
				listOf(tsp("tsp-a", listOf(service("s1"))), tsp("tsp-b"), tsp("tsp-c"))

		useCase.upsertTsp("d1", tsp("tsp-d")).shouldBeRight()
		saved.captured.tlDrafts["d1"]?.trustServiceProviders?.map { it.name } shouldBe
				listOf("tsp-a", "tsp-b", "tsp-c", "tsp-d")
	}

	test("upsertTsp returns error for unknown draft") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()

		useCase.upsertTsp("unknown", tsp("t"))
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("removeTsp removes TSP from draft") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a"), tsp("tsp-b"))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.removeTsp("d1", "tsp-a").shouldBeRight()

		saved.captured.tlDrafts["d1"]?.trustServiceProviders?.shouldHaveSize(1)
		saved.captured.tlDrafts["d1"]?.trustServiceProviders?.first()?.name shouldBe "tsp-b"
	}

	test("removeTsp returns error for unknown TSP name") {
		val existing = baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1")))
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.removeTsp("d1", "nonexistent")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("upsertService adds a service under a TSP") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a"))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsertService("d1", "tsp-a", service("svc-1")).shouldBeRight()

		saved.captured.tlDrafts["d1"]
			?.trustServiceProviders?.first()
			?.services?.shouldHaveSize(1)
	}

	test("upsertService replaces service with same name") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a", listOf(service("svc-1"))))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		val updatedService = TrustServiceDraft(
			name = "svc-1",
			typeIdentifier = "http://other",
			status = "http://status",
			certificatePath = "/new.pem"
		)
		useCase.upsertService("d1", "tsp-a", updatedService).shouldBeRight()

		saved.captured.tlDrafts["d1"]
			?.trustServiceProviders?.first()
			?.services?.first()?.certificatePath shouldBe "/new.pem"
	}

	test("upsertService keeps the start of a service's status when the service is added again with another status") {
		val start = service("svc-1").run {
			TrustServiceStatusStart(typeIdentifier, "sha256-ca", status, "2026-01-10T08:30:15Z")
		}
		val other = service("svc-0").copy(statusStart = start.copy(since = "2025-01-10T08:30:15Z"))
		val stored = listOf(other, service("svc-1").copy(statusStart = start))
		coEvery { configRepository.loadConfig() } returns
			baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a", stored))))).right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		val withdrawn = service("svc-1").copy(status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/withdrawn")

		useCase.upsertService("d1", "tsp-a", withdrawn).shouldBeRight()

		saved.captured.tlDrafts.getValue("d1").trustServiceProviders.single().services shouldBe
			listOf(other, withdrawn.copy(statusStart = start))
	}

	test("upsertService drops the start a service brings along when it replaces none") {
		val start = service("svc-1").run {
			TrustServiceStatusStart(typeIdentifier, "sha256-ca", status, "2026-01-10T08:30:15Z")
		}
		coEvery { configRepository.loadConfig() } returns
			baseConfig.copy(tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a"))))).right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.upsertService("d1", "tsp-a", service("svc-1").copy(statusStart = start)).shouldBeRight()

		saved.captured.tlDrafts.getValue("d1").trustServiceProviders.single().services shouldBe listOf(service("svc-1"))
	}

	test("upsertService returns error for unknown TSP") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1"))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.upsertService("d1", "ghost-tsp", service("s"))
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
			.message shouldContain "ghost-tsp"
	}

	test("removeService removes a service from a TSP") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf(
				"d1" to draft("d1", listOf(tsp("tsp-a", listOf(service("s1"), service("s2")))))
			)
		)
		coEvery { configRepository.loadConfig() } returns existing.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

		useCase.removeService("d1", "tsp-a", "s1").shouldBeRight()

		val services = saved.captured.tlDrafts["d1"]
			?.trustServiceProviders?.first()?.services
		services?.shouldHaveSize(1)
		services?.first()?.name shouldBe "s2"
	}

	test("removeService returns error for unknown service name") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1", listOf(tsp("tsp-a"))))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.removeService("d1", "tsp-a", "ghost-svc")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}

	test("removeService returns error for unknown TSP") {
		val existing = baseConfig.copy(
			tlDrafts = mapOf("d1" to draft("d1"))
		)
		coEvery { configRepository.loadConfig() } returns existing.right()

		useCase.removeService("d1", "ghost-tsp", "svc")
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
	}
	
})

