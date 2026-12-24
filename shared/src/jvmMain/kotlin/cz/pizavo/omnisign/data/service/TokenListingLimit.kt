package cz.pizavo.omnisign.data.service

import arrow.core.left
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps a search for certificates from waiting without end for one token, be it a PKCS#11 token or a certificate
 * store of the operating system.
 *
 * A search asks all tokens at once and shows what they hold when the last of them has answered. A PKCS#11 token
 * that hangs in its login, in reading its keys or in closing never answers, and no call into its library can be cut
 * short, so the search would wait for ever and show the certificates of no other token either. The same goes for
 * a search that waits its turn ([Pkcs11TokenLocks]) while a signature hangs with the token, and for the certificate
 * store of Windows, which asks for the key of each certificate, so also one on a card that hangs.
 *
 * [run] therefore runs the listing of one token in [scope], apart from the search, and gives up on it after a
 * while. The call into the library may still end later, and what follows it then happens all the same: a
 * refused PIN is remembered, and the token's locks are given back.
 *
 * A store has longer than a token, as the system may open a window during the listing that waits for the user.
 * Java exports each key of the macOS Keychain as it is listed, which macOS can ask the user to allow. On Windows it
 * asks for each key silently first, but asks again without that when the provider of the key needs a window, as for
 * a card or a password. A PKCS#11 token is listed with its PIN known, so the time to type it never counts.
 *
 * @param timeout How long a search waits for the listing of one PKCS#11 token, its turn included.
 * @param storeTimeout How long it waits for the listing of a store of the operating system.
 * @param scope Where the listings run and the time is measured.
 */
class TokenListingLimit(
	private val timeout: Duration = DEFAULT_TIMEOUT,
	private val storeTimeout: Duration = DEFAULT_STORE_TIMEOUT,
	private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

	/** Every listing that was given up and has not ended yet, with the id of its token. */
	private val givenUp = ConcurrentHashMap<Job, String>()

	/**
	 * Run [listing], the listing of [token], and return its result, or the error that the token does not answer
	 * once it has taken longer than the limit. It fails with that error at once, without running [listing], while
	 * an earlier listing of the token that was given up has not ended.
	 *
	 * A listing given up, or whose caller is cancelled, is cancelled too, so that one that only waits for its turn
	 * ends without logging in. What a listing throws is thrown here, or logged when it was given up.
	 */
	suspend fun <T> run(token: TokenInfo, listing: suspend () -> OperationResult<T>): OperationResult<T> {
		if (givenUp.containsValue(token.id)) return notAnswering(token).left()
		val limit = if (token.type == TokenType.PKCS11) timeout else storeTimeout
		val running = scope.async { listing() }
		val result = try {
			withContext(scope.coroutineContext.minusKey(Job)) { withTimeoutOrNull(limit) { running.await() } }
		} finally {
			running.cancel()
		}
		if (result != null) return result
		logger.warn { "Listing the certificates of '${token.name}' took longer than $limit; going on without it" }
		givenUp[running] = token.id
		running.invokeOnCompletion { failure ->
			givenUp.remove(running)
			if (failure != null && failure !is CancellationException) {
				logger.warn(failure) { "Listing the certificates of '${token.name}' failed after it was given up" }
			}
		}
		return notAnswering(token).left()
	}

	/** The error that [token] does not answer, in words that fit a PKCS#11 token or a store of the system. */
	private fun notAnswering(token: TokenInfo): SigningError =
		if (token.type == TokenType.PKCS11) {
			SigningError.tokenNotAnswering(token.name)
		} else {
			SigningError.storeNotAnswering(token.name)
		}

	/** The default [timeout] and [storeTimeout], and the logger. */
	companion object {
		/** How long a search waits, by default, for the listing of one PKCS#11 token: thirty seconds. */
		val DEFAULT_TIMEOUT: Duration = 30.seconds

		/** How long it waits, by default, for a store of the system, whose windows the user answers: five minutes. */
		val DEFAULT_STORE_TIMEOUT: Duration = 5.minutes

		private val logger = KotlinLogging.logger {}
	}
}
