package cz.pizavo.omnisign.auth

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Create the refresh token table in this empty database as the builds made between server 2.1.0 and
 * the release after it did, which kept used tokens in it but not yet out of server 2.1.0's reach.
 */
internal fun Database.createRefreshTokensOfUnreleasedBuild() {
	createRefreshTokensOf210()
	transaction(this) {
		exec("ALTER TABLE refresh_token_hashes ADD login_id VARCHAR(64) DEFAULT '' NOT NULL")
		exec("ALTER TABLE refresh_token_hashes ADD used_at_epoch_seconds BIGINT NULL")
		exec("CREATE INDEX refresh_token_hashes_login_id ON refresh_token_hashes (login_id)")
	}
}

/**
 * Store the rows such a build left for one login of [principal]: the tokens [used], the oldest first and
 * each used at the epoch second [usedAt], and the [newest] one. All of them are valid until the epoch
 * second [expiresAt], because such a build gave a used token the expiry of the newest.
 */
internal fun Database.insertLoginOfUnreleasedBuild(
	principal: AuthenticatedPrincipal,
	used: List<String>,
	newest: String,
	usedAt: Long,
	expiresAt: Long,
) {
	val loginId = ExposedRefreshTokenStore.hashToken(used.first())
	(used + newest).forEach { token ->
		insertRefreshTokenOf210(token, principal, expiresAt)
		transaction(this) {
			exec(
				"UPDATE refresh_token_hashes SET login_id = '$loginId', " +
					"used_at_epoch_seconds = ${if (token == newest) "NULL" else usedAt} " +
					"WHERE token_hash = '${ExposedRefreshTokenStore.hashToken(token)}'",
			)
		}
	}
}
