package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.data.serializer.JsonConfigSerializer
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceStatusStart
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk

/**
 * Verifies that every use case that changes the configuration builds the change on a configuration that was really
 * read: when the first read fails and a save would work, it returns the read's error and saves nothing, rather than
 * save the defaults with its change in them over the profiles, renewal jobs and settings the file holds. Each change
 * is then made again, when the configuration can be read, and leaves in place what it does not concern.
 *
 * Every use case that lists or exports a part of the configuration returns the read's error then as well, rather
 * than show or export the defaults, which an import of the export would put in the configuration's place.
 */
class ChangeOfUnreadableConfigTest : FunSpec({

	val list = CustomTrustedListConfig(name = "list", source = "https://example.com/tl.xml")
	val lists = ValidationConfig(customTrustedLists = listOf(list))
	val service = TrustServiceDraft("service", "https://type.example.com", "https://status.example.com", "/ca.pem")
	val provider = TrustServiceProviderDraft(name = "provider", services = listOf(service))
	val stored = AppConfig(
		global = GlobalConfig(
			validation = lists,
			pkcs11ProbeTimeoutSeconds = 77,
			customPkcs11Libraries = listOf(CustomPkcs11Library("library", "/usr/lib/library.so")),
		),
		profiles = mapOf(
			"work" to ProfileConfig(name = "work", validation = lists),
			"home" to ProfileConfig(name = "home", hashAlgorithm = HashAlgorithm.SHA384),
		),
		tlDrafts = mapOf("draft" to CustomTrustedListDraft(name = "draft", trustServiceProviders = listOf(provider))),
		renewalJobs = mapOf("job" to RenewalJob(name = "job", globs = listOf("/archive/*.pdf"))),
	)

	val dated = listOf(
		provider.copy(
			services = listOf(
				service.copy(
					statusStart = TrustServiceStatusStart(
						service.typeIdentifier, identity = "CN=service", service.status, since = "2026-01-01T00:00:00Z",
					),
				),
			),
		),
	)

	val changes = mapOf<String, suspend (ConfigRepository) -> OperationResult<Unit>>(
		"a global setting" to { SetGlobalConfigUseCase(it)() { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) } },
		"a trusted list added" to { ManageTrustedListsUseCase(it).addTrustedList(list.copy(name = "new")) },
		"a profile's trusted list added" to {
			ManageTrustedListsUseCase(it).addTrustedList(list.copy(name = "new"), profileName = "work")
		},
		"a trusted list removed" to { ManageTrustedListsUseCase(it).removeTrustedList("list") },
		"a profile's trusted list removed" to { ManageTrustedListsUseCase(it).removeTrustedList("list", "work") },
		"a draft saved" to { ManageTrustedListsUseCase(it).createDraft(CustomTrustedListDraft(name = "new")).map { } },
		"when a draft's service got its status" to {
			ManageTrustedListsUseCase(it)
				.keepStatusStarts(CustomTrustedListDraft("draft", trustServiceProviders = dated))
		},
		"a draft deleted" to { ManageTrustedListsUseCase(it).deleteDraft("draft") },
		"a draft's provider added" to {
			ManageTrustedListsUseCase(it).upsertTsp("draft", TrustServiceProviderDraft(name = "new"))
		},
		"a draft's provider removed" to { ManageTrustedListsUseCase(it).removeTsp("draft", "provider") },
		"a draft's service added" to {
			ManageTrustedListsUseCase(it).upsertService("draft", "provider", service.copy(name = "new"))
		},
		"a draft's service removed" to { ManageTrustedListsUseCase(it).removeService("draft", "provider", "service") },
		"a renewal job saved" to {
			ManageRenewalJobsUseCase(it).upsert(RenewalJob(name = "new", globs = listOf("/new/*.pdf")))
		},
		"a renewal job removed" to { ManageRenewalJobsUseCase(it).remove("job") },
		"a PKCS#11 library added" to {
			ManagePkcs11LibrariesUseCase(it).addLibrary(CustomPkcs11Library("new", "/usr/lib/new.so"))
		},
		"a PKCS#11 library removed" to { ManagePkcs11LibrariesUseCase(it).removeLibrary("library") },
		"a profile edited" to {
			ManageProfileUseCase(it, mockk()).edit("work") { profile -> profile.copy(description = "Office") }
		},
		"the active profile" to { ManageProfileUseCase(it, mockk()).setActive("work") },
		"the global settings imported" to {
			ExportImportConfigUseCase(it, ConfigSerializerRegistry(listOf(JsonConfigSerializer())), mockk())
				.importGlobal("""{"defaultHashAlgorithm": "SHA512"}""", ConfigFormat.JSON)
		},
	)

	/** The use case that exports the configuration [repository] holds. */
	fun exporting(repository: ConfigRepository) =
		ExportImportConfigUseCase(repository, ConfigSerializerRegistry(listOf(JsonConfigSerializer())), mockk())

	val reads = mapOf<String, suspend (ConfigRepository) -> OperationResult<Any>>(
		"the trusted lists" to { ManageTrustedListsUseCase(it).listTrustedLists() },
		"a profile's trusted lists" to { ManageTrustedListsUseCase(it).listTrustedLists("work") },
		"the drafts" to { ManageTrustedListsUseCase(it).listDrafts() },
		"the renewal jobs" to { ManageRenewalJobsUseCase(it).list() },
		"a renewal job" to { ManageRenewalJobsUseCase(it).get("job") },
		"the PKCS#11 libraries" to { ManagePkcs11LibrariesUseCase(it).listLibraries() },
		"the profiles" to { ManageProfileUseCase(it, mockk()).list() },
		"an export of everything" to { exporting(it).exportApp(ConfigFormat.JSON) },
		"an export of the global settings" to { exporting(it).exportGlobal(ConfigFormat.JSON) },
		"an export of a profile" to { exporting(it).exportProfile("work", ConfigFormat.JSON) },
	)

	for ((what, read) in reads) {
		test("$what: the read fails while the configuration cannot be read, and works once it can be") {
			val repository = MomentarilyUnreadableConfigRepository(stored)

			read(repository).shouldBeLeft() shouldBe repository.unreadable
			read(repository).shouldBeRight()
		}
	}

	for ((what, change) in changes) {
		test("$what: the change is not saved while the configuration cannot be read, and is once it can be") {
			val repository = MomentarilyUnreadableConfigRepository(stored)

			change(repository).shouldBeLeft() shouldBe repository.unreadable
			repository.stored shouldBe stored

			change(repository).shouldBeRight()
			repository.stored shouldNotBe stored
			repository.stored.profiles["home"] shouldBe stored.profiles["home"]
		}
	}
})
