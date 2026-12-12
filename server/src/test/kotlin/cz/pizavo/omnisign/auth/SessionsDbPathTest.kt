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
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.IOException
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/**
 * Verifies [sessionsDbFile]: the [SESSIONS_DB_FILE_PROPERTY] override names the database file while it
 * is set and not blank, and without it the server's session database is `sessions.db` in the
 * configuration directory [appConfigDirectory] resolves, beside the rest of OmniSign's per-user files.
 * Verifies too that [createSessionsDbDirectory] creates the database's directory, and names one it
 * cannot create, and that it and [restrictSessionsDbToOwner] keep the database to the server's account
 * where the file system has POSIX permissions. A ZIP file system that keeps such permissions lets those
 * specs run on Windows too.
 */
class SessionsDbPathTest : FunSpec({

    /**
     * Run [block] while a change of a file's POSIX permissions does nothing, as on a file system that ignores it,
     * such as FAT mounted with `quiet`. `setPosixFilePermissions` is inlined into a call of the static
     * `setPosixFilePermissions` of `java.nio.file.Files`, which is mocked here to return the path untouched.
     */
    fun <T> withPermissionChangesIgnored(block: () -> T): T {
        mockkStatic("java.nio.file.Files")
        try {
            every { any<Path>().setPosixFilePermissions(any()) } answers { firstArg() }
            return block()
        } finally {
            unmockkStatic("java.nio.file.Files")
        }
    }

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

    test("on a POSIX file system, the directories created for the database are the server account's alone") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val dbFile = fs.getPath("/home/.config/omnisign/sessions.db")

            createSessionsDbDirectory(dbFile)

            dbFile.parent.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rwx------")
            dbFile.parent.parent.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rwx------")
        }
    }

    test("on a POSIX file system, a directory the database is put in that exists keeps its permissions") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val directory = fs.getPath("/srv/omnisign").createDirectories()
            directory.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))

            createSessionsDbDirectory(directory.resolve("sessions.db"))

            directory.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rwxr-xr-x")
        }
    }

    test("on a POSIX file system, the database is created readable and writable by the server's account alone") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val dbFile = fs.getPath("/home/.config/omnisign/sessions.db")
            createSessionsDbDirectory(dbFile)

            restrictSessionsDbToOwner(dbFile)

            dbFile.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------")
        }
    }

    test("on a POSIX file system, other accounts lose their permissions on an existing database and its journals") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val directory = fs.getPath("/srv/omnisign").createDirectories()
            val existing = listOf("sessions.db", "sessions.db-journal", "sessions.db-wal").map { name ->
                directory.resolve(name).also {
                    it.writeText("rows")
                    it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))
                }
            }

            restrictSessionsDbToOwner(directory.resolve("sessions.db"))

            existing.forEach { it.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------") }
            directory.resolve("sessions.db").readText() shouldBe "rows"
            directory.resolve("sessions.db-shm").exists() shouldBe false
        }
    }

    test("on a POSIX file system, a journal left beside a database that is gone becomes the server account's alone") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val directory = fs.getPath("/srv/omnisign").createDirectories()
            val journal = directory.resolve("sessions.db-journal").also {
                it.writeText("pages")
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))
            }

            restrictSessionsDbToOwner(directory.resolve("sessions.db"))

            journal.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------")
            directory.resolve("sessions.db").getPosixFilePermissions() shouldBe
                PosixFilePermissions.fromString("rw-------")
        }
    }

    test("a database its file system leaves with other permissions, as FAT can, fails with a message naming them") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val dbFile = fs.getPath("/srv/omnisign").createDirectories().resolve("sessions.db").also {
                it.writeText("rows")
                it.setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))
            }

            val failure = withPermissionChangesIgnored {
                shouldThrow<IllegalStateException> { restrictSessionsDbToOwner(dbFile) }
            }

            failure.message shouldContain "Cannot keep $dbFile, the sessions database, to the server's account"
            failure.message shouldContain "it has the permissions rw-r--r--"
            dbFile.readText() shouldBe "rows"
        }
    }

    test("a database that cannot be created fails with a message naming it, the remedy and the refusal as its cause") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val dbFile = fs.getPath("/missing/sessions.db")

            val failure = shouldThrow<IllegalStateException> { restrictSessionsDbToOwner(dbFile) }

            failure.message shouldContain "Cannot keep $dbFile, the sessions database, to the server's account"
            failure.message shouldContain
                "-Duser.home naming a directory on a file system that keeps POSIX permissions"
            failure.message shouldNotContain SESSIONS_DB_FILE_PROPERTY
            failure.cause.shouldBeInstanceOf<IOException>()
        }
    }

    test("an override's database that cannot be kept to the server's account names the override as the remedy") {
        zipFileSystem(tempdir().toPath().resolve("posix.zip")).use { fs ->
            val dbFile = fs.getPath("/missing/sessions.db")
            val failure = try {
                System.setProperty(SESSIONS_DB_FILE_PROPERTY, dbFile.toString())
                shouldThrow<IllegalStateException> { restrictSessionsDbToOwner(dbFile) }
            } finally {
                System.clearProperty(SESSIONS_DB_FILE_PROPERTY)
            }

            failure.message shouldContain
                "point the $SESSIONS_DB_FILE_PROPERTY system property at a file on a file system that keeps POSIX"
            failure.message shouldNotContain "user.home"
        }
    }

    test("where the file system has no POSIX permissions, as on Windows, the database is left for SQLite to create") {
        zipFileSystem(tempdir().toPath().resolve("plain.zip"), posix = false).use { fs ->
            val dbFile = fs.getPath("/home/omnisign/sessions.db")
            createSessionsDbDirectory(dbFile)

            restrictSessionsDbToOwner(dbFile)

            dbFile.parent.exists() shouldBe true
            dbFile.exists() shouldBe false
        }
    }

    test("on Linux and macOS, the database and the directory created for it are the server account's alone").config(
        enabledIf = { !System.getProperty("os.name").lowercase().contains("win") },
    ) {
        val dbFile = tempdir().resolve("home").resolve("omnisign").resolve("sessions.db")

        createSessionsDbDirectory(dbFile)
        restrictSessionsDbToOwner(dbFile)

        dbFile.parentFile.toPath().getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rwx------")
        dbFile.toPath().getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------")
    }
})

/**
 * Open a ZIP file system at [zip] that keeps POSIX permissions, as the file systems of Linux and macOS do, unless
 * [posix] is `false`, so that the specs see what the server does on either kind of file system on any system.
 */
private fun zipFileSystem(zip: Path, posix: Boolean = true): FileSystem =
    FileSystems.newFileSystem(zip, mapOf("create" to "true", "enablePosixFileAttributes" to posix.toString()))
