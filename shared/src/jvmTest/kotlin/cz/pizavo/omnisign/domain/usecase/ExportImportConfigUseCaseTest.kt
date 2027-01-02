package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.data.serializer.JsonConfigSerializer
import cz.pizavo.omnisign.data.serializer.XmlConfigSerializer
import cz.pizavo.omnisign.data.serializer.YamlConfigSerializer
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.holding
import cz.pizavo.omnisign.domain.repository.savingConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Instant

/**
 * Verifies [ExportImportConfigUseCase] delegation to [ConfigSerializerRegistry],
 * merge logic, and error propagation, and that an import is refused, with nothing saved, when a
 * default or override it carries is among the algorithms the same layer disables, or when it holds an
 * expiration date override that is not in the form `YYYY-MM-DD`. A policy update date is left out of every
 * import, whatever it holds and whichever format it comes in. An import that adds a
 * profile drops every trust scope no profile owns before it saves, one that drops a profile drops its
 * scope once it has saved, returning the error when it cannot, and one that keeps the stored profiles
 * leaves the trust store alone. An
 * import that cannot read the stored configuration drops no scope. A profile stored under a key other
 * than its name keeps both scopes, whether a whole configuration or another profile is imported, and one
 * that an import renames does not inherit a leftover scope of its new name. A profile import refuses a
 * new profile named `none` in any case, the word that stands for no profile, and replaces a stored one.
 *
 * The certificates an imported configuration carries inline, among them those of an export made before
 * the trust store, end up in the trust store, in the global scope or the scope of their profile's name,
 * and the configuration is saved without them, keeping the references with only a path or with nothing.
 * One that cannot be read, or that is not the certificate its reference pins, fails the import before
 * anything changes, and one the store does not take leaves the configuration unsaved.
 *
 * An import saves a timestamp server that names its password by the username alone, as earlier versions did, only
 * where the stored configuration names that key with the same URL and username already, in its global settings or a
 * profile: otherwise the key names the server too then, or none is left where no such key can be made. A key that names
 * a server is saved as it is, and no key fails an import. A stored configuration that cannot be read fails it.
 */
class ExportImportConfigUseCaseTest : FunSpec({
	
	val configRepository = savingConfigRepository()
	val jsonSerializer = JsonConfigSerializer()
	val registry = ConfigSerializerRegistry(listOf(jsonSerializer))
	val trustStore: TrustStore = mockk {
		every { readOnly } returns false
		coEvery { scopes() } returns emptySet<TrustScope>().right()
	}
	val useCase = ExportImportConfigUseCase(configRepository, registry, trustStore)
	
	val baseGlobal = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA256)
	val baseProfile = ProfileConfig(name = "p1", hashAlgorithm = HashAlgorithm.SHA512)
	val baseConfig = AppConfig(
		global = baseGlobal,
		profiles = mapOf("p1" to baseProfile),
		activeProfile = "p1"
	)
	
	test("exportGlobal returns serialized global config") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.exportGlobal(ConfigFormat.JSON).shouldBeRight() shouldContain "SHA256"
	}
	
	test("exportApp returns serialized full config") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.exportApp(ConfigFormat.JSON).shouldBeRight() shouldContain "p1"
	}
	
	test("importGlobal updates only the global section") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val savedSlot = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(savedSlot)) } returns Unit.right()
		
		val newGlobal = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512)
		val serialized = jsonSerializer.serializeGlobal(newGlobal).shouldBeRight()
		
		useCase.importGlobal(serialized, ConfigFormat.JSON).shouldBeRight()
		savedSlot.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		savedSlot.captured.activeProfile shouldBe "p1"
		savedSlot.captured.profiles.shouldHaveSize(1)
	}
	
	test("importApp replaces the entire config") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val savedSlot = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(savedSlot)) } returns Unit.right()
		
		val newConfig = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))
		val serialized = jsonSerializer.serializeApp(newConfig).shouldBeRight()
		
		useCase.importApp(serialized, ConfigFormat.JSON).shouldBeRight()
		savedSlot.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
		savedSlot.captured.profiles.shouldBeEmpty()
	}
	
	test("exportProfile returns serialized profile") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.exportProfile("p1", ConfigFormat.JSON).shouldBeRight() shouldContain "p1"
	}
	
	test("exportProfile returns error for unknown profile") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		useCase.exportProfile("nonexistent", ConfigFormat.JSON)
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError>()
			.message shouldContain "nonexistent"
	}
	
	test("importProfile upserts profile using name from file") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val savedSlot = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(savedSlot)) } returns Unit.right()
		
		val newProfile = ProfileConfig(name = "imported", hashAlgorithm = HashAlgorithm.SHA384)
		val serialized = jsonSerializer.serializeProfile(newProfile).shouldBeRight()
		
		useCase.importProfile(serialized, ConfigFormat.JSON).shouldBeRight() shouldBe "imported"
		savedSlot.captured.profiles.shouldContainKey("imported")
		savedSlot.captured.profiles.shouldHaveSize(2)
	}
	
	test("importProfile respects overrideName") {
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		val savedSlot = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(savedSlot)) } returns Unit.right()
		
		val newProfile = ProfileConfig(name = "imported", hashAlgorithm = HashAlgorithm.SHA384)
		val serialized = jsonSerializer.serializeProfile(newProfile).shouldBeRight()
		
		useCase.importProfile(serialized, ConfigFormat.JSON, overrideName = "renamed")
			.shouldBeRight() shouldBe "renamed"
		savedSlot.captured.profiles.shouldContainKey("renamed")
	}
	
	mapOf(
		"the key of an earlier version" to
			(TimestampServerConfig("https://tsa.example.com/tsr", "u", "u") to "u@https://tsa.example.com/tsr"),
		"an earlier version's key of another user, which nothing stored here names" to
			(TimestampServerConfig("https://a.example/tsr", "u", "v@corp.example") to "u@https://a.example/tsr"),
		"a key that names the server" to
			(TimestampServerConfig("https://a.example/tsr", "u", "v@https://a.example") to "v@https://a.example"),
		"a key that names another server" to
			(TimestampServerConfig("https://a.example/tsr", "u", "u@https://b.example") to "u@https://b.example"),
		"a key without a username" to (TimestampServerConfig("https://tsa.example.com/tsr", null, "u") to null),
		"a key with a blank username" to (TimestampServerConfig("https://tsa.example.com/tsr", " ", "u") to null),
		"a key that a URL without a scheme makes again" to
			(TimestampServerConfig("corp.example", "u", "u@corp.example") to null),
		"no key" to (TimestampServerConfig("https://tsa.example.com/tsr", "u") to null),
	).forEach { (what, case) ->
		val (server, expectedKey) = case

		test("every import, given $what, saves no key that is the username alone") {
			coEvery { configRepository.getCurrentConfig() } returns baseConfig
			coEvery { configRepository.loadConfig() } returns baseConfig.right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
			val expected = server.copy(credentialKey = expectedKey)
			val global = GlobalConfig(timestampServer = server)
			val profile = ProfileConfig(name = "p1", timestampServer = server)
			val app = AppConfig(global = global, profiles = mapOf("p1" to profile))

			val globalText = jsonSerializer.serializeGlobal(global).shouldBeRight()
			useCase.importGlobal(globalText, ConfigFormat.JSON).shouldBeRight()
			saved.captured.global.timestampServer shouldBe expected

			val profileText = jsonSerializer.serializeProfile(profile).shouldBeRight()
			useCase.importProfile(profileText, ConfigFormat.JSON).shouldBeRight()
			saved.captured.profiles.getValue("p1").timestampServer shouldBe expected

			useCase.importApp(jsonSerializer.serializeApp(app).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()
			saved.captured.global.timestampServer shouldBe expected
			saved.captured.profiles.getValue("p1").timestampServer shouldBe expected
		}
	}

	/**
	 * Import [server] over [stored] in each way there is, as the global settings, as a profile and as both in a
	 * whole configuration, and return the credential key it is saved with in each place.
	 */
	suspend fun keysSavedOver(stored: AppConfig, server: TimestampServerConfig): List<String?> {
		coEvery { configRepository.getCurrentConfig() } returns stored
		coEvery { configRepository.loadConfig() } returns stored.right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		val global = GlobalConfig(timestampServer = server)
		val profile = ProfileConfig(name = "new", timestampServer = server)
		val app = AppConfig(global, mapOf("new" to profile))
		val inGlobal = { saved.captured.global.timestampServer?.credentialKey }
		val inProfile = { saved.captured.profiles.getValue("new").timestampServer?.credentialKey }

		useCase.importGlobal(jsonSerializer.serializeGlobal(global).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()
		val globalKey = inGlobal()
		useCase.importProfile(jsonSerializer.serializeProfile(profile).shouldBeRight(), ConfigFormat.JSON)
			.shouldBeRight()
		val profileKey = inProfile()
		useCase.importApp(jsonSerializer.serializeApp(app).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()
		return listOf(globalKey, profileKey, inGlobal(), inProfile())
	}

	/** A configuration whose global settings name [server], and one in which only a profile does. */
	fun configurationsNaming(server: TimestampServerConfig): List<AppConfig> = listOf(
		AppConfig(global = GlobalConfig(timestampServer = server)),
		AppConfig(
			global = GlobalConfig(timestampServer = TimestampServerConfig("https://first.example.com", "w", "w")),
			profiles = mapOf(
				"none" to ProfileConfig(name = "none"),
				"p2" to ProfileConfig(name = "p2", timestampServer = server),
			),
		),
	)

	test("every import keeps a key that is the username alone where the stored URL, username and key are the same") {
		for (username in listOf("u", "renamed", null)) {
			val stored = TimestampServerConfig("https://tsa.example.com/tsr", username, "u")

			for (current in configurationsNaming(stored)) withClue("$current") {
				keysSavedOver(current, stored.copy(timeout = 5000)) shouldBe List(4) { "u" }
			}
		}
	}

	test("every import replaces a key that is the username alone where the stored URL, username or key is another") {
		val url = "https://tsa.example.com/tsr"
		val others = mapOf(
			"another host" to TimestampServerConfig("https://other.example.com/tsr", "u", "u"),
			"another scheme" to TimestampServerConfig("http://tsa.example.com/tsr", "u", "u"),
			"another port" to TimestampServerConfig("https://tsa.example.com:8443/tsr", "u", "u"),
			"another path" to TimestampServerConfig("https://tsa.example.com/other", "u", "u"),
			"the host in another case" to TimestampServerConfig("https://TSA.example.com/tsr", "u", "u"),
			"the default port written out" to TimestampServerConfig("https://tsa.example.com:443/tsr", "u", "u"),
			"another username" to TimestampServerConfig(url, "renamed", "u"),
			"the username in another case" to TimestampServerConfig(url, "U", "u"),
			"no username" to TimestampServerConfig(url, null, "u"),
			"another key" to TimestampServerConfig(url, "u", "v"),
			"the key in another case" to TimestampServerConfig(url, "u", "U"),
			"the new key" to TimestampServerConfig(url, "u", "u@$url"),
			"no key" to TimestampServerConfig(url, "u"),
		)

		for ((what, stored) in others) for (current in configurationsNaming(stored)) withClue("$what: $current") {
			keysSavedOver(current, TimestampServerConfig(url, "u", "u")) shouldBe List(4) { "u@$url" }
		}
	}

	test("importApp keeps a key that is the username alone only for the server the stored configuration names it for") {
		val own = TimestampServerConfig("https://tsa.example.com/tsr", "u", "u")
		val other = TimestampServerConfig("https://other.example.com/tsr", "u", "u")
		coEvery { configRepository.loadConfig() } returns AppConfig(GlobalConfig(timestampServer = own)).right()
		val saved = slot<AppConfig>()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		val imported = AppConfig(
			global = GlobalConfig(timestampServer = other),
			profiles = mapOf(
				"other" to ProfileConfig(name = "other", timestampServer = other),
				"own" to ProfileConfig(name = "own", timestampServer = own),
			),
		)

		useCase.importApp(jsonSerializer.serializeApp(imported).shouldBeRight(), ConfigFormat.JSON).shouldBeRight()

		saved.captured.global.timestampServer?.credentialKey shouldBe "u@https://other.example.com/tsr"
		saved.captured.profiles.mapValues { it.value.timestampServer?.credentialKey } shouldBe
			mapOf("other" to "u@https://other.example.com/tsr", "own" to "u")
	}

	test("no import saves a key that is the username alone when the configuration file cannot be read") {
		val server = TimestampServerConfig("https://tsa.example.com/tsr", "u", "u")
		val global = GlobalConfig(timestampServer = server)
		val profile = ProfileConfig(name = "p", timestampServer = server)
		val app = AppConfig(global, mapOf("p" to profile))
		val file = tempdir().toPath().resolve("config.json")
		val readBefore = FileConfigRepository(file)
		readBefore.changeConfig { app.right() }.shouldBeRight()
		file.writeText("{ not JSON")

		for (repository in listOf(FileConfigRepository(file), readBefore)) {
			val imports = ExportImportConfigUseCase(repository, registry, trustStore)
			val globalText = jsonSerializer.serializeGlobal(global).shouldBeRight()
			val profileText = jsonSerializer.serializeProfile(profile).shouldBeRight()

			imports.importGlobal(globalText, ConfigFormat.JSON).shouldBeLeft()
			imports.importProfile(profileText, ConfigFormat.JSON).shouldBeLeft()
			imports.importApp(jsonSerializer.serializeApp(app).shouldBeRight(), ConfigFormat.JSON).shouldBeLeft()

			file.readText() shouldBe "{ not JSON"
		}
	}

	test("returns error when no serializer registered for format") {
		val emptyRegistry = ConfigSerializerRegistry(emptyList())
		val emptyUseCase = ExportImportConfigUseCase(configRepository, emptyRegistry, trustStore)
		coEvery { configRepository.loadConfig() } returns baseConfig.right()
		
		emptyUseCase.exportGlobal(ConfigFormat.YAML)
			.shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError>()
			.message shouldContain "YAML"
	}

	test("importGlobal refuses a global section whose default hash algorithm it disables, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384, disabledHashAlgorithms = setOf(HashAlgorithm.SHA384))
		val serialized = jsonSerializer.serializeGlobal(global).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore).importGlobal(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_HASH, "SHA384")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importApp refuses a configuration whose global default encryption algorithm it disables, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val config = AppConfig(
			global = GlobalConfig(
				defaultEncryptionAlgorithm = EncryptionAlgorithm.ECDSA,
				disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.ECDSA),
			),
		)
		val serialized = jsonSerializer.serializeApp(config).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore).importApp(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_CANNOT_DISABLE_DEFAULT_ENCRYPTION, "ECDSA")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importApp refuses a configuration with a profile that disables its own hash override, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val config = AppConfig(
			profiles = mapOf(
				"fine" to ProfileConfig(name = "fine", hashAlgorithm = HashAlgorithm.SHA384),
				"broken" to ProfileConfig(
					name = "broken",
					hashAlgorithm = HashAlgorithm.SHA512,
					disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
				),
			),
		)
		val serialized = jsonSerializer.serializeApp(config).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore).importApp(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "broken", "SHA512")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importProfile refuses a profile that disables its own hash override, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val profile = ProfileConfig(
			name = "imported",
			hashAlgorithm = HashAlgorithm.SHA512,
			disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
		)
		val serialized = jsonSerializer.serializeProfile(profile).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore).importProfile(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_HASH, "imported", "SHA512")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importProfile refuses a profile that disables its own encryption override, naming it as it would be saved") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val profile = ProfileConfig(
			name = "imported",
			encryptionAlgorithm = EncryptionAlgorithm.RSA,
			disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.RSA),
		)
		val serialized = jsonSerializer.serializeProfile(profile).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore)
			.importProfile(serialized, ConfigFormat.JSON, overrideName = "renamed").shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_PROFILE_DISABLES_OWN_ENCRYPTION, "renamed", "RSA")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	/** A use case over [repository] that reads every format the product does. */
	fun importing(repository: ConfigRepository) = ExportImportConfigUseCase(
		repository,
		ConfigSerializerRegistry(listOf(jsonSerializer, YamlConfigSerializer(), XmlConfigSerializer())),
		trustStore,
	)

	/** Validation settings whose algorithm constraints hold [updateDate] and [overrides]. */
	fun datedValidation(updateDate: String? = null, overrides: Map<String, String> = emptyMap()) =
		ValidationConfig(
			algorithmConstraints = AlgorithmConstraintsConfig(
				policyUpdateDate = updateDate,
				expirationDateOverrides = overrides,
			),
		)

	test("importGlobal refuses a global section with an override date not in the form YYYY-MM-DD, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val global = GlobalConfig(validation = datedValidation(overrides = mapOf("SHA1" to "2030")))
		val serialized = jsonSerializer.serializeGlobal(global).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore)
			.importGlobal(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ALGORITHM_DATE_INVALID, "expirationDateOverrides.SHA1", "2030")
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importGlobal saves a global section whose algorithm dates are all in the form YYYY-MM-DD") {
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val global = GlobalConfig(
			validation = datedValidation(overrides = mapOf("SHA1" to "2030-12-31", "RSA:1900" to "2031-01-01")),
		)
		val serialized = jsonSerializer.serializeGlobal(global).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, trustStore)
			.importGlobal(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerify(exactly = 1) { repository.saveConfig(baseConfig.copy(global = global)) }
	}

	test("every import leaves out the policy update date, one that is no date included, and keeps the rest") {
		val overrides = mapOf("RSA:1900" to "2030-12-31")
		for (format in ConfigFormat.entries) {
			for (date in listOf("2026-11-12", "1.2.2026")) {
				withClue("$date in $format") {
					val repository = savingConfigRepository()
					val saved = mutableListOf<AppConfig>()
					coEvery { repository.getCurrentConfig() } returns AppConfig()
					coEvery { repository.loadConfig() } returns AppConfig().right()
					coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
					val dated = datedValidation(date, overrides)
					val source = savingConfigRepository()
					coEvery { source.loadConfig() } returns AppConfig(
						global = GlobalConfig(validation = dated),
						profiles = mapOf("p1" to ProfileConfig(name = "p1", validation = dated)),
					).right()
					val exporting = importing(source)
					val useCase = importing(repository)

					useCase.importApp(exporting.exportApp(format).shouldBeRight(), format).shouldBeRight()
					useCase.importGlobal(exporting.exportGlobal(format).shouldBeRight(), format).shouldBeRight()
					useCase.importProfile(exporting.exportProfile("p1", format).shouldBeRight(), format).shouldBeRight()

					val undated = datedValidation(overrides = overrides)
					val global = GlobalConfig(validation = undated)
					val profiles = mapOf("p1" to ProfileConfig(name = "p1", validation = undated))
					saved shouldBe listOf(
						AppConfig(global = global, profiles = profiles),
						AppConfig(global = global),
						AppConfig(profiles = profiles),
					)
				}
			}
		}
	}

	test("importApp refuses a profile's override date not in the form YYYY-MM-DD, and saves nothing") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val config = AppConfig(
			profiles = mapOf(
				"fine" to ProfileConfig(
					name = "fine",
					validation = datedValidation(overrides = mapOf("SHA1" to "2030-12-31")),
				),
				"broken" to ProfileConfig(
					name = "broken",
					validation = datedValidation(overrides = mapOf("SHA1" to "31.12.2030")),
				),
			),
		)
		val serialized = jsonSerializer.serializeApp(config).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore)
			.importApp(serialized, ConfigFormat.JSON).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(
				MessageKey.CONFIG_PROFILE_ALGORITHM_DATE_INVALID,
				"broken",
				"expirationDateOverrides.SHA1",
				"31.12.2030",
			)
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importProfile refuses a date not in the form YYYY-MM-DD, showing what the file gives escaped") {
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val profile = ProfileConfig(
			name = "imported",
			validation = datedValidation(overrides = mapOf("SHA\u001B1" to "2030\n")),
		)
		val serialized = jsonSerializer.serializeProfile(profile).shouldBeRight()

		val error = ExportImportConfigUseCase(repository, registry, trustStore)
			.importProfile(serialized, ConfigFormat.JSON, overrideName = "re\u202Enamed").shouldBeLeft()

		val invalid = error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
		invalid.text shouldBe LocalizableText.of(
			MessageKey.CONFIG_PROFILE_ALGORITHM_DATE_INVALID,
			"re\\u202enamed",
			"expirationDateOverrides.SHA\\u001b1",
			"2030\\u000a",
		)
		invalid.message shouldBe "The algorithm constraint expirationDateOverrides.SHA\\u001b1 of profile " +
			"'re\\u202enamed' holds '2030\\u000a', which is not a date in the form YYYY-MM-DD, such as 2027-12-31"
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	/**
	 * Return a trust store that holds the global scope and the scopes of [profiles], and drops a profile's
	 * scope on request.
	 */
	fun storeWithScopes(vararg profiles: String): TrustStore = mockk {
		every { readOnly } returns false
		coEvery { scopes() } returns (profiles.map { TrustScope.Profile(it) } + TrustScope.Global).toSet().right()
		coEvery { clearProfileScope(any()) } returns Unit.right()
	}

	test("importApp keeps the trust scope of a profile another program created since the import was saved") {
		val repository = savingConfigRepository()
		repository.holding(baseConfig.copy(profiles = mapOf("p1" to baseProfile)))
		val store = storeWithScopes("p1", "new")
		coEvery { store.scopes() } coAnswers {
			val imported = repository.loadConfig().shouldBeRight()
			repository.holding(imported.copy(profiles = mapOf("new" to ProfileConfig(name = "new"))))
			setOf(TrustScope.Profile("p1"), TrustScope.Profile("new")).right()
		}
		val serialized = jsonSerializer.serializeApp(AppConfig()).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerify(exactly = 1) { store.clearProfileScope("p1") }
		coVerify(exactly = 0) { store.clearProfileScope("new") }
	}

	test("importApp drops the trust scope of a stored profile the imported configuration leaves out, once it is saved") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "p2")
		repository.holding(
			baseConfig.copy(profiles = mapOf("p1" to baseProfile, "p2" to baseProfile.copy(name = "p2"))),
		)
		val serialized = jsonSerializer.serializeApp(baseConfig).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerifyOrder {
			repository.saveConfig(match { "p2" !in it.profiles })
			store.clearProfileScope("p2")
		}
		coVerify(exactly = 1) { store.clearProfileScope("p2") }
		coVerify(exactly = 0) { store.clearProfileScope("p1") }
	}

	test("importApp drops a leftover trust scope of a profile it adds before it saves the configuration") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "added")
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val imported = baseConfig.copy(profiles = baseConfig.profiles + ("added" to ProfileConfig(name = "added")))
		val serialized = jsonSerializer.serializeApp(imported).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerifyOrder {
			store.clearProfileScope("added")
			repository.saveConfig(match { "added" in it.profiles })
		}
		coVerify(exactly = 1) { store.clearProfileScope("added") }
		coVerify(exactly = 0) { store.clearProfileScope("p1") }
	}

	test("importApp saves nothing when a leftover trust scope of a profile it adds cannot be dropped") {
		val repository = savingConfigRepository()
		val failure = TrustStoreError.operationFailed(details = "index not writable")
		val store = storeWithScopes("added")
		coEvery { store.clearProfileScope("added") } returns failure.left()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		val imported = baseConfig.copy(profiles = baseConfig.profiles + ("added" to ProfileConfig(name = "added")))
		val serialized = jsonSerializer.serializeApp(imported).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importApp of the stored profiles leaves the trust store alone") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "gone")
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val serialized = jsonSerializer.serializeApp(baseConfig.copy(global = GlobalConfig())).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerify(exactly = 0) { store.scopes() }
		coVerify(exactly = 0) { store.clearProfileScope(any()) }
	}

	test("importApp leaves the trust store alone when the configuration that drops a profile cannot be saved") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "p2")
		val failure = ConfigurationError.saveFailed(details = "disk full")
		coEvery { repository.loadConfig() } returns
			baseConfig.copy(profiles = mapOf("p1" to baseProfile, "p2" to baseProfile.copy(name = "p2"))).right()
		coEvery { repository.saveConfig(any()) } returns failure.left()
		val serialized = jsonSerializer.serializeApp(baseConfig).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 0) { store.clearProfileScope(any()) }
	}

	test("importApp returns the error of dropping the trust scope of a profile it leaves out, with the configuration saved") {
		val repository = savingConfigRepository()
		val failure = TrustStoreError.operationFailed(details = "index not writable")
		val store = storeWithScopes("p1", "p2")
		coEvery { store.clearProfileScope("p2") } returns failure.left()
		repository.holding(
			baseConfig.copy(profiles = mapOf("p1" to baseProfile, "p2" to baseProfile.copy(name = "p2"))),
		)
		val serialized = jsonSerializer.serializeApp(baseConfig).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 1) { repository.saveConfig(match { "p2" !in it.profiles }) }
	}

	test("importProfile under a new name drops every trust scope no profile owns before it saves, and under a stored name leaves the trust store alone") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "imported", "gone")
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val serialized = jsonSerializer.serializeProfile(ProfileConfig(name = "imported")).shouldBeRight()
		val imports = ExportImportConfigUseCase(repository, registry, store)

		imports.importProfile(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerifyOrder {
			store.clearProfileScope("imported")
			repository.saveConfig(match { "imported" in it.profiles })
		}
		coVerify { store.clearProfileScope("gone") }
		coVerify(exactly = 0) { store.clearProfileScope("p1") }

		imports.importProfile(serialized, ConfigFormat.JSON, overrideName = "p1").shouldBeRight()

		coVerify(exactly = 1) { store.scopes() }
	}

	test("importProfile under a new name saves nothing when a leftover trust scope cannot be dropped") {
		val repository = savingConfigRepository()
		val failure = TrustStoreError.operationFailed(details = "index not writable")
		val store = storeWithScopes("imported")
		coEvery { store.clearProfileScope("imported") } returns failure.left()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		val serialized = jsonSerializer.serializeProfile(ProfileConfig(name = "imported")).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importProfile(serialized, ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importProfile refuses a new profile named none in any case, by the file or by the name it is given") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1")
		coEvery { repository.loadConfig() } returns baseConfig.right()
		val imports = ExportImportConfigUseCase(repository, registry, store)
		val namedNone = jsonSerializer.serializeProfile(ProfileConfig(name = "None")).shouldBeRight()
		val imported = jsonSerializer.serializeProfile(ProfileConfig(name = "imported")).shouldBeRight()

		imports.importProfile(namedNone, ConfigFormat.JSON).shouldBeLeft() shouldBe
			ConfigurationError.profileNameReserved("None")
		imports.importProfile(imported, ConfigFormat.JSON, overrideName = "NONE").shouldBeLeft() shouldBe
			ConfigurationError.profileNameReserved("NONE")

		coVerify(exactly = 0) { store.scopes() }
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importProfile replaces a stored profile named none") {
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns
			baseConfig.copy(profiles = mapOf("none" to ProfileConfig(name = "none"))).right()
		val saved = slot<AppConfig>()
		coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
		val serialized =
			jsonSerializer.serializeProfile(ProfileConfig(name = "none", hashAlgorithm = HashAlgorithm.SHA384))
				.shouldBeRight()

		ExportImportConfigUseCase(repository, registry, storeWithScopes("none"))
			.importProfile(serialized, ConfigFormat.JSON).shouldBeRight() shouldBe "none"

		saved.captured.profiles["none"]?.hashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("importApp and importProfile drop no trust scope and save nothing when the stored configuration cannot be read") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "p2")
		val failure = ConfigurationError.loadFailed(details = "config.json is not valid JSON")
		coEvery { repository.loadConfig() } returns failure.left()
		coEvery { repository.getCurrentConfig() } returns AppConfig()
		val imports = ExportImportConfigUseCase(repository, registry, store)
		val imported = baseConfig.copy(profiles = baseConfig.profiles + ("added" to ProfileConfig(name = "added")))
		val appText = jsonSerializer.serializeApp(imported).shouldBeRight()
		val profileText = jsonSerializer.serializeProfile(ProfileConfig(name = "added")).shouldBeRight()

		imports.importApp(appText, ConfigFormat.JSON).shouldBeLeft() shouldBe failure
		imports.importProfile(profileText, ConfigFormat.JSON).shouldBeLeft() shouldBe failure

		coVerify(exactly = 0) { store.scopes() }
		coVerify(exactly = 0) { store.clearProfileScope(any()) }
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}

	test("importApp keeps the scopes of both the key and the name of a profile stored under a key other than its name") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("p1", "P1", "p2", "added", "gone")
		val renamed = baseProfile.copy(name = "P1")
		val stored = baseConfig.copy(profiles = mapOf("p1" to renamed, "p2" to baseProfile.copy(name = "p2")))
		repository.holding(
			stored,
		)
		val imported = stored.copy(profiles = mapOf("p1" to renamed, "added" to ProfileConfig(name = "added")))
		val serialized = jsonSerializer.serializeApp(imported).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerify { store.clearProfileScope("added") }
		coVerify { store.clearProfileScope("gone") }
		coVerify { store.clearProfileScope("p2") }
		coVerify(exactly = 0) { store.clearProfileScope("p1") }
		coVerify(exactly = 0) { store.clearProfileScope("P1") }
	}

	test("importProfile of a new profile keeps the scope of the name of a profile stored under another key") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("work", "Work", "gone")
		coEvery { repository.loadConfig() } returns AppConfig(profiles = mapOf("work" to ProfileConfig(name = "Work"))).right()
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		val serialized = jsonSerializer.serializeProfile(ProfileConfig(name = "imported")).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importProfile(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerify { store.clearProfileScope("gone") }
		coVerify(exactly = 0) { store.clearProfileScope("work") }
		coVerify(exactly = 0) { store.clearProfileScope("Work") }
	}

	test("importApp that renames a profile stored under another key drops a leftover scope of its new name before it saves") {
		val repository = savingConfigRepository()
		val store = storeWithScopes("work", "Work", "Work2")
		repository.holding(AppConfig(profiles = mapOf("work" to ProfileConfig(name = "Work"))))
		val imported = AppConfig(profiles = mapOf("work" to ProfileConfig(name = "Work2")))
		val serialized = jsonSerializer.serializeApp(imported).shouldBeRight()

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		coVerifyOrder {
			store.clearProfileScope("Work2")
			repository.saveConfig(match { it.profiles["work"]?.name == "Work2" })
			store.clearProfileScope("Work")
		}
		coVerify(exactly = 0) { store.clearProfileScope("work") }
	}

	val trustRoot = tempdir().toPath()

	/** A trust store of its own, in a new directory. */
	fun newStore() = FileTrustStore(createTempDirectory(trustRoot, "import-test"))

	/** The DER bytes of a new self-signed certificate whose common name is [cn]. */
	fun selfSignedDer(cn: String): ByteArray {
		val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
		val name = X500Name("CN=$cn,O=OmniSign Test")
		val now = System.currentTimeMillis()
		val builder = JcaX509v3CertificateBuilder(
			name,
			BigInteger.valueOf(now),
			Date(now - 1000L),
			Date(now + 365L * 24 * 60 * 60 * 1000),
			name,
			keyPair.public,
		)
		val signer = JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.private)
		return JcaX509CertificateConverter().getCertificate(builder.build(signer)).encoded
	}

	/** The fingerprint the trust store gives the certificate [der]. */
	suspend fun fingerprintOf(der: ByteArray): String = newStore().inspect(der).shouldBeRight().fingerprint

	/** The fingerprints and trust roles of the certificates [scope] of [store] trusts, in the order it lists them. */
	suspend fun trusted(store: TrustStore, scope: TrustScope): List<Pair<String, TrustedCertificateType>> =
		store.list(scope).shouldBeRight().map { it.fingerprint to it.type }

	/** A reference that carries the certificate [der] inline, as [type], pinned to [fingerprint] when it is given. */
	fun inlineRef(der: ByteArray, type: TrustedCertificateType, fingerprint: String? = null) =
		TrustedCertificateRef(inline = Base64.Default.encode(der), type = type, fingerprint = fingerprint)

	/** Validation settings that trust [refs]. */
	fun trusting(vararg refs: TrustedCertificateRef) = ValidationConfig(trustedCertificates = refs.toList())

	/** The JSON that exports [global]. */
	fun globalJson(global: GlobalConfig): String = jsonSerializer.serializeGlobal(global).shouldBeRight()

	/** The JSON that exports [config]. */
	fun appJson(config: AppConfig): String = jsonSerializer.serializeApp(config).shouldBeRight()

	/** The JSON that exports [profile]. */
	fun profileJson(profile: ProfileConfig): String = jsonSerializer.serializeProfile(profile).shouldBeRight()

	test("importGlobal of global settings exported before the trust store moves their certificates into the global scope and saves the settings without them") {
		val repository = savingConfigRepository()
		val store = newStore()
		val saved = slot<AppConfig>()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
		val root = selfSignedDer("Internal Root")
		val tsa = selfSignedDer("Internal TSA")
		val exported = """
			{
			  "defaultHashAlgorithm" : "SHA256",
			  "validation" : {
			    "trustedCertificates" : [ {
			      "name" : "Internal Root",
			      "type" : "CA",
			      "certificateBase64" : "${Base64.Default.encode(root)}",
			      "subjectDN" : "CN=Internal Root,O=OmniSign Test"
			    }, {
			      "name" : "Internal TSA",
			      "type" : "TSA",
			      "certificateBase64" : "${Base64.Default.encode(tsa)}",
			      "subjectDN" : "CN=Internal TSA,O=OmniSign Test"
			    } ]
			  }
			}
		""".trimIndent()

		ExportImportConfigUseCase(repository, registry, store).importGlobal(exported, ConfigFormat.JSON).shouldBeRight()

		trusted(store, TrustScope.Global) shouldBe listOf(
			fingerprintOf(root) to TrustedCertificateType.CA,
			fingerprintOf(tsa) to TrustedCertificateType.TSA,
		)
		saved.captured.global.validation.trustedCertificates.shouldBeEmpty()
		saved.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
		saved.captured.profiles shouldBe baseConfig.profiles
	}

	test("importApp moves the global settings' inline certificates into the global scope and a new profile's into the scope of its name, keeping the references with only a path or with nothing") {
		val repository = savingConfigRepository()
		val store = newStore()
		val saved = slot<AppConfig>()
		coEvery { repository.loadConfig() } returns AppConfig().right()
		coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
		val root = selfSignedDer("Root")
		val tsa = selfSignedDer("Profile TSA")
		val pathOnly = TrustedCertificateRef(path = "certs/root.pem", type = TrustedCertificateType.CA)
		val nothing = TrustedCertificateRef(type = TrustedCertificateType.ANY)
		val imported = AppConfig(
			global = GlobalConfig(
				validation = trusting(inlineRef(root, TrustedCertificateType.CA, fingerprintOf(root)), pathOnly),
			),
			profiles = mapOf(
				"work" to ProfileConfig(
					name = "Work",
					validation = trusting(nothing, inlineRef(tsa, TrustedCertificateType.TSA)),
				),
			),
		)
		val serialized = appJson(imported)

		ExportImportConfigUseCase(repository, registry, store).importApp(serialized, ConfigFormat.JSON).shouldBeRight()

		trusted(store, TrustScope.Global) shouldBe listOf(fingerprintOf(root) to TrustedCertificateType.CA)
		trusted(store, TrustScope.Profile("Work")) shouldBe listOf(fingerprintOf(tsa) to TrustedCertificateType.TSA)
		trusted(store, TrustScope.Profile("work")).shouldBeEmpty()
		saved.captured.global.validation.trustedCertificates shouldBe listOf(pathOnly)
		saved.captured.profiles.getValue("work").validation?.trustedCertificates shouldBe listOf(nothing)
	}

	test("importProfile reads an inline certificate broken into lines, with spaces and without its padding, into the scope of the name it saves the profile under") {
		val repository = savingConfigRepository()
		val store = newStore()
		val saved = slot<AppConfig>()
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
		val der = listOf("Wrapped", "Wrapped2").map { selfSignedDer(it) }.first { it.size % 3 != 0 }
		val encoded = Base64.Default.encode(der)
		encoded shouldEndWith "="
		val wrapped = encoded.trimEnd('=').chunked(64).joinToString("\n ", prefix = " ", postfix = "\n")
		val profile = ProfileConfig(
			name = "imported",
			validation = trusting(TrustedCertificateRef(inline = wrapped, type = TrustedCertificateType.ANY)),
		)
		val serialized = profileJson(profile)

		ExportImportConfigUseCase(repository, registry, store)
			.importProfile(serialized, ConfigFormat.JSON, overrideName = "renamed").shouldBeRight() shouldBe "renamed"

		trusted(store, TrustScope.Profile("renamed")) shouldBe listOf(fingerprintOf(der) to TrustedCertificateType.ANY)
		trusted(store, TrustScope.Profile("imported")).shouldBeEmpty()
		saved.captured.profiles.getValue("renamed").validation?.trustedCertificates shouldBe emptyList()
		saved.captured.profiles.getValue("p1") shouldBe baseProfile
	}

	test("each import refuses an inline certificate that is not Base64, holds no certificate or is not the one its reference pins, naming it, and changes nothing") {
		val readable = selfSignedDer("Readable")
		val pinned = selfSignedDer("Pinned")
		val other = selfSignedDer("Other")
		val notBase64 = TrustedCertificateRef(inline = "MIIB*not+Base64", type = TrustedCertificateType.CA)
		val notCertificate = TrustedCertificateRef(
			inline = Base64.Default.encode("not a certificate".encodeToByteArray()),
			type = TrustedCertificateType.CA,
		)
		val wronglyPinned = inlineRef(pinned, TrustedCertificateType.CA, fingerprintOf(other))
		val cases = mapOf(
			notBase64 to "Trusted certificate 2 is not Base64, even with its line breaks and spaces ignored",
			notCertificate to "Trusted certificate 2 holds no certificate that can be read",
			wronglyPinned to "Trusted certificate 2 has the fingerprint ${fingerprintOf(pinned)}, not the one it pins",
		)
		val addedScope = TrustScope.Profile("added")
		val profileUnreadable = LocalizableText.of(MessageKey.CONFIG_PROFILE_TRUSTED_CERTIFICATE_UNREADABLE, "added")

		for ((broken, details) in cases) {
			withClue(details) {
				val repository = savingConfigRepository()
				val store = newStore()
				val leftoverDer = selfSignedDer("Leftover")
				val leftover = store.add(addedScope, leftoverDer, TrustedCertificateType.CA).shouldBeRight()
				coEvery { repository.loadConfig() } returns baseConfig.right()
				coEvery { repository.getCurrentConfig() } returns baseConfig
				coEvery { repository.saveConfig(any()) } returns Unit.right()
				val refs = trusting(inlineRef(readable, TrustedCertificateType.CA), broken)
				val imports = ExportImportConfigUseCase(repository, registry, store)
				val added = ProfileConfig(name = "added", validation = refs)
				val withAdded = baseConfig.copy(profiles = baseConfig.profiles + ("added" to added))

				val withGlobal = withAdded.copy(global = GlobalConfig(validation = refs))

				val global = imports.importGlobal(globalJson(GlobalConfig(validation = refs)), ConfigFormat.JSON)
				val appGlobal = imports.importApp(appJson(withGlobal), ConfigFormat.JSON)
				val app = imports.importApp(appJson(withAdded), ConfigFormat.JSON)
				val profile = imports.importProfile(profileJson(added), ConfigFormat.JSON)

				for (error in listOf(global.shouldBeLeft(), appGlobal.shouldBeLeft())) {
					error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
					error.text shouldBe LocalizableText.of(MessageKey.CONFIG_TRUSTED_CERTIFICATE_UNREADABLE)
					error.details shouldBe details
				}
				for (error in listOf(app.shouldBeLeft(), profile.shouldBeLeft())) {
					error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
					error.text shouldBe profileUnreadable
					error.details shouldBe details
				}
				coVerify(exactly = 0) { repository.saveConfig(any()) }
				store.scopes().shouldBeRight() shouldBe setOf(addedScope)
				store.list(addedScope).shouldBeRight() shouldBe listOf(leftover)
			}
		}
	}

	test("importGlobal stores no certificate and saves nothing when the stored configuration cannot be read") {
		val repository = MomentarilyUnreadableConfigRepository(baseConfig)
		val store = newStore()
		val refs = trusting(inlineRef(selfSignedDer("Root"), TrustedCertificateType.CA))

		ExportImportConfigUseCase(repository, registry, store)
			.importGlobal(globalJson(GlobalConfig(validation = refs)), ConfigFormat.JSON)
			.shouldBeLeft() shouldBe repository.unreadable

		store.scopes().shouldBeRight() shouldBe emptySet()
		repository.stored shouldBe baseConfig
	}

	test("each import saves nothing when the trust store does not take a certificate the configuration carries inline") {
		val repository = savingConfigRepository()
		val failure = TrustStoreError.storageFailed(details = "disk full")
		val der = selfSignedDer("Refused")
		val store: TrustStore = mockk {
			every { readOnly } returns false
			coEvery { scopes() } returns emptySet<TrustScope>().right()
			coEvery { inspect(any()) } returns TrustedCertificate(
				fingerprint = "sha256-refused",
				subjectDN = "CN=Refused",
				notBefore = Instant.fromEpochMilliseconds(0),
				notAfter = Instant.fromEpochMilliseconds(1),
				type = TrustedCertificateType.ANY,
			).right()
			coEvery { add(any(), any(), any(), any()) } returns failure.left()
		}
		coEvery { repository.loadConfig() } returns baseConfig.right()
		coEvery { repository.getCurrentConfig() } returns baseConfig
		val refs = trusting(inlineRef(der, TrustedCertificateType.TSA))
		val imports = ExportImportConfigUseCase(repository, registry, store)

		imports.importGlobal(globalJson(GlobalConfig(validation = refs)), ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure
		imports.importApp(appJson(AppConfig(global = GlobalConfig(validation = refs))), ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure
		imports.importProfile(profileJson(baseProfile.copy(validation = refs)), ConfigFormat.JSON)
			.shouldBeLeft() shouldBe failure

		coVerify(exactly = 3) { store.add(any(), match { it.contentEquals(der) }, TrustedCertificateType.TSA, "inline") }
		coVerify(exactly = 0) { repository.saveConfig(any()) }
	}
})
