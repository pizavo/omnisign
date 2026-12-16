package cz.pizavo.omnisign.plugins

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.*
import io.ktor.server.auth.OAuth2RequestParameters
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.request.*

private val logger = KotlinLogging.logger {}

/**
 * The query parameters whose values [loggedRequestUri] keeps: those the server's routes read that hold no secret, and
 * those with which an identity provider tells the callback why a sign-in failed (RFC 6749, section 4.1.2.1).
 */
private val LOGGED_QUERY_PARAMETERS = setOf(
	"profile",
	RETURN_TO_PARAMETER,
	OAuth2RequestParameters.Error,
	OAuth2RequestParameters.ErrorDescription,
	"error_uri",
)

/**
 * What [loggedRequestUri] writes in place of a value it leaves out.
 */
private const val REDACTED_VALUE = "***"

/**
 * Install Ktor [CallLogging] plugin that logs every HTTP request at INFO level.
 *
 * Each log line includes the HTTP status, method, URI, and the correlation ID
 * provided by [configureCallId] (the `X-Request-Id` value for the call). The ID
 * is also registered in the MDC under key `"request-id"` via [callIdMdc], making
 * it available in all log messages emitted during that request's lifecycle.
 *
 * The URI is written as [loggedRequestUri] gives it, without the values of query parameters
 * that may be secret, such as the authorization code and the `state` that an identity
 * provider sends to `/auth/callback/{name}`.
 */
fun Application.configureCallLogging() {
	install(CallLogging) {
		callIdMdc("request-id")
		format { call ->
			val status = call.response.status()
			val method = call.request.httpMethod.value
			val uri = loggedRequestUri(call.request.uri)
			val id = call.callId ?: "-"
			"$status | $method $uri | id=$id"
		}
	}
}

/**
 * The request URI that [configureCallLogging] writes for [uri]: its path as sent, and its query with the name of every
 * parameter, but with the value of each replaced by `***`, except the values of `profile`, `returnTo`, `error`,
 * `error_description` and `error_uri`. Those say which profile a request asked for, where a sign-in is to return, and
 * why an identity provider refused one, and none is secret.
 *
 * An identity provider sends the browser back to `/auth/callback/{name}` with the authorization code and the signed
 * `state` in the query, where a log line would keep them for anyone who can read the log. Values are left out on every
 * path, not on the callbacks alone, so that they are left out too where a callback does not reach its route, as behind
 * a proxy that passes on the path prefix of `OMNISIGN_EXTERNAL_URL`. A parameter's name is compared as sent, so one
 * whose name is percent-encoded loses its value too.
 *
 * @param uri The request's path and query, as [ApplicationRequest.uri] gives them.
 */
internal fun loggedRequestUri(uri: String): String {
	val query = uri.substringAfter('?', missingDelimiterValue = "")
	if (query.isEmpty()) return uri
	val parameters = query.split('&').joinToString("&") { parameter ->
		val name = parameter.substringBefore('=')
		if ('=' !in parameter || name in LOGGED_QUERY_PARAMETERS) parameter else "$name=$REDACTED_VALUE"
	}
	return "${uri.substringBefore('?')}?$parameters"
}
