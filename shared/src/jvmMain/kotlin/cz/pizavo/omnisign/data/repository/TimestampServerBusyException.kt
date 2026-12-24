package cz.pizavo.omnisign.data.repository

import java.io.IOException
import kotlin.time.Instant

/**
 * A timestamp server answered that it has no time for the request, with the HTTP status `429` or `503`.
 * [TimestampReplyResponseHandler] raises it and [TspErrorDetector] finds it among the causes of the failure DSS
 * reports.
 *
 * @param refusal The error DSS's own response handler raises for the answer, whose message names the status.
 * @property askAgainAt When the server wants to be asked again, or `null` when its answer does not say.
 */
class TimestampServerBusyException(refusal: IOException, val askAgainAt: Instant?) :
	IOException(refusal.message, refusal)

/** The [TimestampServerBusyException] among this exception and its causes, or `null` when there is none. */
internal fun Throwable.busyServer(): TimestampServerBusyException? =
	generateSequence(this) { it.cause }.filterIsInstance<TimestampServerBusyException>().firstOrNull()
