package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File

/**
 * Verifies [Pkcs11CandidateCollector] filename heuristics, vendor-name derivation, proxy-path
 * recognition, the OS-source fan-out, and the candidate-enumeration cache.
 *
 * The Windows PC/SC + Calais branch ([Pkcs11PcscCalaisResolver]), the Linux libp11-kit
 * branch ([Pkcs11LibP11KitModuleResolver]) and the macOS CryptoTokenKit branch
 * ([Pkcs11CryptoTokenKitResolver]) are driven through mocks, so no PC/SC context is opened and
 * no discovery subprocess or helper command is started.  These tests cover the OS-agnostic
 * surface, the Linux module-enumeration branch, and the macOS branches.
 */
class Pkcs11CandidateCollectorTest : FunSpec({

	/** A macOS CryptoTokenKit resolver that finds nothing, without starting `security` or `pluginkit`. */
	fun noCryptoTokenKit(): Pkcs11CryptoTokenKitResolver = mockk {
		every { resolvePkcs11Libraries() } returns emptyList()
	}

	/**
	 * A collector whose Windows, Linux and macOS sources find nothing, without a PC/SC context or a
	 * subprocess.
	 */
	fun collector() = Pkcs11CandidateCollector(
		pcscCalaisResolver = mockk<Pkcs11PcscCalaisResolver> {
			every { resolvePkcs11Paths() } returns emptyList()
		},
		libP11KitModuleResolver = mockk<Pkcs11LibP11KitModuleResolver> {
			every { resolveModulePaths() } returns emptyList()
		},
		cryptoTokenKitResolver = noCryptoTokenKit(),
	)

	test("isPkcs11FileName matches known PKCS11 naming patterns") {
		val c = collector()
		c.isPkcs11FileName("eTPKCS11.dll").shouldBeTrue()
		c.isPkcs11FileName("opensc-pkcs11.dll").shouldBeTrue()
		c.isPkcs11FileName("libsofthsm2.so").shouldBeTrue()
		c.isPkcs11FileName("iidp11.dll").shouldBeTrue()
		c.isPkcs11FileName("cmP11.dll").shouldBeTrue()
		c.isPkcs11FileName("libcryptoki.so").shouldBeTrue()
		c.isPkcs11FileName("libp11.so").shouldBeTrue()
		c.isPkcs11FileName("p11-kit.so").shouldBeTrue()
		c.isPkcs11FileName("p11.dll").shouldBeTrue()
	}

	test("isPkcs11FileName rejects unrelated DLLs") {
		val c = collector()
		c.isPkcs11FileName("kernel32.dll").shouldBeFalse()
		c.isPkcs11FileName("ntdll.dll").shouldBeFalse()
		c.isPkcs11FileName("user32.dll").shouldBeFalse()
		c.isPkcs11FileName("libssl.so").shouldBeFalse()
	}

	test("isPkcs11FileName rejects Visual C++ runtime DLLs that contain p11 as a version fragment") {
		val c = collector()
		c.isPkcs11FileName("msvcp110.dll").shouldBeFalse()
		c.isPkcs11FileName("msvcp110_win.dll").shouldBeFalse()
		c.isPkcs11FileName("vcamp110.dll").shouldBeFalse()
		c.isPkcs11FileName("vcomp110.dll").shouldBeFalse()
		c.isPkcs11FileName("msvcp110d.dll").shouldBeFalse()
	}

	test("isPkcs11FileName rejects PKCS11 spy and debugging wrapper libraries") {
		val c = collector()
		c.isPkcs11FileName("pkcs11-spy.so").shouldBeFalse()
		c.isPkcs11FileName("pkcs11-spy.dll").shouldBeFalse()
		c.isPkcs11FileName("pkcs11spy.so").shouldBeFalse()
		c.isPkcs11FileName("PKCS11-SPY.DLL").shouldBeFalse()
		c.isPkcs11FileName("p11-spy.so").shouldBeFalse()
		c.isPkcs11FileName("p11spy.dll").shouldBeFalse()
	}

	test("isPkcs11FileName matches YubiKey YKCS11 library") {
		collector().isPkcs11FileName("libykcs11.so").shouldBeTrue()
		collector().isPkcs11FileName("libykcs11.dylib").shouldBeTrue()
	}

	test("isPkcs11FileName matches SafeNet eTPkcs11 library") {
		collector().isPkcs11FileName("libeTPkcs11.so").shouldBeTrue()
		collector().isPkcs11FileName("eTPKCS11.dll").shouldBeTrue()
	}

	test("isSpyLibrary recognises known spy library filenames") {
		val c = collector()
		c.isSpyLibrary("pkcs11-spy.so").shouldBeTrue()
		c.isSpyLibrary("pkcs11-spy.dll").shouldBeTrue()
		c.isSpyLibrary("pkcs11spy.so").shouldBeTrue()
		c.isSpyLibrary("p11-spy.so").shouldBeTrue()
		c.isSpyLibrary("p11spy.dll").shouldBeTrue()
	}

	test("isSpyLibrary rejects real PKCS11 middleware") {
		val c = collector()
		c.isSpyLibrary("opensc-pkcs11.so").shouldBeFalse()
		c.isSpyLibrary("eTPKCS11.dll").shouldBeFalse()
		c.isSpyLibrary("libsofthsm2.so").shouldBeFalse()
	}

	test("deriveMiddlewareName identifies SafeNet eToken paths") {
		val c = collector()
		c.deriveMiddlewareName("C:\\Windows\\System32\\eTPKCS11.dll") shouldBe "SafeNet eToken"
		c.deriveMiddlewareName("/usr/lib/libeTPkcs11.so") shouldBe "SafeNet eToken"
	}

	test("deriveMiddlewareName identifies Gemalto IDPrime paths") {
		val c = collector()
		c.deriveMiddlewareName("C:\\Windows\\System32\\gclib.dll") shouldBe "Thales/Gemalto IDPrime"
		c.deriveMiddlewareName("/usr/lib/libgclib.so") shouldBe "Thales/Gemalto IDPrime"
	}

	test("deriveMiddlewareName identifies OpenSC paths") {
		val c = collector()
		c.deriveMiddlewareName("/usr/lib/opensc-pkcs11.so") shouldBe "OpenSC"
		c.deriveMiddlewareName("C:\\Windows\\System32\\opensc-pkcs11.dll") shouldBe "OpenSC"
	}

	test("deriveMiddlewareName identifies YubiKey YKCS11 paths") {
		val c = collector()
		c.deriveMiddlewareName("/usr/lib/libykcs11.so") shouldBe "YubiKey (YKCS11)"
		c.deriveMiddlewareName("/usr/local/lib/libykcs11.dylib") shouldBe "YubiKey (YKCS11)"
	}

	test("deriveMiddlewareName falls back to filename for unknown libraries") {
		collector().deriveMiddlewareName("C:\\Some\\Path\\acme-token.dll") shouldBe "acme-token.dll"
	}

	test("discoverViaOs returns empty list without throwing on unknown OS") {
		runCatching { collector().discoverViaOs(os = "haiku", jvmIs64Bit = true) }
			.isSuccess.shouldBeTrue()
	}

	test("discoverViaOs on Linux resolves libp11-kit modules and names them") {
		val opensc = File.createTempFile("opensc-pkcs11", ".so").also { it.deleteOnExit() }
		val resolver = mockk<Pkcs11LibP11KitModuleResolver> {
			every { resolveModulePaths() } returns listOf(opensc.absolutePath)
		}
		val c = Pkcs11CandidateCollector(
			pcscCalaisResolver = mockk(),
			libP11KitModuleResolver = resolver,
			cryptoTokenKitResolver = noCryptoTokenKit(),
		)

		val result = c.discoverViaOs(os = "linux", jvmIs64Bit = true)

		result.shouldHaveSize(1)
		result.first().first shouldBe "OpenSC"
		result.first().second shouldBe opensc.absolutePath
	}

	test("discoverViaOs on macOS offers the CryptoTokenKit bridge the resolver finds, and only on macOS") {
		val bridge = "macOS Smart Card (PC/SC)" to "/usr/lib/ssh-keychain.dylib"
		val cryptoTokenKit = mockk<Pkcs11CryptoTokenKitResolver> {
			every { resolvePkcs11Libraries() } returns listOf(bridge)
		}
		val c = Pkcs11CandidateCollector(
			pcscCalaisResolver = mockk { every { resolvePkcs11Paths() } returns emptyList() },
			libP11KitModuleResolver = mockk { every { resolveModulePaths() } returns emptyList() },
			cryptoTokenKitResolver = cryptoTokenKit,
		)

		c.discoverViaOs(os = "mac os x", jvmIs64Bit = true).first() shouldBe bridge
		c.discoverViaOs(os = "windows 11", jvmIs64Bit = true).shouldBeEmpty()
		c.discoverViaOs(os = "linux", jvmIs64Bit = true).shouldBeEmpty()
		verify(exactly = 1) { cryptoTokenKit.resolvePkcs11Libraries() }
	}

	test("discoverViaP11KitProxy returns empty list when no proxy path exists") {
		val result = collector().discoverViaP11KitProxy(proxyPaths = listOf("/tmp/nonexistent-p11-proxy.so"))
		result.shouldBeEmpty()
	}

	test("discoverViaP11KitProxy returns first existing proxy path") {
		val proxyFile = File.createTempFile("p11-kit-proxy", ".so").also { it.deleteOnExit() }

		val result = collector().discoverViaP11KitProxy(
			proxyPaths = listOf("/tmp/nonexistent.so", proxyFile.absolutePath),
		)

		result.shouldHaveSize(1)
		result.first().first shouldBe "p11-kit Proxy"
		result.first().second shouldBe proxyFile.absolutePath
	}

	test("collectCandidates caches its result so a second call returns the same instance") {
		val lib = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val c = collector()

		val first = c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))
		val second = c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))

		(first === second) shouldBe true
	}

	test("invalidateCandidates forces collectCandidates to re-enumerate") {
		val lib = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val c = collector()

		val first = c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))
		c.invalidateCandidates()
		val second = c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))

		(first === second) shouldBe false
		first shouldBe second
	}

	test("collectCandidates does not cache a list an invalidation overtook, so the next call collects again") {
		val lib = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val c = spyk(collector())
		var collections = 0
		every { c.discoverViaOs(any(), any()) } answers {
			if (++collections == 1) c.invalidateCandidates()
			emptyList()
		}

		c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))
		c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))

		collections shouldBe 2
	}

	test("collectCandidates uses distinct cache entries for different user-library inputs") {
		val lib1 = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val lib2 = File.createTempFile("opensc", ".dll").also { it.deleteOnExit() }
		val c = collector()

		val first = c.collectCandidates(userPkcs11Libraries = listOf("a" to lib1.absolutePath))
		val second = c.collectCandidates(userPkcs11Libraries = listOf("b" to lib2.absolutePath))

		(first === second) shouldBe false
	}

	test("candidateRank follows the candidate list collected last, from the cache or anew") {
		val first = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val second = File.createTempFile("opensc-pkcs11", ".dll").also { it.deleteOnExit() }
		val forward = listOf("First" to first.absolutePath, "Second" to second.absolutePath)
		val c = collector()

		c.collectCandidates(userPkcs11Libraries = forward)
		c.candidateRank(first.absolutePath) shouldBeLessThan c.candidateRank(second.absolutePath)

		c.collectCandidates(userPkcs11Libraries = forward.reversed())
		c.candidateRank(second.absolutePath) shouldBeLessThan c.candidateRank(first.absolutePath)

		c.collectCandidates(userPkcs11Libraries = forward)
		c.candidateRank(first.absolutePath) shouldBeLessThan c.candidateRank(second.absolutePath)
	}

	test("candidateRank puts a path the last candidate list lacks after every candidate") {
		val lib = File.createTempFile("eTPKCS11", ".dll").also { it.deleteOnExit() }
		val c = collector()

		c.candidateRank(lib.absolutePath) shouldBe Int.MAX_VALUE
		c.collectCandidates(userPkcs11Libraries = listOf("Test" to lib.absolutePath))
		c.candidateRank(lib.absolutePath) shouldBeLessThan Int.MAX_VALUE
		c.candidateRank(File(lib.parentFile, "absent-pkcs11.dll").absolutePath) shouldBe Int.MAX_VALUE
	}

	test("collectCandidates keeps one candidate for a library two paths spell differently") {
		val dir = File.createTempFile("pkcs11-alias", "").also { it.delete(); it.mkdirs() }
		try {
			File(dir, "sub").mkdirs()
			val library = File(dir, "vendor-pkcs11.dll").also { it.createNewFile() }
			val throughParent = File(File(File(dir, "sub"), ".."), "vendor-pkcs11.dll").absolutePath

			val candidates = collector().collectCandidates(
				userPkcs11Libraries = listOf("Direct" to library.absolutePath, "Through sub" to throughParent),
			)

			candidates.filter { (_, path) -> File(path).canonicalPath == library.canonicalPath } shouldBe
				listOf("Direct" to library.absolutePath)
		} finally {
			dir.deleteRecursively()
		}
	}

	test("collectCandidates keeps one candidate for two cases of a library path on Windows").config(
		enabledIf = { System.getProperty("os.name").lowercase().contains("win") },
	) {
		val library = File.createTempFile("Vendor-PKCS11", ".dll").also { it.deleteOnExit() }

		val candidates = collector().collectCandidates(
			userPkcs11Libraries = listOf(
				"As created" to library.absolutePath,
				"Lower case" to library.absolutePath.lowercase(),
			),
		)

		val sameFile = candidates.filter { (_, path) ->
			File(path).canonicalPath.equals(library.canonicalPath, ignoreCase = true)
		}
		sameFile shouldBe listOf("As created" to library.absolutePath)
	}

	test("libraryKey resolves an existing library to its real path") {
		val dir = File.createTempFile("pkcs11-key", "").also { it.delete(); it.mkdirs() }
		try {
			File(dir, "sub").mkdirs()
			val library = File(dir, "vendor-pkcs11.so").also { it.createNewFile() }
			val throughParent = File(File(File(dir, "sub"), ".."), "vendor-pkcs11.so").absolutePath

			collector().libraryKey(throughParent, "linux") shouldBe library.toPath().toRealPath().toString()
		} finally {
			dir.deleteRecursively()
		}
	}

	test("libraryKey folds the case of a path it cannot resolve only on Windows") {
		val missing = File.createTempFile("Missing-PKCS11", ".dll").also { it.delete() }.absolutePath
		val c = collector()

		c.libraryKey(missing, "windows 11") shouldBe missing.lowercase()
		c.libraryKey(missing, "linux") shouldBe missing
	}
})
