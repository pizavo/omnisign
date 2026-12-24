package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownUrl
import org.bouncycastle.asn1.cmp.PKIFailureInfo
import java.net.URISyntaxException
import kotlin.time.Instant

/**
 * Detects TSP (Time-Stamp Protocol) related exceptions thrown by the EU DSS library
 * and extracts human-readable failure reasons from PKIFailureInfo codes.
 *
 * The DSS [eu.europa.esig.dss.service.tsp.OnlineTSPSource] wraps TSA failures in
 * a generic [eu.europa.esig.dss.model.DSSException] whose message contains the
 * string `"timestamp token"` and optionally a `PKIFailureInfo: 0x<hex>` code
 * defined by RFC 3161 § 2.4.2.
 */
class TspErrorDetector {
	
	companion object {
		private val PKI_FAILURE_REGEX = Regex("""PKIFailureInfo:\s*0x([0-9a-fA-F]+)""")
		
		/**
		 * The failures RFC 3161 § 2.4.2 names, in the RFC's order, keyed by the bit each sets in the
		 * code DSS prints.
		 *
		 * DSS prints BouncyCastle's `PKIFailureInfo.toString()`, whose value packs the failure bit
		 * string one byte at a time, its first byte lowest, and the bits of each byte from the most
		 * significant down. RFC bit 0, `badAlg`, therefore reads `0x80`, not `0x1`, and bit 25,
		 * `systemFailure`, reads `0x40000000`. BouncyCastle's own constants hold these values.
		 */
		private val PKI_FAILURE_REASONS: Map<Int, String> = mapOf(
			PKIFailureInfo.badAlg to "badAlg — unrecognized or unsupported algorithm",
			PKIFailureInfo.badRequest to "badRequest — transaction not permitted or supported",
			PKIFailureInfo.badDataFormat to "badDataFormat — submitted data has the wrong format",
			PKIFailureInfo.timeNotAvailable to "timeNotAvailable — TSA's time source is not available",
			PKIFailureInfo.unacceptedPolicy to "unacceptedPolicy — requested TSA policy not supported",
			PKIFailureInfo.unacceptedExtension to "unacceptedExtension — requested extension not supported",
			PKIFailureInfo.addInfoNotAvailable to "addInfoNotAvailable — additional information not available",
			PKIFailureInfo.systemFailure to "systemFailure — internal TSA error",
		)
		
		private val MALFORMED_INDICATORS = listOf(
			"malformed timestamp",
			"invalid tsp response",
			"corrupted stream",
			"failed to construct sequence from byte",
		)

		/**
		 * Wordings `eu.europa.esig.dss.service.tsp.OnlineTSPSource` produces itself, which therefore
		 * attribute a failure to the timestamp request rather than to another part of the extension.
		 *
		 * Two of the [MALFORMED_INDICATORS] — `corrupted stream` and `failed to construct sequence
		 * from byte` — are plain BouncyCastle ASN.1 parse errors that a malformed OCSP or CRL response
		 * raises just as readily. Judging a server unusable on those alone would stop a healthy TSA
		 * from being called because a revocation endpoint returned rubbish.
		 */
		private val TSP_SOURCE_MARKERS = listOf(
			"invalid tsp response",
			"no timestamp token has been retrieved",
			"an error occurred during timestamp request",
		)
	}
	
	/**
	 * Determines whether [exception] (or any of its causes) originates from a TSP / timestamp
	 * failure.
	 *
	 * Detection heuristic: walks the full cause chain and checks whether any message contains
	 * the phrase `"timestamp token"`, `"TSP"` together with failure indicators, or any of
	 * the known malformed-response patterns (e.g. `"Invalid TSP response"`,
	 * `"malformed timestamp"`, `"corrupted stream"`).
	 */
	fun isTspException(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }
			.any { e ->
				val msg = e.message ?: return@any false
				msg.contains("timestamp token", ignoreCase = true) ||
						(msg.contains("TSP", ignoreCase = false) &&
								(msg.contains("Failure", ignoreCase = true) || msg.contains(
									"Status",
									ignoreCase = true
								))) ||
						MALFORMED_INDICATORS.any { indicator -> msg.contains(indicator, ignoreCase = true) }
			}
	
	/**
	 * Determines whether [exception] is a timestamp request to the TSA at [tsaUrl] that failed in a
	 * shape [isTspException] does not recognize, such as an HTTP error status the server answered
	 * with: a refused login or a missing page.
	 *
	 * One of four things in the cause chain attributes the failure to the timestamp request.
	 *
	 * - It holds a [TimestampRequestException], which stands in for the others when [tsaUrl] holds what a
	 *   message must not show.
	 * - A message names [tsaUrl] between square brackets. DSS's `CommonsDataLoader` reports every
	 *   request it could not complete as a `DSSExternalResourceException` reading
	 *   `Unable to process POST call for url [...]. Reason : [...]`, an HTTP error status included,
	 *   whose reason never reaches the protocol layer. It reports a failed OCSP or CRL fetch in the
	 *   same shape, so the URL is what tells the two apart, and only the whole of it: a CRL published
	 *   under the timestamp server's address is not the timestamp server.
	 * - A message carries wording only `eu.europa.esig.dss.service.tsp.OnlineTSPSource` produces,
	 *   such as the `An error occurred during timestamp request` it wraps an I/O failure in.
	 * - A [URISyntaxException] is about [tsaUrl], as for one with a `^` in its password: no request
	 *   can be sent to a URL that is no URI.
	 *
	 * A caller that has to tell a failed timestamp request from a revocation failure asks this first,
	 * because both arrive as a `DSSExternalResourceException`.
	 *
	 * @param exception The caught exception (the whole cause chain is inspected).
	 * @param tsaUrl The configured TSA endpoint, or `null` when none could be resolved, in which case
	 *   only the TSP source's wording attributes the failure.
	 * @return `true` when the failure came from the timestamp request.
	 */
	fun isTimestampRequestFailure(exception: Throwable, tsaUrl: String?): Boolean =
		failedRequest(exception) != null || namesTsa(exception, tsaUrl) || isAttributableToTsp(exception) ||
				isNoUri(exception, tsaUrl)

	/**
	 * Determines whether [exception] means the TSA at [tsaUrl] could not be reached, as opposed to
	 * having answered and refused the request.
	 *
	 * Two conditions must both hold, because DSS reports every failed HTTP call the same way:
	 * `CommonsDataLoader` wraps the transport error in a `DSSExternalResourceException` reading
	 * `Unable to process POST call for url [...]. Reason : [...]`, and produces that same shape for an
	 * OCSP or CRL fetch.
	 *
	 * - The cause chain must say that the server or a proxy on the way to it was not reached, or that the
	 *   proxy did not pass the request on ([TransportFailure]), which rules out a server that answered.
	 * - A message must name [tsaUrl] between square brackets, which rules out a revocation endpoint
	 *   failing while the TSA is fine, one under the TSA's own address included.
	 *
	 * A [TimestampRequestException] says itself what kept the request from the TSA.
	 *
	 * [isTspException] does not cover this case, because it looks for TSP wording that a transport
	 * failure never carries: the request never reached the protocol layer.
	 *
	 * @param exception The caught exception (the whole cause chain is inspected).
	 * @param tsaUrl The configured TSA endpoint. Passing `null` leaves the failure unattributable, so
	 *   the result is `false`.
	 * @return `true` when the TSA could not be reached at all.
	 */
	fun isServerUnreachable(exception: Throwable, tsaUrl: String?): Boolean =
		transportFailure(exception, tsaUrl) != null

	/**
	 * What kept the request of [exception] from the TSA at [tsaUrl], or `null` when the TSA answered or the
	 * failure cannot be put down to it ([isServerUnreachable]).
	 */
	private fun transportFailure(exception: Throwable, tsaUrl: String?): TransportFailure? {
		val request = failedRequest(exception)
		return when {
			request != null -> request.transportFailure
			namesTsa(exception, tsaUrl) -> exception.transportFailure()
			else -> null
		}
	}

	/** The [TimestampRequestException] in the [exception] cause chain, or `null` when there is none. */
	private fun failedRequest(exception: Throwable): TimestampRequestException? =
		generateSequence(exception) { it.cause }.firstNotNullOfOrNull { it as? TimestampRequestException }

	/**
	 * The answer of a timestamp server that had no time for the request, which a [TimestampRequestException]
	 * holds itself and which is otherwise among the causes of [exception], or `null` when that is not why the
	 * request failed.
	 */
	private fun busyServer(exception: Throwable): TimestampServerBusyException? =
		failedRequest(exception)?.busyServer ?: exception.busyServer()

	/**
	 * Whether a message in the [exception] cause chain names [tsaUrl] between the square brackets
	 * DSS's data loader puts around the address of a request it could not complete. Matching the
	 * brackets too keeps a longer address that starts with [tsaUrl], such as a CRL the timestamp
	 * server's host publishes, from passing for it. A `null` or blank [tsaUrl] names nothing.
	 */
	private fun namesTsa(exception: Throwable, tsaUrl: String?): Boolean =
		!tsaUrl.isNullOrBlank() && generateSequence(exception) { it.cause }
			.mapNotNull { it.message }
			.any { it.contains("[$tsaUrl]", ignoreCase = true) }

	/**
	 * Whether the [exception] cause chain says that [tsaUrl] is no URI. The white space around it does
	 * not count, because DSS leaves it out before it reads the URL.
	 */
	private fun isNoUri(exception: Throwable, tsaUrl: String?): Boolean =
		generateSequence(exception) { it.cause }.any { it is URISyntaxException && it.input.trim() == tsaUrl?.trim() }

	/**
	 * Classify how a timestamp request failed.
	 *
	 * The kinds answer two different questions about one exception. A batch asks whether calling
	 * the server again is worth anything, which
	 * [TimestampFailureKind.isServerWide][cz.pizavo.omnisign.domain.model.error.isServerWide] answers.
	 * An operator asks which problem it was, since [TimestampFailureKind.UNREACHABLE] is an outage to
	 * wait out, as [TimestampFailureKind.BUSY] is, while [TimestampFailureKind.MALFORMED_RESPONSE] is
	 * usually a URL that does not point at an RFC 3161 endpoint, and
	 * [TimestampFailureKind.UNSUPPORTED_ALGORITHM] a hash algorithm the server does not support.
	 *
	 * [TimestampFailureKind.MALFORMED_RESPONSE] additionally requires wording from
	 * [TSP_SOURCE_MARKERS], so that an ASN.1 parse failure coming from a revocation response is not
	 * blamed on the TSA. A refusal whose failure code names `badAlg` is
	 * [TimestampFailureKind.UNSUPPORTED_ALGORITHM]. Everything else is
	 * [TimestampFailureKind.REJECTED], which is the safe default because it is the one kind that does
	 * not stop a batch.
	 *
	 * @param exception The caught exception (the whole cause chain is inspected).
	 * @param tsaUrl The configured TSA endpoint, used to attribute a transport failure.
	 * @return The kind of failure [exception] represents.
	 */
	fun classify(exception: Throwable, tsaUrl: String?): TimestampFailureKind = when {
		busyServer(exception) != null -> TimestampFailureKind.BUSY
		isServerUnreachable(exception, tsaUrl) -> TimestampFailureKind.UNREACHABLE
		isMalformedResponse(exception) && isAttributableToTsp(exception) ->
			TimestampFailureKind.MALFORMED_RESPONSE

		rejectsHashAlgorithm(exception) -> TimestampFailureKind.UNSUPPORTED_ALGORITHM
		else -> TimestampFailureKind.REJECTED
	}

	/**
	 * Whether the [exception] cause chain carries wording only the DSS TSP source emits, which tells a
	 * generic ASN.1 failure apart from one the timestamp request produced.
	 */
	private fun isAttributableToTsp(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }
			.mapNotNull { it.message }
			.any { msg -> TSP_SOURCE_MARKERS.any { marker -> msg.contains(marker, ignoreCase = true) } }

	/**
	 * Checks whether the [exception] cause chain contains indicators of a malformed
	 * or unparseable TSP response (e.g., the server returned HTML or a truncated byte stream).
	 */
	fun isMalformedResponse(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }
			.any { e ->
				val msg = e.message ?: return@any false
				MALFORMED_INDICATORS.any { indicator -> msg.contains(indicator, ignoreCase = true) }
			}
	
	/**
	 * The message for a failed timestamp request to the server at [tsaUrl], keyed so that each
	 * frontend can show it in its own language. It names the server by its URL, as [shownUrl] shows it,
	 * because the server sends the message to its clients, and the failures the timestamp server
	 * named, if any, as [parsePkiFailureReason] describes them. When the response is malformed
	 * (e.g., the TSA returned HTML instead of an ASN.1 timestamp token), a dedicated hint is produced.
	 * A server that has no time for the request is named as busy, with the time after which it wants to be
	 * asked again when its answer gives one.
	 *
	 * When a proxy kept the request from the server, because it could not be reached itself or did not
	 * pass the request on, the message says so. It does not name the proxy, which clients of the server
	 * have no business to know; the message of the exception does.
	 *
	 * A refusal that names `badAlg` gets the remedy along: the server does not support
	 * [hashAlgorithm], the hash algorithm set for the timestamp server, so another one is to be set,
	 * SHA-256 unless it was SHA-256 already, as that is the one nearly every server supports.
	 *
	 * @param exception The caught exception (cause chain is inspected).
	 * @param tsaUrl The URL of the timestamp server the request went to.
	 * @param hashAlgorithm The hash algorithm the request digested with, or `null` when unknown,
	 *   which leaves the remedy out.
	 * @return The keyed message, which each frontend renders in its own language.
	 */
	fun userMessage(exception: Throwable, tsaUrl: String, hashAlgorithm: HashAlgorithm? = null): LocalizableText.Keyed {
		val server = shownUrl(tsaUrl)
		busyServer(exception)?.let { busy ->
			val time = busy.askAgainAt ?: return LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY, server)
			return LocalizableText.of(
				MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL, server, Instant.fromEpochSeconds(time.epochSeconds).toString(),
			)
		}
		val notReached = when (transportFailure(exception, tsaUrl)) {
			TransportFailure.SERVER_UNREACHABLE -> MessageKey.TIMESTAMP_SERVER_UNREACHABLE
			TransportFailure.PROXY_UNREACHABLE -> MessageKey.TIMESTAMP_PROXY_UNREACHABLE
			TransportFailure.PROXY_REFUSED -> MessageKey.TIMESTAMP_PROXY_REFUSED
			null -> null
		}
		if (notReached != null) return LocalizableText.of(notReached, server)

		if (isMalformedResponse(exception)) {
			return LocalizableText.of(MessageKey.TIMESTAMP_MALFORMED_RESPONSE, server)
		}

		val reason = parsePkiFailureReason(exception)
			?: return LocalizableText.of(MessageKey.TIMESTAMP_NO_TOKEN, server)
		return when {
			hashAlgorithm == null || !rejectsHashAlgorithm(exception) ->
				LocalizableText.of(MessageKey.TIMESTAMP_REJECTED, server, reason)

			hashAlgorithm == HashAlgorithm.SHA256 ->
				LocalizableText.of(MessageKey.TIMESTAMP_SHA256_REJECTED, server, reason)

			else -> LocalizableText.of(MessageKey.TIMESTAMP_HASH_REJECTED, server, reason, hashAlgorithm.name)
		}
	}

	/**
	 * The message of [exception], which stopped an operation that may ask the server at [tsaUrl] for a
	 * timestamp, with that URL as [shownUrl] shows it wherever the message names it, as DSS's data
	 * loader does for every request it could not complete. It goes with the error as its details, which
	 * the server sends to its clients in development mode.
	 *
	 * Where [shownUrl] cannot tell what in the URL is secret and shows its scheme alone, the message ends
	 * with it: the reason DSS writes after the URL may name the host the request went to, which is then a
	 * part of the user information.
	 *
	 * @param exception The caught exception, whether the timestamp request failed or something else.
	 * @param tsaUrl The URL of the configured timestamp server, or `null` when there is none.
	 * @return The message, or `null` when the exception carries none.
	 */
	fun details(exception: Throwable, tsaUrl: String?): String? {
		val url = tsaUrl?.trim().orEmpty()
		val shown = shownUrl(url)
		val message = exception.message
		return when {
			message == null || shown == url -> message
			shown.substringAfter("://") == LEFT_OUT_OF_URL && message.contains(url, ignoreCase = true) ->
				message.take(message.indexOf(url, ignoreCase = true)) + shown
			else -> message.replace(url, shown, ignoreCase = true)
		}
	}

	/**
	 * Whether the first PKIFailureInfo code in the [exception]'s cause chain names `badAlg`: the
	 * server does not support the hash algorithm the request digested with.
	 */
	fun rejectsHashAlgorithm(exception: Throwable): Boolean =
		failureCode(exception)?.let { code -> (code and PKIFailureInfo.badAlg) != 0 } == true

	/**
	 * Decodes the first PKIFailureInfo code in the [exception]'s cause chain into the failures it
	 * names.
	 *
	 * The code is a set of bits, packed as [PKI_FAILURE_REASONS] describes. Every failure RFC 3161
	 * names whose bit is set is described, in the RFC's order and joined by `; `, and the bits it
	 * does not name, such as the further failures of RFC 4210, follow together as an unknown failure
	 * code. A code too long to be one BouncyCastle printed is reported whole as an unknown failure
	 * code.
	 *
	 * @return The description, or `null` when the chain carries no code or the code sets no bit.
	 */
	fun parsePkiFailureReason(exception: Throwable): String? {
		val hex = failureCodeHex(exception) ?: return null
		val code = failureCode(exception) ?: return "unknown failure code 0x$hex"
		val named = PKI_FAILURE_REASONS.filterKeys { bit -> (code and bit) != 0 }
		val unnamed = named.keys.fold(code) { rest, bit -> rest and bit.inv() }
		val unknown = if (unnamed == 0) emptyList() else listOf("unknown failure code 0x${unnamed.toUInt().toString(16)}")
		return (named.values + unknown).joinToString("; ").ifEmpty { null }
	}

	/**
	 * The hexadecimal digits of the first PKIFailureInfo code in the [exception]'s cause chain, as
	 * DSS prints it, or `null` when the chain carries none.
	 */
	private fun failureCodeHex(exception: Throwable): String? {
		val allMessages = generateSequence(exception) { it.cause }
			.mapNotNull { it.message }
			.joinToString(" ")
		return PKI_FAILURE_REGEX.find(allMessages)?.groupValues?.get(1)
	}

	/**
	 * The first PKIFailureInfo code in the [exception]'s cause chain, or `null` when the chain
	 * carries none or one too long to be a code BouncyCastle printed.
	 */
	private fun failureCode(exception: Throwable): Int? =
		failureCodeHex(exception)?.toUIntOrNull(16)?.toInt()
}


