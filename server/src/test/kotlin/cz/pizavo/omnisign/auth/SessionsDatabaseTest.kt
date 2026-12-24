package cz.pizavo.omnisign.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** How many sign-ins the spec lets run at the same moment. */
private const val WORKERS = 6

/** How many sign-ins each of the [WORKERS] makes, one after another. */
private const val ROUNDS = 25

/**
 * Verifies the connections [connectSessionsDb] opens: a transaction of a store waits for one that writes instead of
 * failing because the database is busy, so sign-ins at the same moment all succeed, and the database is the file
 * named, whatever characters its name holds.
 *
 * Each test has a SQLite file of its own in a temporary directory.
 */
class SessionsDatabaseTest : FunSpec({

	val alice = AuthenticatedPrincipal(
		userId = "alice-id",
		email = "alice@example.com",
		displayName = "Alice",
		providerName = "keycloak",
		authTime = Instant.fromEpochSeconds(1_800_000_000),
	)

	val request = LoginRequest(returnTo = "https://omnisign.example.com/", handoffChallenge = "challenge")

	/**
	 * Run [block] while another connection to [dbFile] holds the write lock, as a sign-in at the same moment does,
	 * let that connection commit once [block] has had the time to run into the lock, and return what [block] gives.
	 */
	suspend fun <T> whileAnotherWrites(dbFile: File, block: suspend () -> T): T =
		DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { other ->
			other.createStatement().use { statement ->
				statement.execute("BEGIN IMMEDIATE")
				coroutineScope {
					val waiting = async(Dispatchers.IO) { block() }
					delay(300.milliseconds)
					waiting.isCompleted shouldBe false
					statement.execute("COMMIT")
					waiting.await()
				}
			}
		}

	test("taking a PKCE verifier waits for another transaction that writes") {
		val dbFile = tempdir().resolve("sessions.db")
		val store = ExposedPkceVerifierStore(connectSessionsDb(dbFile)).also { it.initSchema() }
		store.put("state", "verifier", 5.minutes)

		whileAnotherWrites(dbFile) { store.consume("state") } shouldBe "verifier"
	}

	test("taking a login request waits for another transaction that writes") {
		val dbFile = tempdir().resolve("sessions.db")
		val store = ExposedLoginRequestStore(connectSessionsDb(dbFile)).also { it.initSchema() }
		store.put("state", request, 5.minutes)

		whileAnotherWrites(dbFile) { store.consume("state") } shouldBe request
	}

	test("redeeming a hand-off code waits for another transaction that writes") {
		val dbFile = tempdir().resolve("sessions.db")
		val database = connectSessionsDb(dbFile)
		val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
		val store = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }
		val code = store.issue(alice, pkce.begin("state").challenge, 5.minutes)
		val verifier = pkce.consume("state")

		whileAnotherWrites(dbFile) { store.consume(code, verifier.orEmpty()) } shouldBe alice
	}

	test("sign-ins at the same moment all succeed") {
		val database = connectSessionsDb(tempdir().resolve("sessions.db"))
		val pkce = PkceService(ExposedPkceVerifierStore(database).also { it.initSchema() })
		val requests = ExposedLoginRequestStore(database).also { it.initSchema() }
		val codes = ExposedHandoffCodeStore(database, pkce).also { it.initSchema() }

		val signedIn = coroutineScope {
			(1..WORKERS).map { worker ->
				async(Dispatchers.IO) {
					(1..ROUNDS).map { round ->
						val state = "state-$worker-$round"
						val challenge = pkce.begin(state).challenge
						requests.put(state, request.copy(handoffChallenge = challenge), 5.minutes)
						val parked = requests.consume(state)
						val code = codes.issue(alice, parked?.handoffChallenge.orEmpty(), 5.minutes)
						codes.consume(code, pkce.consume(state).orEmpty())
					}
				}
			}.awaitAll().flatten()
		}

		signedIn shouldBe List(WORKERS * ROUNDS) { alice }
	}

	test("a transaction that fails is not tried again, so a caller waits for a held lock once") {
		val database = connectSessionsDb(tempdir().resolve("sessions.db"))
		var attempts = 0

		shouldThrow<SQLException> {
			transaction<Unit>(database) {
				attempts++
				throw SQLException("the database is locked")
			}
		}

		attempts shouldBe 1
	}

	test("the database is the file named, whatever characters its name holds") {
		val names = buildList {
			add("sessions #1 100%25 & more.db")
			if (!System.getProperty("os.name").lowercase().contains("win")) add("sessions?v=1 #2.db")
		}
		for (name in names) {
			val directory = tempdir()
			val store = ExposedPkceVerifierStore(connectSessionsDb(directory.resolve(name))).also { it.initSchema() }

			store.put("state", "verifier", 5.minutes)

			store.consume("state") shouldBe "verifier"
			directory.list().orEmpty().toList() shouldContainExactly listOf(name)
		}
	}
})
