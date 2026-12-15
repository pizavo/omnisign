package cz.pizavo.omnisign.ui.platform

import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * How many bytes of logs, as they lie on disk, a support archive holds at most: 20 MiB, which keeps the archive under
 * the 25 MB GitHub takes as a file attached to an issue.
 */
internal const val SUPPORT_ARCHIVE_BUDGET: Long = 20L * 1024 * 1024

/**
 * A zip of the logs in [dir] and a `diagnostics.txt` that opens with [header]. The archive holds the newest logs
 * whose sizes on disk fit in [budget] bytes together, newest first. The first log that does not fit is cut to its
 * last lines that do when it is a plain log, as the current `omnisign.log` is, and left out when it is one Logback
 * rolled and compressed; every older log is left out. `diagnostics.txt` says which logs the archive holds, which one
 * it cut, and which it left out.
 *
 * @param dir The folder of the logs: `omnisign.log` and the `.log.gz` files Logback rolled it into.
 * @param header The diagnostics `diagnostics.txt` opens with, each line ended.
 * @param budget How many bytes of logs the archive holds at most.
 * @return The bytes of the archive.
 */
internal fun supportLogArchive(dir: Path, header: String, budget: Long = SUPPORT_ARCHIVE_BUDGET): ByteArray {
	val logs = dir.listDirectoryEntries()
		.filter { it.isRegularFile() && (it.name.endsWith(".log") || it.name.endsWith(".log.gz")) }
		.map { it to it.fileSize() }
		.sortedWith(
			compareByDescending<Pair<Path, Long>> { it.first.getLastModifiedTime() }.thenByDescending { it.first.name },
		)
	var left = budget
	val whole = mutableListOf<Pair<Path, Long>>()
	var cut: Path? = null
	val leftOut = mutableListOf<Path>()
	for ((log, size) in logs) {
		when {
			cut != null || leftOut.isNotEmpty() -> leftOut.add(log)
			size <= left -> {
				whole += log to size
				left -= size
			}
			log.name.endsWith(".log") && left > 0 -> cut = log
			else -> leftOut.add(log)
		}
	}
	val buffer = ByteArrayOutputStream()
	ZipOutputStream(buffer).use { zip ->
		/**
		 * Add an entry named [name] holding [bytes] to the archive.
		 */
		fun entry(name: String, bytes: ByteArray) {
			zip.putNextEntry(ZipEntry(name))
			zip.write(bytes)
			zip.closeEntry()
		}

		val diagnostics = buildString {
			append(header)
			val held = whole.joinToString { it.first.name }.ifEmpty { "none" }
			appendLine("Logs, newest first, at most $budget bytes of them: $held")
			cut?.let { appendLine("Cut to its last lines: " + it.name) }
			if (leftOut.isNotEmpty()) appendLine("Left out, being older: " + leftOut.joinToString { it.name })
		}
		entry("diagnostics.txt", diagnostics.encodeToByteArray())
		for ((log, size) in whole) entry(log.name, log.inputStream().use { it.readNBytes(size.toInt()) })
		cut?.let { entry(it.name, lastLinesOf(it, left)) }
	}
	return buffer.toByteArray()
}

/**
 * The last lines of the log at [path] that fit in [bytes] bytes: its last [bytes] bytes from the first line that
 * starts among them, or all of them when no line does. A line starts among them where the byte before it ends a
 * line, so the byte just before them is read too: when it ends a line, the first of them starts one.
 *
 * @param path The log, larger than [bytes].
 * @param bytes How many bytes of its end to keep at most.
 * @return The lines kept.
 */
private fun lastLinesOf(path: Path, bytes: Long): ByteArray {
	val withByteBefore = path.inputStream().use { input ->
		input.skipNBytes((path.fileSize() - bytes - 1).coerceAtLeast(0))
		input.readNBytes(bytes.toInt() + 1)
	}
	val lineEnd = (0 until withByteBefore.size - 1).firstOrNull { withByteBefore[it] == '\n'.code.toByte() }
	return withByteBefore.copyOfRange((lineEnd ?: 0) + 1, withByteBefore.size)
}
