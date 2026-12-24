package cz.pizavo.omnisign.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * SQLite-backed [RefreshTokenStore] implemented with the Exposed SQL framework.
 *
 * Persists refresh tokens in a single `refresh_token_hashes` table; durable across server
 * restarts so legitimate sessions survive deploys. Schema is created on first
 * construction by [initSchema] if not present.
 *
 * Token values are 256-bit cryptographically random byte strings, base64-url-encoded to a
 * 43-character ASCII opaque blob (so an attacker can't distinguish, recover, or iterate
 * tokens). The plaintext token is returned to the client exactly once, by [issue]; only its
 * SHA-256 digest is persisted. [rotate] and [deleteLogin] hash the presented token and look the
 * digest up, which is an ordinary primary-key match — hashing costs the store nothing and
 * needs no secondary index or side channel.
 *
 * Hashing makes the at-rest copy non-replayable: a leaked `sessions.db`, a backup, or a
 * read-only SQL injection yields digests rather than usable bearer credentials. File
 * permissions on the database file, which [restrictSessionsDbToOwner] keeps to the server's
 * account, remain the first line of defence; this is the second.
 *
 * Single-use rotation is enforced on the row count of the UPDATE that marks a token used, not on
 * a SELECT. [rotate] issues a successor only when its own UPDATE reports a row changed, and that
 * UPDATE matches only a token neither used nor expired, so two transactions that present the same
 * token still yield exactly one winner — the second's UPDATE matches nothing. Relying on a SELECT instead
 * would be correct only under SQLite's whole-database write serialization; the UPDATE-count check
 * is what keeps rotation single-use under a READ COMMITTED backend (Postgres/MySQL) too, where
 * both readers would otherwise see an unused row and mint two live successors from one token.
 *
 * The used row stays for as long as its login has a valid token, so that a token presented again is
 * recognised (see [RefreshTokenStore.rotate] for what follows from that). Marking a token used and storing
 * its successor is one transaction, and SQLite runs one writing transaction at a time, so a login
 * removed meanwhile, by its user's sign-out or because another of its tokens came back, cannot
 * live on in a successor stored a moment later.
 *
 * Server 2.1.0 and older versions may open the same database, when an operator goes back to one. They
 * delete a token once it is used, so they accept every row whose expiry lies ahead and know no mark for
 * a used one. The UPDATE that marks a token used therefore also moves its expiry into the past
 * ([EXPIRY_OF_USED_TOKEN]), where such a version refuses it as expired and clears it away, and
 * `remembered_until_epoch_seconds` holds how long this version keeps the row. The newest token of
 * each login is a row like those of such a version, which goes on accepting it.
 *
 * No salt and no password-hashing KDF (bcrypt/argon2/PBKDF2), deliberately. Both exist to
 * make *guessing* a low-entropy secret expensive: a salt defeats precomputed tables over a
 * small keyspace, and a KDF's work factor slows brute force over that same small keyspace.
 * A 256-bit uniformly random token has no keyspace worth enumerating and no precomputation
 * to defeat, so both would add cost and complexity while buying nothing — and a per-row
 * salt would additionally destroy the primary-key lookup, since the store would have to
 * scan every row to discover which salt to apply. Plain SHA-256 is the correct primitive
 * for hashing a high-entropy credential.
 *
 * Backend swap: replacing SQLite with Postgres/MySQL/MSSQL is purely a JDBC URL + driver
 * change in [connectSessionsDb]; this class's code is unchanged.
 *
 * @param database Connected Exposed [Database] handle. The store does not own the
 *   underlying connection pool or close it; lifecycle belongs to the caller (Koin).
 * @param clock Tells when a token is issued, used and presented again; replaced in tests.
 */
class ExposedRefreshTokenStore(
    private val database: Database,
    private val clock: Clock = Clock.System,
) : RefreshTokenStore {

    /**
     * Schema for the `refresh_token_hashes` table.
     *
     * - `token_hash` (PK) — lowercase SHA-256 hex digest of the token handed to the client;
     *   always exactly 64 characters.
     * - `user_id`, `email`, `display_name`, `provider_name` — principal fields copied
     *   verbatim so a refresh can mint a JWT without re-querying any other source.
     * - `auth_time_epoch_seconds` — original SSO authentication time as epoch seconds.
     *   Preserved across rotations so the JWT minted on refresh has the same `auth_time`
     *   claim as the original (see [AuthenticatedPrincipal.authTime]).
     * - `expires_at_epoch_seconds` — token expiry as epoch seconds; a token past this point is
     *   rejected by [rotate], and its row pruned by [pruneExpired] unless it is still remembered as
     *   used. Always [EXPIRY_OF_USED_TOKEN] for a used token.
     * - `login_id` — the same for every token of one login: the `token_hash` of its first
     *   token. Empty only in a row [initSchema] has not completed yet.
     * - `used_at_epoch_seconds` — when the token was exchanged for its successor, as epoch
     *   seconds; `null` while it can still be used.
     * - `remembered_until_epoch_seconds` — until when a used token is recognised when it comes
     *   back, as epoch seconds: the expiry of the newest token of its login. `null` for a token
     *   not used yet.
     */
    private object RefreshTokenHashes : Table("refresh_token_hashes") {
        val tokenHash = varchar("token_hash", TOKEN_HASH_HEX_LENGTH)
        val userId = varchar("user_id", MAX_USER_ID_LENGTH)
        val email = varchar("email", MAX_EMAIL_LENGTH).nullable()
        val displayName = varchar("display_name", MAX_DISPLAY_NAME_LENGTH).nullable()
        val providerName = varchar("provider_name", MAX_PROVIDER_NAME_LENGTH)
        val authTimeEpochSeconds = long("auth_time_epoch_seconds")
        val expiresAtEpochSeconds = long("expires_at_epoch_seconds")
        val loginId = varchar("login_id", TOKEN_HASH_HEX_LENGTH).default("")
        val usedAtEpochSeconds = long("used_at_epoch_seconds").nullable()
        val rememberedUntilEpochSeconds = long("remembered_until_epoch_seconds").nullable()
        override val primaryKey = PrimaryKey(tokenHash)

        init {
            index(false, userId)
            index(false, expiresAtEpochSeconds)
            index(false, loginId)
        }
    }

    /**
     * The pre-hashing `refresh_tokens` table, declared only so [initSchema] can drop it.
     *
     * Rows written by the plaintext-token era are unusable after the switch to hashed
     * storage — [rotate] looks up a digest, which no plaintext value can ever match — so
     * leaving the table in place would strand dead rows whose only remaining property is
     * that they are replayable bearer credentials sitting at rest. Dropping it is both the
     * migration and the point. Sessions are ephemeral (and capped by
     * [cz.pizavo.omnisign.config.SessionConfig.maxSessionSeconds] regardless), so the cost
     * is that anyone holding a refresh token across the upgrade signs in again.
     *
     * Carries no columns: `DROP TABLE` needs only the name.
     */
    private object LegacyPlaintextRefreshTokens : Table("refresh_tokens")

    /**
     * Drop the superseded plaintext table, create `refresh_token_hashes` if it does not already
     * exist, and bring one written by server 2.1.0 or older up to date.
     *
     * Those versions had no `login_id`, `used_at_epoch_seconds` or `remembered_until_epoch_seconds`.
     * The columns are added to the table in place, so the sessions in it live on. Those versions
     * also deleted a token once it was used, so each login has a single row there, which becomes the
     * first token of its login. Such a version can still open the table afterwards: it refuses the
     * used tokens in it and leaves the added columns at their defaults in the rows it writes, which
     * the next start of this one completes, each as a login of its own.
     *
     * Builds made between server 2.1.0 and the release after it gave a used token the expiry of the
     * newest one of its login, so server 2.1.0 would accept it. That expiry becomes the time until
     * which the token is remembered, and [EXPIRY_OF_USED_TOKEN] takes its place. The UPDATE assigns
     * them in this order because MySQL reads a column it has already assigned with its new value.
     *
     * Idempotent; safe to call on every server start. Every statement is a no-op once a
     * deployment has started under this schema, and on a fresh install the drop never
     * matches anything.
     */
    fun initSchema() {
        transaction(database) {
            SchemaUtils.drop(LegacyPlaintextRefreshTokens)
            SchemaUtils.create(RefreshTokenHashes)
            SchemaUtils.addMissingColumnsStatements(RefreshTokenHashes, withLogs = false).forEach { exec(it) }
            RefreshTokenHashes.update({ RefreshTokenHashes.loginId eq "" }) { it[loginId] = tokenHash }
            RefreshTokenHashes.update(
                {
                    RefreshTokenHashes.usedAtEpochSeconds.isNotNull() and
                        (RefreshTokenHashes.expiresAtEpochSeconds neq EXPIRY_OF_USED_TOKEN)
                },
            ) {
                it[rememberedUntilEpochSeconds] = expiresAtEpochSeconds
                it[expiresAtEpochSeconds] = EXPIRY_OF_USED_TOKEN
            }
        }
    }

    override suspend fun issue(principal: AuthenticatedPrincipal, ttl: Duration): RefreshToken =
        withContext(Dispatchers.IO) {
            transaction(database) { insertToken(principal, clock.now() + ttl) }
        }

    override suspend fun rotate(
        token: String,
        cookieToken: String?,
        ttl: (AuthenticatedPrincipal) -> Duration?,
    ): RotatedRefreshToken? =
        withContext(Dispatchers.IO) {
            val hash = hashToken(token)
            transaction(database) {
                val now = clock.now()
                val won = RefreshTokenHashes.update(
                    {
                        (RefreshTokenHashes.tokenHash eq hash) and
                            RefreshTokenHashes.usedAtEpochSeconds.isNull() and
                            (RefreshTokenHashes.expiresAtEpochSeconds greaterEq now.epochSeconds)
                    },
                ) {
                    it[usedAtEpochSeconds] = now.epochSeconds
                    it[expiresAtEpochSeconds] = EXPIRY_OF_USED_TOKEN
                } > 0
                val row = RefreshTokenHashes.selectAll()
                    .where { RefreshTokenHashes.tokenHash eq hash }
                    .singleOrNull()
                when {
                    row == null -> null
                    won -> replaceToken(row, ttl)
                    else -> {
                        removeLoginOfReusedToken(row, cookieToken, now)
                        null
                    }
                }
            }
        }

    /**
     * Marks the token used before it looks up the login. SQLite needs no such order, since the whole
     * transaction holds the write lock ([connectSessionsDb]), but a backend that locks single rows makes
     * this one wait there for a refresh of the same token, and so finds the successor that refresh stored.
     */
    override suspend fun deleteLogin(token: String): Boolean =
        withContext(Dispatchers.IO) {
            val hash = hashToken(token)
            transaction(database) {
                RefreshTokenHashes.update({ RefreshTokenHashes.tokenHash eq hash }) {
                    it[usedAtEpochSeconds] = clock.now().epochSeconds
                }
                RefreshTokenHashes.selectAll()
                    .where { RefreshTokenHashes.tokenHash eq hash }
                    .singleOrNull()
                    ?.let { deleteRowsOfLogin(it[RefreshTokenHashes.loginId]) > 0 }
                    ?: false
            }
        }

    override suspend fun deleteAllFor(userId: String): Int =
        withContext(Dispatchers.IO) {
            transaction(database) {
                RefreshTokenHashes.deleteWhere { RefreshTokenHashes.userId eq userId }
            }
        }

    override suspend fun pruneExpired(): Int =
        withContext(Dispatchers.IO) {
            val now = clock.now().epochSeconds
            transaction(database) {
                val pruned = RefreshTokenHashes.deleteWhere {
                    (expiresAtEpochSeconds less now) and
                        (rememberedUntilEpochSeconds.isNull() or (rememberedUntilEpochSeconds less now))
                }
                if (pruned > 0) {
                    logger.debug { "Pruned $pruned expired refresh-token row(s)" }
                }
                pruned
            }
        }

    /**
     * Store a new token for [principal], valid until [expiresAt], within the caller's transaction.
     *
     * @param loginId The login the token continues, or `null` when it is the first of a new one.
     * @return The token with its plaintext, which is not stored.
     */
    private fun insertToken(
        principal: AuthenticatedPrincipal,
        expiresAt: Instant,
        loginId: String? = null,
    ): RefreshToken {
        val token = generateTokenString()
        val hash = hashToken(token)
        RefreshTokenHashes.insert {
            it[tokenHash] = hash
            it[userId] = principal.userId
            it[email] = principal.email
            it[displayName] = principal.displayName
            it[providerName] = principal.providerName
            it[authTimeEpochSeconds] = principal.authTime.epochSeconds
            it[expiresAtEpochSeconds] = expiresAt.epochSeconds
            it[RefreshTokenHashes.loginId] = loginId ?: hash
        }
        return RefreshToken(token = token, expiresAt = expiresAt)
    }

    /**
     * Store the successor of the token in [row], which this transaction has just marked used, or
     * remove its login when [ttl] says that the session is over.
     *
     * The used tokens of the login, this one included, are then remembered until the successor
     * expires. Remembered only until their own expiry, they would be forgotten while the login goes
     * on when a token's lifetime is shorter than the session, and a thief who had refreshed first
     * would no longer be noticed.
     */
    private fun replaceToken(row: ResultRow, ttl: (AuthenticatedPrincipal) -> Duration?): RotatedRefreshToken {
        val principal = AuthenticatedPrincipal(
            userId = row[RefreshTokenHashes.userId],
            email = row[RefreshTokenHashes.email],
            displayName = row[RefreshTokenHashes.displayName],
            providerName = row[RefreshTokenHashes.providerName],
            authTime = Instant.fromEpochSeconds(row[RefreshTokenHashes.authTimeEpochSeconds]),
        )
        val loginId = row[RefreshTokenHashes.loginId]
        val successorTtl = ttl(principal)
        if (successorTtl == null) {
            deleteRowsOfLogin(loginId)
            return RotatedRefreshToken(principal, successor = null)
        }
        val successor = insertToken(principal, clock.now() + successorTtl, loginId)
        RefreshTokenHashes.update(
            { (RefreshTokenHashes.loginId eq loginId) and RefreshTokenHashes.usedAtEpochSeconds.isNotNull() },
        ) { it[rememberedUntilEpochSeconds] = successor.expiresAt.epochSeconds }
        return RotatedRefreshToken(principal, successor)
    }

    /**
     * Remove every token of the login whose used token in [row] has been presented again, unless it
     * was used within [REUSE_GRACE] or [cookieToken] is the current token of the same login (see
     * [RefreshTokenStore.rotate] for both exceptions). Does nothing for a token that is no longer
     * remembered, or that expired without having been used.
     */
    private fun removeLoginOfReusedToken(row: ResultRow, cookieToken: String?, now: Instant) {
        val rememberedUntil = row[RefreshTokenHashes.rememberedUntilEpochSeconds] ?: return
        if (rememberedUntil < now.epochSeconds || !row.isUsedForLong(now)) return
        val loginId = row[RefreshTokenHashes.loginId]
        if (cookieToken != null && isCurrentTokenOf(loginId, cookieToken, now)) return
        deleteRowsOfLogin(loginId)
        logger.warn {
            "A refresh token of user '${row[RefreshTokenHashes.userId]}' (provider " +
                "'${row[RefreshTokenHashes.providerName]}') was presented again after it had been used, so it " +
                "may have been stolen. Every refresh token of that login has been removed; the user has to " +
                "sign in again."
        }
    }

    /**
     * Whether [token] is the token of the login [loginId] that has not been used yet, or was until a
     * moment ago: another tab of the browser may have used it while this request was on its way.
     */
    private fun isCurrentTokenOf(loginId: String, token: String, now: Instant): Boolean {
        val hash = hashToken(token)
        return RefreshTokenHashes.selectAll()
            .where { (RefreshTokenHashes.tokenHash eq hash) and (RefreshTokenHashes.loginId eq loginId) }
            .singleOrNull()
            ?.let { !it.isUsedForLong(now) }
            ?: false
    }

    /**
     * Whether the token in this row was used longer ago than [REUSE_GRACE].
     */
    private fun ResultRow.isUsedForLong(now: Instant): Boolean {
        val usedAt = this[RefreshTokenHashes.usedAtEpochSeconds] ?: return false
        return now.epochSeconds - usedAt > REUSE_GRACE.inWholeSeconds
    }

    /**
     * Delete every row of the login [loginId], used tokens included.
     *
     * @return The number of rows deleted.
     */
    private fun deleteRowsOfLogin(loginId: String): Int =
        RefreshTokenHashes.deleteWhere { RefreshTokenHashes.loginId eq loginId }

    companion object {
        /**
         * How long after its use a token may come back without its login being removed.
         *
         * Two tabs of a browser may refresh with the same cookie at once, and the one that comes
         * second is no thief. Ten seconds leave both requests time to reach the server.
         */
        private val REUSE_GRACE: Duration = 10.seconds

        /**
         * The `expires_at_epoch_seconds` of every used token: 1 January 1970.
         *
         * Server 2.1.0 and older versions know a used token only by its expiry, and compare that
         * with the clock as it stands when they run. The time of use would not do: those versions
         * still accept a token in the second it expires, and a clock set back would make a used
         * one valid again.
         */
        private const val EXPIRY_OF_USED_TOKEN = 0L

        /**
         * Length, in bytes, of the random portion of each generated refresh token.
         * 32 bytes = 256 bits, well above brute-force-feasibility for a bearer credential.
         */
        const val TOKEN_RANDOM_BYTES = 32

        /**
         * Width of the `token_hash` column: a SHA-256 digest rendered as lowercase hex is
         * always exactly 64 characters, so the column is sized to the value rather than to
         * a guess with headroom.
         */
        const val TOKEN_HASH_HEX_LENGTH = 64

        private val secureRandom = SecureRandom()

        /**
         * Generate a 256-bit random opaque token suitable for use as a refresh token.
         *
         * Output is base64-url-encoded (no padding) for a 43-character ASCII string
         * safe to use in HTTP bodies and headers without escaping.
         */
        fun generateTokenString(): String {
            val bytes = ByteArray(TOKEN_RANDOM_BYTES).also { secureRandom.nextBytes(it) }
            return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes)
        }

        /**
         * Compute the lowercase SHA-256 hex digest under which [token] is stored.
         *
         * Tokens produced by [generateTokenString] are base64url, hence pure ASCII; an
         * arbitrary client-supplied string is hashed over its UTF-8 bytes, which agrees
         * with the ASCII encoding for every value this store could have issued.
         *
         * @param token Plaintext refresh token as presented by a client, or as just minted.
         * @return The 64-character digest used as the primary key.
         */
        fun hashToken(token: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
