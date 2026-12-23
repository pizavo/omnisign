package cz.pizavo.omnisign.plugins

import io.ktor.http.HttpHeaders
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.response.header

/**
 * The plugin that marks every answer of the routes it is installed on `Cache-Control: no-store`, so
 * that no browser or proxy keeps a copy of it.
 *
 * It is installed on the sign-in routes under `/auth`, whose answers carry access and refresh tokens, hand-off codes and the
 * signed-in user. RFC 6749 §5.1 requires the header on a token response, and the callback needs it
 * most: the browser navigates to it, so without the header the tokens or the code could stay in the
 * browser's cache for the next person at a shared machine.
 *
 * The header is set as soon as a call reaches the route, before rate limiting and authentication, so
 * that it is also on an answer one of them gives in the route's place, and on an error answered by
 * `StatusPages`.
 */
internal val NoStore: RouteScopedPlugin<Unit> = createRouteScopedPlugin("NoStore") {
	onCall { call -> call.response.header(HttpHeaders.CacheControl, "no-store") }
}
