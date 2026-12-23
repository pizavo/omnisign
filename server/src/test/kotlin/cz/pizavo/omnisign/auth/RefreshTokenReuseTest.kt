package cz.pizavo.omnisign.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Tests of what [ExposedRefreshTokenStore] does with a refresh token that comes back after its use:
 * it ends the login the token belongs to, unless the token was used a moment ago or the request's
 * cookie holds the valid token of that login.
 *
 * The store runs over a SQLite file of the test's own and on a clock the test moves.
 */
class RefreshTokenReuseTest : FunSpec({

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

	/** Run [block] on a store over a database file of its own. */
	fun withStore(block: suspend (ExposedRefreshTokenStore) -> Unit) {
		val dbFile = File.createTempFile("refresh-reuse-test-", ".db").also { it.delete() }
		try {
			val database = Database.connect(
				"jdbc:sqlite:${dbFile.absolutePath}?busy_timeout=5000",
				driver = "org.sqlite.JDBC",
			)
			runBlocking { block(ExposedRefreshTokenStore(database, clock).also { it.initSchema() }) }
		} finally {
			dbFile.delete()
			File("${dbFile.absolutePath}-journal").delete()
		}
	}

	/** Exchange [token] for its successor, valid for [ttl], and return that one's plaintext. */
	suspend fun ExposedRefreshTokenStore.successorOf(token: String, ttl: Duration = 1.days): String =
		rotate(token) { ttl }.shouldNotBeNull().successor.shouldNotBeNull().token

	/** Whether [token] can still be exchanged, which uses it up. */
	suspend fun ExposedRefreshTokenStore.accepts(token: String): Boolean = rotate(token) { 1.days } != null

	/** What the store logs while [block] runs. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<ILoggingEvent> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.auth") as Logger
		logger.addAppender(appender)
		try {
			block()
		} finally {
			logger.detachAppender(appender)
		}
		return appender.list
	}

	test("a used token that comes back within ten seconds is refused, and its login lives on") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			now += 10.seconds
			val logged = loggedDuring { store.rotate(used) { 1.days }.shouldBeNull() }

			logged.shouldBeEmpty()
			store.accepts(current) shouldBe true
		}
	}

	test("a used token that comes back later ends its login") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			now += 11.seconds
			store.rotate(used) { 1.days }.shouldBeNull()

			store.accepts(current) shouldBe false
			store.deleteLogin(current) shouldBe false
		}
	}

	test("a token used several refreshes ago ends its login, too") {
		withStore { store ->
			val first = store.issue(alice, 1.days).token
			now += 5.seconds
			val second = store.successorOf(first)
			now += 5.seconds
			val third = store.successorOf(second)
			now += 6.seconds

			store.rotate(second) { 1.days }.shouldBeNull()
			store.rotate(first) { 1.days }.shouldBeNull()

			store.accepts(third) shouldBe false
		}
	}

	test("the end of a login is logged with the user and the provider, and with no token or hash") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			now += 1.hours
			val logged = loggedDuring { store.rotate(used) { 1.days } }

			val warning = logged.single()
			warning.level shouldBe Level.WARN
			warning.formattedMessage shouldContain "'alice-id'"
			warning.formattedMessage shouldContain "'keycloak'"
			listOf(used, current).forEach { token ->
				warning.formattedMessage shouldNotContain token
				warning.formattedMessage shouldNotContain ExposedRefreshTokenStore.hashToken(token)
			}
			warning.formattedMessage shouldNotContain "alice@example.com"
		}
	}

	test("another login of the same user is left alone") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val otherLogin = store.issue(alice, 1.days).token
			store.successorOf(used)

			now += 1.hours
			store.rotate(used) { 1.days }.shouldBeNull()

			store.accepts(otherLogin) shouldBe true
		}
	}

	test("a used token is only refused when the cookie holds the valid token of its login") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			now += 1.hours
			val logged = loggedDuring { store.rotate(used, cookieToken = current) { 1.days }.shouldBeNull() }

			logged.shouldBeEmpty()
			store.accepts(current) shouldBe true
		}
	}

	test("a used token ends its login when the cookie holds a used token, too") {
		withStore { store ->
			val first = store.issue(alice, 1.days).token
			val second = store.successorOf(first)
			val third = store.successorOf(second)

			now += 1.hours
			store.rotate(first, cookieToken = second) { 1.days }.shouldBeNull()

			store.accepts(third) shouldBe false
		}
	}

	test("a used token is only refused when the cookie's token was used within ten seconds") {
		withStore { store ->
			val first = store.issue(alice, 1.days).token
			val second = store.successorOf(first)
			now += 1.hours
			val third = store.successorOf(second)

			now += 10.seconds
			val logged = loggedDuring { store.rotate(first, cookieToken = second) { 1.days }.shouldBeNull() }
			logged.shouldBeEmpty()
			val fourth = store.successorOf(third)

			now += 1.seconds
			store.rotate(first, cookieToken = second) { 1.days }.shouldBeNull()
			store.accepts(fourth) shouldBe false
		}
	}

	test("a used token ends its own login only when the cookie holds a token of another one") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)
			val otherLogin = store.issue(alice, 1.days).token

			now += 1.hours
			store.rotate(used, cookieToken = otherLogin) { 1.days }.shouldBeNull()

			store.accepts(current) shouldBe false
			store.accepts(otherLogin) shouldBe true
		}
	}

	test("a used token ends its login when the cookie's token was used just before, but in another login") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)
			val ofOtherLogin = store.issue(alice, 1.days).token

			now += 1.hours
			store.successorOf(ofOtherLogin)
			store.rotate(used, cookieToken = ofOtherLogin) { 1.days }.shouldBeNull()

			store.accepts(current) shouldBe false
		}
	}

	test("a used token ends its login when the cookie holds an unknown token") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			now += 1.hours
			store.rotate(used, cookieToken = "never-issued") { 1.days }.shouldBeNull()

			store.accepts(current) shouldBe false
		}
	}

	test("a cookie's token counts as valid up to the second it expires") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used, ttl = 1.hours)

			now += 1.hours
			store.rotate(used, cookieToken = current) { 1.days }.shouldBeNull()

			store.accepts(current) shouldBe true
		}
	}

	test("a used token ends its login even after it would have expired itself") {
		withStore { store ->
			val first = store.issue(alice, 1.hours).token
			val second = store.successorOf(first, ttl = 1.hours)
			now += 50.minutes
			val third = store.successorOf(second, ttl = 1.hours)

			now += 50.minutes
			store.pruneExpired() shouldBe 0
			val logged = loggedDuring { store.rotate(first) { 1.days }.shouldBeNull() }

			logged.single().level shouldBe Level.WARN
			store.accepts(third) shouldBe false
		}
	}

	test("a refresh does not change how long the used tokens of another login are remembered") {
		withStore { store ->
			val ofOtherLogin = store.issue(alice, 1.days).token
			store.successorOf(ofOtherLogin, ttl = 1.hours)
			store.successorOf(store.issue(alice, 1.days).token)

			now += 1.hours + 1.seconds

			store.pruneExpired() shouldBe 2
		}
	}

	test("the used tokens of a login are forgotten once its newest one has expired") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			store.successorOf(used, ttl = 1.hours)

			now += 1.hours
			store.pruneExpired() shouldBe 0
			now += 1.seconds
			val logged = loggedDuring { store.rotate(used) { 1.days }.shouldBeNull() }

			logged.shouldBeEmpty()
			store.pruneExpired() shouldBe 2
		}
	}

	test("of many requests with the same token at once, exactly one gets a successor") {
		withStore { store ->
			val token = store.issue(alice, 1.days).token

			val answers = withContext(Dispatchers.IO) {
				List(8) { async { store.rotate(token) { 1.days } } }.awaitAll()
			}

			val successor = answers.filterNotNull().single().successor.shouldNotBeNull()
			successor.token shouldNotBe token
			store.accepts(successor.token) shouldBe true
		}
	}

	test("a token of a session that is over gets no successor, and its login is removed") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)

			val rotated = store.rotate(current) { null }.shouldNotBeNull()

			rotated.principal shouldBe alice
			rotated.successor.shouldBeNull()
			store.deleteLogin(used) shouldBe false
			store.deleteLogin(current) shouldBe false
		}
	}

	test("signing out with any token of a login, used or not, removes all of them") {
		withStore { store ->
			val used = store.issue(alice, 1.days).token
			val current = store.successorOf(used)
			val otherLogin = store.issue(alice, 1.days).token

			store.deleteLogin(used) shouldBe true

			store.accepts(current) shouldBe false
			store.deleteLogin(used) shouldBe false
			store.accepts(otherLogin) shouldBe true
			store.deleteLogin(otherLogin) shouldBe true
			store.accepts(otherLogin) shouldBe false
		}
	}
})
