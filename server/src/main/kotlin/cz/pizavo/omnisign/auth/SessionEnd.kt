package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.config.SessionConfig
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * When the session of a user who signed in at [authTime] is over: [SessionConfig.maxSessionSeconds] after the sign-in.
 *
 * Everything that bounds a session goes by this instant: the expiry of its access and refresh tokens, the check of an
 * access token and `/auth/refresh`. A client that still gets a token there can therefore use it.
 *
 * The access token and the sessions database hold the time of the sign-in in whole seconds, without its fraction. The
 * end is therefore counted from the second that follows, whether or not [authTime] still has its fraction, so that no
 * session ends before its time. It lasts up to a second longer instead.
 *
 * @param authTime When the user signed in at the identity provider (see [AuthenticatedPrincipal.authTime]).
 * @return The first instant at which the session is over.
 */
internal fun SessionConfig.sessionEnd(authTime: Instant): Instant =
    Instant.fromEpochSeconds(authTime.epochSeconds + 1) + maxSessionSeconds.seconds
