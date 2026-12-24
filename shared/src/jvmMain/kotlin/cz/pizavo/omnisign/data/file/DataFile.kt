package cz.pizavo.omnisign.data.file

import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.isReadable
import kotlin.io.path.readAttributes

/**
 * Whether the file at this path, which [attributes], read through any links, describe, holds data, as a document
 * does: a regular file, or a file that Windows keeps as a reparse point holding its data, such as a placeholder of
 * OneDrive or other cloud storage, which Java counts as no regular file ([isWrittenInPlace]). A directory, a device,
 * a pipe, a socket and an app execution alias hold none.
 *
 * Neither the attributes nor the tag of the reparse point is read by opening the file for its data, so asking brings
 * nothing from the cloud.
 */
internal fun Path.isDataFile(attributes: BasicFileAttributes): Boolean =
	!attributes.isDirectory && !attributes.isWrittenInPlace { windowsReparseTag(followLinks(toAbsolutePath())) }

/**
 * Whether there is a file at this path, or at the end of the links it names, that holds data ([isDataFile]); `false`
 * also where its attributes cannot be read.
 */
internal fun Path.isDataFile(): Boolean = try {
	isDataFile(readAttributes<BasicFileAttributes>())
} catch (_: IOException) {
	false
}

/**
 * Whether there is a file at this path, or at the end of the links it names, that holds data ([isDataFile]) and that
 * this user may read, as [isReadable] tells: what a file the user names for its contents has to be. A placeholder of
 * cloud storage is one, which Java's `isRegularFile` would refuse.
 */
fun Path.isReadableDataFile(isReadable: (Path) -> Boolean = Path::isReadable): Boolean =
	isDataFile() && isReadable(this)

/**
 * Whether there is a file at this path, or at the end of the links it names, that holds no data because it is a
 * special file: a device, a pipe or a socket, or an app execution alias, whose attributes Java cannot read and which
 * only the tag of its reparse point gives away ([standsForSpecialFile]).
 */
internal fun Path.isSpecialFile(): Boolean = try {
	readAttributes<BasicFileAttributes>().let { !it.isDirectory && !isDataFile(it) }
} catch (_: IOException) {
	hasSpecialFileTag()
}

/** Whether Windows keeps the file at this path, or at the end of the links it names, as one of its special files. */
private fun Path.hasSpecialFileTag(): Boolean = try {
	windowsReparseTag(followLinks(toAbsolutePath()))?.let { standsForSpecialFile(it) } == true
} catch (_: IOException) {
	false
}
