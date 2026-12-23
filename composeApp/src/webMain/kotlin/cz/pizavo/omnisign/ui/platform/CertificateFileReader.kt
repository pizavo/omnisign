package cz.pizavo.omnisign.ui.platform

import io.github.vinceglb.filekit.PlatformFile

/**
 * Wasm/JS stub — the web app adds no certificates to the server's trust store, so certificate
 * file bytes are never read on web.
 */
actual suspend fun readCertificateFileBytes(file: PlatformFile): ByteArray? = null

/**
 * Wasm/JS stub — filesystem access is not available in the browser.
 */
actual suspend fun readCertificateFileBytesFromPath(path: String): ByteArray? = null
