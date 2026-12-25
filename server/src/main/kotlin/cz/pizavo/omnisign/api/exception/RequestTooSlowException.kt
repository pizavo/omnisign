package cz.pizavo.omnisign.api.exception

/**
 * Thrown when the body of a request that is no upload has not arrived whole in the time it has (see
 * [cz.pizavo.omnisign.plugins.configureRequestBodyLimit]).
 *
 * Caught by the StatusPages plugin and mapped to HTTP 408 Request Timeout.
 */
class RequestTooSlowException : RuntimeException(
	"The request did not arrive whole in time, so the server gave it up. Check the connection and send it again.",
)
