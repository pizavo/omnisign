package cz.pizavo.omnisign.data.service

import io.github.oshai.kotlinlogging.KotlinLogging
import javax.smartcardio.CardTerminals
import javax.smartcardio.TerminalFactory

/**
 * Recovers, from inside the running JVM, from the JDK `sun.security.smartcardio`
 * stale-PC/SC-context defect (JDK-8026326 / JDK-8074418 family).
 *
 * `sun.security.smartcardio.PCSCTerminals` establishes the process-wide PC/SC context
 * **once**, lazily, and caches the native handle in a `private static long contextId`.
 * If the platform smart-card service is unavailable at that moment — `pcscd` not yet up
 * on Linux, the Windows *Smart Card* service stopped or auto-stopped because no reader
 * was attached when the JVM first touched `javax.smartcardio` — the establish fails with
 * `SCARD_E_NO_SERVICE`, or yields a handle the service later invalidates.  The static
 * field is then **never re-established for the lifetime of the JVM**: every subsequent
 * `CardTerminals.list()` / `waitForChange()` throws `SCARD_E_SERVICE_STOPPED` (or
 * `SCARD_E_INVALID_HANDLE`, which Windows may report as `WINDOWS_ERROR_INVALID_HANDLE`),
 * even after the service recovers, the reader is plugged in, or the user triggers a
 * manual rescan.  Only `PCSCTerminals.initContext()` establishes the context, and only
 * while the field is `0`; the JDK calls it from nowhere but the
 * constructor of its `PC/SC` terminal factory.  [TerminalFactory.getDefault] builds that
 * factory once, when the class first loads, and if PC/SC could not be reached then, it
 * keeps the empty `None` type instead for the life of the JVM: its `list()` returns no
 * reader and its `waitForChange()` throws [IllegalStateException].  The only remedy the
 * JDK itself offers is a full JVM restart.
 *
 * This class breaks both latches.  [openTerminals] builds a new `PC/SC` factory on every
 * call, which establishes the context whenever the field is `0`.  When the stale-context
 * signature is detected ([isStaleContext]), [resetContext] reflectively zeroes
 * `PCSCTerminals.contextId`, re-invokes its `initContext()` so that the current retry can
 * succeed at once, and empties the JDK's static reader cache, whose readers keep the
 * handle they were built with, so that readers listed after it use the new context.
 * Zeroing the field establishes nothing by itself: when the re-invoke fails because the
 * service is still down, the first [openTerminals] after it comes back does.
 *
 * All reflection is best-effort and fully guarded.  When the JDK internals are
 * unreachable — most commonly because the JVM was not started with
 * `--add-opens java.smartcardio/sun.security.smartcardio=ALL-UNNAMED` — [resetContext]
 * logs the actionable hint and returns `false` rather than throwing, so callers fall
 * back to their existing graceful-degradation path (an empty reader list) exactly as
 * they did before this class existed.
 *
 * @property terminalsClassName Binary name of the class that holds the process-wide context
 *   and the reader cache, the JDK's `sun.security.smartcardio.PCSCTerminals`; a spec names a
 *   stand-in with the same static members, so that [resetContext] never reaches the real
 *   smart-card stack.
 * @property terminalType The terminal factory type [openTerminals] asks
 *   [TerminalFactory.getInstance] for, the JDK's `PC/SC`; a spec names a type that only a
 *   stand-in provider offers, so that no factory of the JDK is built.
 */
class PcscContextRecovery(
	private val terminalsClassName: String = PCSC_TERMINALS_CLASS,
	private val terminalType: String = PCSC_TERMINAL_TYPE,
) {

	/**
	 * The reason of the last [openTerminals] failure that was logged, or `null` once the
	 * readers have opened since; keeps a watcher that retries every few seconds from logging
	 * the same failure over and over.
	 */
	@Volatile
	private var loggedOpenFailure: String? = null

	/**
	 * Open the PC/SC readers through a newly built terminal factory, or return `null` while
	 * the platform's PC/SC stack cannot be reached.
	 *
	 * [TerminalFactory.getInstance] builds a factory on every call, and the factory's
	 * constructor establishes the context when it is `0`: at the first use, after a
	 * [resetContext] whose re-establishment failed, and while the JVM's default factory is
	 * stuck on the `None` type.  A caller that opens the readers again after a failure thus
	 * reaches a stack that has come back since, without a restart.  A failure is logged at
	 * DEBUG when its reason differs from the last one logged.
	 *
	 * @return The new factory's terminals, or `null` when no factory can be built, as while
	 *   the smart-card service is down or no PC/SC library is installed.
	 */
	fun openTerminals(): CardTerminals? =
		try {
			TerminalFactory.getInstance(terminalType, null).terminals().also { loggedOpenFailure = null }
		} catch (e: Throwable) {
			logOpenFailure(e)
			null
		}

	/**
	 * Log, at DEBUG, why [openTerminals] could build no terminal factory, unless the same
	 * reason was logged last.
	 *
	 * @param failure The throwable [TerminalFactory.getInstance] threw; its cause, when it has
	 *   one, names the PC/SC failure, such as `SCARD_E_NO_SERVICE`.
	 */
	private fun logOpenFailure(failure: Throwable) {
		val reason = (failure.cause ?: failure).toString()
		if (reason == loggedOpenFailure) return
		loggedOpenFailure = reason
		logger.debug(failure) { "PC/SC stack unreachable; no $terminalType terminal factory could be built" }
	}

	/**
	 * Whether [error], or any throwable in its `cause` chain, carries the JDK stale
	 * PC/SC context signature: a `SCARD_E_NO_SERVICE`, `SCARD_E_SERVICE_STOPPED` or
	 * `SCARD_E_INVALID_HANDLE` PC/SC return code, or the `WINDOWS_ERROR_INVALID_HANDLE`
	 * the JDK reports when Windows answers with its own invalid-handle code instead.
	 *
	 * Note `SCARD_E_NO_READERS_AVAILABLE` is deliberately **not** a stale signature: the
	 * context is healthy, there are simply no readers attached, and a [resetContext]
	 * would be both wrong and wasteful — callers should keep polling instead (see
	 * [NO_READERS_AVAILABLE]).
	 *
	 * @param error The throwable caught from a `javax.smartcardio` call.
	 * @return `true` when a [resetContext] attempt is warranted.
	 */
	fun isStaleContext(error: Throwable): Boolean =
		STALE_CONTEXT_CODES.any { causeChainContains(error, it) }

	/**
	 * Whether [error], or any throwable within [MAX_CAUSE_DEPTH] levels of its `cause`
	 * chain, has a message containing [code].
	 *
	 * The PC/SC return code lives on the underlying
	 * `sun.security.smartcardio.PCSCException`, which
	 * `javax.smartcardio.CardException("list() failed", cause)` wraps, so the whole
	 * chain is inspected rather than only the top-level message.  The walk is
	 * depth-bounded to stay safe against a pathological self-referential cause chain.
	 *
	 * @param error The throwable to inspect.
	 * @param code The PC/SC return-code token to search for (e.g. `SCARD_E_NO_SERVICE`).
	 * @return `true` if [code] appears in any message along the chain.
	 */
	fun causeChainContains(error: Throwable, code: String): Boolean {
		var current: Throwable? = error
		var depth = 0
		while (current != null && depth < MAX_CAUSE_DEPTH) {
			if (current.message?.contains(code) == true) return true
			current = current.cause
			depth++
		}
		return false
	}

	/**
	 * Reflectively clear the cached static PC/SC context and establish a new one.
	 *
	 * Zeroes `sun.security.smartcardio.PCSCTerminals.contextId` (the dead handle), then
	 * re-invokes its `static synchronized initContext()`, which calls
	 * `SCardEstablishContext` afresh because the field is now `0`, and empties the reader
	 * cache ([clearTerminalCache]).  All three steps run under the monitor of the
	 * `PCSCTerminals` class, which its `static synchronized` methods take too, so no reader
	 * can be cached with the old handle in between.  The reset is reported as a success even
	 * when the re-invoke fails (service genuinely down): with the field `0`, the next
	 * [openTerminals] establishes the context once the service is back, where terminals
	 * opened before would keep failing, since a `list()` or `waitForChange()` on a zero
	 * context establishes none.
	 *
	 * @return `true` if the stale handle was cleared (recovery is now possible); `false`
	 *   if the JDK internals could not be reached — in which case the JVM almost
	 *   certainly lacks `--add-opens java.smartcardio/sun.security.smartcardio=ALL-UNNAMED`.
	 */
	fun resetContext(): Boolean {
		val pcscTerminals = try {
			Class.forName(terminalsClassName)
		} catch (e: Throwable) {
			logger.warn(e) {
				"Could not load $terminalsClassName to reset the stale PC/SC " +
					"context; the JDK smart-card internals are unavailable on this runtime"
			}
			return false
		}

		synchronized(pcscTerminals) {
			val cleared = try {
				val contextId = pcscTerminals.getDeclaredField("contextId")
				contextId.isAccessible = true
				val stale = contextId.getLong(null)
				contextId.setLong(null, 0L)
				logger.info { "Cleared stale PC/SC context handle (was $stale)" }
				true
			} catch (e: Throwable) {
				logger.warn(e) {
					"Could not reflectively reset the stale PC/SC context; start the JVM with " +
						"--add-opens java.smartcardio/sun.security.smartcardio=ALL-UNNAMED so smart-card " +
						"recovery works without a restart"
				}
				false
			}
			if (!cleared) return false

			try {
				val initContext = pcscTerminals.getDeclaredMethod("initContext")
				initContext.isAccessible = true
				initContext.invoke(null)
			} catch (e: Throwable) {
				logger.debug(e) {
					"PC/SC context cleared but the immediate re-establish failed (smart-card service " +
						"still unavailable); the next terminal factory will establish it once the service is back"
				}
			}
			clearTerminalCache(pcscTerminals)
		}
		return true
	}

	/**
	 * Empty the JDK's static reader cache, `PCSCTerminals.terminals`, so that the next
	 * enumeration builds each reader with the context [resetContext] has just established.
	 *
	 * `PCSCTerminals.list()` hands out readers from this map of reader names to weak
	 * references, and each reader, a `TerminalImpl`, keeps the context handle it was built
	 * with in a final field that `isCardPresent()` and `connect()` use.  Until the garbage
	 * collector clears those references, a reader listed after a reset would still use the
	 * dead handle: it would look empty, and a card inserted in it would go unnoticed.  A
	 * failure is logged and leaves the reset itself standing.
	 *
	 * @param pcscTerminals The class that holds the cache, whose monitor the caller holds.
	 */
	private fun clearTerminalCache(pcscTerminals: Class<*>) {
		try {
			val terminals = pcscTerminals.getDeclaredField("terminals")
			terminals.isAccessible = true
			(terminals.get(null) as MutableMap<*, *>).clear()
		} catch (e: Throwable) {
			logger.warn(e) {
				"Could not empty the JDK's PC/SC reader cache; readers listed before the context " +
					"reset may keep using the dead handle until the garbage collector drops them"
			}
		}
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * Binary name of the JDK class that holds the process-wide PC/SC context and the
		 * reader cache, the default of [terminalsClassName].
		 */
		const val PCSC_TERMINALS_CLASS = "sun.security.smartcardio.PCSCTerminals"

		/**
		 * The JDK's terminal factory type for the platform's PC/SC stack, the default of
		 * [terminalType].
		 */
		const val PCSC_TERMINAL_TYPE = "PC/SC"

		/**
		 * PC/SC return code raised when the context is valid but no readers are
		 * attached.  **Not** a stale-context signature: the watcher should keep
		 * polling (it cannot `waitForChange` on an empty reader set) rather than
		 * reset or terminate.  Exposed so reader-state consumers classify it
		 * consistently via [causeChainContains].
		 */
		const val NO_READERS_AVAILABLE = "SCARD_E_NO_READERS_AVAILABLE"

		/**
		 * Upper bound on the `cause`-chain walk in [causeChainContains].  Real
		 * `javax.smartcardio` failures nest at most two levels
		 * (`CardException` → `PCSCException`); the bound only guards against a
		 * pathological cyclic chain.
		 */
		const val MAX_CAUSE_DEPTH = 16

		/**
		 * PC/SC return codes that indicate the cached process-wide context is dead and
		 * will never recover without a [resetContext]: the service was down when the
		 * context was established (`SCARD_E_NO_SERVICE`), the service stopped after a
		 * valid context existed (`SCARD_E_SERVICE_STOPPED`), or the handle is otherwise
		 * no longer valid (`SCARD_E_INVALID_HANDLE`, or `WINDOWS_ERROR_INVALID_HANDLE`, the
		 * name the JDK gives Windows' `ERROR_INVALID_HANDLE`, which the smart-card service
		 * returns for a handle it no longer knows in place of the PC/SC code).
		 */
		val STALE_CONTEXT_CODES = listOf(
			"SCARD_E_NO_SERVICE",
			"SCARD_E_SERVICE_STOPPED",
			"SCARD_E_INVALID_HANDLE",
			"WINDOWS_ERROR_INVALID_HANDLE",
		)
	}
}
