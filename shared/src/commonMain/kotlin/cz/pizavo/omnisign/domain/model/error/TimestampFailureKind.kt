package cz.pizavo.omnisign.domain.model.error

/**
 * Why a timestamp request failed, as carried by [ArchivingError.TimestampFailed].
 *
 * A classification rather than a single "is it worth trying again" flag, because two of the kinds are
 * equivalent to a batch but call for opposite responses from whoever has to fix them: an unreachable
 * server is an outage to wait out, while one that answers without producing a timestamp usually means
 * the configured URL is not an RFC 3161 endpoint. A boolean would answer the first question and lose
 * the second.
 */
enum class TimestampFailureKind {

    /**
     * The request never reached the server — a connect or read timeout, a refused or reset
     * connection, an unresolvable host, a TLS failure, or a proxy that could not be reached itself or
     * did not pass the request on.
     */
    UNREACHABLE,

    /**
     * The server answered that it has no time for the request, with the HTTP status 429 or 503. The next
     * request of a batch would only add to its load.
     */
    BUSY,

    /**
     * The server answered, but with something that is not a timestamp token: an error page from a
     * reverse proxy, a truncated stream, or an endpoint that does not speak RFC 3161. So does one whose
     * timestamp does not verify.
     */
    MALFORMED_RESPONSE,

    /**
     * The server answered and refused this particular request, typically with an RFC 3161
     * `PKIFailureInfo` code.
     *
     * Also the fallback for a timestamp failure that could not be classified further. That is the safe
     * default, being the one kind that does not stop a batch from calling the server again.
     */
    REJECTED,

    /**
     * The server refused the request with the RFC 3161 failure `badAlg`: it does not support the hash
     * algorithm the timestamp server is set to. Every request made with that setting digests with the
     * same algorithm, so unlike [REJECTED] this says the next one will be refused too, until the
     * setting changes.
     */
    UNSUPPORTED_ALGORITHM,
}

/**
 * Whether this failure is a property of the server rather than of one request, so the next document
 * would meet it identically.
 *
 * A batch uses this to decide whether calling the same server again is worth anything.
 * [TimestampFailureKind.REJECTED] is excluded: the server is working and declining this request,
 * which says nothing about the next one. [TimestampFailureKind.UNSUPPORTED_ALGORITHM] is a property
 * of the server and the hash algorithm together, so a batch that sends another algorithm to the same
 * server is to call it again.
 */
val TimestampFailureKind.isServerWide: Boolean
    get() = this != TimestampFailureKind.REJECTED
