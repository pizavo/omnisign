package cz.pizavo.omnisign.data.repository

import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * What kept a request from being answered by its server ([transportFailure]). A server that answered,
 * whatever its answer was, raises none of them.
 */
enum class TransportFailure {
	/**
	 * The server was not reached: a timeout, a refused or reset connection, a host that cannot be resolved,
	 * or a TLS failure.
	 */
	SERVER_UNREACHABLE,

	/** The proxy on the way to the server could not be reached ([ProxyUnreachableException]). */
	PROXY_UNREACHABLE,

	/**
	 * A proxy that was reached did not pass the request on: it opened no tunnel to the server, gave no proper
	 * answer when it was asked for one, sent an answer of its own through one, or refused the proxy login or
	 * asked for one that is not configured.
	 */
	PROXY_REFUSED,
}

/**
 * What kept a request from being answered by its server, as this exception or a cause of it says, or `null`
 * when they say nothing of the kind.
 */
internal fun Throwable.transportFailure(): TransportFailure? {
	val causes = generateSequence(this) { it.cause }
	return when {
		causes.any { it is ProxyUnreachableException } -> TransportFailure.PROXY_UNREACHABLE

		causes.any {
			it is ProxyTunnelRefusedException || it is ProxyNoAnswerException ||
					it is ProxyForgedAnswerException || it is ProxyLoginRefusedException ||
					it is ProxyLoginRequiredException
		} -> TransportFailure.PROXY_REFUSED

		causes.any {
			it is InterruptedIOException || it is SocketException || it is UnknownHostException || it is SSLException
		} -> TransportFailure.SERVER_UNREACHABLE

		else -> null
	}
}
