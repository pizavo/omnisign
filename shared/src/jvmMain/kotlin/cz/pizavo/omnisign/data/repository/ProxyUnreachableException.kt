package cz.pizavo.omnisign.data.repository

import org.apache.hc.core5.http.HttpHost
import java.io.IOException
import java.net.ConnectException

/**
 * A request failed because no connection to the proxy on its route came about ([ProxyConnectExec]), so
 * its server was never asked. The message names the proxy and what [cause] says.
 *
 * It is a [ConnectException], as [cause] mostly is, because HttpClient does not send a request again after
 * one, and [TspErrorDetector] takes one for a server that could not be reached.
 *
 * @param proxy The proxy on the request's route.
 * @param cause Why there is no connection to it.
 */
class ProxyUnreachableException(proxy: HttpHost, cause: IOException) : ConnectException(
	"The proxy ${proxy.toHostString()} could not be reached: ${cause.message ?: cause.javaClass.simpleName}"
) {

	init {
		initCause(cause)
	}
}
