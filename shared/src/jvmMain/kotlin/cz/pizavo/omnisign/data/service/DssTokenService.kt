package cz.pizavo.omnisign.data.service

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.Pkcs11DiagnosticSnapshot
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.spi.DSSPKUtils
import eu.europa.esig.dss.token.*
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.DEROctetString
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import kotlin.coroutines.cancellation.CancellationException

/**
 * JVM implementation of [TokenService] using the EU DSS library.
 *
 * PKCS#11 enumeration is delegated to the discovery subsystem — the cached token list via
 * [Pkcs11Discoverer], physical-presence checks via [Pkcs11ProbeCache], and the diagnostic
 * snapshot via [Pkcs11CandidateCollector].  This class is responsible only for loading
 * certificates, managing credentials, and creating DSS signing tokens.
 *
 * OS-native stores (Windows MY, macOS Keychain) are added alongside PKCS#11 tokens.
 * No credential is requested during discovery; [loadCertificates] prompts via [PasswordCallback]
 * when a PIN is needed, while [loadCertificatesSilent] returns an error instead of prompting so
 * it is safe to call during passive enumeration.
 *
 * [discoverTokens] is a **passive cache reader** — it suspends on
 * [Pkcs11Discoverer.discoveryRunning] until any in-flight cycle (warmup, invalidator-launched
 * rediscovery) finishes, then reads [Pkcs11Discoverer.getCachedTokens] without triggering its
 * own discovery.  The producers are [Pkcs11WarmupService] at startup and
 * [Pkcs11CacheInvalidator] on PC/SC reader-state events.  A caller cancelled while it waits ends
 * cancelled, rather than with a failed discovery.
 *
 * @property tokenLocks The lock of each PKCS#11 token, which the signing repository that opens tokens through this
 *   service must share: held here while a listing or an unlock has a connection to the token open.
 * @property probeTimeout Process-global probe-timeout holder ([Pkcs11ProbeTimeout]); read when
 *   [listCertificatesNoLogin] spawns its probe, so that probe honours the configured
 *   `pkcs11ProbeTimeoutSeconds` as the discovery probes do.
 * @property libraryNames Finds the name by which the JDK can load a token's library. A PKCS#11 token whose
 *   library has none is refused before its PIN is asked for ([unloadable]).
 * @property openPkcs11Token Opens a PKCS#11 token at the slot its [TokenInfo] is pinned to, to log in with
 *   the PIN the [PasswordInputCallback] gives when the token asks for one; by default a DSS
 *   [Pkcs11SignatureToken] that loads the library at exactly the token's path, by the name [libraryNames] gives.
 */
class DssTokenService(
	private val passwordCallback: PasswordCallback,
	private val pkcs11Discoverer: Pkcs11Discoverer = Pkcs11Discoverer(),
	private val probeCache: Pkcs11ProbeCache = Pkcs11ProbeCache(),
	private val candidateCollector: Pkcs11CandidateCollector = Pkcs11CandidateCollector(),
	private val prober: Pkcs11Prober = Pkcs11SubprocessProber(),
	private val pkcs11CacheInvalidator: Pkcs11CacheInvalidator? = null,
	private val pcscMonitorService: PcscMonitorService? = null,
	private val configRepository: ConfigRepository? = null,
	private val sessionCache: Pkcs11SessionCache = Pkcs11SessionCache(),
	private val tokenLocks: Pkcs11TokenLocks = Pkcs11TokenLocks(),
	private val probeTimeout: Pkcs11ProbeTimeout = Pkcs11ProbeTimeout(),
	private val libraryNames: SunPkcs11LibraryNames = SunPkcs11LibraryNames(),
	private val openPkcs11Token: (TokenInfo, PasswordInputCallback) -> AbstractSignatureTokenConnection =
		{ tokenInfo, callback -> pkcs11Token(tokenInfo, callback, libraryNames) },
) : TokenService {

	override val discoveryRunning: StateFlow<Boolean> = pkcs11Discoverer.discoveryRunning

	override suspend fun getDiagnosticSnapshot(): Pkcs11DiagnosticSnapshot {
		val readers = pcscMonitorService?.currentReaders()?.map { reader ->
			Pkcs11DiagnosticSnapshot.PcscReaderInfo(
				name = reader.name,
				cardPresent = reader.cardPresent,
				atrHex = reader.atrHex,
			)
		} ?: emptyList()
		val userLibs = configRepository?.getCurrentConfig()
			?.global?.customPkcs11Libraries
			?.map { it.name to it.path }
			?: emptyList()
		val dropDir = pkcs11DropDir()
		val candidates = candidateCollector
			.collectCandidates(appDataPkcs11Dir = dropDir, userPkcs11Libraries = userLibs)
			.map { (name, path) -> Pkcs11DiagnosticSnapshot.CandidateLibrary(name, path) }
		return Pkcs11DiagnosticSnapshot(
			pcscReaders = readers,
			candidateLibraries = candidates,
			dropDirectoryPath = dropDir.absolutePath,
		)
	}

	override fun rescanTokens() {
		val invalidator = pkcs11CacheInvalidator
		if (invalidator == null) {
			logger.warn { "rescanTokens() called but no Pkcs11CacheInvalidator wired — rescan ignored" }
			return
		}
		logger.info { "Manual rescan requested — invalidating caches and re-running discovery" }
		invalidator.rescan()
	}

	override suspend fun discoverTokens(): OperationResult<List<TokenInfo>> {
		return try {
			pkcs11Discoverer.discoveryRunning.filter { !it }.first()
			val tokens = pkcs11Discoverer.getCachedTokens().toMutableList()

			val os = System.getProperty("os.name").lowercase()
			if (os.contains("win")) {
				tokens.add(
					TokenInfo(
						id = "windows-my",
						name = "Windows Certificate Store (MY)",
						type = TokenType.WINDOWS_MY,
						requiresPin = false,
					)
				)
			}
			if (os.contains("mac")) {
				tokens.add(
					TokenInfo(
						id = "macos-keychain",
						name = "macOS Keychain",
						type = TokenType.MACOS_KEYCHAIN,
						requiresPin = false,
					)
				)
			}

			tokens.right()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			SigningError.discoverTokensFailed(details = e.message, cause = e).left()
		}
	}

	override suspend fun requestPin(tokenInfo: TokenInfo): Sensitive<String>? =
		passwordCallback.requestPassword(
			LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT, tokenInfo.name),
			LocalizableText.of(MessageKey.SIGNING_PIN_PROMPT_TITLE),
		)

	/**
	 * Check physical token presence without supplying a PIN.
	 *
	 * PKCS#11 tokens are checked via [Pkcs11ProbeCache.probeLibrary], which returns a cached
	 * probe result when the cache is warm (the common case after warmup or an
	 * invalidator-driven rediscovery) and only on a cache miss spawns the configured probe
	 * strategy (subprocess-based by default, with a classpath fallback for jpackage
	 * distributions).  That subprocess probe calls `C_GetSlotList` with `CK_TRUE`, which
	 * queries the middleware for slots that currently have a card inserted.  This never calls
	 * `C_Login` and therefore never risks incrementing a wrong-PIN counter.
	 * FILE tokens are checked via [File.exists].
	 * OS-native stores always return true — the subsequent load call handles any failure.
	 */
	override suspend fun probeTokenPresent(tokenInfo: TokenInfo): Boolean = when (tokenInfo.type) {
		TokenType.PKCS11 -> {
			val path = tokenInfo.path
			if (path == null) {
				logger.warn { "PKCS#11 token '${tokenInfo.name}' has no library path — treating as absent" }
				false
			} else {
				val present = probeCache.probeLibrary(path).isNotEmpty()
				logger.debug { "PKCS#11 token '${tokenInfo.name}' at '$path': present=$present" }
				present
			}
		}
		TokenType.FILE -> tokenInfo.path?.let { File(it).exists() } ?: false
		TokenType.WINDOWS_MY, TokenType.MACOS_KEYCHAIN -> true
	}

	/**
	 * Load certificates from [tokenInfo], prompting for credentials via [PasswordCallback]
	 * when the token requires a PIN and none is supplied.
	 *
	 * A PKCS#11 token unlocked earlier whose session is still open is listed from that session
	 * ([unlockedCertificates]) before any PIN is asked for, as a PIN entered then would not be
	 * checked: the token is already logged in. A caller cancelled by then ends cancelled, with no PIN
	 * asked for and no login that would start the PIN pad of the token, and so does one cancelled while its PIN
	 * dialog was open, when that is closed without a PIN.
	 *
	 * A token whose library the user registered as having its own PIN pad ([hasOwnPinPad]) is unlocked
	 * with no PIN, which it asks for on that pad. When it has no pad after all, that login ends before
	 * anything is sent to the token ([MissingTokenPinException]), and the user is asked for the PIN once.
	 *
	 * No PIN is asked for either for a token whose library the JDK cannot load ([unloadable]).
	 */
	override suspend fun loadCertificates(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): OperationResult<List<CertificateEntry>> {
		unlockedCertificates(tokenInfo)?.let { return it.right() }
		unloadable(tokenInfo)?.let { return it.left() }
		currentCoroutineContext().ensureActive()
		var missingPin: MissingTokenPinException? = null
		if (password == null && hasOwnPinPad(tokenInfo)) {
			val listed = loadCertificatesUnlocking(tokenInfo, null)
			missingPin = listed.leftOrNull()?.cause?.missingTokenPin() ?: return listed
			currentCoroutineContext().ensureActive()
		}
		val resolvedPassword = if (password == null && (tokenInfo.requiresPin || missingPin != null)) {
			requestPin(tokenInfo) ?: run {
				currentCoroutineContext().ensureActive()
				return SigningError.pinEntryCancelled(
					tokenInfo.name,
					details = missingPin?.message,
					cause = missingPin,
				).left()
			}
		} else {
			password
		}
		return if (tokenInfo.type == TokenType.PKCS11) {
			loadCertificatesUnlocking(tokenInfo, resolvedPassword)
		} else {
			loadCertificatesInternal(tokenInfo, resolvedPassword)
		}
	}

	/**
	 * Whether [tokenInfo] is served by a PKCS#11 library the user registered as having its own
	 * protected PIN entry ([cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library.protectedAuthenticationPath]).
	 *
	 * For such a library OmniSign first logs in with no PIN and shows no dialog of its own, letting
	 * SunPKCS11 drive the module's secure pad (it detects `CKF_PROTECTED_AUTHENTICATION_PATH` and
	 * logs in with no application-supplied PIN) — so the user enters the PIN once, on the module's
	 * own pad, instead of twice.
	 *
	 * The registered library is matched by the file it names ([Pkcs11CandidateCollector.libraryKey]),
	 * as discovery matches candidates, since the token's path is spelled as the source that found the
	 * library first spells it, such as p11-kit's link to the library the user registered.
	 */
	override suspend fun hasOwnPinPad(tokenInfo: TokenInfo): Boolean {
		if (tokenInfo.type != TokenType.PKCS11) return false
		val path = tokenInfo.path ?: return false
		val libraries = configRepository?.getCurrentConfig()?.global?.customPkcs11Libraries.orEmpty()
		val os = System.getProperty("os.name").lowercase()
		val library = candidateCollector.libraryKey(path, os)
		return libraries.any { it.protectedAuthenticationPath && candidateCollector.libraryKey(it.path, os) == library }
	}

	/**
	 * The certificates of the keys that the unlocked session of [tokenInfo] holds, or null when
	 * [tokenInfo] is not a PKCS#11 token or no session of it is open in the [sessionCache].
	 *
	 * Reading them sends nothing to the token, and counts as a use of the session
	 * ([Pkcs11SessionCache.get]), whose idle time then starts again.
	 */
	private suspend fun unlockedCertificates(tokenInfo: TokenInfo): List<CertificateEntry>? {
		if (tokenInfo.type != TokenType.PKCS11) return null
		return sessionCache.get(tokenInfo.id)?.keys?.let { certificateEntries(it, tokenInfo) }
	}

	/**
	 * Load a PKCS#11 token's certificates while **keeping its authenticated session open** in
	 * the [sessionCache] for reuse by the immediately-following signature.
	 *
	 * This is the explicit-unlock path (interactive PIN entry or a stored credential supplied by
	 * the caller).  On a cache miss the token is unlocked ([unlock]); on a hit the already-unlocked
	 * session is reused so re-listing never re-authenticates.  Either way the certificates are
	 * derived from the same key enumeration the signature will later reuse, so listing and signing
	 * agree.
	 *
	 * The session is **not** closed here — the cache owns its lifetime and closes it once it goes
	 * unused, on card removal ([Pkcs11CacheInvalidator]) or when Koin stops
	 * ([Pkcs11SessionCache.close]). Passive discovery ([loadCertificatesSilent],
	 * [listCertificatesNoLogin]) is deliberately *not* routed through this path, so background
	 * listing never opens a session: [listCertificatesNoLogin] lists the certificates of one only
	 * while it is already open.
	 *
	 * It holds the token's lock ([Pkcs11TokenLocks]), so an unlock waits for a signature or a listing that uses
	 * the token, whose connection would log the token out as it closes, the session kept here included. A
	 * second unlock that arrives while the first still logs in, as on a PIN pad, waits for it and is then
	 * served from its session.
	 *
	 * A caller cancelled while it waits for its turn, or while it looks for a kept session, ends
	 * cancelled rather than with a failed listing, and leaves a session kept for the token as it is.
	 * Anything else that stops the listing drops the session: an exception, returned as the listing's
	 * error, and a JVM [Error], which is thrown on. An exception that came once the caller was cancelled, as
	 * when that gave up a login on the token's PIN pad, drops the session too but ends the caller cancelled.
	 *
	 * Fails without a login while an older session of the token is still closing ([notAnswering]).
	 */
	private suspend fun loadCertificatesUnlocking(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): OperationResult<List<CertificateEntry>> = tokenLocks.withLock(tokenInfo.id) {
		try {
			val session = sessionCache.get(tokenInfo.id)
				?: notAnswering(tokenInfo)?.let { return@withLock it.left() }
				?: unlock(tokenInfo, password)
			certificateEntries(session.keys, tokenInfo).right()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			sessionCache.invalidate(tokenInfo.id)
			currentCoroutineContext().ensureActive()
			SigningError.loadCertificatesFromTokenFailed(tokenInfo.name, details = e.message, cause = e).left()
		} catch (e: Error) {
			sessionCache.invalidate(tokenInfo.id)
			throw e
		}
	}

	/**
	 * The error that the PKCS#11 token [tokenInfo] does not answer, when an older session of it has still not
	 * closed ([Pkcs11SessionCache.readyForLogin]), or null when the token can be logged in to. That session would
	 * log out the login made now as soon as it closes. Called with the token's lock held ([Pkcs11TokenLocks]).
	 */
	private suspend fun notAnswering(tokenInfo: TokenInfo): SigningError? =
		if (sessionCache.readyForLogin(tokenInfo.id)) null else SigningError.tokenNotAnswering(tokenInfo.name)

	/**
	 * The error that the JDK cannot load the library of the PKCS#11 token [tokenInfo] from where it lies
	 * ([SunPkcs11LibraryNames.loadableName]), or null when it can, and for a token of another type.
	 */
	private fun unloadable(tokenInfo: TokenInfo): SigningError? {
		if (tokenInfo.type != TokenType.PKCS11) return null
		val path = tokenInfo.path ?: return null
		return if (libraryNames.loadableName(path) == null) SigningError.libraryNotLoadable(tokenInfo.name) else null
	}

	/**
	 * Open the PKCS#11 token [tokenInfo] with [password], read its keys in one login (`C_Login`), and
	 * hold the logged-in session in the [sessionCache] under [TokenInfo.id].
	 *
	 * The token's copy of the PIN is wiped once its keys are read, as the session signs with them
	 * without it. A token whose keys cannot be read, as when it refuses the PIN, is closed at once, and so
	 * is one whose session the cache fails to store, as when the JVM can start no thread for the countdown
	 * of its idle time: no one else would log it out any more.
	 *
	 * The token's [Pkcs11SessionCache.generation] is read before it logs in, so that a session whose
	 * token is logged out before it is stored, as when a card is removed or the user rescans for tokens
	 * meanwhile, is closed rather than kept ([Pkcs11SessionCache.put]). Its keys are returned all the same.
	 *
	 * Without a [password], the token asks for the PIN on its own pad, or, when it has none, its keys
	 * cannot be read ([MissingTokenPinException]).
	 *
	 * An unlock cancelled by then, as while OmniSign's PIN dialog was open, ends cancelled with nothing sent to
	 * the token, though the user entered a PIN.
	 */
	private suspend fun unlock(tokenInfo: TokenInfo, password: Sensitive<String>?): Pkcs11SessionCache.CachedSession {
		currentCoroutineContext().ensureActive()
		val protection = pinProtection(password)
		try {
			val generation = sessionCache.generation(tokenInfo.id)
			val token = openPkcs11Token(tokenInfo, pinCallback(protection))
			try {
				return Pkcs11SessionCache.CachedSession(token, token.keys)
					.also { sessionCache.put(tokenInfo.id, it, generation) }
			} catch (e: Throwable) {
				runCatching { token.close() }.exceptionOrNull()?.let(e::addSuppressed)
				throw e
			}
		} finally {
			protection.destroy()
		}
	}

	/**
	 * Load certificates without prompting for credentials.
	 * Returns an error immediately, without opening the token, when it is a PKCS#11 token and no PIN, or an empty
	 * one, is supplied: a PIN pad of its own would ask for the PIN.
	 * Prefer this during passive discovery to avoid blocking on user input.
	 *
	 * A PKCS#11 token unlocked earlier whose session is still open is listed from that session
	 * ([unlockedCertificates]) rather than opened again, as closing the connection opened for the
	 * listing would log the token out, and the session kept for its signatures with it. Another one is
	 * opened with the token's lock held ([Pkcs11TokenLocks]), so the listing waits for a signature or an
	 * unlock that uses the token, and then reads the session the unlock kept. A PKCS#11 token opened for
	 * the listing is counted as logged out once it has closed ([Pkcs11SessionCache.invalidate]), however the
	 * listing ended, so that the cache keeps no session that this has logged out. None is opened while an older
	 * session of the token is still closing ([notAnswering]), nor one whose library the JDK cannot load
	 * ([unloadable]).
	 */
	override suspend fun loadCertificatesSilent(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): OperationResult<List<CertificateEntry>> {
		unlockedCertificates(tokenInfo)?.let { return it.right() }
		if (tokenInfo.type != TokenType.PKCS11) return loadCertificatesInternal(tokenInfo, password)
		unloadable(tokenInfo)?.let { return it.left() }
		if (password?.value.isNullOrEmpty()) {
			return SigningError.loadCertificatesFromTokenFailed(
				tokenInfo.name,
				details = "PIN required for PKCS#11 token '${shownInReport(tokenInfo.name)}'",
			).left()
		}
		return tokenLocks.withLock(tokenInfo.id) {
			unlockedCertificates(tokenInfo)?.right() ?: notAnswering(tokenInfo)?.left() ?: try {
				loadCertificatesInternal(tokenInfo, password)
			} finally {
				sessionCache.invalidate(tokenInfo.id)
			}
		}
	}

	/**
	 * Enumerate a PKCS#11 token's public certificate objects without `C_Login`, along with the
	 * certificates of a session of the token unlocked earlier and still open.
	 *
	 * A token kept unlocked in the [sessionCache] is listed from its session first
	 * ([unlockedCertificates]), which sends nothing to the token; without it, a token whose
	 * certificates are private objects would be listed as locked again after it was unlocked, and
	 * unlocking it again would ask for a PIN that its open session leaves unchecked. The public
	 * certificates the probe lists then follow, those already listed from the session left out, as
	 * they have the same alias. The aliases are told apart among all of them ([CertificateAliases]), in
	 * whichever slot each was found.
	 *
	 * The public ones are read by [publicCertificates]. It runs the out-of-process `--certs` probe
	 * ([Pkcs11Prober.runCertProbe]) so a misbehaving
	 * module cannot crash this JVM, killing it after the configured [probeTimeout] as discovery
	 * kills its probes, parses the returned DER, and builds [CertificateEntry]s
	 * whose [CertificateEntry.alias] is the same deterministic, content-derived value the
	 * PIN path ([loadCertificatesInternal]) produces, and whose [CertificateEntry.pkcs11SlotId]
	 * records the exact slot each object was enumerated in — so a certificate listed here
	 * resolves to the same key, in the same slot, when
	 * [DssSigningRepository][cz.pizavo.omnisign.data.repository.DssSigningRepository] later signs
	 * with the PIN, even on a card that presents more than one token-present slot.
	 *
	 * The probe walks every token-present slot of the library, and other tokens on the same
	 * middleware sit in some of them, so only the certificates of the slots whose token serial
	 * number, read in the same probe run, is this token's ([pkcs11TokenSerial]) are kept, compared
	 * by [normalizeSerial]. Another token's certificate listed under this one would ask for this
	 * token's PIN and then log in to the other token's slot with it, spending one of that token's
	 * PIN attempts.
	 *
	 * Returns an empty list (never an error) for non-PKCS#11 tokens, and for a token with no open
	 * session whose id carries no serial or a blank one, which would match the slot of every token
	 * that reports none, whose probe fails, or which exposes no public certificates — callers then
	 * fall back to the PIN-prompt path.
	 */
	override suspend fun listCertificatesNoLogin(
		tokenInfo: TokenInfo,
	): OperationResult<List<CertificateEntry>> {
		if (tokenInfo.type != TokenType.PKCS11) return emptyList<CertificateEntry>().right()
		val unlocked = sessionCache.get(tokenInfo.id)?.keys.orEmpty().inPinnedSlot(tokenInfo)
		return locatedEntries(unlocked + publicCertificates(tokenInfo), tokenInfo).distinctBy { it.alias }.right()
	}

	/**
	 * The certificates the `--certs` probe lists as public objects in the slots of the PKCS#11
	 * token [tokenInfo], as [listCertificatesNoLogin] describes, each with the exact slot it was
	 * enumerated in, or an empty list when the token's id carries no serial or a blank one, or the
	 * probe fails.
	 */
	private fun publicCertificates(tokenInfo: TokenInfo): List<Pair<X509Certificate, Long?>> {
		val libraryPath = tokenInfo.path ?: return emptyList()
		val serial = tokenInfo.pkcs11TokenSerial()?.let(::normalizeSerial)?.takeIf { it.isNotEmpty() }
			?: return emptyList()
		return runCatching {
			val result = prober.runCertProbe(libraryPath, probeTimeout.seconds)
			if (result is Pkcs11SubprocessResult.Success) {
				val ownSlots = prober.parseIdentities(result.stdout, libraryPath)
					.filter { normalizeSerial(it.serialNumber) == serial }
					.mapTo(mutableSetOf()) { it.slotId }
				parseProbeNoLoginCerts(result.stdout)
					.filter { it.slotId in ownSlots }
					.map { it.certificate to it.slotId }
			} else {
				emptyList()
			}
		}.getOrDefault(emptyList())
	}

	override suspend fun getSigningToken(
		certificateEntry: CertificateEntry,
		password: Sensitive<String>,
	): OperationResult<SigningToken> = openSigningToken(certificateEntry.tokenInfo, password)

	/**
	 * Open a signing token as [TokenService.openSigningToken] describes.
	 *
	 * The caller holds the lock of a PKCS#11 token ([Pkcs11TokenLocks]) from before this call until it has
	 * closed the connection, as the lock could not outlast this call if it were taken here. Such a token is not
	 * opened while an older session of it is still closing ([notAnswering]), nor when the JDK cannot load its
	 * library ([unloadable]).
	 */
	override suspend fun openSigningToken(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): OperationResult<SigningToken> {
		unloadable(tokenInfo)?.let { return it.left() }
		if (tokenInfo.type == TokenType.PKCS11) notAnswering(tokenInfo)?.let { return it.left() }
		return try {
			DssSigningToken(createDssToken(tokenInfo, password)).right()
		} catch (e: Exception) {
			SigningError.createSigningTokenFailed(details = e.message, cause = e).left()
		}
	}

	override suspend fun requestPassword(prompt: LocalizableText, title: LocalizableText): Sensitive<String>? =
		passwordCallback.requestPassword(prompt, title)

	/**
	 * Open [tokenInfo] with [password], list the certificates of its keys, and close it again, so that
	 * a listing never holds the token open.
	 *
	 * A token whose keys cannot be read, as when it refuses a stale PIN, is closed before the error is
	 * returned. A PKCS#11 token registers its provider before it logs in, and only closing it removes
	 * the provider and ends its session on the card, so every failed listing would otherwise leave one
	 * of each behind until the process exits. A failure to close it then is added to the error as a
	 * suppressed exception, as [unlock] adds it, so the error still says why the keys could not be read.
	 */
	private fun loadCertificatesInternal(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): OperationResult<List<CertificateEntry>> {
		return try {
			val token = createDssToken(tokenInfo, password)
			val certificates = try {
				certificateEntries(token.keys, tokenInfo)
			} catch (e: Throwable) {
				runCatching { token.close() }.exceptionOrNull()?.let(e::addSuppressed)
				throw e
			}
			token.close()
			certificates.right()
		} catch (e: Exception) {
			SigningError.loadCertificatesFromTokenFailed(tokenInfo.name, details = e.message, cause = e).left()
		}
	}

	/**
	 * Build a [CertificateEntry] for the certificate of each of [keys], read together from [tokenInfo] at the slot
	 * it is pinned to.  Shared by the logged-in enumeration paths ([loadCertificatesInternal],
	 * [loadCertificatesUnlocking] and [unlockedCertificates]), so a certificate listed at unlock time resolves to
	 * the same alias the signature matches.
	 */
	private fun certificateEntries(keys: List<DSSPrivateKeyEntry>, tokenInfo: TokenInfo): List<CertificateEntry> =
		locatedEntries(keys.inPinnedSlot(tokenInfo), tokenInfo)

	/** The certificate of each of these keys, with the slot that [tokenInfo] is pinned to. */
	private fun List<DSSPrivateKeyEntry>.inPinnedSlot(tokenInfo: TokenInfo): List<Pair<X509Certificate, Long?>> =
		map { it.certificate.certificate to tokenInfo.pkcs11SlotId }

	/**
	 * Build a [CertificateEntry] for each of [certificates], all those listed together from [tokenInfo], each
	 * with the slot it was found in, or null outside PKCS#11, deriving the deterministic aliases
	 * ([CertificateAliases]), DN strings, validity window, key usages, and QC-statement flags.
	 *
	 * [CertificateEntry.pkcs11SlotId] is the exact slot a certificate was found in, so a card that
	 * exposes several token-present slots resolves each certificate to the slot that holds its key,
	 * even though discovery collapses the card to a single [TokenInfo].
	 */
	private fun locatedEntries(
		certificates: List<Pair<X509Certificate, Long?>>,
		tokenInfo: TokenInfo,
	): List<CertificateEntry> {
		val aliases = CertificateAliases.of(certificates.map { it.first }, tokenInfo)
		return certificates.zip(aliases) { (certificate, slotId), names ->
			val (isQualified, isQscd) = extractQcStatements(certificate)
			CertificateEntry(
				alias = names.listed,
				subjectDN = certificate.subjectX500Principal.name,
				issuerDN = certificate.issuerX500Principal.name,
				serialNumber = certificate.serialNumber.toString(),
				validFrom = certificate.notBefore.toKotlinInstant(),
				validTo = certificate.notAfter.toKotlinInstant(),
				keyUsages = extractKeyUsages(certificate.keyUsage),
				tokenInfo = tokenInfo,
				isQualified = isQualified,
				isQscd = isQscd,
				pkcs11SlotId = slotId,
				keyAlgorithm = certificate.publicKey.algorithm,
				keySize = keySizeOf(certificate),
				otherAliases = names.others,
				sharedAliases = names.shared,
				fingerprint = fingerprintOf(certificate),
			)
		}
	}

	/** The size of the key of [certificate] in bits as DSS counts it, or `null` when DSS cannot tell. */
	private fun keySizeOf(certificate: X509Certificate): Int? =
		DSSPKUtils.getPublicKeySize(certificate.publicKey).takeIf { it > 0 }

	/**
	 * Convert the X.509 key usage bitmask returned by
	 * [java.security.cert.X509Certificate.getKeyUsage] into a list of human-readable names.
	 * Returns an empty list when the extension is absent (null).
	 */
	private fun extractKeyUsages(keyUsage: BooleanArray?): List<String> {
		if (keyUsage == null) return emptyList()
		return KEY_USAGE_NAMES.filterIndexed { index, _ -> index < keyUsage.size && keyUsage[index] }
	}

	/**
	 * Read the QCStatements X.509 extension from [cert] and return whether the certificate
	 * carries the QcCompliance and QcSSCD statements.
	 *
	 * Both values are `null` when the QCStatements extension (`1.3.6.1.5.5.7.1.3`) is absent
	 * or cannot be parsed — callers should treat `null` as "unknown" rather than "false".
	 *
	 * @return Pair of (isQualified, isQscd); each element is `true` when the corresponding
	 *   OID is present in the statement sequence, `false` when the extension exists but the
	 *   OID is absent, and `null` when the extension itself is missing or unreadable.
	 */
	private fun extractQcStatements(cert: X509Certificate): Pair<Boolean?, Boolean?> {
		val extBytes = cert.getExtensionValue(QC_STATEMENTS_EXTENSION_OID) ?: return null to null
		return runCatching {
			val octetStr = ASN1Primitive.fromByteArray(extBytes) as DEROctetString
			val seq = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(octetStr.octets))
			val oids = (0 until seq.size()).mapNotNull { i ->
				(seq.getObjectAt(i) as? ASN1Sequence)
					?.getObjectAt(0)
					?.let { ASN1ObjectIdentifier.getInstance(it).id }
			}.toSet()
			(QC_COMPLIANCE_OID in oids) to (QC_SSCD_OID in oids)
		}.getOrDefault(null to null)
	}

	/**
	 * Open the DSS token connection for [tokenInfo]: a PKCS#11 token through [openPkcs11Token] with
	 * [password] as its PIN ([pinCallback]), a PKCS#12 file with [password] as the file's password, or the
	 * operating system's certificate store, which takes no password.
	 *
	 * DSS is given the PKCS#12 file as a stream, which it closes: opening the file itself, it would fail with an
	 * exception whose message is the path alone when the file cannot be read, where that of the stream adds why.
	 *
	 * @throws IllegalStateException when a PKCS#12 file is given no [password].
	 * @throws IllegalArgumentException when a PKCS#12 file token has no path.
	 */
	private fun createDssToken(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
	): AbstractSignatureTokenConnection = when (tokenInfo.type) {
		TokenType.PKCS11 -> openPkcs11Token(tokenInfo, pinCallback(pinProtection(password)))
		TokenType.FILE -> {
			val filePath = tokenInfo.path
				?: throw IllegalArgumentException("Path required for file token '${tokenInfo.name}'")
			val pwd = password ?: error("Password required for file token '${tokenInfo.name}'")
			KeystoreFileToken(File(filePath).inputStream(), KeyStore.PasswordProtection(pwd.value.toCharArray()))
		}
		TokenType.WINDOWS_MY -> MSCAPISignatureToken()
		TokenType.MACOS_KEYCHAIN -> AppleSignatureToken()
	}

	/**
	 * [SigningToken] adapter wrapping a DSS [AbstractSignatureTokenConnection].
	 */
	private class DssSigningToken(
		private val token: AbstractSignatureTokenConnection,
	) : SigningToken {
		override fun getDssToken(): Any = token
		override fun close() = token.close()
	}

	private companion object {
		val logger = KotlinLogging.logger {}

		/** The protection that holds [pin] for a login, and an empty one when no PIN is known. */
		fun pinProtection(pin: Sensitive<String>?): KeyStore.PasswordProtection =
			KeyStore.PasswordProtection(pin?.value.orEmpty().toCharArray())

		/**
		 * The callback that gives DSS the PIN [protection] holds when the login to a token asks for it.
		 *
		 * When [protection] holds none, or an empty one, the callback throws a [MissingTokenPinException]
		 * instead, so that no login ever sends a token an empty PIN, which the token may count as a wrong
		 * one. A token with a PIN pad of its own logs in there and never asks the callback.
		 */
		fun pinCallback(protection: KeyStore.PasswordProtection): PasswordInputCallback =
			if (protection.password.isEmpty()) {
				PasswordInputCallback { throw MissingTokenPinException() }
			} else {
				PrefilledPasswordCallback(protection)
			}

		/**
		 * Open the PKCS#11 token [tokenInfo] at the slot it is pinned to, or at slot 0, DSS's default,
		 * when it is pinned to none, to log in with the PIN [callback] gives.
		 *
		 * DSS only doubles the backslashes of the library's path, so the JDK would read a line break in
		 * `C:\Program Files\nCipher`. The token has the name [libraryNames] finds for the library instead,
		 * written by [sunPkcs11LibraryText].
		 */
		fun pkcs11Token(
			tokenInfo: TokenInfo,
			callback: PasswordInputCallback,
			libraryNames: SunPkcs11LibraryNames,
		): Pkcs11SignatureToken =
			object : Pkcs11SignatureToken(tokenInfo.path, callback, tokenInfo.pkcs11SlotId?.toInt() ?: 0, -1, null) {
				override fun escapePath(pathToEscape: String?): String =
					pathToEscape?.let { sunPkcs11LibraryText(libraryNames.requireLoadableName(it)) }.orEmpty()
			}

		/**
		 * OID of the QCStatements X.509 extension (RFC 3739 / ETSI EN 319 412).
		 */
		const val QC_STATEMENTS_EXTENSION_OID = "1.3.6.1.5.5.7.1.3"

		/**
		 * OID for `id-etsi-qcs-QcCompliance` — indicates a qualified certificate under eIDAS.
		 */
		const val QC_COMPLIANCE_OID = "0.4.0.1862.1.1"

		/**
		 * OID for `id-etsi-qcs-QcSSCD` — indicates the private key resides on a QSCD.
		 */
		const val QC_SSCD_OID = "0.4.0.1862.1.4"

		val KEY_USAGE_NAMES = listOf(
			"digitalSignature", "nonRepudiation", "keyEncipherment", "dataEncipherment",
			"keyAgreement", "keyCertSign", "cRLSign", "encipherOnly", "decipherOnly",
		)
	}
}
