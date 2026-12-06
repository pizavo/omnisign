package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.appConfigDirectory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException

/**
 * Verifies [sessionsDbFile]: the [SESSIONS_DB_FILE_PROPERTY] override names the database file while it
 * is set and not blank, and without it the server's session database is `sessions.db` in the
 * configuration directory [appConfigDirectory] resolves, beside the rest of OmniSign's per-user files.
 * Verifies too that [createSessionsDbDirectory] creates the database's directory, and names one it
 * cannot create.
 */
class SessionsDbPathTest : FunSpec({

    test("without the override the session database is sessions.db in the configuration directory") {
        System.getProperty(SESSIONS_DB_FILE_PROPERTY).shouldBeNull()

        sessionsDbFile() shouldBe appConfigDirectory().resolve("sessions.db").toFile()
    }

    test("the override names the session database, and a blank one leaves it in the configuration directory") {
        val file = tempfile("sessions-", ".db")
        try {
            System.setProperty(SESSIONS_DB_FILE_PROPERTY, file.absolutePath)
            sessionsDbFile() shouldBe file

            System.setProperty(SESSIONS_DB_FILE_PROPERTY, " ")
            sessionsDbFile() shouldBe appConfigDirectory().resolve("sessions.db").toFile()
        } finally {
            System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
        }
    }

    test("the database's directory is created with the parents it lacks, and one that exists is kept") {
        val dbFile = tempdir().resolve("home").resolve("omnisign").resolve("sessions.db")

        createSessionsDbDirectory(dbFile)
        dbFile.parentFile.isDirectory shouldBe true

        createSessionsDbDirectory(dbFile)
        dbFile.parentFile.isDirectory shouldBe true
        dbFile.exists() shouldBe false
    }

    test("a directory that cannot be created fails with a message naming it, and the refusal as its cause") {
        val home = tempfile("home-", ".txt")
        val directory = home.resolve("omnisign")

        val failure = shouldThrow<IllegalStateException> {
            createSessionsDbDirectory(directory.resolve("sessions.db"))
        }

        failure.message shouldContain "Cannot create ${directory.path}, the directory of the sessions database"
        failure.message shouldContain "-Duser.home naming a directory its account can write, or on Windows " +
            "with APPDATA"
        failure.message shouldNotContain SESSIONS_DB_FILE_PROPERTY
        failure.cause.shouldBeInstanceOf<IOException>()
        directory.exists() shouldBe false
    }

    test("a directory the override puts the database in that cannot be created names the override as the remedy") {
        val directory = tempfile("home-", ".txt").resolve("omnisign")
        val dbFile = directory.resolve("sessions.db")
        val failure = try {
            System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.absolutePath)
            shouldThrow<IllegalStateException> { createSessionsDbDirectory(sessionsDbFile()) }
        } finally {
            System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
        }

        failure.message shouldContain "Cannot create ${directory.path}, the directory of the sessions database"
        failure.message shouldContain "Point the $SESSIONS_DB_FILE_PROPERTY system property at a file"
        failure.message shouldNotContain "user.home"
    }

    test("a blank override, which leaves the database in the configuration directory, gives the home's remedy") {
        val directory = tempfile("home-", ".txt").resolve("omnisign")
        val failure = try {
            System.setProperty(SESSIONS_DB_FILE_PROPERTY, " ")
            shouldThrow<IllegalStateException> { createSessionsDbDirectory(directory.resolve("sessions.db")) }
        } finally {
            System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
        }

        failure.message shouldContain "-Duser.home naming a directory its account can write"
        failure.message shouldNotContain SESSIONS_DB_FILE_PROPERTY
    }
})
