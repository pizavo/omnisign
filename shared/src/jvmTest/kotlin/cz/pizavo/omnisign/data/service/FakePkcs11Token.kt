package cz.pizavo.omnisign.data.service

import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.PasswordInputCallback
import eu.europa.esig.dss.token.Pkcs11SignatureToken
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.AuthProvider
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.security.auth.Subject
import javax.security.auth.callback.CallbackHandler
import javax.security.auth.callback.PasswordCallback
import javax.security.auth.login.FailedLoginException
import javax.security.auth.login.LoginException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * A PKCS#11 token with one key, faked below DSS: DSS's own [Pkcs11SignatureToken] reads the key through a key store
 * that logs in as `P11KeyStore` and `SunPKCS11` do in JDK 25, so a spec sees each `C_Login` the token would be sent
 * and the exceptions in which the JDK and DSS wrap what stops one. No library is loaded.
 *
 * A login asks the callback for the PIN only when the token has no PIN pad of its own. It counts for every
 * connection to the token, as a login does for the whole process: another connection then reads the keys without one,
 * and the first of them to close logs the token out, after which the keys read before sign no more.
 *
 * @property pin The PIN that the token accepts.
 * @property ownPinPad Whether the token reports `CKF_PROTECTED_AUTHENTICATION_PATH`, taking its PIN on its own pad.
 */
class FakePkcs11Token(
	private val pin: String = "1234",
	private val ownPinPad: Boolean = false,
) {
	private val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

	/** The certificate of the token's key. */
	val certificate: X509Certificate = run {
		val subject = X500Name("CN=Card Holder")
		val now = Clock.System.now()
		val holder = JcaX509v3CertificateBuilder(
			subject,
			BigInteger.ONE,
			Date(now.minus(1.days).toEpochMilliseconds()),
			Date(now.plus(365.days).toEpochMilliseconds()),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
		JcaX509CertificateConverter().getCertificate(holder)
	}

	/** The PIN of each `C_Login` sent to the token, in order, `null` for a login on its own PIN pad. */
	val logins = CopyOnWriteArrayList<String?>()

	/** How many connections to the token are open, each a provider that DSS registers until it is closed. */
	val openConnections = AtomicInteger()

	/** What a login on the token's own PIN pad does, such as fail as one that is cancelled there does. */
	var atPinPad: () -> Unit = {}

	/** What happens when a login asks for the PIN, before the callback is asked for it. */
	var atPinRequest: () -> Unit = {}

	/** What happens when a key of the token is asked to sign, before it does. */
	var atSign: () -> Unit = {}

	/** What happens when an open connection to the token is closed, before that logs the token out. */
	var atClose: () -> Unit = {}

	/** The login the token is in, a new object for each, or null while it is logged out. */
	private val currentLogin = AtomicReference<Any?>()

	/** A DSS connection to the token that logs in with the PIN of [callback] when its keys are read. */
	fun connect(callback: PasswordInputCallback): AbstractSignatureTokenConnection = Connection(callback)

	/** Send the token a `C_Login` with [entered], or let it ask on its own pad when that is null. */
	private fun login(entered: String?) {
		logins += entered
		if (entered == null) atPinPad()
		if (entered != null && entered != pin) {
			throw FailedLoginException().apply { initCause(Exception("CKR_PIN_INCORRECT")) }
		}
		currentLogin.set(Any())
	}

	/**
	 * The connection DSS opens to the token, with [callback] to give the PIN.
	 */
	private inner class Connection(callback: PasswordInputCallback) :
		Pkcs11SignatureToken("fake-pkcs11", callback, 0, -1, null) {
		private var provider: Provider? = null

		/** The login this connection read its keys in, which they sign in only while the token stays in it. */
		var keysLogin: Any? = null

		override fun getProvider(): Provider =
			provider ?: TokenProvider(this).also {
				provider = it
				openConnections.incrementAndGet()
			}

		override fun getSignatureInstance(javaSignatureAlgorithm: String): Signature {
			atSign()
			if (keysLogin == null || keysLogin !== currentLogin.get()) throw ProviderException("CKR_USER_NOT_LOGGED_IN")
			return Signature.getInstance(javaSignatureAlgorithm)
		}

		override fun close() {
			if (provider == null) return
			atClose()
			currentLogin.set(null)
			openConnections.decrementAndGet()
			provider = null
		}
	}

	/**
	 * A provider that offers the token's key store to [connection], as SunPKCS11 does.
	 */
	private inner class TokenProvider(connection: Connection) :
		AuthProvider("FakePkcs11", "1.0", "Reads the keys of a fake token") {
		init {
			putService(
				object : Service(this, "KeyStore", "PKCS11", TokenKeyStore::class.java.name, null, null) {
					override fun newInstance(constructorParameter: Any?): Any = TokenKeyStore(connection)
				},
			)
		}

		override fun login(subject: Subject?, handler: CallbackHandler?) = Unit
		override fun logout() = Unit
		override fun setCallbackHandler(handler: CallbackHandler?) = Unit
	}

	/**
	 * The token's key store as [connection] reads it, which logs in when it is loaded, unless the token is logged in
	 * already, and then holds the token's key as `signer`.
	 */
	private inner class TokenKeyStore(private val connection: Connection) : KeyStoreSpi() {

		override fun engineLoad(parameter: KeyStore.LoadStoreParameter?) {
			val handler = (parameter?.protectionParameter as KeyStore.CallbackHandlerProtection).callbackHandler
			try {
				if (currentLogin.get() == null) login(if (ownPinPad) null else pinFrom(handler))
			} catch (e: LoginException) {
				throw IOException("load failed", e)
			}
			connection.keysLogin = currentLogin.get()
		}

		/** The PIN [handler] gives, asked for as `SunPKCS11.login` asks. */
		private fun pinFrom(handler: CallbackHandler): String {
			atPinRequest()
			val request = PasswordCallback("PKCS11 Token Password: ", false)
			try {
				handler.handle(arrayOf(request))
			} catch (e: Exception) {
				throw LoginException("Unable to perform password callback").apply { initCause(e) }
			}
			return request.password.concatToString()
		}

		override fun engineAliases(): Enumeration<String> = Collections.enumeration(listOf("signer"))
		override fun engineIsKeyEntry(alias: String?): Boolean = true
		override fun engineGetEntry(alias: String?, parameter: KeyStore.ProtectionParameter?): KeyStore.Entry =
			KeyStore.PrivateKeyEntry(keyPair.private, arrayOf<Certificate>(certificate))

		override fun engineLoad(stream: InputStream?, password: CharArray?) = unused()
		override fun engineGetKey(alias: String?, password: CharArray?): Key = unused()
		override fun engineGetCertificateChain(alias: String?): Array<Certificate> = unused()
		override fun engineGetCertificate(alias: String?): Certificate = unused()
		override fun engineGetCreationDate(alias: String?): Date = unused()
		override fun engineContainsAlias(alias: String?): Boolean = unused()
		override fun engineSize(): Int = unused()
		override fun engineIsCertificateEntry(alias: String?): Boolean = unused()
		override fun engineGetCertificateAlias(certificate: Certificate?): String = unused()
		override fun engineDeleteEntry(alias: String?) = unused()
		override fun engineSetCertificateEntry(alias: String?, certificate: Certificate?) = unused()
		override fun engineSetKeyEntry(alias: String?, key: Key?, secret: CharArray?, chain: Array<out Certificate>?) =
			unused()
		override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = unused()
		override fun engineStore(stream: OutputStream?, password: CharArray?) = unused()

		/** Fail a call that neither DSS nor OmniSign makes. */
		private fun unused(): Nothing = throw UnsupportedOperationException("DSS does not call this")
	}
}
