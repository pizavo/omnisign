package cz.pizavo.omnisign.data.file

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserDefinedFileAttributeView
import kotlin.io.path.createFile
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileAttributesView
import kotlin.io.path.fileSize
import kotlin.io.path.fileStore
import kotlin.io.path.getAttribute
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.isWritable
import kotlin.io.path.moveTo
import kotlin.io.path.readAttributes
import kotlin.io.path.readBytes
import kotlin.io.path.readSymbolicLink
import kotlin.random.Random

/** The most symbolic links [replaceFileContents] follows from the path it is given to the file it writes. */
private const val MAX_SYMBOLIC_LINKS: Int = 40

/** The bit of `dos:attributes` that says Windows compresses a file on disk, `FILE_ATTRIBUTE_COMPRESSED`. */
private const val FILE_ATTRIBUTE_COMPRESSED: Int = 0x800

/** The bit of `dos:attributes` that says Windows encrypts a file with EFS, `FILE_ATTRIBUTE_ENCRYPTED`. */
private const val FILE_ATTRIBUTE_ENCRYPTED: Int = 0x4000

/**
 * The alternate data stream in which Windows keeps the zone a file came from, by which it and other programs tell a
 * file from the internet, which they open in a protected view or warn of.
 */
private const val ZONE_IDENTIFIER: String = "Zone.Identifier"

/** The most bytes of a [ZONE_IDENTIFIER] that a new file takes over, far more than Windows and browsers write. */
private const val ZONE_IDENTIFIER_LIMIT: Int = 64 * 1024

/**
 * The POSIX permissions a new file that is to replace another has until it gets those of the other: readable and
 * writable by its owner alone.
 */
private val OWNER_ONLY: FileAttribute<Set<PosixFilePermission>> = PosixFilePermissions.asFileAttribute(
	setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
)

/**
 * Replace the contents of the file at [path] with [bytes] in one step where a new file can take its place, creating
 * the directories it needs.
 *
 * The bytes are written and forced to disk in a new file beside the file they replace, and then moved over it,
 * atomically where the file system supports that, so the file is not truncated in place: when the write fails part
 * way, on a full disk for example, or Windows refuses to replace a file another program holds open, the file keeps
 * its contents, and a reader sees either them or [bytes]. That matters most when a signed or timestamped document is
 * written over the one it was made from, which may be its only copy, as the CLI does when its output is its input,
 * and the desktop app does when the user saves over the original. The new file shares the directory, so that the
 * move stays on one file system, has a short name, so that it fits wherever the file does, takes the owner, group
 * and permissions of the file it replaces, or on Windows its hidden and system flags and the mark that it came from
 * the internet, before a byte is written to it ([createReplacement]), and is removed again when a step fails. Other
 * alternate data streams of the old file, and its extended attributes elsewhere, are lost with it. Until the move,
 * the disk holds both files, so a disk without room for the new one beside the old fails the write, and the old one
 * stays as it was. A file that Windows keeps as a reparse point holding its data, as OneDrive and other cloud
 * storage may keep theirs, is replaced as a regular file is ([isWrittenInPlace]). A file the file system can neither
 * describe nor let the process open, such as an app execution alias on Windows, is taken for one that does not
 * exist, so the new file is moved into its place unless the system refuses that.
 *
 * Where no new file can stand in for the old one, the bytes are written into the file in place: into a device or
 * pipe, such as `/dev/null`, or anything else the file system cannot describe but lets the process open, such as
 * `NUL` on Windows; into a file with other names (hard links), which then all name the new contents; into a file in a
 * directory where no new file can be made; into a file whose owner, group or access control list a new file
 * cannot have; and into a file that Windows compresses or encrypts where a new file beside it would not be, so
 * that it stays so. A write in place that fails part way may leave the file incomplete, and says so by throwing
 * an [IncompleteWriteException].
 *
 * A directory or a file that cannot be written to is refused, and a new file gets the permissions the system gives a
 * new file. When [path] is a symbolic link, the file its chain of links ends at is written, and the links are kept.
 *
 * @param path The file to replace or create.
 * @param bytes The complete new contents.
 * @throws WriteRefusedException when [path] names a directory, a file that may not be written to, or a loop of
 *   symbolic links, which it leaves as they were.
 * @throws IncompleteWriteException when a write in place fails part way.
 * @throws IOException when the bytes cannot be written otherwise, the file at [path] then left as it was.
 */
fun replaceFileContents(path: Path, bytes: ByteArray): Unit = replaceFileContents(path, bytes, null, ::moveOver)

/**
 * Replace the contents of the file at [path] with [bytes] as [replaceFileContents] does, but only while the file
 * still holds [expectedContents], what the caller read from it before it made [bytes] from them, so that a save
 * another program made in the meantime is not overwritten. It has a name of its own rather than being an overload
 * of [replaceFileContents], so that a reference to that function, as a spec that mocks it takes, stays unambiguous.
 *
 * The file is read and compared at the last step before the one that replaces it: after the new file beside it has
 * been written and forced to disk, just before it is moved over the file, and, for a file written in place, just
 * before it is opened and cut. The check and that step are still two steps, so a save that lands between them is
 * lost, and on Linux and macOS so is a write that another program, holding the file open since before the move,
 * makes after it. A file that is gone is not created again, and neither are the directories it was in.
 *
 * @param path The file to replace.
 * @param bytes The complete new contents.
 * @param expectedContents What the file has to hold for it to be replaced.
 * @throws ContentsChangedException when the file holds anything else, is gone, or cannot be read, which it leaves as
 *   it is.
 * @throws WriteRefusedException when [path] names a directory, a file that may not be written to, or a loop of
 *   symbolic links, which it leaves as they were.
 * @throws IncompleteWriteException when a write in place fails part way.
 * @throws IOException when the bytes cannot be written otherwise, the file at [path] then left as it was.
 */
fun replaceFileContentsIfUnchanged(path: Path, bytes: ByteArray, expectedContents: ByteArray): Unit =
	replaceFileContents(path, bytes, expectedContents, ::moveOver)

/**
 * Replace the contents of the file at [path] with [bytes] as the public [replaceFileContents] and
 * [replaceFileContentsIfUnchanged] do, moving the new file into place through [moveIntoPlace], which lets the specs
 * make that step fail.
 *
 * @param path The file to replace or create.
 * @param bytes The complete new contents.
 * @param expectedContents What the file has to hold for it to be replaced, or `null` to replace it whatever it holds.
 * @param moveIntoPlace Moves the new file over the file it replaces, or into the place of one that does not exist
 *   yet, as [moveOver] does.
 * @throws ContentsChangedException when [expectedContents] are given and the file holds anything else, is gone, or
 *   cannot be read, which it leaves as it is.
 * @throws WriteRefusedException when [path] names a directory, a file that may not be written to, or a loop of
 *   symbolic links, which it leaves as they were.
 * @throws IncompleteWriteException when a write in place fails part way.
 * @throws IOException when the bytes cannot be written otherwise, the file at [path] then left as it was.
 */
internal fun replaceFileContents(
	path: Path,
	bytes: ByteArray,
	expectedContents: ByteArray? = null,
	moveIntoPlace: (replacement: Path, target: Path) -> Unit,
) {
	val attributes = try {
		path.readAttributes<BasicFileAttributes>()
	} catch (_: NoSuchFileException) {
		null
	} catch (_: FileSystemException) {
		val channel = path.openInPlaceOrNull(expectedContents)
		if (channel != null) return writeInPlace(channel, path, bytes, sync = false)
		null
	}
	when {
		attributes == null -> path.checkHolds(expectedContents)
		attributes.isDirectory -> throw WriteRefusedException(path, WriteRefusedException.Refusal.DIRECTORY)
		attributes.isWrittenInPlace { windowsReparseTag(followLinks(path.toAbsolutePath())) } ->
			return writeInPlace(openInPlace(path, expectedContents), path, bytes, sync = false)
		!path.isWritable() -> throw WriteRefusedException(path, WriteRefusedException.Refusal.READ_ONLY)
	}
	val target = followLinks(path.toAbsolutePath())
	if (attributes != null && target.hasOtherNames()) {
		return writeInPlace(openInPlace(target, expectedContents), target, bytes, sync = true)
	}
	target.createParentDirectories()
	val replacement = target.createReplacement(replacing = attributes != null)
		?: return writeInPlace(openInPlace(target, expectedContents), target, bytes, sync = true)
	try {
		FileChannel.open(replacement, StandardOpenOption.WRITE).use { it.writeFully(bytes, sync = true) }
		target.checkHolds(expectedContents)
		moveIntoPlace(replacement, target)
	} finally {
		replacement.deleteIfExists()
	}
}

/**
 * Make sure the file at this path holds [expected], where the caller of [replaceFileContents] gave contents it
 * expects the file to hold, just before the step that replaces it.
 *
 * @throws ContentsChangedException when it holds anything else, is gone, or cannot be read.
 */
private fun Path.checkHolds(expected: ByteArray?) {
	if (expected != null && !holds(expected)) throw ContentsChangedException(this)
}

/**
 * Whether the file at this path can be read and holds exactly [bytes]. A file of another size is not read at all, so
 * one another program made too large to read is reported as changed rather than failing the write.
 */
private fun Path.holds(bytes: ByteArray): Boolean = try {
	fileSize() == bytes.size.toLong() && readBytes().contentEquals(bytes)
} catch (_: IOException) {
	false
}

/**
 * The file a write to [path] replaces: [path] itself, or the file its chain of symbolic links ends at, which may
 * not exist yet.
 *
 * @throws WriteRefusedException when the chain is longer than [MAX_SYMBOLIC_LINKS], as a loop of links makes it.
 */
internal fun followLinks(path: Path): Path {
	var target = path
	var links = 0
	while (target.isSymbolicLink()) {
		if (++links > MAX_SYMBOLIC_LINKS) {
			throw WriteRefusedException(path, WriteRefusedException.Refusal.LINK_LOOP)
		}
		target = target.resolveSibling(target.readSymbolicLink())
	}
	return target
}

/**
 * Whether the file at this path has names besides this one, hard links that would go on naming the old file if a
 * new one took its place. Linux and macOS tell through the `unix:nlink` attribute, and Windows through
 * [windowsLinkCount]; a file whose names neither tells of counts as having one.
 */
private fun Path.hasOtherNames(): Boolean {
	val names = try {
		getAttribute("unix:nlink") as Int
	} catch (_: UnsupportedOperationException) {
		windowsLinkCount(this) ?: 1
	}
	return names > 1
}

/**
 * Make, beside the file at this path, the empty file that is to take its place ([newReplacement]), with the
 * attributes of the file there, if there is one ([takeAttributesOf]).
 *
 * @param replacing Whether there is a file at this path for the new one to replace.
 * @return The new file, or `null` when the file at this path is to be written in place instead: when no new file
 *   can be made in its directory, or the new one cannot have its attributes.
 * @throws IOException when the new file cannot be made, and there is no file to write in place instead.
 */
private fun Path.createReplacement(replacing: Boolean): Path? {
	val replacement = newReplacement(replacing) ?: return null
	var standsIn = false
	try {
		standsIn = !replacing || replacement.takeAttributesOf(this)
	} finally {
		if (!standsIn) replacement.deleteIfExists()
	}
	return replacement.takeIf { standsIn }
}

/**
 * Make, beside the file at this path, an empty file under a short name of its own, `.omnisign-<hex>.tmp`, for
 * [createReplacement]. Where it is to replace a file on a file system with POSIX permissions, it starts readable and
 * writable by its owner alone ([OWNER_ONLY]), so that no one else can open it before it has the permissions of the
 * file it replaces, and so read what is written to it later; a file new at this path gets the permissions the system
 * gives a new file.
 *
 * @param replacing Whether there is a file at this path for the new one to replace.
 * @return The new file, or `null` when the directory refuses new files and there is a file at this path to write in
 *   place instead.
 * @throws IOException when the new file cannot be made otherwise.
 */
internal fun Path.newReplacement(replacing: Boolean): Path? {
	val replacement = resolveSibling(".omnisign-${Random.nextLong().toULong().toString(16)}.tmp")
	val initial: Array<FileAttribute<*>> =
		if (replacing && "posix" in fileSystem.supportedFileAttributeViews()) arrayOf(OWNER_ONLY) else emptyArray()
	return try {
		replacement.createFile(*initial)
	} catch (e: AccessDeniedException) {
		if (replacing) null else throw e
	}
}

/**
 * Give this new file the attributes of [original] that a new file does not have: the owner, group and POSIX
 * permissions of [original] where its file system has POSIX permissions, and otherwise, where it has DOS flags, as
 * the file systems of Windows do, the hidden and system flags of [original] ([takeDosAttributesOf]), once this file
 * has the owner and access control list of [original] where the file system keeps those ([hasAclOf]). Where the file
 * system has alternate data streams, this file takes the one that says where [original] came from as well
 * ([takeZoneIdentifierOf]). A file system with none of them has nothing to keep.
 *
 * @return Whether this file now stands in for [original] unchanged, which it does not where the account may not give
 *   it the owner or group of [original], where it lacks the access control list of [original], where it is not
 *   compressed or encrypted as [original] is, or where the attributes of either file cannot be read.
 */
private fun Path.takeAttributesOf(original: Path): Boolean = try {
	val store = original.fileStore()
	when {
		store.supportsFileAttributeView(PosixFileAttributeView::class.java) -> {
			val wanted = original.fileAttributesView<PosixFileAttributeView>().readAttributes()
			val view = fileAttributesView<PosixFileAttributeView>()
			view.owner = wanted.owner()
			view.setGroup(wanted.group())
			view.setPermissions(wanted.permissions())
			true
		}
		store.supportsFileAttributeView(AclFileAttributeView::class.java) && !hasAclOf(original) -> false
		store.supportsFileAttributeView(DosFileAttributeView::class.java) -> {
			takeZoneIdentifierOf(original)
			takeDosAttributesOf(original)
		}
		else -> true
	}
} catch (_: IOException) {
	false
} catch (_: UnsupportedOperationException) {
	false
}

/**
 * Give this new file the [ZONE_IDENTIFIER] of [original], where it has one and the file system has alternate data
 * streams, so that a document from the internet stays marked as such. Java reads and writes it as a user-defined
 * attribute of the file, since a [Path] takes no name with a colon in it.
 *
 * Every other alternate data stream of [original] is left out, as what it says about the old contents need not hold
 * for the new ones. A mark that cannot be read or written, or is longer than [ZONE_IDENTIFIER_LIMIT], is left out too:
 * it is no reason to write the file in place, or not at all.
 */
internal fun Path.takeZoneIdentifierOf(original: Path) {
	val mark = ByteBuffer.allocate(ZONE_IDENTIFIER_LIMIT)
	try {
		if (!original.fileStore().supportsFileAttributeView(UserDefinedFileAttributeView::class.java)) return
		original.fileAttributesView<UserDefinedFileAttributeView>().read(ZONE_IDENTIFIER, mark)
		fileAttributesView<UserDefinedFileAttributeView>().write(ZONE_IDENTIFIER, mark.flip())
	} catch (_: IOException) {
		return
	}
}

/**
 * Whether this new file has the owner and access control list of [original], as a new file in the same directory
 * usually does, so that the same accounts may do the same with it.
 *
 * @throws IOException when the owner or list of either file cannot be read.
 */
private fun Path.hasAclOf(original: Path): Boolean {
	val wanted = original.fileAttributesView<AclFileAttributeView>()
	val view = fileAttributesView<AclFileAttributeView>()
	return view.owner == wanted.owner && view.acl == wanted.acl
}

/**
 * Give this new file the hidden and system flags of [original], where it is compressed and encrypted as [original]
 * is. Windows lets a single file be compressed, or encrypted with EFS, while a new file beside it is so only where its
 * directory is, and the document in an encrypted file must not move to one that is not, readable to anyone who may
 * read the disk, so such a file is written in place instead, which keeps it so.
 *
 * @return Whether this file now stands in for [original] unchanged.
 * @throws IOException when the attributes of either file cannot be read, or the flags cannot be set.
 */
private fun Path.takeDosAttributesOf(original: Path): Boolean {
	if (!sameCompressionAndEncryption(windowsAttributes(), original.windowsAttributes())) return false
	val flags = original.readAttributes<DosFileAttributes>()
	val dos = fileAttributesView<DosFileAttributeView>()
	dos.setHidden(flags.isHidden)
	dos.setSystem(flags.isSystem)
	return true
}

/**
 * Whether two files are compressed alike and encrypted alike, by the bits of their `dos:attributes`, [first] and
 * [second], whatever else the bits say.
 */
internal fun sameCompressionAndEncryption(first: Int, second: Int): Boolean =
	((first xor second) and (FILE_ATTRIBUTE_COMPRESSED or FILE_ATTRIBUTE_ENCRYPTED)) == 0

/** The attributes Windows keeps for the file at this path, as the bits of its `dos:attributes`. */
private fun Path.windowsAttributes(): Int = getAttribute("dos:attributes") as Int

/**
 * Whether the file these attributes describe, which is not a directory, is written in place because no new file is to
 * take its place: a device, a pipe, a socket, or a special file or a link that Windows keeps as a reparse point, all
 * of which Java counts as neither a regular file nor a directory. Java counts so too a file that Windows keeps as a
 * reparse point holding a file's data ([holdsFileData]), a placeholder of OneDrive or other cloud storage or a file
 * that deduplication or a storage manager moved, which holds a document as a regular file does and is replaced as one.
 *
 * @param reparseTag Reads the tag of the reparse point the file is on Windows ([windowsReparseTag]), `null` for a
 *   file that is none and off Windows; it is called only for a file that is not a regular one.
 */
internal fun BasicFileAttributes.isWrittenInPlace(reparseTag: () -> Int?): Boolean {
	if (isRegularFile) return false
	val tag = reparseTag() ?: return true
	return !holdsFileData(tag)
}

/**
 * Move [replacement] over [target], atomically where the file system supports that, and in one move that replaces
 * [target] otherwise.
 */
internal fun moveOver(replacement: Path, target: Path) {
	try {
		replacement.moveTo(target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
	} catch (_: AtomicMoveNotSupportedException) {
		replacement.moveTo(target, StandardCopyOption.REPLACE_EXISTING)
	}
}

/**
 * Open the file at [path] to write it in place, cutting away what it holds where it is a regular file, once it is
 * found to hold [expectedContents], where they are given ([checkHolds]).
 *
 * @throws ContentsChangedException when the file does not hold [expectedContents].
 * @throws IOException when it cannot be opened, the file then left as it was.
 */
private fun openInPlace(path: Path, expectedContents: ByteArray?): FileChannel {
	path.checkHolds(expectedContents)
	return FileChannel.open(
		path,
		StandardOpenOption.WRITE,
		StandardOpenOption.CREATE,
		StandardOpenOption.TRUNCATE_EXISTING,
	)
}

/**
 * Open the file at this path to write it in place ([openInPlace]) once it is found to hold [expectedContents], where
 * they are given, or return `null` where it cannot be opened.
 *
 * @throws ContentsChangedException when the file does not hold [expectedContents].
 */
private fun Path.openInPlaceOrNull(expectedContents: ByteArray?): FileChannel? {
	checkHolds(expectedContents)
	return try {
		openInPlace(this, null)
	} catch (_: IOException) {
		null
	}
}

/**
 * Write [bytes] into the file at [path] in place, creating it where it does not exist, and force them to disk, for a
 * caller that found no new file could take its place.
 *
 * @throws IncompleteWriteException when the write fails, which may leave the file incomplete.
 * @throws IOException when the file cannot be opened, which is then left as it was.
 */
internal fun writeInPlace(path: Path, bytes: ByteArray): Unit =
	writeInPlace(openInPlace(path, null), path, bytes, sync = true)

/**
 * Write [bytes] through [channel], which [openInPlace] opened on the file at [path], and close it.
 *
 * @param sync Whether to force the bytes to disk, as for a regular file; a device or pipe has no disk to force them
 *   to.
 * @throws IncompleteWriteException when the write fails, which may leave the file incomplete.
 */
private fun writeInPlace(channel: FileChannel, path: Path, bytes: ByteArray, sync: Boolean) {
	try {
		channel.use { it.writeFully(bytes, sync) }
	} catch (e: IOException) {
		throw IncompleteWriteException(path, e)
	}
}

/** Write all of [bytes] through this channel, and force them to disk when [sync] is set. */
internal fun FileChannel.writeFully(bytes: ByteArray, sync: Boolean) {
	val buffer = ByteBuffer.wrap(bytes)
	while (buffer.hasRemaining()) {
		write(buffer)
	}
	if (sync) force(true)
}

