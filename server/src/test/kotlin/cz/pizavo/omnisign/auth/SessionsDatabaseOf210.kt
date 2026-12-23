package cz.pizavo.omnisign.auth

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Create the refresh token table in this empty database exactly as server 2.1.0 did, by the
 * statements that version ran.
 */
internal fun Database.createRefreshTokensOf210() {
	val statements = checkNotNull(AuthenticatedPrincipal::class.java.getResource("/refresh-tokens-of-server-2.1.0.sql"))
		.readText().lines().filter { it.isNotBlank() }
	transaction(this) { statements.forEach { exec(it) } }
}

/**
 * Store the row server 2.1.0 wrote for [token] of [principal], valid until the epoch second [expiresAt].
 */
internal fun Database.insertRefreshTokenOf210(token: String, principal: AuthenticatedPrincipal, expiresAt: Long) {
	transaction(this) {
		exec(
			"INSERT INTO refresh_token_hashes (token_hash, user_id, email, display_name, provider_name, " +
				"auth_time_epoch_seconds, expires_at_epoch_seconds) VALUES (" +
				"'${ExposedRefreshTokenStore.hashToken(token)}', '${principal.userId}', '${principal.email}', " +
				"'${principal.displayName}', '${principal.providerName}', ${principal.authTime.epochSeconds}, " +
				"$expiresAt)",
		)
	}
}
