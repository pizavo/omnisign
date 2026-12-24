package cz.pizavo.omnisign.data.service

import arrow.core.left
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
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps a search for certificates from waiting without end for one token that it logs in to.
 *
 * A search asks all tokens at once and shows what they hold when the last of them has answered. A token that
 * hangs in its login, in reading its keys or in closing never answers, and no call into its library can be cut
 * short, so the search would wait for ever and show the certificates of no other token either. The same goes for
 * a search that waits its turn ([Pkcs11TokenLocks]) while a signature hangs with the token.
 *
 * [run] therefore runs the listing of one token in [scope], apart from the search, and gives up on it after
 * [timeout]. The call into the library may still end later, and what follows it then happens all the same: a
 * refused PIN is remembered, and the token's locks are given back.
 *
 * @param timeout How long a search waits for the listing of one token, its turn included.
 * @param scope Where the listings run and the time is measured.
 */
class Pkcs11ListingLimit(
	private val timeout: Duration = DEFAULT_TIMEOUT,
	private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

	/** The last listing given up for each token, by the token's id. */
	private val givenUp = ConcurrentHashMap<String, Job>()

	/**
	 * Run [listing], the listing of [token], and return its result, or the error that the token does not answer
	 * once it has taken longer than [timeout]. It fails with that error at once, without running [listing], while
	 * an earlier listing of the token that was given up has not ended.
	 *
	 * A listing given up, or whose caller is cancelled, is cancelled too, so that one that only waits for its turn
	 * ends without logging in. What a listing throws is thrown here, or logged when it was given up.
	 */
	suspend fun <T> run(token: TokenInfo, listing: suspend () -> OperationResult<T>): OperationResult<T> {
		if (givenUp[token.id]?.isCompleted == false) return SigningError.tokenNotAnswering(token.name).left()
		val running = scope.async { listing() }
		val result = try {
			withContext(scope.coroutineContext.minusKey(Job)) { withTimeoutOrNull(timeout) { running.await() } }
		} finally {
			running.cancel()
		}
		if (result != null) return result
		logger.warn {
			"Listing the certificates of token '${token.name}' took longer than $timeout; going on without it"
		}
		givenUp[token.id] = running
		running.invokeOnCompletion { failure ->
			if (failure != null && failure !is CancellationException) {
				logger.warn(failure) {
					"Listing the certificates of token '${token.name}' failed after it was given up"
				}
			}
		}
		return SigningError.tokenNotAnswering(token.name).left()
	}

	/** The default [timeout], and the logger. */
	companion object {
		/** How long a search waits, by default, for the listing of one token: thirty seconds. */
		val DEFAULT_TIMEOUT: Duration = 30.seconds

		private val logger = KotlinLogging.logger {}
	}
}
