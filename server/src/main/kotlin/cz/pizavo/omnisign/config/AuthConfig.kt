package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.value.Sensitive

/**
 * Root authentication configuration block for the OmniSign server.
 *
 * When `null` (not present in `server.yml`) the server starts without authentication
 * support. When present and [enabled] is `true`, all API routes require a valid JWT session
 * token, except `/api/v1/health`, `/api/v1/capabilities`, `/api/v1/credits` and the
 * `/auth/​**` endpoints, of which only `GET /auth/session` requires one.
 * With [enabled] `false` the block is set aside, though still checked at startup: its
 * providers are neither contacted nor offered for sign-in, and no session can be started or
 * renewed.
 *
 * Example `server.yml` snippet. Note: secret-bearing fields (`session.secret`, OIDC
 * `clientSecret`) are resolved from environment variables — they cannot appear in YAML.
 * See [ServerSecrets] for the env-var names. The exception is [oauthStateSecret], a YAML
 * field that should reference its variable instead of holding the key.
 *
 * ```yaml
 * auth:
 *   enabled: true
 *   oauthStateSecret: "${OMNISIGN_OAUTH_NONCE_SECRET}"
 *   session:
 *     issuer: omnisign
 *     tokenExpirySeconds: 300   # the default; raise only for clients that cannot refresh
 *     # secret resolved from OMNISIGN_JWT_SECRET
 *   providers:
 *     - type: oidc
 *       name: google
 *       preset: GOOGLE
 *       clientId: "…"
 *       allowedEmailDomains: ["yourcompany.com"]
 *       # clientSecret resolved from OMNISIGN_OIDC_GOOGLE_CLIENT_SECRET
 *     - type: oidc
 *       name: microsoft
 *       preset: MICROSOFT
 *       tenantId: "common"
 *       clientId: "…"
 *       allowedEmailDomains: ["contoso.com"]
 *       # clientSecret resolved from OMNISIGN_OIDC_MICROSOFT_CLIENT_SECRET
 * ```
 *
 * @property enabled When `true`, all operational API routes require a valid JWT Bearer token.
 *   Must be combined with a non-empty [providers] list to be functional. When `false`,
 *   authentication is off as without this block: the API is open, and [providers] are not
 *   set up.
 * @property providers Ordered list of active SSO providers.
 * @property session JWT session token settings.
 * @property allowedRedirectUris URLs a completed login may hand the browser back to, listed in
 *   full and matched exactly. Empty by default, which disables the hand-off entirely and leaves
 *   the callback answering with token JSON — right for a server with no browser front-end.
 *
 *   Populate it with the page the OmniSign web app is served from
 *   (e.g. `["https://omnisign.example.com/"]`) to let the app sign users in. The app asks to be
 *   returned to one of these; a login that asks for anything else is refused before it starts,
 *   and the callback checks the address again.
 *
 *   Matching is exact — not a prefix, not a host comparison — and that is the whole point of the
 *   field. A prefix match on `https://omnisign.example.com` would also accept
 *   `https://omnisign.example.com.attacker.test`, and a host match would accept any path on the
 *   host including one an attacker can influence. Since the callback delivers a hand-off code to
 *   whatever URL this permits, a loose match here turns the login endpoint into a credential
 *   delivery service for someone else's page. Entries must be absolute URLs; `http` is accepted
 *   only for loopback hosts, so a development origin works and a production one cannot be
 *   downgraded by a typo. Rejected at startup otherwise ([validateAuthConfig]).
 * @property oauthStateSecret HMAC key used to sign and verify the OAuth2 `state` parameter
 *   on the authorization-code callback, so that the callback accepts only a `state` this server
 *   issued (a login cookie ties it to the browser, see `configureAuthentication`). Must be at
 *   least 64 bytes (512 bits). Typically declared via env-var substitution:
 *   `oauthStateSecret: "${OMNISIGN_OAUTH_NONCE_SECRET}"`. A key written out in the file works too,
 *   but [ServerConfigLoader] warns of it at every start. It is required whenever an OIDC
 *   provider is configured: the `NonceManager` binding resolves it with `requireNotNull` and
 *   startup fails when it is absent or too short. There is no ephemeral-key fallback, in
 *   development mode or otherwise — a generated-per-boot key would silently invalidate every
 *   in-flight login on restart. Deployments without OIDC providers never resolve the binding
 *   and may leave it unset. Wrapped in [Sensitive] so the value cannot leak through
 *   `toString` (data-class-generated, logger interpolation, status pages echoing
 *   `cause.message`).
 */
data class AuthConfig(
	val enabled: Boolean = false,
	val providers: List<SsoProviderConfig> = emptyList(),
	val session: SessionConfig = SessionConfig(),
	val allowedRedirectUris: List<String> = emptyList(),
	val oauthStateSecret: Sensitive<String>? = null,
)

