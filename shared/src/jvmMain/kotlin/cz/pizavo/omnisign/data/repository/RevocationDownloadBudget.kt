package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * What one document operation may still spend on revocation data, and what it has already fetched. The two
 * [RevocationDataLoader]s of a verifier share one and ask it before every request.
 *
 * The addresses belong to certificate authorities, but a document decides how many certificates it holds, and
 * DSS asks for each one's revocation data. Without a limit on all requests together, one document could keep an
 * operation busy for as long as it liked, and have it send any number of requests to those authorities. So, for
 * one operation:
 * - the requests take at most the time, number and size of [limits] in all. What the operation spends on
 *   anything else, such as waiting for a PIN, does not count. The time is that of a request from its start to the
 *   end of its answer, whatever the server does in between: one that is running when the time is over is given up
 *   on. The size is that of everything the servers send as a body, a refusal or a redirect too. A redirect that is
 *   followed, or a second try after a connection broke, is part of its request and counts as none of its own;
 * - the same thing is asked once. DSS keeps an answer it accepts, but fetches a list it rejects again for each
 *   certificate that names it, however large the list is, and any list again for the certificates of another
 *   issuer. A timestamp changes that: DSS then wants revocation data that is newer than the timestamp, so
 *   [forgetAnswers] is called after each;
 * - a request that failed is sent once more when DSS needs it again, and no third time;
 * - a server that let [TIMEOUTS_IN_A_ROW] requests in a row wait until they timed out is not asked again. One
 *   such request says little on a slow day, when the next may well be answered, and an answer starts the count
 *   again. Giving up on the first would leave a document whose signers share a responder without its data. Behind
 *   a proxy it may be the proxy that is slow, which looks the same from here, so the error does not blame either.
 *
 * Once a limit is reached, every further request fails at once, which leaves the revocation data of a
 * certificate out, as any other failed request does. The user learns why from [warnings], and one warning in the
 * log names the limit.
 *
 * The verifier of each operation gets one of its own from [DssServiceFactory], so neither an earlier document
 * nor another request the server handles at the same time takes any of it.
 *
 * @property limits How much the operation may fetch.
 * @property timeSource Measures the requests: the system's monotonic clock, or one a spec sets.
 */
class RevocationDownloadBudget(
	private val limits: RevocationDownloadLimits = RevocationDownloadLimits.FOR_OWN_DOCUMENTS,
	private val timeSource: TimeSource = TimeSource.Monotonic,
) {
	private val answers = mutableMapOf<Any, ByteArray>()
	private val failures = mutableMapOf<Any, Int>()
	private val timeouts = mutableMapOf<String, Int>()
	private var requests = 0
	private var spent = Duration.ZERO

	/** When the time is over, if the request that was sent last goes on until then. */
	@Volatile
	private var deadline: TimeMark? = null

	/** The size of all bodies so far. The thread of a request that was given up on may still add to it. */
	private val received = AtomicLong()

	/** Whether something was not fetched because a limit was reached. */
	private val usedUp = AtomicBoolean()

	/** The limit on the time, in the words of an error. */
	private val timeLimit = "the requests took ${limits.maxTime.toString(DurationUnit.SECONDS)}"

	/** The limit on the size, in the words of an error. */
	private val sizeLimit = "the answers hold ${limits.maxBytes} bytes"

	/** What the user should know about the revocation data: that a limit left some of it out, if one did. */
	fun warnings(): List<LocalizableText> =
		if (usedUp.get()) listOf(LocalizableText.of(MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED)) else emptyList()

	/** Forget the answers, because a timestamp was made since, so that DSS can get newer ones. */
	@Synchronized
	fun forgetAnswers() = answers.clear()

	/**
	 * What [url] answers to [content], or to a plain download without it, from [ask] the first time and from memory
	 * after that.
	 *
	 * @param abort Ends the request [ask] has sent; see [downloadWithin], on whose thread [ask] runs.
	 * @param ask Sends the request and reads the answer. It reads each body with [read] or [skip] where it can.
	 * @throws DSSExternalResourceException When a limit is reached, or [url] is not to be asked again, or the
	 *   calling thread is interrupted. A failure of [ask] is passed on.
	 */
	@Synchronized
	fun fetch(url: String, content: ByteArray? = null, abort: () -> Unit = {}, ask: () -> ByteArray): ByteArray {
		val request = url to content?.asList()
		answers[request]?.let { return it }
		val server = (SERVER.find(url)?.value ?: url).lowercase()
		if (failures.getOrDefault(request, 0) >= TRIES) {
			throw DSSExternalResourceException("'$url' is skipped, as it failed $TRIES times in this operation")
		}
		if (timeouts.getOrDefault(server, 0) >= TIMEOUTS_IN_A_ROW) {
			throw DSSExternalResourceException(
				"'$url' is skipped, as $TIMEOUTS_IN_A_ROW requests to $server got no answer in time in this operation"
			)
		}
		val timeLeft = limits.maxTime - spent
		when {
			requests >= limits.maxRequests -> refuse("fetch '$url'", "${limits.maxRequests} requests were sent")
			!timeLeft.isPositive() -> refuse("fetch '$url'", timeLimit)
			received.get() >= limits.maxBytes -> refuse("fetch '$url'", sizeLimit)
		}
		requests++
		val receivedBefore = received.get()
		val started = timeSource.markNow()
		deadline = started + timeLeft
		try {
			val answer = downloadWithin(timeLeft, "revocation-download", abort, ask)
			if (received.get() == receivedBefore) received.addAndGet(answer.size.toLong())
			answers[request] = answer
			timeouts -= server
			return answer
		} catch (_: TimeoutException) {
			refuse("wait any longer for '$url'", timeLimit)
		} catch (e: InterruptedException) {
			Thread.currentThread().interrupt()
			throw DSSExternalResourceException("Unable to fetch '$url': the operation was cancelled", e)
		} catch (e: Exception) {
			failures.merge(request, 1, Int::plus)
			if (generateSequence<Throwable>(e) { it.cause }.any { it is SocketTimeoutException }) {
				timeouts.merge(server, 1, Int::plus)
			}
			throw e
		} finally {
			spent += started.elapsedNow()
		}
	}

	/**
	 * Read the answer in [body] to its end, or until it breaks a limit. What was read counts even when the request
	 * then fails, as an answer that broke a limit does.
	 *
	 * @param close Closes the connection before an error is raised. Closing the stream could otherwise read the rest
	 *   of the answer.
	 * @throws DSSExternalResourceException When the answer would break a limit.
	 */
	fun read(body: InputStream, close: () -> Unit = {}): ByteArray =
		ByteArrayOutputStream().also { copy(body, it, close) }.toByteArray()

	/**
	 * Read [body] as [read] does and keep none of it: the body of an answer nobody needs, as a refusal or a redirect
	 * has one.
	 */
	fun skip(body: InputStream, close: () -> Unit = {}) = copy(body, OutputStream.nullOutputStream(), close)

	/** Copy [body] to [target] and count it, until its end or a limit; [read] says what [close] does. */
	private fun copy(body: InputStream, target: OutputStream, close: () -> Unit) {
		val chunk = ByteArray(READ_CHUNK_BYTES)
		while (true) {
			val limit = when {
				deadline?.hasPassedNow() == true -> timeLimit
				received.get() >= limits.maxBytes -> sizeLimit
				else -> null
			}
			if (limit != null) {
				close()
				refuse("read the rest of an answer", limit)
			}
			val read = try {
				body.read(chunk)
			} catch (e: IOException) {
				close()
				throw e
			}
			if (read < 0) return
			target.write(chunk, 0, read)
			received.addAndGet(read.toLong())
		}
	}

	/** Refuse to do [what] because of [limit], and warn of it unless that was done already. */
	private fun refuse(what: String, limit: String): Nothing {
		if (usedUp.compareAndSet(false, true)) {
			logger.warn {
				"No more revocation data is fetched for this document: $limit, the limit for one operation. " +
						"Certificates that lack it cannot be checked for revocation."
			}
		}
		throw DSSExternalResourceException("Refused to $what: $limit, the limit for one operation")
	}

	companion object {
		/** How often the same thing is asked when it fails. */
		private const val TRIES = 2

		/** The number of requests in a row a server may leave unanswered. */
		private const val TIMEOUTS_IN_A_ROW = 2

		/** Size of each read from an answer. */
		private const val READ_CHUNK_BYTES = 8 * 1024

		/** The scheme, host and port at the start of a URL, which need not be a valid URI after them. */
		private val SERVER = Regex("^[^:/?#]+://[^/?#]*")
	}
}
