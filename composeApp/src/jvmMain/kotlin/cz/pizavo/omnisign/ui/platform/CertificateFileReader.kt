package cz.pizavo.omnisign.ui.platform

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.absolutePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.path.Path
import kotlin.io.path.readBytes

/**
 * JVM implementation — resolves the [PlatformFile] to a filesystem path and reads its bytes on
 * [Dispatchers.IO].
 */
actual suspend fun readCertificateFileBytes(file: PlatformFile): ByteArray? =
    readCertificateFileBytesFromPath(file.absolutePath())

/**
 * JVM implementation — reads the certificate file bytes from the given filesystem [path] on
 * [Dispatchers.IO].
 */
actual suspend fun readCertificateFileBytesFromPath(path: String): ByteArray? =
    withContext(Dispatchers.IO) { Path(path).readBytes() }
