package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.data.repository.appConfigDirectory
import java.io.File
import java.io.IOException
import kotlin.io.path.createDirectories

/**
 * System property that, when set, overrides the OS-specific default returned by
 * [sessionsDbFile]. Intended for tests so each run can redirect to a temp file rather
 * than polluting the user's per-user app-data directory.
 */
const val SESSIONS_DB_FILE_PROPERTY = "omnisign.sessions.dbFile"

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
 * directory with [createSessionsDbDirectory] when it opens the database; existence of the file
 * itself is not asserted here.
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
 * Create the directory of the sessions database [dbFile], with any parent it lacks, unless it
 * exists already, so that SQLite can create the file there.
 *
 * Creating it fails when it lies under a home directory that does not exist and that the server's
 * account may not create, as the home a system account's entry names often is. Failing here names
 * the directory, where SQLite would report only that it cannot open the database.
 *
 * @param dbFile The sessions database, as [sessionsDbFile] resolves it.
 * @throws IllegalStateException when the directory does not exist and cannot be created; the
 *   message names the directory, the reason and the remedy [sessionsDbRemedy] gives, and the
 *   [IOException] that refused it is the cause.
 */
fun createSessionsDbDirectory(dbFile: File) {
    val directory = dbFile.absoluteFile.parentFile?.toPath() ?: return
    try {
        directory.createDirectories()
    } catch (e: IOException) {
        throw IllegalStateException(
            "Cannot create $directory, the directory of the sessions database ($e). ${sessionsDbRemedy()}",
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
