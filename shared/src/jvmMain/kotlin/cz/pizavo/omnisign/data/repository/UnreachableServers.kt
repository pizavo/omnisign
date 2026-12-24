package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * The servers one operation does not ask again, because an earlier request to them came to nothing.
 * [RevocationDataLoader] and [AiaDataLoader] keep one for each operation, so the next operation does ask
 * the servers it holds.
 *
 * @property reason What the servers failed at, as the error of a skipped request says it: "is skipped, as
 *   it [reason] earlier in this operation".
 */
class UnreachableServers(private val reason: String) {

	private val servers: MutableSet<String> = ConcurrentHashMap.newKeySet()

	/** Note that [server] is not to be asked again. */
	fun add(server: String) {
		servers += server
	}

	/**
	 * Check that [server] may still be asked.
	 *
	 * @throws DSSExternalResourceException When it is one of the servers not to ask again.
	 */
	fun refuseIfUnreachable(server: String) {
		if (server in servers) {
			throw DSSExternalResourceException("$server is skipped, as it $reason earlier in this operation")
		}
	}

	/**
	 * Run [ask], which asks [server] for data, unless [server] is one not to ask again. It becomes one
	 * when [ask] fails because no connection came about or [isTimeout] says so.
	 *
	 * @param isTimeout Whether an error says that [server] kept the request waiting for too long, which
	 *   HTTP and LDAP report with different exceptions.
	 * @throws DSSExternalResourceException When [server] is not to be asked again.
	 */
	fun <T> askUnlessUnreachable(server: String, isTimeout: (Throwable) -> Boolean, ask: () -> T): T {
		refuseIfUnreachable(server)
		try {
			return ask()
		} catch (e: Exception) {
			val unreachable = generateSequence<Throwable>(e) { it.cause }.any {
				it is ConnectException || it is NoRouteToHostException || it is UnknownHostException || isTimeout(it)
			}
			if (unreachable) add(server)
			throw e
		}
	}
}
