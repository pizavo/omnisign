package cz.pizavo.omnisign.ui.platform

import kotlin.coroutines.cancellation.CancellationException

/**
 * Wasm/JS actual that has the browser download [bytes] ([startBrowserDownload]).
 *
 * The browser has no filesystem to write to via an absolute path, so [path] is
 * treated as a suggested file name — only the trailing component after `/` or
 * `\` is used as the download's name. The browser then routes the file to
 * the user's downloads directory (subject to any per-site "always ask where
 * to save" preference).
 *
 * Returns `null` on success and a short error description on failure; the
 * exception is intentionally not propagated so the calling ViewModel can
 * transition into its error state without an unhandled throwable. Only the
 * [CancellationException] of a cancelled caller is, since it is no failure.
 */
actual suspend fun writeBytesToPath(path: String, bytes: ByteArray): String? {
    return try {
        val filename = path
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifEmpty { "document.pdf" }
        startBrowserDownload(bytes, filename)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e.writeFailureReason()
    }
}

/**
 * Wasm/JS actual: the exception's message, or its type's name when it has none, since no file system
 * is involved in a browser download.
 */
internal actual suspend fun Throwable.writeFailureReason(): String =
    message ?: this::class.simpleName ?: "Unknown error triggering browser download"
