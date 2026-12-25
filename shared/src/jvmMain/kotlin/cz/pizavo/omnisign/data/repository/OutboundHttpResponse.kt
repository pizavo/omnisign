package cz.pizavo.omnisign.data.repository

/**
 * The answer of a server to an [OutboundHttpRequest], whatever its status. No answer of a proxy becomes one.
 *
 * @property status The HTTP status.
 * @property reason The reason phrase next to the status, or an empty text without one.
 * @property headers The headers in the order they came, by name and value.
 * @property body The whole body, empty when the answer has none. A call gives up an answer whose body is too
 *   large (see [OutboundHttpCall]).
 */
class OutboundHttpResponse(
	val status: Int,
	val reason: String,
	val headers: List<Pair<String, String>>,
	val body: ByteArray,
)
