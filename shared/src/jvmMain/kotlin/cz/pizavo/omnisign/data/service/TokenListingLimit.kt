package cz.pizavo.omnisign.data.service

import arrow.core.left
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps a search for certificates from waiting without end for one token, be it a PKCS#11 token or a certificate
 * store of the operating system, and keeps searches from piling up behind one that hangs.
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
 * One listing of a token runs at a time, however many searches there are and however many of them are cancelled, as
 * when the user closes the signing dialog and opens it again. The time it has is therefore its own and runs out also
 * when no search waits for it any more. A search that finds a listing under way waits for it to end but does not take
 * its answer over, as what made the user search again may have happened after it began, such as a card put in. The
 * searches that waited then share one new listing, as far as they list the token in the same way
 * ([TokenListingAccess]). No search is thus given an answer older than itself.
 *
 * A store has longer than a token, as the system may open a window during the listing that waits for the user.
 * Java exports each key of the macOS Keychain as it is listed, which macOS can ask the user to allow. On Windows it
 * asks for each key silently first, but asks again without that when the provider of the key needs a window, as for
 * a card or a password. A PKCS#11 token is listed with its PIN known, so the time to type it never counts.
 *
 * @param T What a listing finds.
 * @param timeout How long the listing of one PKCS#11 token may take, its turn included.
 * @param storeTimeout How long the listing of a store of the operating system may take.
 * @param scope Where the listings run. One that hangs blocks its thread, so by default they have threads of their
 *   own, which a view of [Dispatchers.IO] adds to those of [Dispatchers.IO] itself.
 * @param timer Where the time of a listing runs out, which must be no thread that a listing can block.
 */
class TokenListingLimit<T>(
	private val timeout: Duration = DEFAULT_TIMEOUT,
	private val storeTimeout: Duration = DEFAULT_STORE_TIMEOUT,
	private val scope: CoroutineScope =
		CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(LISTING_THREADS)),
	private val timer: CoroutineDispatcher = Dispatchers.Default,
) {

	/** Guards [running] and the [Listing.searches] of each listing. */
	private val lock = Any()

	/** The listing of each token that has not ended yet, given up or not, by the id of the token. */
	private val running = HashMap<String, Listing<T>>()

	/**
	 * Run [listing], which lists [token] with [access], and return its result, or the error that the token does not
	 * answer once it has taken longer than the limit.
	 *
	 * While an earlier listing of the token runs, this waits for it to end, for what is left of its time, and fails
	 * with that error when it does not, at once when it was given up already. Another search that waited may have begun
	 * a new listing with the same [access] by then, whose result is returned instead of running [listing].
	 *
	 * A listing is cancelled once no search waits for its result any more, as it was given up or all of them were
	 * cancelled, so that one that only waits for its turn ends without logging in. What a listing throws is thrown
	 * here, or logged when it was given up.
	 */
	suspend fun run(
		token: TokenInfo,
		access: TokenListingAccess,
		listing: suspend () -> OperationResult<T>,
	): OperationResult<T> {
		while (true) {
			awaitEarlier(token)?.let { return it.left() }
			currentCoroutineContext().ensureActive()
			val joined = joinOrBegin(token, access, listing) ?: continue
			try {
				return joined.result().also { currentCoroutineContext().ensureActive() }
			} finally {
				leave(joined)
			}
		}
	}

	/**
	 * Wait for the listing of [token] that is under way, if any, and return the error that the token does not answer
	 * when it is given up first, or was before, or `null` when the token can be listed.
	 *
	 * Whoever asks the user for the PIN of [token] calls this first, so that it is not asked for in vain.
	 */
	suspend fun awaitEarlier(token: TokenInfo): SigningError? {
		val earlier = synchronized(lock) { running[token.id] } ?: return null
		val hasEnded = select {
			earlier.answer.onJoin { true }
			earlier.givenUp.onJoin { false }
		}
		return if (hasEnded) null else notAnswering(token)
	}

	/**
	 * Join the listing of [token] that is under way if a search waits for it and it has the same [access], or begin
	 * [listing] if none is. Returns `null` when the one under way cannot be joined.
	 */
	private fun joinOrBegin(
		token: TokenInfo,
		access: TokenListingAccess,
		listing: suspend () -> OperationResult<T>,
	): Listing<T>? {
		val begun = synchronized(lock) {
			val current = running[token.id]?.takeUnless { it.answer.isCompleted }
			if (current != null) {
				if (current.searches == 0 || current.token != token || current.access != access) return null
				current.searches++
				return current
			}
			Listing(token, access, scope.async(start = CoroutineStart.LAZY) { listing() })
				.also { running[token.id] = it }
		}
		begin(begun)
		return begun
	}

	/** Start [listing] and its time, and forget it, and the PIN it holds, as it ends. */
	private fun begin(listing: Listing<T>) {
		val name = listing.token.name
		val countdown = scope.launch(timer) {
			val limit = if (listing.token.type == TokenType.PKCS11) timeout else storeTimeout
			delay(limit)
			giveUp(listing, limit)
		}
		listing.answer.invokeOnCompletion { failure ->
			countdown.cancel()
			synchronized(lock) { running.remove(listing.token.id, listing) }
			if (listing.givenUp.isCompleted && failure != null && failure !is CancellationException) {
				logger.warn(failure) { "Listing the certificates of '$name' failed after it was given up" }
			}
		}
		listing.answer.start()
	}

	/** Let the searches that wait for [listing], which has taken longer than [limit], go on without it. */
	private fun giveUp(listing: Listing<T>, limit: Duration) {
		if (listing.answer.isCompleted) return
		logger.warn {
			"Listing the certificates of '${listing.token.name}' took longer than $limit; going on without it"
		}
		listing.givenUp.complete()
	}

	/** Wait for the result of this listing, which is the error that its token does not answer once it is given up. */
	private suspend fun Listing<T>.result(): OperationResult<T> = select {
		givenUp.onJoin { notAnswering(token).left() }
		answer.onAwait { it }
	}

	/** Note that a search less waits for [listing], and cancel it when that was the last one. */
	private fun leave(listing: Listing<T>) {
		if (synchronized(lock) { --listing.searches } == 0) listing.answer.cancel()
	}

	/** The error that [token] does not answer, in words that fit a PKCS#11 token or a store of the system. */
	private fun notAnswering(token: TokenInfo): SigningError =
		if (token.type == TokenType.PKCS11) {
			SigningError.tokenNotAnswering(token.name)
		} else {
			SigningError.storeNotAnswering(token.name)
		}

	/**
	 * A listing that has begun.
	 *
	 * @property token The token it lists.
	 * @property access How it gets at the certificates.
	 * @property answer Its result.
	 */
	private class Listing<T>(
		val token: TokenInfo,
		val access: TokenListingAccess,
		val answer: Deferred<OperationResult<T>>,
	) {
		/** Completed when the listing is given up. */
		val givenUp = Job()

		/** How many searches wait for its result, the one that began it included. */
		var searches = 1
	}

	/** The defaults of the limit, and the logger. */
	companion object {
		/** How long the listing of one PKCS#11 token may take by default: thirty seconds. */
		val DEFAULT_TIMEOUT: Duration = 30.seconds

		/** How long that of a store of the system, whose windows the user answers, may take: five minutes. */
		val DEFAULT_STORE_TIMEOUT: Duration = 5.minutes

		private const val LISTING_THREADS = 64

		private val logger = KotlinLogging.logger {}
	}
}
