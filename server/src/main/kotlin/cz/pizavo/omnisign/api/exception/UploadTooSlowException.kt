package cz.pizavo.omnisign.api.exception

/**
 * Thrown when the rest of an upload does not arrive, or arrives too slowly (see
 * [cz.pizavo.omnisign.api.MultipartFormReader]).
 *
 * Caught by the StatusPages plugin and mapped to HTTP 408 Request Timeout.
 */
class UploadTooSlowException : RuntimeException(
	"The upload stopped or was too slow, so the server gave it up. Check the connection and send the document again.",
)
