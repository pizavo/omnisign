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
import java.io.StreamTokenizer
import java.io.StringReader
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
 * holds, read back as SunPKCS#11 reads it ([libraryIn]).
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
	fun probeOver(token: FakeTokenKeyStore) = Pkcs11NoLoginCertProbe(
		openKeyStore = { config ->
			token.configuration = config
			object : KeyStore(token, provider, "PKCS11") {}
		},
	)

	/** An existing file standing in for a PKCS#11 library, which no fake token loads. */
	fun library(): String = tempfile("fake-pkcs11", ".dll").absolutePath

	/**
	 * The `library` value of the inline SunPKCS#11 [configuration], read as JDK 25's `sun.security.pkcs11.Config` reads
	 * it, property expansion aside: its text after `--`, each `\n` in it turned into a line break, is split by a
	 * [StreamTokenizer] set up as `Config.setupTokenizer` sets one up, and the words and quoted strings that follow
	 * `library =` on its line are joined as `Config.parseLine` joins them. Any other token there fails, as it does in
	 * `Config.parseLine`.
	 */
	fun libraryIn(configuration: String): String {
		val text = configuration.removePrefix("--").replace("\\n", "\n")
		val tokenizer = StreamTokenizer(StringReader(text)).apply {
			resetSyntax()
			wordChars('a'.code, 'z'.code)
			wordChars('A'.code, 'Z'.code)
			wordChars('0'.code, '9'.code)
			":._-/\\$*+~{}".forEach { wordChars(it.code, it.code) }
			whitespaceChars(0, ' '.code)
			commentChar('#'.code)
			eolIsSignificant(true)
			quoteChar('"'.code)
		}
		while (tokenizer.nextToken() != StreamTokenizer.TT_EOF) {
			if (tokenizer.ttype != StreamTokenizer.TT_WORD || tokenizer.sval != "library") continue
			check(tokenizer.nextToken() == '='.code) { "Expected '=', read $tokenizer" }
			val parts = mutableListOf<String>()
			while (tokenizer.nextToken() != StreamTokenizer.TT_EOL && tokenizer.ttype != StreamTokenizer.TT_EOF) {
				check(tokenizer.ttype == StreamTokenizer.TT_WORD || tokenizer.ttype == '"'.code) {
					"Unexpected value $tokenizer"
				}
				parts += tokenizer.sval
			}
			return parts.joinToString(" ")
		}
		error("No library in $configuration")
	}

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

		paths.map { libraryIn(Pkcs11NoLoginCertProbe().buildInlineConfig("Card", it, 1L)) } shouldBe paths
	}

	test("the key store is opened with the configuration of the library the probe was given") {
		val folder = tempdir().resolve("Program Files (x86) #1").resolve("new").apply { mkdirs() }
		val library = folder.resolve("lib.dll").apply { writeText("") }.absolutePath
		val token = FakeTokenKeyStore(loginRequired = false, protectedPath = false)

		probeOver(token).enumerate("Open token", library, 1L).loaded shouldBe true

		libraryIn(token.configuration) shouldBe library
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
