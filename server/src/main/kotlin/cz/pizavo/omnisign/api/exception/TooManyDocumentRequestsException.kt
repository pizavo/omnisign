package cz.pizavo.omnisign.api.exception

/**
 * Thrown before a request's document is read when its client already has [limit] document requests at the server, the
 * most one client may have at a time (see [cz.pizavo.omnisign.api.DocumentRequestPlaces]).
 *
 * Caught by the StatusPages plugin and mapped to HTTP 429 Too Many Requests.
 *
 * @property limit The most document requests one client may have at a time.
 */
class TooManyDocumentRequestsException(val limit: Int) : RuntimeException(
	"This server takes at most $limit documents from one client at a time, and that many of yours are still being " +
		"uploaded, waiting or in work. Send this one again once one of them has been answered.",
)
