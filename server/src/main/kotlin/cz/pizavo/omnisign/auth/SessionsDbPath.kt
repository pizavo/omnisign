package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.appConfigDirectory
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystem
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.setPosixFilePermissions

/**
 * System property that, when set, overrides the OS-specific default returned by
 * [sessionsDbFile]. Intended for tests so each run can redirect to a temp file rather
 * than polluting the user's per-user app-data directory.
 */
const val SESSIONS_DB_FILE_PROPERTY = "omnisign.sessions.dbFile"

/**
 * The permissions of a directory created for the sessions database where the file system has POSIX permissions:
 * the server's account may list, enter and change it, and no other account may (`0700`).
 */
private val OWNER_ONLY_DIRECTORY = PosixFilePermissions.fromString("rwx------")

/**
 * The permissions of the sessions database, and of the journal files SQLite keeps beside it, where the file system
 * has POSIX permissions: the server's account may read and write them, and no other account may (`0600`).
 */
private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

/**
 * The suffixes SQLite adds to a database's name for the files it keeps beside it: the rollback journal and, in WAL
 * mode, the write-ahead log and its shared-memory index.
 */
private val SQLITE_SIDE_FILE_SUFFIXES = listOf("-journal", "-wal", "-shm")

/**
 * Resolve the platform-appropriate location of the server's refresh-token store SQLite
 * database file: `sessions.db` in the configuration directory [appConfigDirectory] resolves.
 *
 * - **Windows**: `%APPDATA%/omnisign/sessions.db`
 * - **macOS**: `~/Library/Application Support/omnisign/sessions.db`
 * - **Linux/other**: `~/.config/omnisign/sessions.db`
 *
 * `~` is the JVM's `user.home`, which Java on Linux takes from the account's entry in the user
 * database rather than from `HOME`; a server started with `-Duser.home` uses the directory it names.
 *
 * The [SESSIONS_DB_FILE_PROPERTY] system property takes precedence when set, redirecting
 * to an arbitrary path — tests use this to write to a temp file.
 *
 * Sibling to the PKCS#11 drop directory (`pkcs11/` there) — both live
 * under the same per-user configuration directory. The server's Koin module creates the parent
 * directory with [createSessionsDbDirectory], and keeps the file to its account with
 * [restrictSessionsDbToOwner], when it opens the database; neither is asserted here.
 *
 * @return The sessions database [File]; neither parent nor file is required to exist
 *   on disk at the time of this call.
 */
fun sessionsDbFile(): File {
    System.getProperty(SESSIONS_DB_FILE_PROPERTY)?.takeIf { it.isNotBlank() }?.let {
        return File(it)
    }
    return appConfigDirectory().resolve("sessions.db").toFile()
}

/**
 * Create the directory of the sessions database [dbFile] as the overload that takes a [Path] does.
 *
 * @param dbFile The sessions database, as [sessionsDbFile] resolves it.
 * @throws IllegalStateException when the directory does not exist and cannot be created.
 */
fun createSessionsDbDirectory(dbFile: File) = createSessionsDbDirectory(dbFile.absoluteFile.toPath())

/**
 * Create the directory of the sessions database [dbFile], with any parent it lacks, unless it
 * exists already, so that SQLite can create the file there. Where the file system has POSIX
 * permissions, each directory created is open to the server's account alone (`0700`); a directory
 * that exists keeps its permissions.
 *
 * Creating it fails when it lies under a home directory that does not exist and that the server's
 * account may not create, as the home a system account's entry names often is. Failing here names
 * the directory, where SQLite would report only that it cannot open the database.
 *
 * @param dbFile The sessions database.
 * @throws IllegalStateException when the directory does not exist and cannot be created; the
 *   message names the directory, the reason and the remedy [sessionsDbRemedy] gives, and the
 *   [IOException] that refused it is the cause.
 */
fun createSessionsDbDirectory(dbFile: Path) {
    val directory = dbFile.toAbsolutePath().parent ?: return
    try {
        if (dbFile.fileSystem.hasPosixPermissions()) {
            directory.createDirectories(PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY))
        } else {
            directory.createDirectories()
        }
    } catch (e: IOException) {
        throw IllegalStateException(
            "Cannot create $directory, the directory of the sessions database ($e). ${sessionsDbRemedy()}",
            e,
        )
    }
}

/**
 * Keep the sessions database [dbFile] to the server's account as the overload that takes a [Path] does.
 *
 * @param dbFile The sessions database, as [sessionsDbFile] resolves it.
 * @throws IllegalStateException when the database cannot be created, its permissions cannot be changed, or it is
 *   left with other permissions.
 */
fun restrictSessionsDbToOwner(dbFile: File) = restrictSessionsDbToOwner(dbFile.absoluteFile.toPath())

/**
 * Keep the sessions database [dbFile], in the directory [createSessionsDbDirectory] has created, to the server's
 * account where the file system has POSIX permissions: create it, unless it exists, readable and writable by that
 * account alone (`0600`) from the moment it exists; take every other permission off an existing one, and off the
 * journal files SQLite keeps beside it, where an earlier version left them readable by other accounts; and check
 * that the database has no other permissions then, as a file system that cannot keep them, such as FAT, leaves it
 * with others. SQLite gives a journal file it creates the permissions of the database. The database holds the
 * IDs, e-mail addresses and names of the users signed in, and the secrets of the sign-ins under way.
 *
 * Where the file system has no POSIX permissions, as on Windows, whose `APPDATA` folder is its account's alone,
 * nothing is changed, and SQLite creates the file.
 *
 * @param dbFile The sessions database.
 * @throws IllegalStateException when the database cannot be created, its permissions cannot be changed, as when
 *   another account owns it, or it is left with other permissions, as on a file system that keeps no POSIX
 *   permissions; the message names the file, the reason and the remedies, and the [IOException] that refused it
 *   is the cause.
 */
fun restrictSessionsDbToOwner(dbFile: Path) {
    if (!dbFile.fileSystem.hasPosixPermissions()) return
    try {
        val sideFiles = SQLITE_SIDE_FILE_SUFFIXES.map { dbFile.resolveSibling("${dbFile.fileName}$it") }
        val earlierFiles = try {
            dbFile.createFile(PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE))
            sideFiles
        } catch (_: FileAlreadyExistsException) {
            listOf(dbFile) + sideFiles
        }
        for (file in earlierFiles) {
            try {
                file.setPosixFilePermissions(OWNER_ONLY_FILE)
            } catch (_: NoSuchFileException) {
            }
        }
        val permissions = dbFile.getPosixFilePermissions()
        if (permissions != OWNER_ONLY_FILE) {
            throw IOException("it has the permissions ${PosixFilePermissions.toString(permissions)}")
        }
    } catch (e: IOException) {
        throw IllegalStateException(
            "Cannot keep $dbFile, the sessions database, to the server's account ($e). Give that account the " +
                "file, or the directory it is created in, or ${sessionsDbPermissionsRemedy()}.",
            e,
        )
    }
}

/**
 * How to give the sessions database a directory the server's account can write, as [sessionsDbFile]
 * chose it: through [SESSIONS_DB_FILE_PROPERTY] when that named the file, and otherwise through the
 * directory the configuration directory lies under, the JVM's `user.home`, or `APPDATA` on Windows.
 */
private fun sessionsDbRemedy(): String =
    if (System.getProperty(SESSIONS_DB_FILE_PROPERTY).isNullOrBlank()) {
        "Start the server with -Duser.home naming a directory its account can write, or on Windows " +
            "with APPDATA naming one."
    } else {
        "Point the $SESSIONS_DB_FILE_PROPERTY system property at a file in a directory the server's " +
            "account can write."
    }

/**
 * How to move the sessions database to a file system that keeps POSIX permissions, as [sessionsDbFile] chose its
 * place: through [SESSIONS_DB_FILE_PROPERTY] when that named the file, and otherwise through the JVM's `user.home`,
 * which the configuration directory lies under on Linux and macOS.
 */
private fun sessionsDbPermissionsRemedy(): String =
    if (System.getProperty(SESSIONS_DB_FILE_PROPERTY).isNullOrBlank()) {
        "start the server with -Duser.home naming a directory on a file system that keeps POSIX permissions"
    } else {
        "point the $SESSIONS_DB_FILE_PROPERTY system property at a file on a file system that keeps POSIX " +
            "permissions"
    }

/**
 * Whether this file system keeps POSIX permissions, as those of Linux and macOS do and those of Windows do not.
 */
private fun FileSystem.hasPosixPermissions(): Boolean = "posix" in supportedFileAttributeViews()
