package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.exception.ServerBusyException
import cz.pizavo.omnisign.api.exception.TooManyDocumentRequestsException
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import kotlinx.coroutines.Job

/**
 * Admits the requests that carry a document, so many of one client and so many in all at a time, and refuses the rest
 * before their upload is read.
 *
 * An upload is written to the disk before its request gets its turn in the [DocumentOperationLimiter], which bounds
 * how many documents are worked on but not how many wait. A client that kept uploading faster than the server works
 * would fill the disk. The answer in turn, which may be the signed document, stays in memory until the client has
 * taken it. A request therefore holds a place from before its upload is read until its file is deleted and its answer
 * has gone out.
 *
 * @param limits How many places there are, and how many of them one client may hold.
 */
class DocumentRequestPlaces(private val limits: DocumentRequestsConfig) {

	private val lock = Any()

	/** How many places each client holds, guarded by [lock]. A client that holds none is not listed. */
	private val places = HashMap<ClientKey, Int>()

	/**
	 * Run [request] in a place of [client]'s, and give the place back once both it and [answer] have ended, however
	 * they end. The caller does not wait for [answer].
	 *
	 * @param client Whom the place counts against (see [clientKey]).
	 * @param answer Completes once the answer to the client has gone out or been given up. Without it, the place is
	 *   given back when [request] ends.
	 * @param request Reads the upload, handles it, answers and deletes it.
	 * @return What [request] returns.
	 * @throws TooManyDocumentRequestsException If [client] holds as many places as one client may.
	 * @throws ServerBusyException If all clients together hold every place.
	 */
	suspend fun <T> hold(client: ClientKey, answer: Job? = null, request: suspend () -> T): T {
		take(client)
		try {
			return request()
		} finally {
			if (answer == null) giveBack(client) else answer.invokeOnCompletion { giveBack(client) }
		}
	}

	/** How many places each client holds. A client that holds none is not listed. */
	internal fun placesByClient(): Map<ClientKey, Int> = synchronized(lock) { places.toMap() }

	/** Count one more place against [client], or throw as [hold] does. */
	private fun take(client: ClientKey) = synchronized(lock) {
		val held = places[client] ?: 0
		if (held >= limits.perClient) throw TooManyDocumentRequestsException(limits.perClient)
		if (places.values.sum() >= limits.total) throw ServerBusyException()
		places[client] = held + 1
	}

	/** Count one place less against [client]. */
	private fun giveBack(client: ClientKey) = synchronized(lock) {
		val left = places.getValue(client) - 1
		if (left == 0) places.remove(client) else places[client] = left
	}
}
