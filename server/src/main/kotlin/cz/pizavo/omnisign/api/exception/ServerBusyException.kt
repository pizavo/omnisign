package cz.pizavo.omnisign.api.exception

/**
 * Thrown before a request's document is read when the server already has as many document requests of all clients
 * together as it takes at a time (see [cz.pizavo.omnisign.api.DocumentRequestPlaces]).
 *
 * Caught by the StatusPages plugin and mapped to HTTP 503 Service Unavailable.
 */
class ServerBusyException : RuntimeException(
	"The server is busy with as many documents as it takes at a time. Send this one again in a little while.",
)
