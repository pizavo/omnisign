package cz.pizavo.omnisign.data.repository

/**
 * The loader that sends the requests to a timestamp server.
 *
 * It passes on a timestamp reply that comes with an HTTP error status ([TimestampReplyResponseHandler]), so
 * that a server's refusal reaches DSS with its failure code, and a request that fails names the server
 * without the credentials its URL may hold ([hidingTimestampUrl]). A reply that takes longer to read than the
 * current [DocumentWork] may go on ends the operation before DSS reads it.
 *
 * @param loginGuard Withholds a login the proxy has refused, as every loader's does.
 */
class TimestampDataLoader(loginGuard: ProxyLoginGuard) :
	ProxyAuthDataLoader(ProxyAuthDataLoader.TIMESTAMP_QUERY, loginGuard = loginGuard) {

	init {
		httpClientResponseHandler = TimestampReplyResponseHandler()
	}

	override fun post(url: String, content: ByteArray): ByteArray =
		hidingTimestampUrl(url) { super.post(url, content) }
			.also { DocumentWork.current()?.checkBeforeReading(it) }
}
