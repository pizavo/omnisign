package cz.pizavo.omnisign.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Tests of what server 2.1.0 does with a `sessions.db` that [ExposedRefreshTokenStore] has written, as
 * after an operator has gone back to that version: it has to refuse every token that has been used and
 * go on accepting the newest one of each login.
 *
 * Both versions work on the same database file and on one clock, which the test moves. Server 2.1.0 is
 * [RefreshTokenStoreOf210], which runs that version's own statements.
 */
class RefreshTokenDowngradeTest : FunSpec({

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
		val dbFile = File.createTempFile("refresh-downgrade-test-", ".db").also { it.delete() }
		try {
			block(Database.connect("jdbc:sqlite:${dbFile.absolutePath}", driver = "org.sqlite.JDBC"))
		} finally {
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Start the current server on this database. */
	fun Database.startCurrent(): ExposedRefreshTokenStore =
		ExposedRefreshTokenStore(this, clock).also { it.initSchema() }

	/** Start server 2.1.0 on this database, before its first clean-up. */
	fun Database.start210(): RefreshTokenStoreOf210 =
		RefreshTokenStoreOf210(this, clock).also { it.initSchema() }

	/** Exchange [token] for its successor, valid for [ttl], and return that one's plaintext. */
	suspend fun ExposedRefreshTokenStore.successorOf(token: String, ttl: Duration = 8.hours): String =
		rotate(token) { ttl }.shouldNotBeNull().successor.shouldNotBeNull().token

	/** Exchange [token] for its successor as server 2.1.0 did, valid for the 30 days that version gave it. */
	fun RefreshTokenStoreOf210.successorOf(token: String): String = issue(consume(token).shouldNotBeNull(), 30.days)

	listOf(
		"in the very second of its use" to Duration.ZERO,
		"a second after its use" to 1.seconds,
		"ten seconds after its use" to 10.seconds,
		"an hour after its use" to 1.hours,
		"when the clock has been set back by a day" to (-1).days,
	).forEach { (moment, passed) ->
		test("server 2.1.0 refuses a used token $moment, and accepts its successor") {
			withDatabase { database ->
				val current = database.startCurrent()
				val used = current.issue(alice, 8.hours).token
				val newest = current.successorOf(used)

				now += passed
				val old = database.start210()

				old.consume(used).shouldBeNull()
				old.consume(newest) shouldBe alice
			}
		}
	}

	listOf(8.hours, 1.minutes).forEach { lifetime ->
		test("server 2.1.0 accepts only the newest token after several refreshes, each valid for $lifetime") {
			withDatabase { database ->
				val current = database.startCurrent()
				val tokens = mutableListOf(current.issue(alice, lifetime).token)
				repeat(5) {
					now += 50.seconds
					tokens += current.successorOf(tokens.last(), lifetime)
				}

				val old = database.start210()

				tokens.dropLast(1).forEach { old.consume(it).shouldBeNull() }
				old.consume(tokens.last()) shouldBe alice
			}
		}
	}

	test("server 2.1.0 refuses a used token of one login while another login goes on") {
		withDatabase { database ->
			val current = database.startCurrent()
			val used = current.issue(alice, 8.hours).token
			current.successorOf(used)
			val otherLogin = current.issue(alice, 8.hours).token

			val old = database.start210()

			old.consume(used).shouldBeNull()
			old.consume(otherLogin) shouldBe alice
		}
	}

	test("server 2.1.0 accepts no token of a login that was signed out, with its newest token or a used one") {
		withDatabase { database ->
			val current = database.startCurrent()
			val tokens = List(2) { current.issue(alice, 8.hours).token }.map { it to current.successorOf(it) }
			current.deleteLogin(tokens[0].second) shouldBe true
			current.deleteLogin(tokens[1].first) shouldBe true

			val old = database.start210()

			tokens.flatMap { it.toList() }.forEach { old.consume(it).shouldBeNull() }
		}
	}

	test("server 2.1.0 accepts no token of a login that ended because a used one came back") {
		withDatabase { database ->
			val current = database.startCurrent()
			val used = current.issue(alice, 8.hours).token
			val newest = current.successorOf(used)
			now += 1.hours
			current.rotate(used) { 8.hours }.shouldBeNull()

			val old = database.start210()

			listOf(used, newest).forEach { old.consume(it).shouldBeNull() }
		}
	}

	test("server 2.1.0 accepts no token of a session that was over") {
		withDatabase { database ->
			val current = database.startCurrent()
			val used = current.issue(alice, 8.hours).token
			val newest = current.successorOf(used)
			current.rotate(newest) { null }.shouldNotBeNull().successor.shouldBeNull()

			val old = database.start210()

			listOf(used, newest).forEach { old.consume(it).shouldBeNull() }
		}
	}

	test("the first clean-up of server 2.1.0 removes the used tokens and nothing else") {
		withDatabase { database ->
			val current = database.startCurrent()
			val first = current.issue(alice, 8.hours).token
			val second = current.successorOf(first)
			val newest = current.successorOf(second)

			val old = database.start210()

			old.pruneExpired() shouldBe 2
			old.consume(newest) shouldBe alice
		}
	}

	listOf(true, false).forEach { cleanedUp ->
		val afterwards = if (cleanedUp) "after its clean-up" else "before it has cleaned up"
		test("no used token comes back to life when server 2.1.0, $afterwards, hands over to this version again") {
			withDatabase { database ->
				val firstRun = database.startCurrent()
				val used = mutableListOf(firstRun.issue(alice, 8.hours).token)
				used += firstRun.successorOf(used.last())

				val old = database.start210()
				if (cleanedUp) old.pruneExpired()
				used += old.successorOf(used.last())
				used += old.successorOf(used.last())

				val secondRun = database.startCurrent()
				val newest = secondRun.successorOf(used.last())
				now += 1.hours
				used.dropLast(1).forEach { secondRun.rotate(it) { 8.hours }.shouldBeNull() }

				val oldAgain = database.start210()
				used.forEach { oldAgain.consume(it).shouldBeNull() }
				oldAgain.consume(newest) shouldBe alice
			}
		}
	}

	test("a login that server 2.1.0 signed out stays ended when this version starts again") {
		withDatabase { database ->
			val firstRun = database.startCurrent()
			val used = firstRun.issue(alice, 8.hours).token
			val newest = firstRun.successorOf(used)
			database.start210().delete(newest) shouldBe true

			val secondRun = database.startCurrent()

			listOf(used, newest).forEach { secondRun.rotate(it) { 8.hours }.shouldBeNull() }
			val oldAgain = database.start210()
			listOf(used, newest).forEach { oldAgain.consume(it).shouldBeNull() }
		}
	}
})
