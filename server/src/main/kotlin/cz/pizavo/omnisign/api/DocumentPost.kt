package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.ServerConfig
import io.ktor.server.routing.*
import org.koin.ktor.ext.inject

/**
 * Mount a `POST` route that works on an uploaded document, and have [handler] answer only the requests the server
 * takes on.
 *
 * Before the body is read, a request is refused when [operation] is disabled ([requireOperation]), when it names a
 * profile in its query string ([requireNoQueryProfile]), and when its client, or all clients together, already have as
 * many documents at the server as they may. Only that last check gives it one of the [DocumentRequestPlaces], so a
 * request refused by another, or for want of a sign-in, never takes one. The place is given back when [handler] has
 * ended and the answer has gone out to the client ([AnswerDelivery]).
 *
 * @param path The route's path.
 * @param operation The operation the route belongs to.
 * @param handler Reads the body with [receiveParts], answers the request and deletes the upload with
 *   [deleteFileParts].
 */
fun Route.documentPost(path: String, operation: AllowedOperation, handler: suspend RoutingContext.() -> Unit) {
	val serverConfig by inject<ServerConfig>()
	val places by inject<DocumentRequestPlaces>()

	post(path) {
		if (!call.requireOperation(operation, serverConfig)) return@post
		if (!call.requireNoQueryProfile()) return@post
		places.hold(call.clientKey(), answer = AnswerDelivery.of(call)?.ended) { handler() }
	}
}
