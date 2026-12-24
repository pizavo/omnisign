package cz.pizavo.omnisign.auth

import org.jetbrains.exposed.v1.jdbc.Database
import org.sqlite.SQLiteConfig
import java.io.File

/**
 * How long, in milliseconds, a transaction on the sessions database waits for the write lock another one holds
 * before it fails with `SQLITE_BUSY`.
 *
 * 5 seconds: the transactions of the session stores read and write a row or two, so a wait is over in moments even
 * when several sign-ins meet. The limit only bounds a stall, as when another program holds the lock.
 */
private const val SQLITE_BUSY_TIMEOUT_MS = 5_000

/**
 * Open the sessions database [dbFile] for the stores that share it.
 *
 * SQLite lets one connection at a time write to a database. Every transaction takes that write lock as it begins
 * (`BEGIN IMMEDIATE`), waiting up to [SQLITE_BUSY_TIMEOUT_MS] for the one that holds it. SQLite's own default takes
 * the lock at a transaction's first write, and refuses it at once, without that wait, to a transaction that has read
 * already while another one writes, since the two could wait for each other for ever. The stores look a row up
 * before they delete it, so sign-ins that met would fail. A transaction that only reads therefore waits for the
 * others too, which costs little here: each touches a row or two, and most of them write.
 *
 * Both settings go to the driver as properties rather than in the JDBC URL, where the driver would take them for a
 * part of the name of a file whose name holds a `?`.
 *
 * @param dbFile The sessions database, as [sessionsDbFile] resolves it. SQLite creates it with the first
 *   transaction when it does not exist.
 * @return The handle the stores take; it opens a connection for each transaction.
 */
fun connectSessionsDb(dbFile: File): Database {
    val config = SQLiteConfig().apply {
        busyTimeout = SQLITE_BUSY_TIMEOUT_MS
        setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
    }
    val url = "jdbc:sqlite:${dbFile.absolutePath}"
    return Database.connect(getNewConnection = { config.createConnection(url) })
}
