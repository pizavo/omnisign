package cz.pizavo.omnisign.data.service

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Kernel32Util
import com.sun.jna.platform.win32.WinReg
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Windows-only resolver: maps the cards in connected PC/SC readers to their PKCS#11
 * middleware library paths via the Calais registry.
 *
 * For every reader with a card inserted it reads the card's ATR and looks up the
 * `Pkcs11Lib` path of the card registered with a matching ATR in
 * `HKLM\SOFTWARE\Microsoft\Cryptography\Calais\SmartCards`, whose variables it expands
 * ([libraryPath]).  Only library paths that actually exist on disk are returned; naming and
 * merging into the candidate set is the caller's ([Pkcs11CandidateCollector]) concern.
 *
 * This is the single owner of the PC/SC enumeration + Calais lookup responsibility,
 * including transparent recovery from the JDK `sun.security.smartcardio` stale-context
 * defect via [PcscContextRecovery].  It is split out of [Pkcs11CandidateCollector] so the
 * Windows smart-card stack stays isolated from the OS-source merge logic.
 *
 * @property pcscRecovery Recovers the JDK's process-wide PC/SC context after the
 *   `sun.security.smartcardio` stale-context defect so [resolvePkcs11Paths] can
 *   re-enumerate readers within the same JVM session instead of returning empty until
 *   restart.  See [PcscContextRecovery].
 * @property terminalsProvider Opens the readers, returning `null` while the PC/SC stack
 *   cannot be reached; called for every enumeration and again for the retry after a
 *   context reset.  Defaults to [PcscContextRecovery.openTerminals], which builds a new
 *   terminal factory on each call, so that a stack that comes back is reached without a
 *   restart; tests inject a fake [CardTerminals].
 * @property calaisCards Reads the cards registered in the Calais registry, each entry's
 *   values by the name of its subkey, with `ATR` and `ATRMask` as byte arrays and
 *   `Pkcs11Lib` as text.  Defaults to reading the registry ([readCalaisCards]); tests pass
 *   entries instead.
 * @property readerTimeout How long listing the readers may take, and then each of them, before
 *   it is given up ([withinTimeout]).
 * @property expandVariables Replaces the variables in a registered path, each written between two
 *   percent signs, with their values, and leaves one it does not know as it is.  Defaults to the
 *   call Windows offers for it, `ExpandEnvironmentStrings`; tests pass a function of their own.
 */
class Pkcs11PcscCalaisResolver(
	private val pcscRecovery: PcscContextRecovery = PcscContextRecovery(),
	private val terminalsProvider: () -> CardTerminals? = pcscRecovery::openTerminals,
	private val calaisCards: () -> Map<String, Map<String, Any>> = { readCalaisCards() },
	private val readerTimeout: Duration = DEFAULT_READER_TIMEOUT,
	private val expandVariables: (String) -> String = Kernel32Util::expandEnvironmentStrings,
) {

	/** The registered paths whose variables could not be expanded, which the log has named already. */
	private val reportedPaths = ConcurrentHashMap.newKeySet<String>()

	/**
	 * List PC/SC smart card readers via [javax.smartcardio.TerminalFactory] and resolve the
	 * PKCS#11 middleware path for each inserted card from
	 * `HKLM\SOFTWARE\Microsoft\Cryptography\Calais\SmartCards`.
	 *
	 * Returns an empty list when no smart card service is running, no readers are connected,
	 * or the platform PC/SC stack is unreachable.  Genuine per-reader failures (mute card,
	 * JNA registry load issues, unexpected connect errors) are logged at WARN with their
	 * stack trace and swallowed; the known stale-context churn during a probe is logged
	 * concisely at INFO and recovered elsewhere (the watcher and the custom-library path),
	 * so discovery degrades gracefully to the user-supplied escape hatches in
	 * [Pkcs11CandidateCollector.collectCandidates].  A reader that does not answer within
	 * [readerTimeout] is left out in the same way, as every search for tokens waits for this one.
	 *
	 * The implementation uses [javax.smartcardio] (the same stack [PcscMonitorService] uses
	 * for hot-insert events) rather than direct `winscard.dll` JNA calls.  Both are equivalent
	 * on Windows, but the smartcardio path is more robust against JNA marshaling issues that
	 * have caused silent enumeration failures in the past.
	 *
	 * @return Absolute paths to PKCS#11 libraries resolved from inserted cards that exist on
	 *   disk; never `null`, possibly empty.
	 */
	fun resolvePkcs11Paths(): List<String> {
		val terminals = withinTimeout("listing the readers") { listPcscTerminals() }.orEmpty()

		if (terminals.isEmpty()) {
			logger.info { "pcscCalais: no PC/SC readers detected" }
			return emptyList()
		}

		logger.info { "pcscCalais: ${terminals.size} reader(s) found: ${terminals.map { it.name }}" }
		val results = terminals.mapNotNull { terminal ->
			runCatching {
				withinTimeout("reading the card in '${terminal.name}'") { resolveLibrary(terminal) }
			}.onFailure { e ->
				if (pcscRecovery.isStaleContext(e)) {
					logger.info { "pcscCalais: reader='${terminal.name}' probe skipped — PC/SC context went stale during the probe (known service churn; recovered by the watcher and the custom-library path)" }
				} else {
					logger.warn(e) { "pcscCalais: failed to probe reader '${terminal.name}'" }
				}
			}.getOrNull()
		}

		logger.info { "pcscCalais: returning ${results.size} resolved path(s): $results" }
		return results
	}

	/**
	 * Resolve the PKCS#11 library of the card in [terminal] from the card's ATR ([resolveFromAtr]).
	 *
	 * @return The library, or `null` when the reader holds no card, no library is registered for the
	 *   card, or the registered one does not exist on disk.
	 * @throws javax.smartcardio.CardException When the card cannot be read.
	 */
	private fun resolveLibrary(terminal: CardTerminal): String? {
		if (!terminal.isCardPresent) {
			logger.info { "pcscCalais: reader='${terminal.name}' has no card inserted" }
			return null
		}
		val card = terminal.connect("*")
		try {
			val atr = card.atr.bytes
			val atrHex = atr.joinToString("") { "%02X".format(it) }
			val resolvedPath = resolveFromAtr(atr, atrHex)
			when {
				resolvedPath == null -> logger.warn {
					"pcscCalais: reader='${terminal.name}' atr=$atrHex - no matching Pkcs11Lib in Calais registry"
				}
				!File(resolvedPath).exists() -> logger.warn {
					"pcscCalais: reader='${terminal.name}' atr=$atrHex resolved to '$resolvedPath' but the file " +
						"does not exist on disk"
				}
				else -> {
					logger.info { "pcscCalais: reader='${terminal.name}' atr=$atrHex -> '$resolvedPath'" }
					return resolvedPath
				}
			}
			return null
		} finally {
			runCatching { card.disconnect(false) }
		}
	}

	/**
	 * Run [action], calls to the PC/SC stack that [what] describes, on a thread of its own, and give up on
	 * it once it has taken longer than [readerTimeout].
	 *
	 * Such a call cannot be cut short, and one to a card or reader that hangs never returns.  The thread is
	 * a daemon, so that it does not keep the process alive.
	 *
	 * @return What [action] returned, or `null` when it was given up, which is logged.
	 * @throws Throwable What [action] threw.
	 */
	private fun <T> withinTimeout(what: String, action: () -> T): T? {
		val task = FutureTask(action)
		thread(isDaemon = true, name = "omnisign-pcsc-calais") { task.run() }
		return try {
			task.get(readerTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
		} catch (e: ExecutionException) {
			throw e.cause ?: e
		} catch (_: TimeoutException) {
			logger.warn { "pcscCalais: $what took longer than $readerTimeout; going on without it" }
			null
		}
	}

	/**
	 * Enumerate PC/SC readers, transparently recovering from the JDK
	 * `sun.security.smartcardio` stale-context defect.
	 *
	 * The first failure in a session is typically `SCARD_E_NO_SERVICE` (the Windows
	 * *Smart Card* service is demand-stopped when no reader is attached); the JDK then
	 * caches a dead context and every later `list()` throws `SCARD_E_SERVICE_STOPPED`
	 * for the rest of the session — including the user's manual rescan.  On that
	 * signature [pcscRecovery] clears the stale handle and the enumeration is retried
	 * exactly once, through newly opened terminals ([listReaders]).  While the PC/SC stack
	 * cannot be reached at all, the list is empty.  `SCARD_E_NO_READERS_AVAILABLE` is the
	 * benign "no token plugged in" case — on the first attempt **and** after the reset
	 * retry — and degrades to a clean empty list logged at INFO (no warning / stack
	 * trace).  A genuinely persistent failure that survives the reset is logged at WARN
	 * with its stack trace and degrades to an empty list so discovery falls back to the
	 * user-supplied escape hatches in [Pkcs11CandidateCollector.collectCandidates].
	 */
	private fun listPcscTerminals(): List<CardTerminal> {
		return try {
			listReaders()
		} catch (e: Exception) {
			if (pcscRecovery.isStaleContext(e) && pcscRecovery.resetContext()) {
				logger.info { "pcscCalais: stale PC/SC context detected — reset and retrying enumeration" }
				runCatching { listReaders() }
					.onFailure { retry ->
						if (pcscRecovery.causeChainContains(retry, PcscContextRecovery.NO_READERS_AVAILABLE)) {
							logger.info { "pcscCalais: no PC/SC readers detected after context reset" }
						} else {
							logger.warn(retry) { "pcscCalais: PC/SC enumeration still failing after context reset" }
						}
					}
					.getOrDefault(emptyList())
			} else if (pcscRecovery.causeChainContains(e, PcscContextRecovery.NO_READERS_AVAILABLE)) {
				emptyList()
			} else {
				logger.warn(e) { "pcscCalais: PC/SC terminal enumeration failed" }
				emptyList()
			}
		}
	}

	/**
	 * List the readers of terminals newly opened through [terminalsProvider].
	 *
	 * @return The readers the PC/SC stack reports, or none while it cannot be reached.
	 * @throws javax.smartcardio.CardException When the enumeration fails, as it does on a
	 *   stale context.
	 */
	private fun listReaders(): List<CardTerminal> {
		val terminals = terminalsProvider() ?: run {
			logger.info { "pcscCalais: PC/SC stack unreachable (no smart-card service or PC/SC library)" }
			return emptyList()
		}
		return terminals.list()
	}

	/**
	 * Look up the PKCS#11 library of a card with the ATR [atr] among the cards registered in
	 * `HKLM\SOFTWARE\Microsoft\Cryptography\Calais\SmartCards` ([calaisCards]).
	 *
	 * The first entry whose `ATR` matches [atr] under its `ATRMask` ([atrMatches]), as
	 * Windows matches a card to its registration, gives its `Pkcs11Lib` ([libraryPath]).  Only that value
	 * names a library: an entry without it, such as one that names only a `Crypto Provider`,
	 * is passed over.  When no entry with a library matches, the first `Pkcs11Lib` that
	 * exists on disk is returned instead and logged at INFO as a guess, which serves a card
	 * that no middleware registered on a computer with only one vendor's middleware.
	 *
	 * @param atr The card's answer to reset.
	 * @param atrHex [atr] in hexadecimal, for the log.
	 * @return The library of the matching entry, the guess, or `null` when the registry
	 *   cannot be read or names no library.
	 */
	private fun resolveFromAtr(atr: ByteArray, atrHex: String): String? {
		val cards = runCatching { calaisCards() }.getOrElse { e ->
			logger.warn(e) { "pcscCalais: could not read the Calais registry" }
			return null
		}
		var guess: Pair<String, String>? = null
		for ((name, values) in cards) {
			val registered = values[PKCS11_LIB_VALUE] as? String ?: continue
			if (atrMatches(atr, values[ATR_VALUE], values[ATR_MASK_VALUE])) {
				logger.info { "pcscCalais: atr=$atrHex matches the registered card '$name'" }
				return libraryPath(name, registered)
			}
			if (guess == null) guess = libraryPath(name, registered).takeIf { File(it).exists() }?.let { name to it }
		}
		return guess?.let { (name, library) ->
			logger.info {
				"pcscCalais: atr=$atrHex matches no registered card; guessing '$library', the PKCS#11 " +
					"library registered for '$name'"
			}
			library
		}
	}

	/**
	 * The path of the library that [registered] names, the `Pkcs11Lib` of the registered card [name].
	 *
	 * An installer may register the path with variables in it, as in `%ProgramFiles%\Vendor\pkcs11.dll`.
	 * Windows expands them only for a program that asks it to, and [calaisCards] returns the text as it is
	 * registered, so [expandVariables] does that here.  A path that exists as it is written is kept, percent
	 * signs included.
	 *
	 * A variable that Windows does not know stays in the path, and all of them do when the call fails.  The
	 * log then says so, once for each registered path, as every search for tokens looks it up again.
	 */
	private fun libraryPath(name: String, registered: String): String {
		if (!VARIABLE.containsMatchIn(registered) || File(registered).exists()) return registered
		val expansion = runCatching { expandVariables(registered) }
		val path = expansion.getOrDefault(registered)
		if (VARIABLE.containsMatchIn(path) && reportedPaths.add(registered)) {
			logger.warn(expansion.exceptionOrNull()) {
				"pcscCalais: could not expand every variable in '$registered', the library registered for '$name'"
			}
		}
		return path
	}

	private companion object {
		val logger = KotlinLogging.logger {}

		/**
		 * How long listing the readers, and then each reader, may take by default: ten seconds.
		 */
		val DEFAULT_READER_TIMEOUT: Duration = 10.seconds

		/**
		 * The registry key, under `HKEY_LOCAL_MACHINE`, that holds a subkey for every smart card
		 * registered on the computer.
		 */
		const val CALAIS_CARDS_KEY = "SOFTWARE\\Microsoft\\Cryptography\\Calais\\SmartCards"

		/**
		 * The value of a registered card that names its PKCS#11 library.
		 */
		const val PKCS11_LIB_VALUE = "Pkcs11Lib"

		/**
		 * A variable in a registered path: its name between two percent signs.
		 */
		val VARIABLE = Regex("%[^%]+%")

		/**
		 * The value of a registered card that holds its ATR, a `REG_BINARY`.
		 */
		const val ATR_VALUE = "ATR"

		/**
		 * The optional value of a registered card that holds the mask its ATR is compared
		 * under, a `REG_BINARY` as long as the ATR.
		 */
		const val ATR_MASK_VALUE = "ATRMask"

		/**
		 * Read every card registered under [CALAIS_CARDS_KEY], each entry's values by the name
		 * of its subkey; JNA reads a `REG_BINARY` value, as `ATR` and `ATRMask` are, as a byte
		 * array.  An entry whose values cannot be read is left out.
		 *
		 * @return The registered cards' values by card name.
		 * @throws com.sun.jna.platform.win32.Win32Exception When the key cannot be read.
		 */
		fun readCalaisCards(): Map<String, Map<String, Any>> =
			Advapi32Util.registryGetKeys(WinReg.HKEY_LOCAL_MACHINE, CALAIS_CARDS_KEY).mapNotNull { name ->
				runCatching {
					name to Advapi32Util.registryGetValues(WinReg.HKEY_LOCAL_MACHINE, "$CALAIS_CARDS_KEY\\$name")
				}.getOrNull()
			}.toMap()

		/**
		 * Whether a card's [atr] matches the [registered] ATR of a Calais entry under the
		 * entry's [mask]: the registered ATR is a byte array as long as [atr], and the two agree
		 * in every bit the mask sets, or in every bit when the entry has no mask.  A mask that
		 * is not a byte array as long as [atr] matches nothing.
		 *
		 * @param atr The card's answer to reset.
		 * @param registered The entry's `ATR` value.
		 * @param mask The entry's `ATRMask` value, or `null` when it has none.
		 * @return `true` when the entry describes the card.
		 */
		fun atrMatches(atr: ByteArray, registered: Any?, mask: Any?): Boolean {
			if (registered !is ByteArray || registered.size != atr.size) return false
			if (mask == null) return registered.contentEquals(atr)
			if (mask !is ByteArray || mask.size != atr.size) return false
			return atr.indices.all { ((atr[it].toInt() xor registered[it].toInt()) and mask[it].toInt()) == 0 }
		}
	}
}
