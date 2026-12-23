package cz.pizavo.omnisign.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [ExposedRefreshTokenStore].
 *
 * Each test allocates a unique on-disk SQLite file (deleted in `finally`) rather than
 * `jdbc:sqlite::memory:` because Exposed opens connections on demand and SQLite's
 * `:memory:` database is per-connection — different transactions would see different
 * empty databases, defeating the store's persistence semantics. An on-disk temp file is
 * shared across connections and gives the tests the same durability behavior as
 * production. The journal sidecar (`<file>-journal`) is cleaned up alongside.
 *
 * [RefreshTokenReuseTest] covers what the store does with a token that comes back after its use,
 * and [RefreshTokenUpgradeTest] what it does with the table of an earlier version.
 */
class ExposedRefreshTokenStoreTest : FunSpec({

    /** Run [block] with a database in a new SQLite file and that file, which is deleted afterwards. */
    fun withDatabase(block: suspend (Database, File) -> Unit) {
        val tempDb = File.createTempFile("exposed-store-test-", ".db").also { it.delete() }
        try {
            val database = Database.connect(
                "jdbc:sqlite:${tempDb.absolutePath}",
                driver = "org.sqlite.JDBC",
            )
            kotlinx.coroutines.runBlocking { block(database, tempDb) }
        } finally {
            tempDb.delete()
            File("${tempDb.absolutePath}-journal").delete()
        }
    }

    /** Run [block] on a store in a database of its own ([withDatabase]). */
    fun withStore(block: suspend (ExposedRefreshTokenStore) -> Unit) {
        withDatabase { database, _ ->
            block(ExposedRefreshTokenStore(database).also { it.initSchema() })
        }
    }

    val samplePrincipal = AuthenticatedPrincipal(
        userId = "u1",
        email = "alice@example.com",
        displayName = "Alice",
        providerName = "test",
        authTime = Clock.System.now(),
    )

    test("issue returns a unique opaque token and a future expiry") {
        withStore { store ->
            val first = store.issue(samplePrincipal, 1.days)
            val second = store.issue(samplePrincipal, 1.days)
            first.token.shouldNotBeBlank()
            second.token.shouldNotBeBlank()
            first.token shouldNotBe second.token
            (first.expiresAt > Clock.System.now()) shouldBe true
        }
    }

    test("a token is 43 characters of the URL-safe Base64 alphabet, without padding") {
        val tokens = List(200) { ExposedRefreshTokenStore.generateTokenString() }

        tokens.forEach { it shouldMatch Regex("^[A-Za-z0-9_-]{43}$") }
        tokens.flatMap { it.toList() } shouldContainAll listOf('-', '_')
    }

    test("a token is stored under its SHA-256 in lowercase hex, which finds the tokens earlier versions stored") {
        ExposedRefreshTokenStore.hashToken("abc") shouldBe
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }

    test("rotate returns the bound principal and a new token, once") {
        withStore { store ->
            val issued = store.issue(samplePrincipal, 1.days)

            val rotated = store.rotate(issued.token) { 2.days }.shouldNotBeNull()
            rotated.principal.userId shouldBe samplePrincipal.userId
            rotated.principal.email shouldBe samplePrincipal.email
            rotated.principal.displayName shouldBe samplePrincipal.displayName
            rotated.principal.providerName shouldBe samplePrincipal.providerName
            rotated.principal.authTime.epochSeconds shouldBe samplePrincipal.authTime.epochSeconds
            val successor = rotated.successor.shouldNotBeNull()
            successor.token shouldNotBe issued.token
            (successor.expiresAt - issued.expiresAt > 23.hours) shouldBe true

            store.rotate(issued.token) { 1.days }.shouldBeNull()
            store.rotate(successor.token) { 1.days }.shouldNotBeNull()
        }
    }

    test("rotate returns null for an unknown token") {
        withStore { store ->
            store.rotate("nope-never-issued") { 1.days }.shouldBeNull()
        }
    }

    test("rotate returns null for an expired token") {
        withStore { store ->
            val issued = store.issue(samplePrincipal, (-2).seconds)
            store.rotate(issued.token) { 1.days }.shouldBeNull()
            store.rotate(issued.token) { 1.days }.shouldBeNull()
        }
    }

    test("deleteLogin returns true on hit, false on miss; idempotent") {
        withStore { store ->
            val issued = store.issue(samplePrincipal, 1.days)
            store.deleteLogin(issued.token) shouldBe true
            store.deleteLogin(issued.token) shouldBe false
            store.deleteLogin("never-issued") shouldBe false
        }
    }

    test("deleteAllFor wipes every refresh token for a single userId") {
        withStore { store ->
            store.issue(samplePrincipal, 1.days)
            store.issue(samplePrincipal, 1.days)
            store.issue(samplePrincipal.copy(userId = "u2"), 1.days)

            val deleted = store.deleteAllFor("u1")
            deleted shouldBe 2

            store.deleteAllFor("u1") shouldBe 0
            store.deleteAllFor("u2") shouldBe 1
        }
    }

    test("pruneExpired deletes only rows whose expiry is in the past") {
        withStore { store ->
            val fresh = store.issue(samplePrincipal, 1.days)
            val stale = store.issue(samplePrincipal.copy(userId = "u-stale"), (-1).seconds)

            store.pruneExpired() shouldBe 1
            store.rotate(fresh.token) { 1.days }.shouldNotBeNull()
            store.rotate(stale.token) { 1.days }.shouldBeNull()
        }
    }

    /**
     * Asserts the at-rest property directly against the database file rather than against a
     * column the store controls: whatever schema the store settles on, the bytes on disk
     * must not contain a replayable bearer credential. Reading the file as ASCII is enough
     * — the token is base64url and SQLite stores text verbatim, so a plaintext token would
     * appear as a literal substring.
     */
    test("issue writes the token's digest to disk and never its plaintext") {
        withDatabase { database, dbFile ->
            val store = ExposedRefreshTokenStore(database).also { it.initSchema() }
            val issued = store.issue(samplePrincipal, 1.days)

            val onDisk = dbFile.readBytes().toString(Charsets.US_ASCII)
            onDisk shouldNotContain issued.token
            onDisk shouldContain ExposedRefreshTokenStore.hashToken(issued.token)
        }
    }

    /**
     * The plaintext-era `refresh_tokens` table must not survive a boot under the hashed
     * schema. Its rows are already unusable — [ExposedRefreshTokenStore.rotate] matches on
     * a digest, which no plaintext value can equal — so the only property they retain is
     * being replayable credentials at rest, which is precisely what hashing removes.
     */
    test("initSchema drops a pre-existing plaintext refresh_tokens table") {
        withDatabase { database, _ ->
            transaction(database) {
                exec("CREATE TABLE refresh_tokens (token VARCHAR(64) NOT NULL PRIMARY KEY)")
                exec("INSERT INTO refresh_tokens (token) VALUES ('plaintext-token-from-a-past-release')")
            }

            ExposedRefreshTokenStore(database).initSchema()

            val survived = transaction(database) {
                exec("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'refresh_tokens'") { rs ->
                    rs.next()
                }
            }
            survived shouldBe false
        }
    }
})
