package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.exception.RequestTooSlowException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A [ByteReadChannel] that passes on what arrives in [delegate] until [limit] has gone by since it was made, and
 * from then on fails every wait for more with [RequestTooSlowException].
 *
 * The limit is one for the whole body, whether or not bytes go on arriving, so a sender cannot stretch it by sending
 * a little at a time. What has arrived by then can still be read, and a body that has ended by then ends as it would
 * without a limit, however late its reader gets to it.
 *
 * It runs no coroutine of its own, and leaves [delegate] open when it fails, for whoever discards the rest.
 *
 * @param delegate The request body.
 * @param limit How long [delegate] may take to end.
 */
@OptIn(InternalAPI::class)
internal class TimeLimitedByteReadChannel(
	private val delegate: ByteReadChannel,
	limit: Duration,
) : ByteReadChannel by delegate {

	private val deadline = TimeSource.Monotonic.markNow() + limit

	override suspend fun awaitContent(min: Int): Boolean {
		if (delegate.isClosedForRead) return delegate.awaitContent(min)
		return withTimeoutOrNull(-deadline.elapsedNow()) { delegate.awaitContent(min) }
			?: throw RequestTooSlowException()
	}
}
