package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.auth.MAX_PROVIDER_NAME_LENGTH
import cz.pizavo.omnisign.auth.characterCount
import cz.pizavo.omnisign.auth.isMatchableEmailDomainEntry
import cz.pizavo.omnisign.domain.model.text.shownUrl
import java.net.URI

/**
 * Validate operator-supplied authentication configuration at server startup.
 *
 * Catches six classes of misconfiguration that the data-class layer cannot:
 *
 * 1. **Empty `allowedEmailDomains` on an [OidcProviderConfig].** Jackson can reject the
 *    missing-field case (since the property is non-nullable with no default) but it
 *    cannot detect an explicit `allowedEmailDomains: []` in YAML. For a signing service
 *    that distinction matters: an empty list reads as "deny everyone" to the operator
 *    but, without this check, would collapse into "allow everyone" at the deserialiser
 *    level. Both the empty and the missing case must surface with the same
 *    operator-facing message so the path of least resistance is to make a deliberate
 *    choice (`["*"]` for explicit allow-all, or a concrete list).
 *
 *    Two lists that look deliberate are refused as well, since each fails open or shut:
 *    `"*"` beside other entries, which restrict nothing because the filter admits every
 *    account once `"*"` is listed; and an entry no address can match (see
 *    [isMatchableEmailDomainEntry]), such as `"@contoso.com"` or `"https://contoso.com"`,
 *    which quietly turns away every login it was meant to admit.
 *
 * 2. **Empty value list under `requiredClaims.<key>`.** A `requiredClaims` entry with
 *    no accepted values silently rejects every login on that claim — almost always a
 *    typo where the operator meant to write actual values. Surfacing it loudly at
 *    startup prevents a quiet 100%-rejection outage in production.
 *
 * 3. **Malformed `allowedRedirectUris` entries.** These are matched exactly and nothing
 *    normalises them first, so an entry that is not a complete absolute URL can only ever
 *    fail to match — a login that dead-ends at the callback rather than an error anyone can
 *    trace. Rejecting `http` for non-loopback hosts belongs here too: the entry decides
 *    where a hand-off code is delivered, and delivering one over cleartext hands it to the
 *    network. Neither is something [cz.pizavo.omnisign.auth.isRedirectUriAllowed] can
 *    reasonably second-guess at request time — by then the operator is not watching.
 *
 * 4. **A scope Sign in with Apple does not offer** on a [SsoProviderPreset.APPLE] provider,
 *    such as the default `profile`. Apple would refuse every login at its own page, where the
 *    operator sees nothing of it.
 *
 * 5. **A provider name longer than [MAX_PROVIDER_NAME_LENGTH].** The sessions database holds no
 *    longer one, so every login through that provider would fail after the user has signed in.
 *
 * 6. **A duration of the `session` block that is 0 or less**, such as `maxSessionSeconds: 0` written
 *    to mean "no limit". The server would sign users in at the identity provider and then turn them
 *    away, or issue tokens that have expired already, and nothing would name the setting.
 *
 * Called from [cz.pizavo.omnisign.moduleWith] before any provider-dependent component
 * is wired into the application module, so a misconfiguration aborts the server boot
 * with a clear `IllegalArgumentException` rather than producing an undefined runtime
 * state.
 *
 * @param authConfig Root authentication configuration, or `null` when the server configuration has
 *   none. A block that sets `enabled: false` is checked as well.
 * @throws IllegalArgumentException with a provider-named message when any OIDC provider
 *   has a name of more than [MAX_PROVIDER_NAME_LENGTH] characters,
 *   an empty `allowedEmailDomains` list, one that holds `"*"` beside other entries or an
 *   entry no address can match, a `requiredClaims` entry with an empty accepted-values
 *   list, or, under the Apple preset, a scope Apple does not offer, and with the offending
 *   entry when an `allowedRedirectUris` entry is not an absolute `https` URL (or an `http` one
 *   on a loopback host), and with the setting when `tokenExpirySeconds`,
 *   `refreshTokenLifetimeSeconds` or `maxSessionSeconds` is 0 or less.
 */
fun validateAuthConfig(authConfig: AuthConfig?) {
	val config = authConfig ?: return
	config.providers.filterIsInstance<OidcProviderConfig>().forEach { provider ->
		require(provider.name.characterCount() <= MAX_PROVIDER_NAME_LENGTH) {
			"provider '${provider.name}' has a name of more than $MAX_PROVIDER_NAME_LENGTH characters, which the " +
				"sessions database does not hold, so no login through it could succeed. Shorten the name, and " +
				"change the redirect URI registered at the identity provider and the name of the secret with it."
		}
		require(provider.allowedEmailDomains.isNotEmpty()) {
			"provider '${provider.name}' must set allowedEmailDomains. " +
				"Use [\"*\"] to allow any domain, or list specific ones."
		}
		require("*" !in provider.allowedEmailDomains || provider.allowedEmailDomains.all { it == "*" }) {
			"provider '${provider.name}' lists \"*\" in allowedEmailDomains beside other entries. " +
				"\"*\" admits every account the identity provider signs in, so the other entries " +
				"would restrict nothing. Use [\"*\"] alone to allow any domain, or list only the " +
				"domains to allow."
		}
		provider.allowedEmailDomains.forEach { entry ->
			require(isMatchableEmailDomainEntry(entry)) {
				"provider '${provider.name}' has the allowedEmailDomains entry '$entry', which no " +
					"email address can match, so it would admit nobody. Write the bare domain, " +
					"e.g. \"contoso.com\", with no '@', scheme, wildcard, spaces or trailing dot. A " +
					"domain with ß, the Greek final ς or a zero-width joiner matches only in its " +
					"xn-- spelling."
			}
		}
		provider.requiredClaims?.forEach { (key, values) ->
			require(values.isNotEmpty()) {
				"provider '${provider.name}' has requiredClaims.$key with no accepted values — " +
					"all logins would be rejected. Either list values or remove the key."
			}
		}
		if (provider.preset == SsoProviderPreset.APPLE) {
			val unsupported = provider.scopes.filterNot { it in APPLE_SCOPES }
			require(unsupported.isEmpty()) {
				"provider '${provider.name}' uses the APPLE preset and requests the scopes " +
					"${unsupported.joinToString()}, which Sign in with Apple does not offer. Set " +
					"scopes: [openid, email]; without a scopes list, the provider requests " +
					"openid, email and profile."
			}
		}
	}
	config.allowedRedirectUris.forEach(::validateRedirectUri)
	validateSessionDurations(config.session)
}

/**
 * Check that each duration of the `auth.session` block is above zero.
 *
 * @param session The block, with the default of every setting it leaves out.
 * @throws IllegalArgumentException naming the setting, its value and what it would do.
 */
private fun validateSessionDurations(session: SessionConfig) {
	require(session.tokenExpirySeconds >= 1) {
		"auth.session.tokenExpirySeconds is ${session.tokenExpirySeconds}, which would let every access " +
			"token expire as it is issued, so that the server would answer every request with 401. Set it to the " +
			"number of seconds an access token lasts, 1 or more, or remove it for the default of 5 minutes."
	}
	require(session.refreshTokenLifetimeSeconds >= 1) {
		"auth.session.refreshTokenLifetimeSeconds is ${session.refreshTokenLifetimeSeconds}, which would let " +
			"every refresh token expire as it is issued, so that users would have to sign in again whenever an " +
			"access token expires. Set it to the number of seconds a session lasts without being refreshed, 1 or " +
			"more, or remove it for the default of 30 days."
	}
	require(session.maxSessionSeconds >= 1) {
		"auth.session.maxSessionSeconds is ${session.maxSessionSeconds}, which would end every session as it starts, " +
			"so that sign-ins would be turned away with 401 SESSION_EXPIRED. Set it to the number of seconds a " +
			"session lasts from the sign-in, 1 or more, or remove it for the default of 8 hours."
	}
}

/**
 * The scopes Sign in with Apple offers, per its discovery document.
 */
private val APPLE_SCOPES = setOf("openid", "name", "email")

/**
 * Check a single `auth.allowedRedirectUris` entry.
 *
 * The host is compared as [isLoopbackHost] expects it: [URI.getHost] keeps an IPv6 literal's
 * brackets and the case it was written in, so both are normalised first.
 *
 * @param entry The configured value.
 * @throws IllegalArgumentException naming [entry], without the credentials it may hold ([shownUrl]), and
 *   what is wrong with it.
 */
private fun validateRedirectUri(entry: String) {
	val shown = shownUrl(entry)
	val url = runCatching { URI(entry) }.getOrNull()
	require(url != null && url.isAbsolute && url.host != null) {
		"auth.allowedRedirectUris entry '$shown' is not an absolute URL. Write the page the " +
			"web app is served from in full, scheme and host included — e.g. " +
			"\"https://omnisign.example.com/\". Entries are matched exactly, so a partial " +
			"value can never match and the login would fail at the callback."
	}
	val scheme = url.scheme.lowercase()
	require(scheme == "https" || scheme == "http") {
		"auth.allowedRedirectUris entry '$shown' uses the scheme '$scheme'. Only https (or " +
			"http on a loopback host, for development) can receive a hand-off code."
	}
	require(scheme == "https" || isLoopbackHost(url.host.removeSurrounding("[", "]").lowercase())) {
		"auth.allowedRedirectUris entry '$shown' is plain http on a non-loopback host. The " +
			"callback delivers a single-use hand-off code to this URL, so " +
			"over cleartext it is delivered to the network as well. Use https, or a loopback " +
			"host (127.0.0.1, ::1, localhost) for local development."
	}
}
