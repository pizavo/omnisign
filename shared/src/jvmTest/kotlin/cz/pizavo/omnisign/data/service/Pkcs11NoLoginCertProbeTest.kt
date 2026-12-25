package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.security.auth.callback.CallbackHandler
import javax.security.auth.callback.PasswordCallback
import javax.security.auth.login.LoginException

/**
 * Verifies that [Pkcs11NoLoginCertProbe] never logs in to a token: a missing library short-circuits without touching
 * the security provider; a token that requires a login is reported as needing one and is sent no PIN; a token that
 * takes its PIN on its own pad is not asked to log in, so its pad never prompts; and a token that requires no login
 * is listed. It also verifies that the inline configuration names the library whole, whatever characters its path
 * holds, read back by the JDK's own parser ([libraryReadBySunPkcs11]), and by its short path where the JDK cannot hand
 * its own to Windows ([SunPkcs11LibraryNames]).
 *
 * The tokens are [FakeTokenKeyStore]s, which log in on load as SunPKCS#11's key store does in JDK 25
 * (`P11KeyStore.engineLoad` and `login`, and `SunPKCS11.login`), honouring `keyStoreCompatibilityMode` from the inline
 * configuration the probe passes, and record each `C_Login` they would call instead of calling one.
 */
class Pkcs11NoLoginCertProbeTest : FunSpec({

	/**
	 * A token's key store that logs in on load as SunPKCS#11's does, recording in [logins] the PIN of every `C_Login` it
	 * would call, `null` for a login on the token's own pad.
	 *
	 * @property loginRequired Whether the token reports `CKF_LOGIN_REQUIRED`.
	 * @property protectedPath Whether the token reports `CKF_PROTECTED_AUTHENTICATION_PATH`, taking its PIN on its pad.
	 * @property entries The token's entries, by alias, visible once the key store has loaded.
	 */
	class FakeTokenKeyStore(
		private val loginRequired: Boolean,
		private val protectedPath: Boolean,
		private val entries: Map<String, Certificate?> = emptyMap(),
	) : KeyStoreSpi() {

		/** The inline SunPKCS#11 configuration the key store was opened with. */
		var configuration = ""

		/** The PIN of each `C_Login` the key store would have called, `null` for a login on the pad. */
		val logins = mutableListOf<String?>()

		override fun engineLoad(stream: InputStream?, password: CharArray?) =
			login(password?.let { pin -> CallbackHandler { (it.single() as PasswordCallback).password = pin } })

		override fun engineLoad(param: KeyStore.LoadStoreParameter?) =
			login(
				when (val protection = param?.protectionParameter) {
					is KeyStore.CallbackHandlerProtection -> protection.callbackHandler
					is KeyStore.PasswordProtection -> protection.password?.let { pin ->
						CallbackHandler { (it.single() as PasswordCallback).password = pin }
					}
					else -> throw IllegalArgumentException("unsupported ProtectionParameter")
				},
			)

		/**
		 * Log in with [handler] as `P11KeyStore.login` and `SunPKCS11.login` do, wrapping a refusal as
		 * `P11KeyStore.engineLoad` does.
		 */
		private fun login(handler: CallbackHandler?) {
			try {
				val compatibilityMode = "keyStoreCompatibilityMode=false" !in configuration
				if (protectedPath && handler != null && !compatibilityMode) {
					throw LoginException("can not specify password if token supports protected authentication path")
				}
				if (!loginRequired) return
				if (protectedPath) {
					logins += null
					return
				}
				if (handler == null) {
					throw LoginException(
						"no password provided, and no callback handler available for retrieving password",
					)
				}
				val request = PasswordCallback("PKCS11 Token Password: ", false)
				try {
					handler.handle(arrayOf(request))
				} catch (e: Exception) {
					throw LoginException("Unable to perform password callback").apply { initCause(e) }
				}
				logins += request.password?.concatToString()
			} catch (e: LoginException) {
				throw IOException("load failed", e)
			}
		}

		override fun engineAliases(): Enumeration<String> = Collections.enumeration(entries.keys)
		override fun engineContainsAlias(alias: String?): Boolean = alias in entries
		override fun engineSize(): Int = entries.size
		override fun engineGetCertificate(alias: String?): Certificate? = entries[alias]
		override fun engineIsKeyEntry(alias: String?): Boolean = false
		override fun engineIsCertificateEntry(alias: String?): Boolean = alias in entries
		override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
		override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
		override fun engineGetCreationDate(alias: String?): Date? = null
		override fun engineGetCertificateAlias(cert: Certificate?): String? = null
		override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) =
			throw UnsupportedOperationException()
		override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) =
			throw UnsupportedOperationException()
		override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) =
			throw UnsupportedOperationException()
		override fun engineDeleteEntry(alias: String?) = throw UnsupportedOperationException()
		override fun engineStore(stream: OutputStream?, password: CharArray?) = throw UnsupportedOperationException()
	}

	val provider = object : Provider("FakePkcs11", "1.0", "A provider whose key stores are fake tokens") {}

	/** A probe whose key store is [token], opened with the configuration the probe passes. */
	fun probeOver(token: FakeTokenKeyStore, libraryNames: SunPkcs11LibraryNames = SunPkcs11LibraryNames()) =
		Pkcs11NoLoginCertProbe(
			openKeyStore = { config ->
				token.configuration = config
				object : KeyStore(token, provider, "PKCS11") {}
			},
			libraryNames = libraryNames,
		)

	/** The names of libraries on a Czech Windows, which gives each file [shortPath] as its short path. */
	fun namesOnCzechWindows(shortPath: String?) =
		SunPkcs11LibraryNames(onWindows = true, ansiCodePage = { 1250 }, shortPath = { shortPath })

	/** An empty file standing in for a library, in a folder with letters outside ASCII. */
	fun libraryOutsideAscii(): String =
		tempdir().resolve("Jiří").apply { mkdirs() }.resolve("token.dll").apply { writeText("") }.path

	/** An existing file standing in for a PKCS#11 library, which no fake token loads. */
	fun library(): String = tempfile("fake-pkcs11", ".dll").absolutePath

	test("enumerate reports not-loaded for a missing library without invoking SunPKCS11") {
		var opened = false
		val result = Pkcs11NoLoginCertProbe(openKeyStore = { opened = true; null }).enumerate(
			tokenName = "Phantom Token",
			libraryPath = "/does/not/exist/eTPKCS11.dll",
			slotId = 3L,
		)

		result.loaded shouldBe false
		result.error!! shouldContain "library not found"
		result.entries.shouldBeEmpty()
		result.tokenName shouldBe "Phantom Token"
		result.libraryPath shouldBe "/does/not/exist/eTPKCS11.dll"
		result.slotId shouldBe 3L
		opened shouldBe false
	}

	test("the configuration names a library whole, whatever characters its path holds") {
		val paths = listOf(
			"C:\\Program Files (x86)\\nCipher\\#1\\Tomáš\\cknfast.dll",
			"C:\\Users\\Tomáš\\AppData\\Roaming\\omnisign\\pkcs11\\newlib.dll",
			"/opt/a \"quoted\" name/back\\slash.so",
			"/opt/line\nfeed and\rreturn.so",
		)

		val probe = Pkcs11NoLoginCertProbe(libraryNames = SunPkcs11LibraryNames(onWindows = false))

		paths.map { libraryReadBySunPkcs11(probe.buildInlineConfig("Card", it, 1L)) } shouldBe paths
	}

	test("the key store is opened with the configuration of the library the probe was given") {
		val folder = tempdir().resolve("Program Files (x86) #1").resolve("new").apply { mkdirs() }
		val library = folder.resolve("lib.dll").apply { writeText("") }.absolutePath
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false)

		probeOver(token).enumerate("Open token", library, 1L).loaded shouldBe true

		libraryReadBySunPkcs11(token.configuration) shouldBe library
	}

	test("a library whose path the JDK cannot name to Windows is opened at its short path, and reported by its own") {
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false)
		val library = libraryOutsideAscii()

		val result = probeOver(token, namesOnCzechWindows("C:\\JI10BB~1\\token.dll")).enumerate("Card", library, 1L)

		result.loaded shouldBe true
		result.libraryPath shouldBe library
		libraryReadBySunPkcs11(token.configuration) shouldBe "C:\\JI10BB~1\\token.dll"
	}

	test("a library that the JDK can load by no name is reported with the reason, and no key store is opened") {
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false)

		val result = probeOver(token, namesOnCzechWindows(null)).enumerate("Card", libraryOutsideAscii(), 1L)

		result.loaded shouldBe false
		result.error!! shouldContain "characters outside ASCII"
		token.configuration shouldBe ""
	}

	test("a library that loses its short path while the probe runs is not opened at its full path") {
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false)
		val shortPaths = ArrayDeque(listOf("C:\\JI10BB~1\\token.dll", null))
		val names = SunPkcs11LibraryNames(
			onWindows = true, ansiCodePage = { 1250 }, shortPath = { shortPaths.removeFirst() },
		)

		val result = probeOver(token, names).enumerate("Card", libraryOutsideAscii(), 1L)

		result.loaded shouldBe false
		result.error!! shouldContain "can no longer be loaded"
		token.configuration shouldBe ""
	}

	test("a token that requires a login is reported as needing one, and no PIN is sent to it") {
		val token = FakeTokenKeyStore(loginRequired = true, protectedPath = false)

		val result = probeOver(token).enumerate("eToken", library(), 1L)

		result.loaded shouldBe false
		result.error!! shouldContain "requires a login"
		result.entries.shouldBeEmpty()
		token.logins.shouldBeEmpty()
	}

	test("a token that takes its PIN on its own pad is not asked to log in, so its pad never prompts") {
		val token = FakeTokenKeyStore(loginRequired = true, protectedPath = true)

		val result = probeOver(token).enumerate("Pad token", library(), 2L)

		result.loaded shouldBe false
		result.error!! shouldContain "protected authentication path"
		token.logins.shouldBeEmpty()
	}

	test("a token that requires no login is listed") {
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false, entries = mapOf("Signing" to null))

		val result = probeOver(token).enumerate("Open token", library(), null)

		result.loaded shouldBe true
		result.error shouldBe null
		result.entries.map { it.alias } shouldBe listOf("Signing")
		token.logins.shouldBeEmpty()
	}
})
