package cz.pizavo.omnisign.data.service

/**
 * Signals that a [ConflatedProbeGate] leader was canceled while coalesced waiters were
 * pending.
 *
 * This is deliberately **not** a [kotlin.coroutines.cancellation.CancellationException]
 * so that waiters from non-canceled coroutine scopes receive a regular, retriable error
 * rather than having their own scope silently canceled by a foreign cancellation.
 *
 * Callers that catch this exception should treat it as a transient failure.  The one caller,
 * the rediscovery of [Pkcs11CacheInvalidator], logs it, and the tokens it would have cached stay
 * unlisted until the next PC/SC reader event or a rescan ([Pkcs11CacheInvalidator.rescan], the
 * user's Rescan), which is how to retry: reopening the signing dialog starts no discovery, as the
 * dialog only reads the tokens that startup warmup, reader events and rescans cached.
 *
 * @param message Human-readable description of the cancellation.
 * @param cause The original [kotlin.coroutines.cancellation.CancellationException] from the leader's coroutine.
 */
class LeaderCancelledException(
	message: String,
	cause: Throwable,
) : RuntimeException(message, cause)


