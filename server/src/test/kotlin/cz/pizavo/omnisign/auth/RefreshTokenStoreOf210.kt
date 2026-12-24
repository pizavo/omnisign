package cz.pizavo.omnisign.auth

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The refresh token store of server 2.1.0, for tests of what that version does with a database a
 * newer one has written.
 *
 * The columns and the statements are those of its `ExposedRefreshTokenStore`, word for word, so do not
 * change them along with the current store. Only the clock is new: a test moves it, where that version
 * read the system's.
 *
 * @param database Database the store works on.
 * @param clock Tells when a token is issued and when it has expired.
 */
internal class RefreshTokenStoreOf210(
	private val database: Database,
	private val clock: Clock,
) {

	/** The table as server 2.1.0 declared it, which knows neither a login nor a used token. */
	private class RefreshTokenHashes : Table("refresh_token_hashes") {
		val tokenHash = varchar("token_hash", ExposedRefreshTokenStore.TOKEN_HASH_HEX_LENGTH)
		val userId = varchar("user_id", 256)
		val email = varchar("email", 320).nullable()
		val displayName = varchar("display_name", 256).nullable()
		val providerName = varchar("provider_name", 64)
		val authTimeEpochSeconds = long("auth_time_epoch_seconds")
		val expiresAtEpochSeconds = long("expires_at_epoch_seconds")
		override val primaryKey = PrimaryKey(tokenHash)

		init {
			index(false, userId)
			index(false, expiresAtEpochSeconds)
		}
	}

	/** The one instance of the table that every statement uses. */
	private val refreshTokenHashes = RefreshTokenHashes()

	/** The pre-hashing table, which server 2.1.0 dropped at its start. */
	private val legacyPlaintextRefreshTokens = Table("refresh_tokens")

	/** What server 2.1.0 did to the tables at its start. */
	fun initSchema() {
		transaction(database) {
			SchemaUtils.drop(legacyPlaintextRefreshTokens)
			SchemaUtils.create(refreshTokenHashes)
		}
	}

	/** Store a new token for [principal], valid for [ttl], as after a sign-in, and return its plaintext. */
	fun issue(principal: AuthenticatedPrincipal, ttl: Duration): String {
		val token = ExposedRefreshTokenStore.generateTokenString()
		val expiresAt = clock.now() + ttl
		transaction(database) {
			refreshTokenHashes.insert {
				it[tokenHash] = ExposedRefreshTokenStore.hashToken(token)
				it[userId] = principal.userId
				it[email] = principal.email
				it[displayName] = principal.displayName
				it[providerName] = principal.providerName
				it[authTimeEpochSeconds] = principal.authTime.epochSeconds
				it[expiresAtEpochSeconds] = expiresAt.epochSeconds
			}
		}
		return token
	}

	/** Use up [token], as `/auth/refresh` did, and return its user, or `null` when the token was refused. */
	fun consume(token: String): AuthenticatedPrincipal? {
		val hash = ExposedRefreshTokenStore.hashToken(token)
		return transaction(database) {
			val row = refreshTokenHashes.selectAll()
				.where { refreshTokenHashes.tokenHash eq hash }
				.singleOrNull()
				?: return@transaction null
			if (refreshTokenHashes.deleteWhere { refreshTokenHashes.tokenHash eq hash } == 0) {
				return@transaction null
			}
			val expiresAt = row[refreshTokenHashes.expiresAtEpochSeconds]
			if (expiresAt < clock.now().epochSeconds) {
				null
			} else {
				AuthenticatedPrincipal(
					userId = row[refreshTokenHashes.userId],
					email = row[refreshTokenHashes.email],
					displayName = row[refreshTokenHashes.displayName],
					providerName = row[refreshTokenHashes.providerName],
					authTime = Instant.fromEpochSeconds(row[refreshTokenHashes.authTimeEpochSeconds]),
				)
			}
		}
	}

	/** Remove [token], and no other, as `/auth/logout` did, and return whether it was stored. */
	fun delete(token: String): Boolean {
		val hash = ExposedRefreshTokenStore.hashToken(token)
		return transaction(database) {
			refreshTokenHashes.deleteWhere { refreshTokenHashes.tokenHash eq hash } > 0
		}
	}

	/** Remove every expired token, as at the start and hourly after it, and return how many there were. */
	fun pruneExpired(): Int {
		val now = clock.now().epochSeconds
		return transaction(database) {
			refreshTokenHashes.deleteWhere { expiresAtEpochSeconds less now }
		}
	}
}
