package cz.pizavo.omnisign.domain.usecase

import arrow.core.right
import cz.pizavo.omnisign.data.loggedText
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * Verifies [MigrateTrustedCertificatesUseCase] reads legacy inline trusted certificates straight
 * from the on-disk config, imports them into the [FileTrustStore] under the correct scope, clears
 * the inline lists, and is a no-op when there is nothing to migrate. A config the typed model rejects
 * is never replaced by the cleared defaults, nor is one the repository cannot read for a moment, and one that
 * starts with a byte order mark is migrated.
 * A store that cannot take the certificates, as one whose index cannot be read, stops the migration
 * with the config file left as it was, while a certificate the store rejects as not a certificate
 * is skipped. The log entry about a config file that does not parse quotes no part of it.
 */
class MigrateTrustedCertificatesUseCaseTest : FunSpec({

	fun selfSignedDerBase64(cn: String): String {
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
		val der = JcaX509CertificateConverter().getCertificate(builder.build(signer)).encoded
		return Base64.encode(der)
	}

	test("migrates inline certs from the config file into the store and clears them") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val caB64 = selfSignedDerBase64("Root")
		val tsaB64 = selfSignedDerBase64("Tsa")
		configPath.writeText(
			"""
			{
			  "global": {
			    "validation": {
			      "trustedCertificates": [
			        { "name": "ca", "type": "CA", "certificateBase64": "$caB64", "subjectDN": "CN=Root" }
			      ]
			    }
			  },
			  "profiles": {
			    "p1": {
			      "name": "p1",
			      "validation": {
			        "trustedCertificates": [
			          { "name": "tsa", "type": "TSA", "certificateBase64": "$tsaB64", "subjectDN": "CN=Tsa" }
			        ]
			      }
			    }
			  }
			}
			""".trimIndent(),
		)
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 2

		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.CA
		store.list(TrustScope.Profile("p1")).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
		repo.getCurrentConfig().global.validation.trustedCertificates.shouldBeEmpty()
		repo.getCurrentConfig().profiles.getValue("p1").validation!!.trustedCertificates.shouldBeEmpty()
	}

	test("a store whose index cannot be read stops the migration and leaves the inline certs in the config file") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val text = """
			{
			  "global": {
			    "validation": {
			      "trustedCertificates": [
			        { "name": "ca", "type": "CA", "certificateBase64": "${selfSignedDerBase64("Root")}", "subjectDN": "CN=Root" }
			      ]
			    }
			  }
			}
			""".trimIndent()
		configPath.writeText(text)
		val index = dir.resolve("trusted-certs").createDirectories().resolve("contents.cbor")
		index.writeBytes(byteArrayOf(0xA1.toByte()))

		val error = MigrateTrustedCertificatesUseCase(
			FileConfigRepository(configPath),
			FileTrustStore(index.parent),
			configPath,
		)().shouldBeLeft()

		error.shouldBeInstanceOf<TrustStoreError.StorageFailed>().text shouldBe
			LocalizableText.of(MessageKey.TRUSTSTORE_INDEX_UNREADABLE, index.toAbsolutePath().toString())
		configPath.readText() shouldBe text
		index.readBytes().toList() shouldBe listOf(0xA1.toByte())
	}

	test("a configuration that cannot be read for the clearing is not saved, and the next run clears it") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		configPath.writeText(
			"""{"global": {"validation": {"trustedCertificates":
				[{"name": "ca", "type": "CA", "certificateBase64": "${selfSignedDerBase64("Root")}"}]}}}""",
		)
		val stored = AppConfig(
			global = GlobalConfig(
				validation = ValidationConfig(
					trustedCertificates = listOf(TrustedCertificateRef(type = TrustedCertificateType.CA)),
				),
			),
			profiles = mapOf("work" to ProfileConfig(name = "work")),
		)
		val repository = MomentarilyUnreadableConfigRepository(stored)
		val store = FileTrustStore(dir.resolve("trusted-certs"))
		val migrate = MigrateTrustedCertificatesUseCase(repository, store, configPath)

		migrate().shouldBeLeft() shouldBe repository.unreadable
		repository.stored shouldBe stored

		migrate().shouldBeRight()
		repository.stored shouldBe stored.copy(global = GlobalConfig())
		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.CA
	}

	test("an inline cert that another program puts in the configuration before the clearing is migrated too") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val certs = listOf("Root", "Second").map {
			val der = selfSignedDerBase64(it)
			"""{ "name": "$it", "type": "CA", "certificateBase64": "$der", "subjectDN": "CN=$it" }"""
		}

		/** Write a configuration whose global settings hold [inline] to the config file. */
		fun write(inline: List<String>) =
			configPath.writeText("""{"global": {"validation": {"trustedCertificates": [${inline.joinToString()}]}}}""")
		write(certs.take(1))
		val stored = FileConfigRepository(configPath)
		val repo = object : ConfigRepository by stored {
			override suspend fun changeConfig(change: suspend (AppConfig) -> OperationResult<AppConfig>) =
				write(certs).let { stored.changeConfig(change) }
		}
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 2

		store.list(TrustScope.Global).shouldBeRight().map { it.subjectDN.substringAfterLast(",") }
			.shouldContainExactlyInAnyOrder("CN=Root", "CN=Second")
		configPath.readText() shouldNotContain "certificateBase64"
	}

	test("an inline cert the store rejects as not a certificate is skipped, and the others are migrated and cleared") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val notACertificate = Base64.encode(byteArrayOf(1, 2, 3))
		configPath.writeText(
			"""
			{
			  "global": {
			    "validation": {
			      "trustedCertificates": [
			        { "name": "broken", "type": "CA", "certificateBase64": "$notACertificate", "subjectDN": "CN=Broken" },
			        { "name": "ca", "type": "CA", "certificateBase64": "${selfSignedDerBase64("Root")}", "subjectDN": "CN=Root" }
			      ]
			    }
			  }
			}
			""".trimIndent(),
		)
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 1

		store.list(TrustScope.Global).shouldBeRight().single().subjectDN shouldBe "O=OmniSign Test,CN=Root"
		repo.getCurrentConfig().global.validation.trustedCertificates.shouldBeEmpty()
	}

	test("inline certs in a config file that starts with a byte order mark are migrated") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val caB64 = selfSignedDerBase64("Root")
		configPath.writeText(
			"\uFEFF" + """{ "global": { "validation": { "trustedCertificates": [ { "name": "ca", "type": "CA", "certificateBase64": "$caB64" } ] } } }""",
		)
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 1

		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.CA
		repo.getCurrentConfig().global.validation.trustedCertificates.shouldBeEmpty()
	}

	test("a missing config file is a no-op") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 0
		store.list(TrustScope.Global).shouldBeRight().shouldBeEmpty()
	}

	test("the Base64 of an inline cert is read with or without its padding, and a cert with broken Base64 is skipped") {
		val configPath = createTempDirectory("migrate-test").resolve("config.json")
		val readable = listOf("TGVnYWN5IHJvb3Q=", "TGVnYWN5IFRTQQ==", "TGVnYWN5IFRTQQ", "++//")
		val broken = listOf("MIIB*broken", "TGVnYWN5IFRTQQ=", "-_-_")
		val entries = (broken + readable).joinToString {
			"""{ "name": "ca", "type": "CA", "certificateBase64": "$it", "subjectDN": "CN=Root" }"""
		}
		configPath.writeText("""{ "global": { "validation": { "trustedCertificates": [$entries] } } }""")
		val added = mutableListOf<ByteArray>()
		val store = mockk<TrustStore> {
			coEvery { add(TrustScope.Global, capture(added), any(), any()) } returns mockk<TrustedCertificate>().right()
		}

		val migrated = MigrateTrustedCertificatesUseCase(FileConfigRepository(configPath), store, configPath)()

		migrated.shouldBeRight() shouldBe readable.size
		added.map { it.toString(Charsets.ISO_8859_1) } shouldContainExactly
			listOf("Legacy root", "Legacy TSA", "Legacy TSA", "\u00FB\u00EF\u00FF")
	}

	test("a config without inline certs is a no-op") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		configPath.writeText("""{ "global": { "validation": { "trustedCertificates": [] } } }""")
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeRight() shouldBe 0
	}

	test("a config the typed model rejects is left as it was, though its certificates are migrated") {
		val dir = createTempDirectory("migrate-test")
		val configPath = dir.resolve("config.json")
		val caB64 = selfSignedDerBase64("Root")
		val text = """
			{
			  "global": {
			    "defaultHashAlgorithm": "SHA3_1024",
			    "validation": {
			      "trustedCertificates": [
			        { "name": "ca", "type": "CA", "certificateBase64": "$caB64", "subjectDN": "CN=Root" }
			      ]
			    }
			  },
			  "profiles": { "work": { "name": "work" } }
			}
			""".trimIndent()
		configPath.writeText(text)
		val repo = FileConfigRepository(configPath)
		val store = FileTrustStore(dir.resolve("trusted-certs"))

		MigrateTrustedCertificatesUseCase(repo, store, configPath)().shouldBeLeft()

		configPath.readText() shouldBe text
		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.CA
	}

	test("an account that can keep no config file, as one without a home directory, has nothing to migrate or to log") {
		val home = createTempDirectory("migrate-test").resolve("home")
		home.writeText("a file where the home directory should be")
		val configPath = home.resolve("config.json")
		val migrate = MigrateTrustedCertificatesUseCase(FileConfigRepository(configPath), mockk(), configPath)

		val logged = loggedText(MigrateTrustedCertificatesUseCase::class) { migrate().shouldBeRight() shouldBe 0 }

		logged shouldBe ""
	}

	test("the log says where a config file does not parse, without quoting the URL before that place") {
		val configPath = createTempDirectory("migrate-test").resolve("config.json")
		configPath.writeText(
			"""{"global": {"timestampServer": {"url": "https://user:secret@tsa.example.org/tsr?key=token" "x": 5}}}"""
		)
		val migrate = MigrateTrustedCertificatesUseCase(FileConfigRepository(configPath), mockk(), configPath)

		val logged = loggedText(MigrateTrustedCertificatesUseCase::class) { migrate().shouldBeRight() shouldBe 0 }

		logged shouldContain "Could not parse $configPath"
		logged shouldContain "The document is not valid JSON at line 1, column 93."
		listOf("user:", "secret", "key=", "tsa.example.org").forEach { logged shouldNotContain it }
	}
})
