package cz.pizavo.omnisign.ui.platform

/**
 * Persist the signing / timestamp result [bytes] to the platform's idiomatic save target.
 *
 * The [path] argument is treated as a full filesystem path on the JVM (desktop, CLI)
 * and as a suggested file name on the web (only the trailing component is meaningful —
 * browsers cannot accept an absolute target path due to sandboxing). On the desktop
 * the function writes the bytes into a new file beside that path, which then takes the
 * place of a file there in one step, so that a write that fails leaves that file as it
 * was; on the web target it triggers the browser's standard download (the file lands in
 * the user's downloads directory, subject to whatever per-site "always ask where to
 * save" preference the user has).
 *
 * @param path Absolute filesystem path on JVM; suggested file name on web (the
 *   trailing `/` or `\` component is used as the download name there).
 * @param bytes Bytes to persist.
 * @return `null` on success, or a short error description suitable for surfacing in a
 *   dialog when the write fails. The exception is intentionally not propagated so the
 *   calling ViewModel can transition into its error state without an unhandled throwable.
 */
expect suspend fun writeBytesToPath(path: String, bytes: ByteArray): String?

/**
 * Why writing a file failed with this exception, for the user, as [writeBytesToPath] says it: on the
 * desktop in the user's language where the writer refused the file or the file system gave no reason
 * of its own.
 */
internal expect suspend fun Throwable.writeFailureReason(): String
