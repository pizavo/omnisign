package cz.pizavo.omnisign.data.repository

import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Whether this exception, or a cause of it, says that a server was not reached: a timeout, a refused or
 * reset connection, a host that cannot be resolved, or a TLS failure. A server that answered, whatever
 * its answer was, raises none of them.
 */
internal fun Throwable.isTransportFailure(): Boolean = generateSequence(this) { it.cause }.any {
	it is InterruptedIOException || it is SocketException || it is UnknownHostException || it is SSLException
}
