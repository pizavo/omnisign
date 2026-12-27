package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * What one document operation may still spend on downloading issuer certificates, and what it has already
 * downloaded. [AiaDataLoader] asks it before every download.
 *
 * The addresses come from the certificates in the document, so from whoever made it, and an answer can
 * hold a certificate that names further ones. Without a limit on all of them together, a small document
 * could name enough of them to hold up its operation for as long as it liked, however short each download
 * is. So, for one operation:
 * - the downloads take at most [maxTime] in all. The time the operation spends on anything else, such as
 *   fetching revocation lists or waiting for a PIN, does not count: it would cost an honest document the
 *   issuers DSS asks for last;
 * - at most [maxAddresses] addresses are asked;
 * - the answers hold about [maxBytes] in all, as they are kept until the operation ends;
 * - an address is asked once. What came of it, an answer or a failure, serves every later request for it:
 *   DSS builds the same chains again for each step of a signature or an extension;
 * - a server that could not be reached or did not answer in time is not asked for another address
 *   ([unreachableServers]).
 *
 * Only a request that is sent counts as an address. Once a limit is reached, every further download fails
 * at once, which leaves a chain incomplete, as any other failed download does, and one warning says why.
 *
 * The defaults leave an honest document alone. A certificate names one or two addresses and a chain lacks
 * at most three issuers, so [MAX_ADDRESSES] is enough for more than thirty chains from different
 * authorities, such as several signatures and the archive timestamps of many years. Those of one authority
 * share their issuers. An issuer takes a fraction of a second and a few kilobytes. [MAX_TIME] leaves room
 * for ten servers that are gone, which take [RevocationDataLoader.MAX_CONNECT_TIMEOUT_MILLIS] each, and
 * [MAX_BYTES] for several times what a hundred addresses would send.
 *
 * The verifier of each operation gets a loader and a budget of its own from [DssServiceFactory], so
 * neither an earlier document nor another request the server handles at the same time takes any of it. Nor
 * does the search for the timestamp servers of the document, which gets a smaller one ([TrustSearch]).
 *
 * @property maxTime Limit on the time spent on downloads in all.
 * @property maxAddresses Limit on the number of addresses asked.
 * @property maxBytes Size of all answers together from which no further address is asked.
 * @property timeSource Measures the downloads: the system's monotonic clock, or one a spec sets.
 */
class AiaDownloadBudget(
	private val maxTime: Duration = MAX_TIME,
	private val maxAddresses: Int = MAX_ADDRESSES,
	private val maxBytes: Int = MAX_BYTES,
	private val timeSource: TimeSource = TimeSource.Monotonic,
) {
	/** The servers that are not asked for another address, as a download from them failed for want of an answer. */
	val unreachableServers = UnreachableServers("could not be reached or did not answer in time")

	private val outcomes = mutableMapOf<String, Result<ByteArray>>()
	private var spent = Duration.ZERO
	private var received = 0L
	private var warned = false

	/**
	 * The answer of [url], from [ask] the first time and from memory after that.
	 *
	 * @param server The server [url] names, as [unreachableServers] knows it.
	 * @param ask Downloads [url] within the time it is given, which is what is left of [maxTime].
	 * @throws DSSExternalResourceException When a limit is reached or [server] is not to be asked again.
	 *   A failure of [ask] is passed on, each time [url] is asked for.
	 */
	@Synchronized
	fun download(url: String, server: String, ask: (Duration) -> ByteArray): ByteArray {
		outcomes[url]?.let { return it.getOrThrow() }
		unreachableServers.refuseIfUnreachable(server)
		reachedLimit()?.let { refuse(url, it) }
		val started = timeSource.markNow()
		val outcome = runCatching { ask(maxTime - spent) }
		spent += started.elapsedNow()
		received += outcome.getOrNull()?.size ?: 0
		outcomes[url] = outcome
		return outcome.getOrThrow()
	}

	/** Which limit the downloads so far have reached, in words, or `null` when there is room for another. */
	private fun reachedLimit(): String? = when {
		spent >= maxTime -> "the downloads took ${maxTime.toString(DurationUnit.SECONDS)}"
		outcomes.size >= maxAddresses -> "$maxAddresses addresses were asked"
		received >= maxBytes -> "the answers hold $maxBytes bytes"
		else -> null
	}

	/** Refuse to download [url] because of [limit], and warn of it unless that was done already. */
	private fun refuse(url: String, limit: String): Nothing {
		if (!warned) {
			warned = true
			logger.warn {
				"No more issuer certificates are downloaded for this document: $limit, the limit for one operation. " +
						"A certificate chain that lacks an issuer stays incomplete."
			}
		}
		throw DSSExternalResourceException("Refused to download '$url': $limit, the limit for one operation")
	}

	companion object {
		/** Default [maxTime]: twice what a single download gets with the default timeouts. */
		val MAX_TIME: Duration = 60.seconds

		/** Default [maxAddresses]. */
		const val MAX_ADDRESSES = 100

		/** Default [maxBytes]: 8 MiB. */
		const val MAX_BYTES = 8 * AiaDataLoader.MAX_RESPONSE_BYTES
	}
}
