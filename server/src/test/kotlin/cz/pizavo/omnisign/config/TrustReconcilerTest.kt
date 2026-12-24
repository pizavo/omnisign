package cz.pizavo.omnisign.config

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateRef
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.nio.file.Path
import java.security.KeyStore
import kotlin.io.encoding.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.time.Instant

/**
 * Verifies [TrustReconciler] imports declared references, checks the fingerprint pin before it
 * stores a certificate, decodes wrapped inline Base64, references a stored copy when the source is
 * gone and reports why that fails, clears scopes the configuration drops, and rejects malformed
 * entries. One test runs it on a real [FileTrustStore] whose index cannot be read, and the tests of
 * which stored copy a gone source stands for run it on a real store boot after boot, while the file
 * at a path changes from one certificate of the end-to-end signer's chain to the other.
 */
class TrustReconcilerTest : FunSpec({

	val trustStore: TrustStore = mockk()
	val reconciler = TrustReconciler(trustStore)
	val root = tempdir().toPath()

	beforeTest { clearMocks(trustStore) }

	/** A stored CA certificate with [fingerprint]. */
	fun anchor(fingerprint: String) = TrustedCertificate(
		fingerprint = fingerprint,
		subjectDN = "CN=Test",
		notBefore = Instant.fromEpochMilliseconds(0),
		notAfter = Instant.fromEpochMilliseconds(0),
		type = TrustedCertificateType.CA,
	)

	/** A configuration that declares [refs] as the trusted certificates of the global scope. */
	fun globalConfig(vararg refs: TrustedCertificateRef) =
		AppConfig(global = GlobalConfig(validation = ValidationConfig(trustedCertificates = refs.toList())))

	/** A new empty directory below [root]. */
	fun newDir() = createTempDirectory(root, "reconcile")

	val chain = KeyStore.getInstance("PKCS12").run {
		TrustReconcilerTest::class.java.getResourceAsStream("/e2e/signer.test.p12")!!
			.use { load(it, "test1234".toCharArray()) }
		getCertificateChain("key").map { it.encoded }
	}
	val rotatedOut = chain.first()
	val current = chain.last()
	val fromFile = TrustedCertificateRef(path = "ca.pem", type = TrustedCertificateType.CA)
	val keptInline = TrustedCertificateRef(inline = Base64.Default.encode(rotatedOut), type = TrustedCertificateType.CA)

	/**
	 * Configuration whose global scope declares [global], beside the [profiles], each given as its
	 * name and the references it declares.
	 */
	fun configOf(global: List<TrustedCertificateRef>, vararg profiles: Pair<String, List<TrustedCertificateRef>>) =
		AppConfig(
			global = GlobalConfig(validation = ValidationConfig(trustedCertificates = global)),
			profiles = profiles.associate { (name, refs) ->
				name to ProfileConfig(name = name, validation = ValidationConfig(trustedCertificates = refs))
			},
		)

	/** Reconcile [config], whose files are in [configDir], into the store in [storeDir], as a server boot does. */
	suspend fun boot(storeDir: Path, configDir: Path, config: AppConfig) =
		TrustReconciler(FileTrustStore(storeDir)).reconcile(config, configDir)

	/** The fingerprints [scope] references in the store in [storeDir], read as the next boot reads them. */
	suspend fun referencedIn(storeDir: Path, scope: TrustScope): List<String> =
		FileTrustStore(storeDir).list(scope).getOrNull().shouldNotBeNull().map { it.fingerprint }

	/** The fingerprint the store gives the certificate [der]. */
	suspend fun fingerprintOf(der: ByteArray): String =
		FileTrustStore(newDir()).inspect(der).getOrNull().shouldNotBeNull().fingerprint

	test("imports a path-based reference into the global scope") {
		val dir = newDir()
		dir.resolve("ca.pem").writeBytes(byteArrayOf(1, 2, 3))
		coEvery { trustStore.add(any(), any(), any(), any()) } returns anchor("sha256-aa").right()
		coEvery { trustStore.scopes() } returns setOf(TrustScope.Global).right()
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(anchor("sha256-aa")).right()

		reconciler.reconcile(globalConfig(TrustedCertificateRef(path = "ca.pem", type = TrustedCertificateType.CA)), dir)

		coVerify { trustStore.add(TrustScope.Global, any(), TrustedCertificateType.CA, "ca.pem") }
	}

	test("a fingerprint pin mismatch aborts startup before the certificate is stored") {
		val dir = newDir()
		dir.resolve("ca.pem").writeBytes(byteArrayOf(1, 2, 3))
		coEvery { trustStore.inspect(any()) } returns anchor("sha256-real").right()

		val failure = shouldThrow<IllegalStateException> {
			reconciler.reconcile(
				globalConfig(
					TrustedCertificateRef(path = "ca.pem", type = TrustedCertificateType.CA, fingerprint = "sha256-pinned"),
				),
				dir,
			)
		}

		failure.message shouldContain "declared fingerprint sha256-pinned but the certificate is sha256-real"
		coVerify(exactly = 0) { trustStore.add(any(), any(), any(), any()) }
	}

	test("a certificate that matches its pin is imported") {
		val dir = newDir()
		dir.resolve("ca.pem").writeBytes(byteArrayOf(1, 2, 3))
		coEvery { trustStore.inspect(any()) } returns anchor("sha256-pin").right()
		coEvery { trustStore.add(any(), any(), any(), any()) } returns anchor("sha256-pin").right()
		coEvery { trustStore.scopes() } returns setOf(TrustScope.Global).right()
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(anchor("sha256-pin")).right()

		reconciler.reconcile(
			globalConfig(TrustedCertificateRef(path = "ca.pem", type = TrustedCertificateType.CA, fingerprint = "sha256-pin")),
			dir,
		)

		coVerify { trustStore.add(TrustScope.Global, any(), TrustedCertificateType.CA, "ca.pem") }
	}

	test("an inline certificate wrapped over several lines, as a YAML block holds a PEM body, is decoded") {
		val dir = newDir()
		var imported: ByteArray? = null
		coEvery { trustStore.add(any(), any(), any(), any()) } answers {
			imported = secondArg()
			anchor("sha256-inline").right()
		}
		coEvery { trustStore.scopes() } returns setOf(TrustScope.Global).right()
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(anchor("sha256-inline")).right()

		reconciler.reconcile(
			globalConfig(TrustedCertificateRef(inline = "AQID\n  BAU\r\n", type = TrustedCertificateType.CA)),
			dir,
		)

		imported?.toList() shouldBe listOf<Byte>(1, 2, 3, 4, 5)
	}

	test("inline Base64 that does not decode aborts startup") {
		val dir = newDir()

		val failure = shouldThrow<IllegalStateException> {
			reconciler.reconcile(globalConfig(TrustedCertificateRef(inline = "AQ*D", type = TrustedCertificateType.CA)), dir)
		}

		failure.message shouldContain "invalid Base64"
	}

	test("references the stored copy when the source file is gone") {
		val dir = newDir()
		coEvery { trustStore.reference(any(), any(), any()) } returns Unit.right()
		coEvery { trustStore.scopes() } returns setOf(TrustScope.Global).right()
		coEvery { trustStore.list(TrustScope.Global) } returns listOf(anchor("sha256-pin")).right()

		reconciler.reconcile(
			globalConfig(
				TrustedCertificateRef(path = "gone.pem", type = TrustedCertificateType.TSA, fingerprint = "sha256-pin"),
			),
			dir,
		)

		coVerify { trustStore.reference(TrustScope.Global, "sha256-pin", TrustedCertificateType.TSA) }
	}

	test("a source that is gone with no stored copy left aborts startup saying so") {
		val dir = newDir()
		coEvery { trustStore.reference(any(), any(), any()) } returns
			TrustStoreError.noStoredCertificate("sha256-pin", TrustScope.Global).left()

		val failure = shouldThrow<IllegalStateException> {
			reconciler.reconcile(
				globalConfig(TrustedCertificateRef(path = "gone.pem", type = TrustedCertificateType.CA, fingerprint = "sha256-pin")),
				dir,
			)
		}

		failure.message shouldContain "the source gone.pem is gone and no stored copy exists for sha256-pin"
	}

	test("a stored copy the store cannot reference for another reason aborts startup with the store's own message") {
		val dir = newDir()
		val unreadable = TrustStoreError.indexUnreadable("/srv/trusted-certs/contents.cbor")
		coEvery { trustStore.reference(any(), any(), any()) } returns unreadable.left()

		val failure = shouldThrow<IllegalStateException> {
			reconciler.reconcile(
				globalConfig(TrustedCertificateRef(path = "gone.pem", type = TrustedCertificateType.CA, fingerprint = "sha256-pin")),
				dir,
			)
		}

		failure.message shouldContain unreadable.message
		failure.message shouldNotContain "no stored copy"
	}

	test("a gone source file stands for the certificate the scope last took from it, not one the file held before") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")
		val declared = configOf(listOf(fromFile), "archive" to listOf(keptInline))

		file.writeBytes(rotatedOut)
		boot(storeDir, configDir, declared)
		file.writeBytes(current)
		boot(storeDir, configDir, declared)
		file.deleteExisting()
		boot(storeDir, configDir, declared)

		referencedIn(storeDir, TrustScope.Global) shouldBe listOf(fingerprintOf(current))
		FileTrustStore(storeDir).resolve(TrustScope.Global).getOrNull().shouldNotBeNull()
			.map { it.der.toList() } shouldBe listOf(current.toList())
	}

	test("a gone source file stands for the certificate that came from it, not for another one the scope holds") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")

		file.writeBytes(current)
		boot(storeDir, configDir, configOf(listOf(fromFile)))
		file.deleteExisting()
		boot(storeDir, configDir, configOf(listOf(keptInline, fromFile)))

		referencedIn(storeDir, TrustScope.Global) shouldContainExactlyInAnyOrder
			listOf(fingerprintOf(rotatedOut), fingerprintOf(current))
	}

	test("a gone source file aborts startup, changing nothing, when the scope holds two certificates from it") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")
		val legacy = TrustedCertificateRef(path = "legacy.pem", type = TrustedCertificateType.CA)
		val declared = configOf(listOf(fromFile, legacy))

		file.writeBytes(rotatedOut)
		boot(storeDir, configDir, configOf(listOf(fromFile)))
		file.writeBytes(current)
		configDir.resolve("legacy.pem").writeBytes(rotatedOut)
		boot(storeDir, configDir, declared)
		file.deleteExisting()
		val failure = shouldThrow<IllegalStateException> { boot(storeDir, configDir, declared) }

		failure.message shouldContain "2 stored certificates came from it"
		failure.message shouldContain fingerprintOf(rotatedOut)
		failure.message shouldContain fingerprintOf(current)
		referencedIn(storeDir, TrustScope.Global) shouldContainExactlyInAnyOrder
			listOf(fingerprintOf(current), fingerprintOf(rotatedOut))
	}

	test("a gone source file stands, in a scope new to it, for the one certificate that came from it") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")

		file.writeBytes(current)
		boot(storeDir, configDir, configOf(listOf(fromFile)))
		file.deleteExisting()
		boot(storeDir, configDir, configOf(listOf(fromFile), "p" to listOf(fromFile)))

		referencedIn(storeDir, TrustScope.Global) shouldBe listOf(fingerprintOf(current))
		referencedIn(storeDir, TrustScope.Profile("p")) shouldBe listOf(fingerprintOf(current))
	}

	test("a gone source file aborts startup in a scope new to it when two certificates came from it") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")
		val declared = configOf(listOf(fromFile), "archive" to listOf(keptInline))

		file.writeBytes(rotatedOut)
		boot(storeDir, configDir, declared)
		file.writeBytes(current)
		boot(storeDir, configDir, declared)
		file.deleteExisting()
		val failure = shouldThrow<IllegalStateException> {
			boot(
				storeDir,
				configDir,
				configOf(listOf(fromFile), "archive" to listOf(keptInline), "p" to listOf(fromFile)),
			)
		}

		failure.message shouldContain "2 stored certificates came from it"
		referencedIn(storeDir, TrustScope.Profile("p")) shouldBe emptyList()
		referencedIn(storeDir, TrustScope.Global) shouldBe listOf(fingerprintOf(current))
	}

	test("a gone source file with no pin and no certificate from it in the store aborts startup saying so") {
		val configDir = newDir()
		val storeDir = newDir()

		val failure = shouldThrow<IllegalStateException> { boot(storeDir, configDir, configOf(listOf(fromFile))) }

		failure.message shouldContain "its source file is gone, no fingerprint is pinned, and no stored copy records it"
	}

	test("a stored copy that is missing or damaged is written anew at the next boot from what declares it") {
		listOf<(Path) -> Unit>({ it.deleteExisting() }, { it.writeBytes(byteArrayOf(1, 2, 3)) }).forEach { spoil ->
			val configDir = newDir()
			val storeDir = newDir()
			val declared = configOf(listOf(fromFile, keptInline))
			configDir.resolve("ca.pem").writeBytes(current)
			boot(storeDir, configDir, declared)
			storeDir.listDirectoryEntries("*.der").forEach(spoil)

			FileTrustStore(storeDir).resolve(TrustScope.Global).isLeft() shouldBe true
			boot(storeDir, configDir, declared)

			FileTrustStore(storeDir).resolve(TrustScope.Global).getOrNull().shouldNotBeNull()
				.map { it.der.toList() } shouldContainExactlyInAnyOrder listOf(current.toList(), rotatedOut.toList())
		}
	}

	test("a gone source file whose stored copy is missing aborts startup, naming that certificate and no other") {
		val configDir = newDir()
		val storeDir = newDir()
		val file = configDir.resolve("ca.pem")
		val declared = configOf(listOf(fromFile), "archive" to listOf(keptInline))
		file.writeBytes(rotatedOut)
		boot(storeDir, configDir, declared)
		file.writeBytes(current)
		boot(storeDir, configDir, declared)
		file.deleteExisting()
		storeDir.resolve("${fingerprintOf(current)}.der").deleteExisting()

		val failure = shouldThrow<IllegalStateException> { boot(storeDir, configDir, declared) }

		failure.message shouldContain "no stored copy exists for ${fingerprintOf(current)}"
	}

	test("a real store whose index cannot be read aborts startup with its own message and leaves the directory as it is") {
		val dir = newDir()
		val index = dir.resolve("contents.cbor")
		index.writeBytes(byteArrayOf(0xA1.toByte()))

		val failure = shouldThrow<IllegalStateException> {
			TrustReconciler(FileTrustStore(dir)).reconcile(AppConfig(), dir)
		}

		failure.message shouldContain "enumerate trust scopes"
		failure.message shouldContain index.toAbsolutePath().toString()
		dir.listDirectoryEntries().map { it.name } shouldBe listOf("contents.cbor")
		index.readBytes().toList() shouldBe listOf(0xA1.toByte())
	}

	test("clears a scope the configuration no longer declares") {
		val dir = newDir()
		coEvery { trustStore.scopes() } returns setOf(TrustScope.Global, TrustScope.Profile("old")).right()
		coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
		coEvery { trustStore.clearProfileScope("old") } returns Unit.right()

		reconciler.reconcile(AppConfig(global = GlobalConfig()), dir)

		coVerify { trustStore.clearProfileScope("old") }
	}

	test("rejects an entry that sets both path and inline") {
		val dir = newDir()
		shouldThrow<IllegalStateException> {
			reconciler.reconcile(
				globalConfig(TrustedCertificateRef(path = "a.pem", inline = "AAAA", type = TrustedCertificateType.CA)),
				dir,
			)
		}
	}
})
