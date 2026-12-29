package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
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
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.ConfigSerializerRegistry
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.Charset
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Date
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.encoding.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Verifies [ConfigArchiveUseCase] round-trips the configuration and its scoped trust material
 * through the ZIP archive: a global cert, through a global archive and through a full one, a
 * profile-scoped cert (with name override), and a cert-free export, whose trust manifest names its
 * format version as every export's does. An archive a newer version made, by its manifest's version,
 * is refused before anything else of it is read, and one whose manifest names no version imports as
 * one of version 1. An archive of another kind
 * than the import reads is refused with nothing changed, and a global import restores the global
 * trust scope alone. An archive that holds no manifest, or whose manifest or a certificate it lists
 * cannot be read, is refused in the same way, as are one whose entry names are not UTF-8 and one that
 * unpacks to more than an import accepts. An export holds the same bytes in every time zone, and one over a trust
 * index that cannot be read fails with the store's error. A full import drops the certificates of a
 * stored profile it leaves out, and neither a full nor a profile import lets a profile it adds inherit
 * certificates left behind under its name.
 *
 * Each import replaces the trusted certificates of what it imports, the global settings, every profile
 * or the one profile it saves, with those the archive holds and those its configuration carries inline.
 * It removes the old ones only once the configuration is saved and the archive's certificates restored,
 * so an import that fails before then removes none, and one that cannot find, list or remove them fails
 * with the store's error and keeps them beside the restored ones. A full export lists the certificates
 * of a profile kept under another key than its name under both, so that importing it keeps them.
 *
 * A policy update date among the algorithm settings of an archive is left out, whichever kind of archive
 * brings it.
 *
 * A timestamp server password that an archive names by the username alone, as those of earlier versions do,
 * is named for its server once imported, whichever kind of archive brings it, unless the configuration it is
 * imported over names it that way for the same server.
 */
class ConfigArchiveUseCaseTest : FunSpec({

	fun serializers() = ConfigSerializerRegistry(
		listOf(JsonConfigSerializer(), XmlConfigSerializer(), YamlConfigSerializer()),
	)

	fun inMemoryRepo(initial: AppConfig): ConfigRepository = object : ConfigRepository {
		private var current = initial
		override suspend fun loadConfig(): OperationResult<AppConfig> = current.right()
		override suspend fun saveConfig(config: AppConfig): OperationResult<Unit> {
			current = config
			return Unit.right()
		}

		override suspend fun getCurrentConfig(): AppConfig = current

		override suspend fun setActiveProfile(name: String?): OperationResult<Unit> {
			current = current.copy(activeProfile = name)
			return Unit.right()
		}
	}

	val root = tempdir().toPath()

	fun newStore() = FileTrustStore(createTempDirectory(root, "archive-test"))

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

	fun archiveUseCase(repo: ConfigRepository, store: FileTrustStore) =
		ConfigArchiveUseCase(repo, ExportImportConfigUseCase(repo, serializers(), store), store)

	fun unzip(archive: ByteArray): Map<String, ByteArray> {
		val entries = LinkedHashMap<String, ByteArray>()
		ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
			generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes() }
		}
		return entries
	}

	fun zip(entries: Map<String, ByteArray>): ByteArray {
		val buffer = ByteArrayOutputStream()
		ZipOutputStream(buffer).use { zip ->
			for ((name, bytes) in entries) {
				zip.putNextEntry(ZipEntry(name))
				zip.write(bytes)
				zip.closeEntry()
			}
		}
		return buffer.toByteArray()
	}

	test("global archive round-trips the config and a global trusted cert") {
		val sourceStore = newStore()
		val fingerprint = sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val archive = archiveUseCase(inMemoryRepo(AppConfig(global = GlobalConfig())), sourceStore)
			.exportGlobal(ConfigFormat.JSON).shouldBeRight()

		ConfigArchiveUseCase.isArchive(archive) shouldBe true

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importGlobal(archive).shouldBeRight()

		val restored = destStore.list(TrustScope.Global).shouldBeRight()
		restored.map { it.fingerprint } shouldBe listOf(fingerprint)
		restored.single().type shouldBe TrustedCertificateType.CA
	}

	test("app archive round-trips a profile and its profile-scoped trusted cert") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA).shouldBeRight()
		val archive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.YAML).shouldBeRight()

		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()
		archiveUseCase(destRepo, destStore).importApp(archive).shouldBeRight()

		destRepo.getCurrentConfig().profiles.shouldContainKey("p1")
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
	}

	test("every archive import leaves out the policy update date and keeps the other algorithm settings") {
		val constraints = AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RSA:1900" to "2030-12-31"))
		val dated = ValidationConfig(algorithmConstraints = constraints.copy(policyUpdateDate = "2026-11-12"))
		val source = archiveUseCase(
			inMemoryRepo(
				AppConfig(
					global = GlobalConfig(validation = dated),
					profiles = mapOf("p1" to ProfileConfig(name = "p1", validation = dated)),
				)
			),
			newStore(),
		)
		val appRepo = inMemoryRepo(AppConfig())
		val globalRepo = inMemoryRepo(AppConfig())
		val profileRepo = inMemoryRepo(AppConfig())

		archiveUseCase(appRepo, newStore())
			.importApp(source.exportApp(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		archiveUseCase(globalRepo, newStore())
			.importGlobal(source.exportGlobal(ConfigFormat.YAML).shouldBeRight()).shouldBeRight()
		archiveUseCase(profileRepo, newStore())
			.importProfile(source.exportProfile("p1", ConfigFormat.XML).shouldBeRight()).shouldBeRight()

		appRepo.getCurrentConfig().global.validation.algorithmConstraints shouldBe constraints
		appRepo.getCurrentConfig().profiles.getValue("p1").validation?.algorithmConstraints shouldBe constraints
		globalRepo.getCurrentConfig().global.validation.algorithmConstraints shouldBe constraints
		profileRepo.getCurrentConfig().profiles.getValue("p1").validation?.algorithmConstraints shouldBe constraints
	}

	test("an archive that names a TSA password by the username alone is imported naming it for its server") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "u", credentialKey = "u")
		val source = archiveUseCase(
			inMemoryRepo(
				AppConfig(
					global = GlobalConfig(timestampServer = tsa),
					profiles = mapOf("p1" to ProfileConfig(name = "p1", timestampServer = tsa)),
				)
			),
			newStore(),
		)
		val expected = tsa.copy(credentialKey = "u@https://tsa.example.com/tsr")
		val appRepo = inMemoryRepo(AppConfig())
		val globalRepo = inMemoryRepo(AppConfig())
		val profileRepo = inMemoryRepo(AppConfig())

		archiveUseCase(appRepo, newStore())
			.importApp(source.exportApp(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		archiveUseCase(globalRepo, newStore())
			.importGlobal(source.exportGlobal(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		archiveUseCase(profileRepo, newStore())
			.importProfile(source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()).shouldBeRight()

		appRepo.getCurrentConfig().global.timestampServer shouldBe expected
		appRepo.getCurrentConfig().profiles.getValue("p1").timestampServer shouldBe expected
		globalRepo.getCurrentConfig().global.timestampServer shouldBe expected
		profileRepo.getCurrentConfig().profiles.getValue("p1").timestampServer shouldBe expected
	}

	test("an archive restored over a configuration that names a TSA password by the username alone keeps it so") {
		val tsa = TimestampServerConfig(url = "https://tsa.example.com/tsr", username = "renamed", credentialKey = "u")
		val config = AppConfig(
			global = GlobalConfig(timestampServer = tsa),
			profiles = mapOf("p1" to ProfileConfig(name = "p1", timestampServer = tsa)),
		)
		val repo = inMemoryRepo(config)
		val archives = archiveUseCase(repo, newStore())

		archives.importApp(archives.exportApp(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		repo.getCurrentConfig() shouldBe config
		archives.importGlobal(archives.exportGlobal(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		repo.getCurrentConfig() shouldBe config
		archives.importProfile(archives.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()).shouldBeRight()
		repo.getCurrentConfig() shouldBe config
	}

	test("no archive is made of a configuration that cannot be read, or not again for its trusted certificates") {
		val config = AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))).right()
		val unreadable = ConfigurationError.unreadable("/cfg/config.json")
		val exports = listOf<suspend (ConfigArchiveUseCase) -> OperationResult<ByteArray>>(
			{ it.exportFullConfig() },
			{ it.exportGlobal(ConfigFormat.JSON) },
			{ it.exportProfile("p1", ConfigFormat.JSON) },
		)
		for ((export, readsNeeded) in exports.zip(listOf(2, 1, 2))) for (readsThatWork in 0 until readsNeeded) {
			val repository: ConfigRepository = mockk {
				coEvery { loadConfig() } returnsMany List(readsThatWork) { config } + listOf(unreadable.left())
				coEvery { getCurrentConfig() } returns AppConfig()
			}

			export(archiveUseCase(repository, newStore())).shouldBeLeft() shouldBe unreadable
		}
	}

	test("app archive restores the global settings' trusted cert beside a profile's") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		val globalFingerprint = sourceStore.add(TrustScope.Global, selfSignedDer("GlobalRoot"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val profileFingerprint = sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileTsa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		val archive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importApp(archive).shouldBeRight()

		val global = destStore.list(TrustScope.Global).shouldBeRight()
		global.map { it.fingerprint } shouldBe listOf(globalFingerprint)
		global.single().type shouldBe TrustedCertificateType.CA
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().map { it.fingerprint } shouldBe listOf(profileFingerprint)
	}

	test("profile archive import honors the name override and scopes trust to the new name") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("orig" to ProfileConfig(name = "orig"))))
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Profile("orig"), selfSignedDer("X"), TrustedCertificateType.ANY).shouldBeRight()
		val archive = archiveUseCase(sourceRepo, sourceStore).exportProfile("orig", ConfigFormat.JSON).shouldBeRight()

		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()
		archiveUseCase(destRepo, destStore).importProfile(archive, overrideName = "renamed").shouldBeRight() shouldBe "renamed"

		destRepo.getCurrentConfig().profiles.shouldContainKey("renamed")
		destStore.list(TrustScope.Profile("renamed")).shouldBeRight().single().type shouldBe TrustedCertificateType.ANY
		destStore.list(TrustScope.Profile("orig")).shouldBeRight().shouldBeEmpty()
	}

	test("a profile kept under another key than its name exports its certificates under its name, so that its import restores them") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("key" to ProfileConfig(name = "other-name"))))
		val sourceStore = newStore()
		val fingerprint = sourceStore.add(TrustScope.Profile("key"), selfSignedDer("KeyedCa"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val archive = archiveUseCase(sourceRepo, sourceStore).exportProfile("key", ConfigFormat.JSON).shouldBeRight()

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importProfile(archive).shouldBeRight() shouldBe "other-name"

		destStore.list(TrustScope.Profile("other-name")).shouldBeRight().map { it.fingerprint } shouldBe listOf(fingerprint)
	}

	test("a full archive import drops the certificates of a stored profile it leaves out, and a profile it adds inherits none left behind under its name") {
		val destRepo = inMemoryRepo(
			AppConfig(profiles = mapOf("kept" to ProfileConfig(name = "kept"), "dropped" to ProfileConfig(name = "dropped"))),
		)
		val destStore = newStore()
		destStore.add(TrustScope.Profile("kept"), selfSignedDer("KeptCa"), TrustedCertificateType.CA).shouldBeRight()
		destStore.add(TrustScope.Profile("dropped"), selfSignedDer("DroppedCa"), TrustedCertificateType.CA).shouldBeRight()
		destStore.add(TrustScope.Profile("added"), selfSignedDer("LeftoverCa"), TrustedCertificateType.CA).shouldBeRight()
		val sourceRepo = inMemoryRepo(
			AppConfig(profiles = mapOf("kept" to ProfileConfig(name = "kept"), "added" to ProfileConfig(name = "added"))),
		)
		val sourceStore = newStore()
		val addedFingerprint = sourceStore.add(TrustScope.Profile("added"), selfSignedDer("AddedTsa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		val archive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()

		archiveUseCase(destRepo, destStore).importApp(archive).shouldBeRight()

		destStore.list(TrustScope.Profile("dropped")).shouldBeRight().shouldBeEmpty()
		destStore.list(TrustScope.Profile("added")).shouldBeRight().map { it.fingerprint } shouldBe listOf(addedFingerprint)
		destStore.list(TrustScope.Profile("kept")).shouldBeRight().shouldBeEmpty()
	}

	test("a profile archive imported under a new name inherits none of the certificates left behind under that name") {
		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()
		destStore.add(TrustScope.Profile("renamed"), selfSignedDer("LeftoverCa"), TrustedCertificateType.CA).shouldBeRight()
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("orig" to ProfileConfig(name = "orig"))))
		val sourceStore = newStore()
		val fingerprint = sourceStore.add(TrustScope.Profile("orig"), selfSignedDer("OrigCa"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val archive = archiveUseCase(sourceRepo, sourceStore).exportProfile("orig", ConfigFormat.JSON).shouldBeRight()

		archiveUseCase(destRepo, destStore).importProfile(archive, overrideName = "renamed").shouldBeRight()

		destStore.list(TrustScope.Profile("renamed")).shouldBeRight().map { it.fingerprint } shouldBe listOf(fingerprint)
	}

	test("a cert-free export still produces a valid archive that imports cleanly") {
		val archive = archiveUseCase(inMemoryRepo(AppConfig()), newStore())
			.exportGlobal(ConfigFormat.JSON).shouldBeRight()

		ConfigArchiveUseCase.isArchive(archive) shouldBe true

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importGlobal(archive).shouldBeRight()
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
	}

	test("every export writes the format version of its trust manifest, though the manifest lists no certificate") {
		val repo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val useCase = archiveUseCase(repo, newStore())

		listOf(
			useCase.exportApp(ConfigFormat.JSON),
			useCase.exportGlobal(ConfigFormat.JSON),
			useCase.exportProfile("p1", ConfigFormat.JSON),
		).forEach { result ->
			val manifest = unzip(result.shouldBeRight()).getValue("trust-manifest.json").decodeToString()
			Json.parseToJsonElement(manifest).jsonObject["version"]?.jsonPrimitive?.int shouldBe 1
		}
	}

	test("an export over a trust index that cannot be read fails with the store's error rather than leaving the certs out") {
		val dir = createTempDirectory(root, "archive-test")
		FileTrustStore(dir).add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val index = dir.resolve("contents.cbor")
		val written = index.readBytes()
		index.writeBytes(written.copyOf(written.size / 2))
		val useCase = archiveUseCase(
			inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1")))),
			FileTrustStore(dir),
		)

		listOf(
			useCase.exportApp(ConfigFormat.JSON),
			useCase.exportGlobal(ConfigFormat.JSON),
			useCase.exportProfile("p1", ConfigFormat.JSON),
		).forEach { result ->
			result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>().text shouldBe
				LocalizableText.of(MessageKey.TRUSTSTORE_INDEX_UNREADABLE, index.toAbsolutePath().toString())
		}
	}

	test("an export of a scope whose certificate file is missing or damaged fails and names it") {
		listOf<(Path) -> Unit>({ it.deleteExisting() }, { it.writeBytes(byteArrayOf(1, 2, 3)) }).forEach { spoil ->
			val dir = createTempDirectory(root, "archive-test")
			val certificate = FileTrustStore(dir)
				.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
			spoil(dir.resolve("${certificate.fingerprint}.der"))
			val useCase = archiveUseCase(inMemoryRepo(AppConfig()), FileTrustStore(dir))

			listOf(useCase.exportApp(ConfigFormat.JSON), useCase.exportGlobal(ConfigFormat.JSON)).forEach { result ->
				val error = result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>()
				error.text shouldBe
					LocalizableText.of(MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE, certificate.subjectDN)
				error.details.shouldNotBeNull() shouldContain "${certificate.fingerprint}.der"
			}
		}
	}

	test("two exports of identical state are byte-for-byte identical") {
		val store = newStore()
		store.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val repo = inMemoryRepo(AppConfig(global = GlobalConfig()))
		val first = archiveUseCase(repo, store).exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val second = archiveUseCase(repo, store).exportGlobal(ConfigFormat.JSON).shouldBeRight()
		first shouldBe second
	}

	test("importApp refuses a global archive and leaves the configuration and the trust store as they were") {
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val archive = archiveUseCase(inMemoryRepo(AppConfig()), sourceStore).exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val existing = AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1")), activeProfile = "p1")
		val destRepo = inMemoryRepo(existing)
		val destStore = newStore()

		val error = archiveUseCase(destRepo, destStore).importApp(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_DOCUMENT_GLOBAL_NOT_APP)
		destRepo.getCurrentConfig() shouldBe existing
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
	}

	test("importGlobal refuses a full archive and leaves the configuration and the trust store as they were") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA).shouldBeRight()
		val archive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.YAML).shouldBeRight()
		val existing = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val destRepo = inMemoryRepo(existing)
		val destStore = newStore()

		val error = archiveUseCase(destRepo, destStore).importGlobal(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_DOCUMENT_APP_NOT_GLOBAL)
		destRepo.getCurrentConfig() shouldBe existing
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
	}

	test("importProfile refuses a full archive and adds no profile") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA).shouldBeRight()
		val archive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.XML).shouldBeRight()
		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()

		val error = archiveUseCase(destRepo, destStore).importProfile(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_DOCUMENT_APP_NOT_PROFILE)
		destRepo.getCurrentConfig() shouldBe AppConfig()
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
	}

	test("importGlobal restores only the manifest's global entries, even when it lists a profile's") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		val globalFingerprint = sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA).shouldBeRight()
		val fullArchive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()
		val globalText = ExportImportConfigUseCase(sourceRepo, serializers(), newStore()).exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val archive = zip(unzip(fullArchive) + ("config.json" to globalText.encodeToByteArray()))

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importGlobal(archive).shouldBeRight()

		destStore.list(TrustScope.Global).shouldBeRight().map { it.fingerprint } shouldBe listOf(globalFingerprint)
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
	}

	test("importApp refuses an archive whose manifest lists a certificate it does not hold, and changes nothing") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		val fingerprint = sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		val entries = unzip(archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight())
		val archive = zip(entries - "trusted-certs/$fingerprint.der")
		val existing = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val destRepo = inMemoryRepo(existing)
		val destStore = newStore()

		val error = archiveUseCase(destRepo, destStore).importApp(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_MISSING_DER_ENTRY, fingerprint)
		destRepo.getCurrentConfig() shouldBe existing
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
	}

	test("importApp refuses an archive holding a certificate that does not parse, and changes nothing") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val fingerprint = sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		val entries = unzip(archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight())
		val archive = zip(entries + ("trusted-certs/$fingerprint.der" to "not a certificate".encodeToByteArray()))
		val existing = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val destRepo = inMemoryRepo(existing)
		val destStore = newStore()

		archiveUseCase(destRepo, destStore).importApp(archive).shouldBeLeft().shouldBeInstanceOf<TrustStoreError.ParseFailed>()

		destRepo.getCurrentConfig() shouldBe existing
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
		destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
	}

	test("importApp refuses an archive whose manifest cannot be read, saying where, and changes nothing") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val entries = unzip(archiveUseCase(sourceRepo, newStore()).exportApp(ConfigFormat.JSON).shouldBeRight())
		val manifest = """{"entries": [{"scope": "profile:p1", "fingerprint": ["""
		val archive = zip(entries + ("trust-manifest.json" to manifest.encodeToByteArray()))
		val existing = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val destRepo = inMemoryRepo(existing)

		val error = archiveUseCase(destRepo, newStore()).importApp(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ARCHIVE_CORRUPT_MANIFEST)
		error.details.shouldNotBeNull() shouldContain "The document is not valid JSON at line 1, column "
		error.details.shouldNotBeNull() shouldNotContain "profile:p1"
		destRepo.getCurrentConfig() shouldBe existing
	}

	test("importGlobal and importProfile refuse an archive whose trust material is broken, and change nothing") {
		val sourceRepo = inMemoryRepo(AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"))))
		val sourceStore = newStore()
		val globalFingerprint = sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val profileFingerprint = sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		val globalEntries = unzip(archiveUseCase(sourceRepo, sourceStore).exportGlobal(ConfigFormat.JSON).shouldBeRight())
		val profileEntries = unzip(archiveUseCase(sourceRepo, sourceStore).exportProfile("p1", ConfigFormat.JSON).shouldBeRight())
		val existing = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))

		fun broken(entries: Map<String, ByteArray>, fingerprint: String) = mapOf(
			"a certificate it does not hold" to zip(entries - "trusted-certs/$fingerprint.der"),
			"a certificate that does not parse" to
				zip(entries + ("trusted-certs/$fingerprint.der" to "not a certificate".encodeToByteArray())),
			"a manifest that cannot be read" to zip(entries + ("trust-manifest.json" to "{".encodeToByteArray())),
		)

		for ((case, archive) in broken(globalEntries, globalFingerprint)) {
			withClue("importGlobal, $case") {
				val destRepo = inMemoryRepo(existing)
				val destStore = newStore()

				archiveUseCase(destRepo, destStore).importGlobal(archive).shouldBeLeft()

				destRepo.getCurrentConfig() shouldBe existing
				destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
			}
		}
		for ((case, archive) in broken(profileEntries, profileFingerprint)) {
			withClue("importProfile, $case") {
				val destRepo = inMemoryRepo(existing)
				val destStore = newStore()

				archiveUseCase(destRepo, destStore).importProfile(archive).shouldBeLeft()

				destRepo.getCurrentConfig() shouldBe existing
				destStore.list(TrustScope.Profile("p1")).shouldBeRight().shouldBeEmpty()
			}
		}
	}

	test("importProfile restores only the certificates of the profile its configuration holds, though the manifest lists the global settings' and another profile's") {
		val sourceRepo = inMemoryRepo(
			AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1"), "p2" to ProfileConfig(name = "p2"))),
		)
		val sourceStore = newStore()
		sourceStore.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val profileFingerprint = sourceStore.add(TrustScope.Profile("p1"), selfSignedDer("ProfileCa"), TrustedCertificateType.TSA)
			.shouldBeRight().fingerprint
		sourceStore.add(TrustScope.Profile("p2"), selfSignedDer("OtherCa"), TrustedCertificateType.CA).shouldBeRight()
		val fullArchive = archiveUseCase(sourceRepo, sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()
		val profileText = ExportImportConfigUseCase(sourceRepo, serializers(), newStore()).exportProfile("p1", ConfigFormat.JSON)
			.shouldBeRight()
		val archive = zip(unzip(fullArchive) + ("config.json" to profileText.encodeToByteArray()))

		val destStore = newStore()
		archiveUseCase(inMemoryRepo(AppConfig()), destStore).importProfile(archive).shouldBeRight() shouldBe "p1"

		destStore.list(TrustScope.Profile("p1")).shouldBeRight().map { it.fingerprint } shouldBe listOf(profileFingerprint)
		destStore.list(TrustScope.Profile("p2")).shouldBeRight().shouldBeEmpty()
		destStore.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
	}

	test("an archive that unpacks to exactly 64 MiB is imported, and one a byte larger is refused") {
		val limit = 64 * 1024 * 1024
		val configText = ExportImportConfigUseCase(inMemoryRepo(AppConfig()), serializers(), newStore()).exportApp(ConfigFormat.JSON)
			.shouldBeRight().encodeToByteArray()
		val manifest = "{}".encodeToByteArray()

		/** An archive of the configuration, an empty trust manifest and padding that unpacks to [size] bytes. */
		fun unpackingTo(size: Int) = zip(
			mapOf(
				"config.json" to configText,
				"trust-manifest.json" to manifest,
				"padding.bin" to ByteArray(size - configText.size - manifest.size),
			),
		)

		archiveUseCase(inMemoryRepo(AppConfig()), newStore()).importApp(unpackingTo(limit)).shouldBeRight()
		val error = archiveUseCase(inMemoryRepo(AppConfig()), newStore()).importApp(unpackingTo(limit + 1)).shouldBeLeft()
		error.details shouldBe "The archive unpacks to more than 64 MiB"
	}

	test("an archive with an entry name that is not UTF-8 is refused as unreadable") {
		val buffer = ByteArrayOutputStream()
		ZipOutputStream(buffer, Charset.forName("windows-1250")).use { zip ->
			zip.putNextEntry(ZipEntry("příloha.pdf"))
			zip.write(byteArrayOf(1, 2, 3))
			zip.closeEntry()
		}
		val destRepo = inMemoryRepo(AppConfig())

		val error = archiveUseCase(destRepo, newStore()).importApp(buffer.toByteArray()).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ARCHIVE_UNREADABLE)
		destRepo.getCurrentConfig() shouldBe AppConfig()
	}

	test("an archive that unpacks to more than 64 MiB in all is refused, though no entry alone does") {
		val buffer = ByteArrayOutputStream()
		val mebibyte = ByteArray(1024 * 1024)
		ZipOutputStream(buffer).use { zip ->
			for (name in listOf("a.bin", "b.bin")) {
				zip.putNextEntry(ZipEntry(name))
				repeat(40) { zip.write(mebibyte) }
				zip.closeEntry()
			}
		}
		val destRepo = inMemoryRepo(AppConfig())

		val error = archiveUseCase(destRepo, newStore()).importApp(buffer.toByteArray()).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ARCHIVE_UNREADABLE)
		error.details shouldBe "The archive unpacks to more than 64 MiB"
		destRepo.getCurrentConfig() shouldBe AppConfig()
	}

	test("an export holds the same bytes whatever time zone the machine that writes it is in") {
		val store = newStore()
		store.add(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA).shouldBeRight()
		val repo = inMemoryRepo(AppConfig(global = GlobalConfig()))
		val original = TimeZone.getDefault()
		val exports = try {
			listOf("UTC", "Europe/Prague", "America/New_York").map { zone ->
				TimeZone.setDefault(TimeZone.getTimeZone(zone))
				archiveUseCase(repo, store).exportGlobal(ConfigFormat.JSON).shouldBeRight()
			}
		} finally {
			TimeZone.setDefault(original)
		}

		exports[1] shouldBe exports[0]
		exports[2] shouldBe exports[0]
		ZipInputStream(ByteArrayInputStream(exports[0])).use { zip ->
			generateSequence { zip.nextEntry }.map { it.timeLocal.toString() }.toSet() shouldBe setOf("2000-01-01T00:00")
		}
	}

	/** The fingerprints and trust roles of the certificates [scope] of [store] trusts, in the order it lists them. */
	suspend fun trusted(store: TrustStore, scope: TrustScope): List<Pair<String, TrustedCertificateType>> =
		store.list(scope).shouldBeRight().map { it.fingerprint to it.type }

	/** Add [der] to [scope] of this store as [type], returning the fingerprint the store gives it. */
	suspend fun FileTrustStore.trust(scope: TrustScope, der: ByteArray, type: TrustedCertificateType): String =
		add(scope, der, type).shouldBeRight().fingerprint

	val p1 = TrustScope.Profile("p1")
	val withP1 = AppConfig(profiles = mapOf("p1" to ProfileConfig(name = "p1")))

	test("a full archive import replaces the trusted certificates of the global settings and of each profile with those it holds") {
		val shared = selfSignedDer("SharedCa")
		val sourceStore = newStore()
		val newRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		val sharedTsa = sourceStore.trust(p1, shared, TrustedCertificateType.TSA)
		val archive = archiveUseCase(inMemoryRepo(withP1), sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()
		val destStore = newStore()
		destStore.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
		destStore.trust(p1, selfSignedDer("OldTsa"), TrustedCertificateType.TSA)
		destStore.trust(p1, shared, TrustedCertificateType.CA)

		archiveUseCase(inMemoryRepo(withP1), destStore).importApp(archive).shouldBeRight()

		trusted(destStore, TrustScope.Global) shouldBe listOf(newRoot to TrustedCertificateType.CA)
		trusted(destStore, p1) shouldBe listOf(sharedTsa to TrustedCertificateType.TSA)
	}

	test("a global archive import replaces the global trusted certificates and leaves those of the profiles") {
		val sourceStore = newStore()
		val newRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		val archive = archiveUseCase(inMemoryRepo(AppConfig()), sourceStore)
			.exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val destStore = newStore()
		destStore.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
		val profileCa = destStore.trust(p1, selfSignedDer("ProfileCa"), TrustedCertificateType.CA)

		archiveUseCase(inMemoryRepo(withP1), destStore).importGlobal(archive).shouldBeRight()

		trusted(destStore, TrustScope.Global) shouldBe listOf(newRoot to TrustedCertificateType.CA)
		trusted(destStore, p1) shouldBe listOf(profileCa to TrustedCertificateType.CA)
	}

	test("a profile archive import replaces the trusted certificates of the profile it saves, under its own name or another, and leaves the rest") {
		val sourceStore = newStore()
		val imported = sourceStore.trust(p1, selfSignedDer("ImportedTsa"), TrustedCertificateType.TSA)
		val archive = archiveUseCase(inMemoryRepo(withP1), sourceStore)
			.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()
		val p2 = TrustScope.Profile("p2")
		val destRepo = inMemoryRepo(AppConfig(profiles = withP1.profiles + ("p2" to ProfileConfig(name = "p2"))))
		val destStore = newStore()
		val root = destStore.trust(TrustScope.Global, selfSignedDer("Root"), TrustedCertificateType.CA)
		destStore.trust(p1, selfSignedDer("OldP1"), TrustedCertificateType.CA)
		val oldP2 = destStore.trust(p2, selfSignedDer("OldP2"), TrustedCertificateType.CA)
		val useCase = archiveUseCase(destRepo, destStore)

		useCase.importProfile(archive).shouldBeRight() shouldBe "p1"

		trusted(destStore, p1) shouldBe listOf(imported to TrustedCertificateType.TSA)
		trusted(destStore, p2) shouldBe listOf(oldP2 to TrustedCertificateType.CA)

		useCase.importProfile(archive, overrideName = "p2").shouldBeRight() shouldBe "p2"

		trusted(destStore, p2) shouldBe listOf(imported to TrustedCertificateType.TSA)
		trusted(destStore, p1) shouldBe listOf(imported to TrustedCertificateType.TSA)
		trusted(destStore, TrustScope.Global) shouldBe listOf(root to TrustedCertificateType.CA)
	}

	test("each archive import keeps the certificates its configuration carries inline beside those it restores") {
		val sourceStore = newStore()
		val archivedRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("ArchivedRoot"), TrustedCertificateType.CA)
		val archivedTsa = sourceStore.trust(p1, selfSignedDer("ArchivedTsa"), TrustedCertificateType.TSA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val inlineDer = selfSignedDer("InlineCa")
		val inline = ValidationConfig(
			trustedCertificates = listOf(
				TrustedCertificateRef(inline = Base64.Default.encode(inlineDer), type = TrustedCertificateType.CA),
			),
		)
		val withInline = AppConfig(
			global = GlobalConfig(validation = inline),
			profiles = mapOf("p1" to ProfileConfig(name = "p1", validation = inline)),
		)
		val json = JsonConfigSerializer()
		val inlineEntry = newStore().inspect(inlineDer).shouldBeRight().fingerprint to TrustedCertificateType.CA
		val rootEntry = archivedRoot to TrustedCertificateType.CA
		val tsaEntry = archivedTsa to TrustedCertificateType.TSA

		/** [archive] with its configuration replaced by [text], which must be JSON, as the archive's own is. */
		fun withConfig(archive: ByteArray, text: String) =
			zip(unzip(archive) + ("config.json" to text.encodeToByteArray()))

		val fullStore = newStore()
		val full = withConfig(
			source.exportApp(ConfigFormat.JSON).shouldBeRight(),
			json.serializeApp(withInline).shouldBeRight(),
		)
		archiveUseCase(inMemoryRepo(AppConfig()), fullStore).importApp(full).shouldBeRight()
		trusted(fullStore, TrustScope.Global) shouldContainExactlyInAnyOrder listOf(inlineEntry, rootEntry)
		trusted(fullStore, p1) shouldContainExactlyInAnyOrder listOf(inlineEntry, tsaEntry)

		val globalStore = newStore()
		val global = withConfig(
			source.exportGlobal(ConfigFormat.JSON).shouldBeRight(),
			json.serializeGlobal(withInline.global).shouldBeRight(),
		)
		archiveUseCase(inMemoryRepo(AppConfig()), globalStore).importGlobal(global).shouldBeRight()
		trusted(globalStore, TrustScope.Global) shouldContainExactlyInAnyOrder listOf(inlineEntry, rootEntry)

		val profileStore = newStore()
		val profile = withConfig(
			source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight(),
			json.serializeProfile(withInline.profiles.getValue("p1")).shouldBeRight(),
		)
		archiveUseCase(inMemoryRepo(AppConfig()), profileStore).importProfile(profile).shouldBeRight()
		trusted(profileStore, p1) shouldContainExactlyInAnyOrder listOf(inlineEntry, tsaEntry)
	}

	test("a full export lists the certificates of a profile kept under another key than its name under both, so that importing it keeps them") {
		val repo = inMemoryRepo(AppConfig(profiles = mapOf("key" to ProfileConfig(name = "Named"))))
		val store = newStore()
		val named = store.trust(TrustScope.Profile("Named"), selfSignedDer("NamedCa"), TrustedCertificateType.CA)
		val keyed = store.trust(TrustScope.Profile("key"), selfSignedDer("KeyedTsa"), TrustedCertificateType.TSA)
		val useCase = archiveUseCase(repo, store)

		useCase.importApp(useCase.exportApp(ConfigFormat.JSON).shouldBeRight()).shouldBeRight()

		trusted(store, TrustScope.Profile("Named")) shouldBe listOf(named to TrustedCertificateType.CA)
		trusted(store, TrustScope.Profile("key")) shouldBe listOf(keyed to TrustedCertificateType.TSA)
	}

	test("the export of a profile kept under another key than its name holds the certificates of both scopes") {
		val named = TrustScope.Profile("Named")
		val keyed = TrustScope.Profile("key")
		val both = selfSignedDer("BothCa")
		val sourceStore = newStore()
		val ca = TrustedCertificateType.CA
		val tsa = TrustedCertificateType.TSA
		val expected = setOf(
			sourceStore.trust(named, selfSignedDer("NamedCa"), ca) to ca,
			sourceStore.trust(keyed, selfSignedDer("KeyedTsa"), tsa) to tsa,
			sourceStore.trust(named, both, ca) to ca,
		)
		sourceStore.trust(keyed, both, tsa)
		sourceStore.trust(p1, selfSignedDer("OtherCa"), TrustedCertificateType.CA)
		val sourceRepo = inMemoryRepo(AppConfig(profiles = withP1.profiles + ("key" to ProfileConfig(name = "Named"))))
		val archive = archiveUseCase(sourceRepo, sourceStore).exportProfile("key", ConfigFormat.JSON).shouldBeRight()

		for (name in listOf(null, "renamed")) {
			val destStore = newStore()
			val savedName = archiveUseCase(inMemoryRepo(AppConfig()), destStore)
				.importProfile(archive, overrideName = name).shouldBeRight()

			savedName shouldBe (name ?: "Named")
			trusted(destStore, TrustScope.Profile(savedName)).toSet() shouldBe expected
			destStore.scopes().shouldBeRight() shouldBe setOf(TrustScope.Profile(savedName))
		}
	}

	test("an archive import that fails to restore a certificate removes none of those the store held") {
		val failure = TrustStoreError.storageFailed(details = "disk full")
		val refused = selfSignedDer("Refused")
		val sourceStore = newStore()
		sourceStore.trust(TrustScope.Global, refused, TrustedCertificateType.CA)
		sourceStore.trust(p1, refused, TrustedCertificateType.TSA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val full = source.exportApp(ConfigFormat.JSON).shouldBeRight()
		val global = source.exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val profile = source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()

		/**
		 * Run [import] over a store that holds a certificate in the global scope and in `p1` and refuses
		 * [refused], and check that it fails with [failure] and leaves both certificates where they were.
		 */
		suspend fun failsKeepingOld(import: suspend (ConfigArchiveUseCase) -> OperationResult<*>) {
			val store = spyk(newStore())
			val oldRoot = store.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
			val oldCa = store.trust(p1, selfSignedDer("OldCa"), TrustedCertificateType.CA)
			coEvery { store.add(any(), match { it.contentEquals(refused) }, any(), any()) } returns failure.left()

			import(archiveUseCase(inMemoryRepo(withP1), store)).shouldBeLeft() shouldBe failure

			trusted(store, TrustScope.Global) shouldBe listOf(oldRoot to TrustedCertificateType.CA)
			trusted(store, p1) shouldBe listOf(oldCa to TrustedCertificateType.CA)
		}

		withClue("full") { failsKeepingOld { it.importApp(full) } }
		withClue("global") { failsKeepingOld { it.importGlobal(global) } }
		withClue("profile") { failsKeepingOld { it.importProfile(profile) } }
	}

	test("an archive import that fails to save the configuration removes none of the certificates the store held") {
		val sourceStore = newStore()
		sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		sourceStore.trust(p1, selfSignedDer("NewCa"), TrustedCertificateType.CA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val full = source.exportApp(ConfigFormat.JSON).shouldBeRight()
		val global = source.exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val profile = source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()
		val failure = ConfigurationError.saveFailed(details = "disk full")
		val failingRepo = object : ConfigRepository by inMemoryRepo(withP1) {
			override suspend fun saveConfig(config: AppConfig): OperationResult<Unit> = failure.left()
		}

		/**
		 * Run [import] with a configuration that cannot be saved over a store that holds a certificate in the
		 * global scope and in `p1`, and check that it fails with [failure] and leaves both where they were.
		 */
		suspend fun failsKeepingOld(import: suspend (ConfigArchiveUseCase) -> OperationResult<*>) {
			val store = newStore()
			val oldRoot = store.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
			val oldCa = store.trust(p1, selfSignedDer("OldCa"), TrustedCertificateType.CA)

			import(archiveUseCase(failingRepo, store)).shouldBeLeft() shouldBe failure

			trusted(store, TrustScope.Global) shouldBe listOf(oldRoot to TrustedCertificateType.CA)
			trusted(store, p1) shouldBe listOf(oldCa to TrustedCertificateType.CA)
		}

		withClue("full") { failsKeepingOld { it.importApp(full) } }
		withClue("global") { failsKeepingOld { it.importGlobal(global) } }
		withClue("profile") { failsKeepingOld { it.importProfile(profile) } }
	}

	test("an archive import that cannot find, list or remove the certificates it replaces fails with the store's error and keeps them beside those it restored") {
		val failure = TrustStoreError.storageFailed(details = "disk full")
		val sourceStore = newStore()
		val newRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		val newCa = sourceStore.trust(p1, selfSignedDer("NewCa"), TrustedCertificateType.CA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val full = source.exportApp(ConfigFormat.JSON).shouldBeRight()
		val global = source.exportGlobal(ConfigFormat.JSON).shouldBeRight()
		val profile = source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight()

		/**
		 * Run [import] over a store that holds a certificate in the global scope and in `p1` and on which
		 * [failing], the name of a store call, fails, and check that it fails with [failure] and leaves the
		 * certificate each of [replaced] held beside the one the import restored there, reading the store's
		 * files anew.
		 */
		suspend fun failsKeepingBoth(
			failing: String,
			replaced: List<TrustScope>,
			import: suspend (ConfigArchiveUseCase) -> OperationResult<*>,
		) {
			val directory = createTempDirectory(root, "archive-test")
			val store = spyk(FileTrustStore(directory))
			val old = mapOf(
				TrustScope.Global to store.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA),
				p1 to store.trust(p1, selfSignedDer("OldCa"), TrustedCertificateType.CA),
			)
			val new = mapOf(TrustScope.Global to newRoot, p1 to newCa)
			when (failing) {
				"scopes" -> coEvery { store.scopes() } returns failure.left()
				"list" -> coEvery { store.list(any()) } returns failure.left()
				else -> coEvery { store.remove(any(), any()) } returns failure.left()
			}

			import(archiveUseCase(inMemoryRepo(withP1), store)).shouldBeLeft() shouldBe failure

			for (scope in replaced) {
				trusted(FileTrustStore(directory), scope) shouldContainExactlyInAnyOrder listOf(
					old.getValue(scope) to TrustedCertificateType.CA,
					new.getValue(scope) to TrustedCertificateType.CA,
				)
			}
		}

		val both = listOf(TrustScope.Global, p1)
		withClue("full, scopes") { failsKeepingBoth("scopes", both) { it.importApp(full) } }
		withClue("full, list") { failsKeepingBoth("list", both) { it.importApp(full) } }
		withClue("full, remove") { failsKeepingBoth("remove", both) { it.importApp(full) } }
		withClue("global, remove") { failsKeepingBoth("remove", listOf(TrustScope.Global)) { it.importGlobal(global) } }
		withClue("profile, remove") { failsKeepingBoth("remove", listOf(p1)) { it.importProfile(profile) } }
	}

	test("a full, a global and a profile import refuse an archive without a trust manifest and leave the configuration and the trusted certificates as they were") {
		val sourceStore = newStore()
		sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		sourceStore.trust(p1, selfSignedDer("NewCa"), TrustedCertificateType.CA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val existing = withP1.copy(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))

		/** [archive] without the trust manifest every export writes. */
		fun withoutManifest(archive: ByteArray) = zip(unzip(archive) - "trust-manifest.json")

		val full = withoutManifest(source.exportApp(ConfigFormat.JSON).shouldBeRight())
		val global = withoutManifest(source.exportGlobal(ConfigFormat.JSON).shouldBeRight())
		val profile = withoutManifest(source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight())

		/**
		 * Run [import] over a store that holds a certificate in the global scope and in `p1`, and check that it
		 * refuses the archive for its missing manifest and leaves the configuration and both certificates as
		 * they were.
		 */
		suspend fun refusesKeepingAll(import: suspend (ConfigArchiveUseCase) -> OperationResult<*>) {
			val destRepo = inMemoryRepo(existing)
			val destStore = newStore()
			val oldRoot = destStore.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
			val oldCa = destStore.trust(p1, selfSignedDer("OldCa"), TrustedCertificateType.CA)

			val error = import(archiveUseCase(destRepo, destStore)).shouldBeLeft()

			error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
				LocalizableText.of(MessageKey.CONFIG_ARCHIVE_MISSING_MANIFEST)
			error.message shouldBe "Configuration archive is missing its trust manifest (trust-manifest.json); " +
				"it is damaged or was not written by OmniSign"
			destRepo.getCurrentConfig() shouldBe existing
			trusted(destStore, TrustScope.Global) shouldBe listOf(oldRoot to TrustedCertificateType.CA)
			trusted(destStore, p1) shouldBe listOf(oldCa to TrustedCertificateType.CA)
		}

		withClue("full") { refusesKeepingAll { it.importApp(full) } }
		withClue("global") { refusesKeepingAll { it.importGlobal(global) } }
		withClue("profile") { refusesKeepingAll { it.importProfile(profile) } }
	}

	/** [archive] with its trust manifest's fields changed by [change]. */
	fun withManifest(archive: ByteArray, change: (Map<String, JsonElement>) -> Map<String, JsonElement>): ByteArray {
		val entries = unzip(archive)
		val manifest = Json.parseToJsonElement(entries.getValue("trust-manifest.json").decodeToString()).jsonObject
		return zip(entries + ("trust-manifest.json" to JsonObject(change(manifest)).toString().encodeToByteArray()))
	}

	test("a full, a global and a profile import refuse an archive a newer version made, before reading anything else") {
		val sourceStore = newStore()
		sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		sourceStore.trust(p1, selfSignedDer("NewCa"), TrustedCertificateType.CA)
		val source = archiveUseCase(inMemoryRepo(withP1), sourceStore)
		val existing = withP1.copy(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512))
		val exports = mapOf(
			"full" to source.exportApp(ConfigFormat.JSON).shouldBeRight(),
			"global" to source.exportGlobal(ConfigFormat.JSON).shouldBeRight(),
			"profile" to source.exportProfile("p1", ConfigFormat.JSON).shouldBeRight(),
		)
		val imports = mapOf<String, suspend (ConfigArchiveUseCase, ByteArray) -> OperationResult<*>>(
			"full" to { useCase, archive -> useCase.importApp(archive) },
			"global" to { useCase, archive -> useCase.importGlobal(archive) },
			"profile" to { useCase, archive -> useCase.importProfile(archive) },
		)

		/** [archive] with a manifest of version 2 that this build could read, the rest left as it is. */
		fun sameFormat(archive: ByteArray) = withManifest(archive) { it + ("version" to JsonPrimitive(2)) }

		/**
		 * [archive] with a manifest of version 2 that adds a field this build does not know, and without the
		 * configuration entry this build looks for.
		 */
		fun newFormat(archive: ByteArray) = zip(
			unzip(withManifest(archive) { it + ("version" to JsonPrimitive(2)) + ("signers" to JsonArray(emptyList())) })
				.filterKeys { !it.startsWith("config.") } + ("configuration.json" to "{}".encodeToByteArray()),
		)

		for ((kind, export) in exports) {
			for ((variant, archive) in listOf("same format" to sameFormat(export), "new format" to newFormat(export))) {
				withClue("$kind, $variant") {
					val destRepo = inMemoryRepo(existing)
					val destStore = newStore()
					val oldRoot = destStore.trust(TrustScope.Global, selfSignedDer("OldRoot"), TrustedCertificateType.CA)
					val oldCa = destStore.trust(p1, selfSignedDer("OldCa"), TrustedCertificateType.CA)

					val error = imports.getValue(kind)(archiveUseCase(destRepo, destStore), archive).shouldBeLeft()

					error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
						LocalizableText.of(MessageKey.CONFIG_ARCHIVE_NEWER_VERSION, "2")
					error.message shouldBe "Configuration archive was made by a newer version of OmniSign " +
						"(trust manifest format 2); update OmniSign to import it"
					destRepo.getCurrentConfig() shouldBe existing
					trusted(destStore, TrustScope.Global) shouldBe listOf(oldRoot to TrustedCertificateType.CA)
					trusted(destStore, p1) shouldBe listOf(oldCa to TrustedCertificateType.CA)
				}
			}
		}
	}

	test("an archive whose trust manifest names no version, as older builds wrote it, imports as one of version 1") {
		val sourceStore = newStore()
		val newRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		val newCa = sourceStore.trust(p1, selfSignedDer("NewCa"), TrustedCertificateType.TSA)
		val export = archiveUseCase(inMemoryRepo(withP1), sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()
		val archive = withManifest(export) { it - "version" }
		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()

		archiveUseCase(destRepo, destStore).importApp(archive).shouldBeRight()

		destRepo.getCurrentConfig().profiles.shouldContainKey("p1")
		trusted(destStore, TrustScope.Global) shouldBe listOf(newRoot to TrustedCertificateType.CA)
		trusted(destStore, p1) shouldBe listOf(newCa to TrustedCertificateType.TSA)
	}

	test("an archive whose trust manifest holds a setting this version does not know is refused, saying where") {
		val export = archiveUseCase(inMemoryRepo(withP1), newStore()).exportApp(ConfigFormat.JSON).shouldBeRight()
		val archive = withManifest(export) { it + ("signers" to JsonArray(emptyList())) }
		val destRepo = inMemoryRepo(AppConfig())

		val error = archiveUseCase(destRepo, newStore()).importApp(archive).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ARCHIVE_CORRUPT_MANIFEST)
		error.details shouldBe
			"The document holds a setting at line 1, column 15 that this version of OmniSign does not know."
		destRepo.getCurrentConfig() shouldBe AppConfig()
	}

	test("an archive whose configuration and trust manifest start with a byte order mark is read as one without it") {
		/** [archive] with a byte order mark before each JSON file it holds. */
		fun marked(archive: ByteArray) = zip(
			unzip(archive).mapValues { (name, bytes) ->
				if (name.endsWith(".json")) "\uFEFF".encodeToByteArray() + bytes else bytes
			},
		)

		val sourceStore = newStore()
		val newRoot = sourceStore.trust(TrustScope.Global, selfSignedDer("NewRoot"), TrustedCertificateType.CA)
		val export = archiveUseCase(inMemoryRepo(withP1), sourceStore).exportApp(ConfigFormat.JSON).shouldBeRight()
		val destRepo = inMemoryRepo(AppConfig())
		val destStore = newStore()

		archiveUseCase(destRepo, destStore).importApp(marked(export)).shouldBeRight()

		destRepo.getCurrentConfig().profiles.shouldContainKey("p1")
		trusted(destStore, TrustScope.Global) shouldBe listOf(newRoot to TrustedCertificateType.CA)

		val newer = marked(withManifest(export) { it + ("version" to JsonPrimitive(2)) })
		archiveUseCase(destRepo, destStore).importApp(newer).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>().text shouldBe
			LocalizableText.of(MessageKey.CONFIG_ARCHIVE_NEWER_VERSION, "2")
	}
})
