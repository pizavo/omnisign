package cz.pizavo.omnisign.data.repository

import java.io.IOException

/**
 * An [OutboundHttpRequest] did not get through the proxy on its way, so the server never answered it, and mostly was
 * never asked.
 *
 * The message names the proxy and what went wrong, and at most the host and port of the server and the username the
 * proxy refused. It holds no password, nothing of the request, and nothing the proxy wrote, so it may stand in a log.
 *
 * @param message What went wrong at which proxy.
 * @param cause What HttpClient made of it, or `null` for a request that was not sent.
 */
class OutboundProxyException(message: String, cause: Throwable? = null) : IOException(message, cause)
