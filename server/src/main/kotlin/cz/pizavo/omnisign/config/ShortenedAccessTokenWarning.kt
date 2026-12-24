package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.auth.sessionEnd

/**
 * The warning the server logs at startup when `auth.session` gives access tokens a longer life than
 * the session they belong to, or `null` when it does not, or authentication is off.
 *
 * Nothing is refused: each token ends with its session (see [sessionEnd]), so the longer
 * [SessionConfig.tokenExpirySeconds] only has less effect than it says. An operator who raised it for
 * clients that cannot refresh would otherwise learn from those clients that they are signed out
 * sooner, and nothing would name [SessionConfig.maxSessionSeconds], the setting to raise.
 *
 * @param authConfig The `auth` block of `server.yml`, or `null` when it has none.
 */
fun shortenedAccessTokenWarning(authConfig: AuthConfig?): String? {
	val session = authConfig?.takeIf { it.enabled }?.session ?: return null
	if (session.tokenExpirySeconds <= session.maxSessionSeconds) return null
	return "⚠️  auth.session.tokenExpirySeconds is ${session.tokenExpirySeconds}, but access tokens end with their " +
		"session at the latest, auth.session.maxSessionSeconds after the sign-in, which is " +
		"${session.maxSessionSeconds}. If clients that cannot refresh need their tokens for longer, raise " +
		"maxSessionSeconds to ${session.tokenExpirySeconds} as well."
}
