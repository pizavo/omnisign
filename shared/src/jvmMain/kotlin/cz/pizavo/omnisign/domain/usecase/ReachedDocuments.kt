package cz.pizavo.omnisign.domain.usecase

import java.io.File
import java.io.IOException
import java.nio.file.attribute.BasicFileAttributes

/**
 * The documents that the globs of a renewal job reach, each of them once.
 *
 * A job can reach a document by several paths: through a symbolic link or a junction as well as without it, through
 * two such links, or through two globs. Checked and renewed once for each path, it would cost a backup and a
 * timestamp for each, and be counted as often. Linux and macOS give every file a key that tells. Windows gives none,
 * so there the real paths are compared, which means opening the files. Only those that look like a document reached
 * before are resolved, by their size and times, which the search has read already: an archive may hold many thousands
 * of documents on a network drive. Those look the same on every path to a document, so two that differ are two files.
 * Where no real path can be had, a document stays listed under each of its paths, as leaving one out by mistake would
 * cost it its protection.
 *
 * Of the paths to a document, the one that leads there without a link is kept, whichever was found first, as the one
 * its user knows and the reports should name.
 *
 * @param realPathOf Resolves the links in the path of a file. On Windows, [File.getCanonicalFile] also names a file on
 *   a connected network drive by the address of its share, which `Path.toRealPath` does only for one behind a link.
 */
internal class ReachedDocuments(private val realPathOf: (File) -> File = File::getCanonicalFile) {

	/** The documents to renew by their absolute paths, in the order in which they were found. */
	private val kept = LinkedHashMap<String, File>()

	/** The absolute paths found so far, also those of the documents that are not [kept] under them. */
	private val found = HashSet<String>()

	/** What tells a document apart, its key or its real path, with the absolute path it is [kept] under. */
	private val pathByIdentity = HashMap<Any, String>()

	/** The first document of each look, or `null` once another one has the same and both were resolved. */
	private val firstOfLook = HashMap<Any, File?>()

	/** The documents to renew, in the order in which they were found. */
	val files: List<File> get() = kept.values.toList()

	/**
	 * Take the document at [file], unless it is one that was reached before.
	 *
	 * @param file The document, by an absolute path.
	 * @param attributes What the file system says of it, read through any links, or `null` when that could not be read.
	 */
	fun add(file: File, attributes: BasicFileAttributes?) {
		val path = pathOf(file)
		if (!found.add(path)) return
		val identity = when {
			attributes == null -> path
			attributes.fileKey() != null -> attributes.fileKey()
			else -> {
				val look = Triple(attributes.size(), attributes.lastModifiedTime(), attributes.creationTime())
				if (look !in firstOfLook) {
					firstOfLook[look] = file
					kept[path] = file
					return
				}
				firstOfLook.put(look, null)?.let { first -> pathByIdentity[resolve(first).path] = pathOf(first) }
				resolve(file).path
			}
		}
		val known = pathByIdentity[identity]?.let(kept::getValue)
		if (known != null) {
			if (detourOf(file) >= detourOf(known)) return
			kept.remove(pathOf(known))
		}
		kept[path] = file
		pathByIdentity[identity] = path
	}

	/** The absolute path of [file] without redundant names. */
	private fun pathOf(file: File): String = file.toPath().toAbsolutePath().normalize().toString()

	/** The real path of [file], or its own when that cannot be had. */
	private fun resolve(file: File): File = try {
		realPathOf(file)
	} catch (_: IOException) {
		File(pathOf(file))
	}

	/**
	 * How many names at the front of the path of [file] the real path does not end with: none where no link is on the
	 * way, nor where only the way to the whole archive leads through one, as `/var` does on macOS.
	 */
	private fun detourOf(file: File): Int {
		val names = File(pathOf(file)).toPath().toList()
		val realNames = resolve(file).toPath().toList()
		val shared = names.asReversed().zip(realNames.asReversed()).takeWhile { (name, real) -> name == real }
		return names.size - shared.size
	}
}
