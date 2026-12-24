package cz.pizavo.omnisign.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Tests of what [ExposedRefreshTokenStore.initSchema] does to the `sessions.db` of an earlier version:
 * that of server 2.1.0, whose refresh token table does not know which login a token belongs to or
 * whether it was used, and that of a build made since, whose used tokens server 2.1.0 would accept.
 *
 * Each test creates the table with the statements of that version. [RefreshTokenDowngradeTest] covers
 * the way back to server 2.1.0.
 */
class RefreshTokenUpgradeTest : FunSpec({

	val testStart = Instant.fromEpochSeconds(1_800_000_000)
	var now = testStart
	val clock = object : Clock {
		override fun now(): Instant = now
	}

	val alice = AuthenticatedPrincipal(
		userId = "alice-id",
		email = "alice@example.com",
		displayName = "Alice",
		providerName = "keycloak",
		authTime = testStart - 1.hours,
	)

	beforeTest { now = testStart }

	/** Run [block] on an empty database in a file of its own. */
	suspend fun withDatabase(block: suspend (Database) -> Unit) {
		val dbFile = File.createTempFile("refresh-upgrade-test-", ".db").also { it.delete() }
		try {
			block(Database.connect("jdbc:sqlite:${dbFile.absolutePath}", driver = "org.sqlite.JDBC"))
		} finally {
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Every row of [query], its columns joined with a bar. */
	fun Database.rows(query: String): List<String> = transaction(this) {
		exec(query) { rows ->
			buildList {
				while (rows.next()) {
					add((1..rows.metaData.columnCount).joinToString("|") { rows.getString(it).orEmpty() })
				}
			}
		}.orEmpty()
	}

	/** The columns and indexes of the refresh token table. */
	fun Database.refreshTokenSchema(): List<String> =
		rows("SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('refresh_token_hashes')") +
			rows("SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = 'refresh_token_hashes'")

	/** Leave this empty database as a build made since server 2.1.0 did: one login, [used] and [newest] its tokens. */
	fun Database.fillAsUnreleasedBuild(used: List<String>, newest: String, expiresAt: Instant) {
		createRefreshTokensOfUnreleasedBuild()
		insertLoginOfUnreleasedBuild(alice, used, newest, testStart.epochSeconds, expiresAt.epochSeconds)
	}

	test("an upgraded table has the columns and indexes of a new one") {
		withDatabase { upgraded ->
			withDatabase { fresh ->
				upgraded.createRefreshTokensOf210()

				ExposedRefreshTokenStore(upgraded, clock).initSchema()
				ExposedRefreshTokenStore(fresh, clock).initSchema()

				upgraded.refreshTokenSchema() shouldContainExactlyInAnyOrder fresh.refreshTokenSchema()
			}
		}
	}

	test("the sessions of server 2.1.0 live on, each as a login of its own") {
		withDatabase { database ->
			val expiry = (testStart + 30.days).epochSeconds
			database.createRefreshTokensOf210()
			database.insertRefreshTokenOf210("token-of-the-laptop", alice, expiry)
			database.insertRefreshTokenOf210("token-of-the-phone", alice, expiry)

			val store = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }
			val rotated = store.rotate("token-of-the-laptop") { 1.days }.shouldNotBeNull()
			now += 1.hours
			store.rotate("token-of-the-laptop") { 1.days }.shouldBeNull()

			rotated.principal shouldBe alice
			store.rotate(rotated.successor.shouldNotBeNull().token) { 1.days }.shouldBeNull()
			store.rotate("token-of-the-phone") { 1.days }.shouldNotBeNull()
		}
	}

	test("a second start changes nothing, used tokens included") {
		withDatabase { database ->
			database.createRefreshTokensOf210()
			database.insertRefreshTokenOf210("token-of-2.1.0", alice, (testStart + 30.days).epochSeconds)
			val firstStart = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }
			val successor = firstStart.rotate("token-of-2.1.0") { 1.days }.shouldNotBeNull().successor.shouldNotBeNull()
			val schema = database.refreshTokenSchema()
			val rows = database.rows("SELECT * FROM refresh_token_hashes ORDER BY token_hash")

			val secondStart = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }

			database.refreshTokenSchema() shouldBe schema
			database.rows("SELECT * FROM refresh_token_hashes ORDER BY token_hash") shouldBe rows
			now += 1.hours
			secondStart.rotate("token-of-2.1.0") { 1.days }.shouldBeNull()
			secondStart.rotate(successor.token) { 1.days }.shouldBeNull()
		}
	}

	test("server 2.1.0 can still write to an upgraded table, and the next start takes its rows over") {
		withDatabase { database ->
			val store = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }
			database.insertRefreshTokenOf210("laptop", alice, (testStart + 30.days).epochSeconds)
			database.insertRefreshTokenOf210("phone", alice, (testStart + 30.days).epochSeconds)

			store.initSchema()

			store.deleteLogin("laptop") shouldBe true
			store.rotate("phone") { 1.days }.shouldNotBeNull()
		}
	}

	test("the table of a build made since server 2.1.0 gets the columns and indexes of a new one") {
		withDatabase { upgraded ->
			withDatabase { fresh ->
				upgraded.createRefreshTokensOfUnreleasedBuild()

				ExposedRefreshTokenStore(upgraded, clock).initSchema()
				ExposedRefreshTokenStore(fresh, clock).initSchema()

				upgraded.refreshTokenSchema() shouldContainExactlyInAnyOrder fresh.refreshTokenSchema()
			}
		}
	}

	test("the first start takes the used tokens of a build made since server 2.1.0 out of that server's reach") {
		withDatabase { database ->
			database.fillAsUnreleasedBuild(listOf("first", "second"), "newest", testStart + 8.hours)
			val old = RefreshTokenStoreOf210(database, clock)

			ExposedRefreshTokenStore(database, clock).initSchema()

			old.consume("first").shouldBeNull()
			old.consume("second").shouldBeNull()
			old.consume("newest") shouldBe alice
		}
	}

	test("a used token of a build made since server 2.1.0 still ends its login, for as long as that one lasts") {
		withDatabase { database ->
			database.fillAsUnreleasedBuild(listOf("first", "second"), "newest", testStart + 8.hours)
			val store = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }

			now += 8.hours
			store.pruneExpired() shouldBe 0
			store.rotate("first") { 1.days }.shouldBeNull()

			store.rotate("newest") { 1.days }.shouldBeNull()
		}
	}

	test("the used tokens of a build made since server 2.1.0 are forgotten with their login") {
		withDatabase { database ->
			database.fillAsUnreleasedBuild(listOf("first", "second"), "newest", testStart + 8.hours)
			val store = ExposedRefreshTokenStore(database, clock).also { it.initSchema() }

			now += 8.hours + 1.seconds

			store.pruneExpired() shouldBe 3
		}
	}

	test("a second start changes nothing in the database of a build made since server 2.1.0") {
		withDatabase { database ->
			database.fillAsUnreleasedBuild(listOf("first", "second"), "newest", testStart + 8.hours)
			ExposedRefreshTokenStore(database, clock).initSchema()
			val rows = database.rows("SELECT * FROM refresh_token_hashes ORDER BY token_hash")

			ExposedRefreshTokenStore(database, clock).initSchema()

			database.rows("SELECT * FROM refresh_token_hashes ORDER BY token_hash") shouldBe rows
		}
	}
})
