package cz.pizavo.omnisign.data.repository

import org.slf4j.MDC
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration

/**
 * Run [download] on a thread of its own and give up on it once [limit] has passed.
 *
 * HttpClient's timeouts limit each wait for the next bytes, not the whole download. A server that sends its answer a
 * byte at a time, headers included, keeps every such wait short and the download going for as long as it likes.
 *
 * Giving up interrupts the thread, which ends a pause before another try and the wait for an LDAP answer, and then
 * calls [abort], which closes the connection of an HTTP request. Neither ends a name lookup or a wait for an FTP
 * server, so the thread may finish one after the caller has gone on. It is a daemon thread, which keeps no program
 * running. What it logs carries the caller's diagnostic context, so the server's log can still tell the request it
 * belongs to.
 *
 * @param threadName The name of the thread, for the log.
 * @param abort Ends the request [download] has sent. It is called only when the download is given up on.
 * @return What [download] returns. What it throws is thrown on.
 * @throws java.util.concurrent.TimeoutException When [limit] passes before the download is over.
 * @throws InterruptedException When the calling thread is interrupted while it waits.
 */
internal fun <T> downloadWithin(limit: Duration, threadName: String, abort: () -> Unit, download: () -> T): T {
	val task = FutureTask(download)
	val context = MDC.getCopyOfContextMap()
	thread(isDaemon = true, name = threadName) {
		context?.let(MDC::setContextMap)
		task.run()
	}
	try {
		return task.get(limit.inWholeNanoseconds, TimeUnit.NANOSECONDS)
	} catch (e: ExecutionException) {
		throw e.cause ?: e
	} finally {
		if (!task.isDone) {
			task.cancel(true)
			abort()
		}
	}
}
