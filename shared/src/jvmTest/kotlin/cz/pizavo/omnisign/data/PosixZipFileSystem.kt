package cz.pizavo.omnisign.data

import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Path

/**
 * Create a ZIP file system at [zip] that keeps POSIX permissions, as the file systems of Linux and macOS do, so that
 * a spec sees on every operating system which permissions the code gives its files.
 */
internal fun posixZipFileSystem(zip: Path): FileSystem =
	FileSystems.newFileSystem(zip, mapOf("create" to "true", "enablePosixFileAttributes" to "true"))
