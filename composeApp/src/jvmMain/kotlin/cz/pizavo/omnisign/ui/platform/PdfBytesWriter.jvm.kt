package cz.pizavo.omnisign.ui.platform

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File

private val logger = KotlinLogging.logger {}

/**
 * JVM actual that writes [bytes] to disk at [path], creating parent directories as needed.
 *
 * Returns the exception message on failure so the calling ViewModel can surface it in its
 * error state. Catches all [Throwable]s defensively — disk-write failures (permission, full
 * volume, locked file) should never crash the signing flow.
 */
actual suspend fun writeBytesToPath(path: String, bytes: ByteArray): String? {
    return try {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        null
    } catch (e: Throwable) {
        logger.warn(e) { "Writing the chosen file failed" }
        e.failureReason()
    }
}

/**
 * A short description of this failure for the user: its message, or its type's name when it has
 * none.
 */
internal fun Throwable.failureReason(): String = message ?: this::class.simpleName ?: "Unknown error"
