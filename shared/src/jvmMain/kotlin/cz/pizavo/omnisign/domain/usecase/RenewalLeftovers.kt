package cz.pizavo.omnisign.domain.usecase

import cz.pizavo.omnisign.data.file.newReplacement
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.io.path.deleteIfExists
import kotlin.io.path.getAttribute
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readAttributes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * How old a temporary file has to be before it is taken for one that a killed run left. A renewal works with one for
 * minutes, so this leaves room for a computer that was put to sleep on the way.
 */
private val LEFTOVER_AGE: Duration = 7.days

/**
 * The names of a renewal's copy, probe and verify file, with the name of the document and the random number, below
 * 2^64, that Java puts into the name of a temporary file. One in ten thousand of those numbers has fewer than 16
 * digits, so a name with such a number is rather somebody else's.
 */
private val BESIDE_DOCUMENT = Regex("""\.(.+)\.(?:backup|probe|verify)\.([1-9]\d{15,19})\.tmp""")

/** The names [newReplacement] makes, with a random number that hardly ever has fewer than 12 of its 16 digits. */
private val REPLACEMENT = Regex("""\.omnisign-[1-9a-f][0-9a-f]{11,15}\.tmp""")

/**
 * Delete the temporary files that renewals killed on the way left in [directory], each of which can be as large as a
 * document.
 *
 * A renewal deletes its temporary files itself, so only one that was killed, or whose computer went down, leaves any.
 * Nothing in them is of use: the document stays as it was until the last step, which moves a finished file over it.
 *
 * No other file may ever be deleted here, one of a renewal that is still running on another computer as little as one
 * of the user's. So a file goes only when everything says what it is. It has exactly the name a renewal gives, for one
 * of the [documents] where the name holds one, and is no document of the job itself. It is a plain file, not a link, a
 * folder or a placeholder of cloud storage. And every time the file system keeps of it, when it was made, last written
 * and last changed in any way, is longer than [LEFTOVER_AGE] ago. Whatever cannot be read or told leaves the file where
 * it is.
 *
 * The files the desktop app and the CLI write their results through have the names of [newReplacement] as well, so
 * those of a killed app that lie beside the documents go too.
 *
 * @param directory The directory of some documents a job covers.
 * @param documents The names of these documents.
 * @param entries What [directory] holds.
 * @param timeIn The time by the clock that gives the files in a directory their times, or `null` when nothing tells it.
 */
internal fun deleteRenewalLeftovers(
	directory: File,
	documents: Set<String>,
	entries: List<File>,
	timeIn: (Path) -> Instant? = ::fileSystemTime,
) {
	val candidates = entries.filter { isNamedAsLeftover(it.name, documents) }.map { it.toPath() }
	if (candidates.isEmpty()) return
	val now = timeIn(directory.toPath()) ?: return
	candidates.filter { candidate -> ageOf(candidate, now)?.let { it > LEFTOVER_AGE } == true }.forEach { leftover ->
		try {
			if (leftover.deleteIfExists()) logger.info { "Deleted $leftover, which a killed renewal had left" }
		} catch (e: IOException) {
			logger.warn(e) { "Could not delete $leftover, which a killed renewal had left" }
		}
	}
}

/** Whether a renewal gives [name] to a temporary file, and none of the [documents] of the job has that name. */
private fun isNamedAsLeftover(name: String, documents: Set<String>): Boolean = name !in documents &&
	(REPLACEMENT.matches(name) || BESIDE_DOCUMENT.matchEntire(name)?.destructured?.let { (document, number) ->
		document in documents && number.toULongOrNull() != null
	} == true)

/**
 * The time by the clock that gives the files in [directory] their times, which on a network drive is the server's and
 * may differ from this computer's, or `null` when no file can be made there to tell it.
 */
private fun fileSystemTime(directory: Path): Instant? = try {
	directory.resolve("clock").newReplacement(replacing = false)?.let { made ->
		try {
			Instant.fromEpochMilliseconds(made.getLastModifiedTime().toMillis())
		} finally {
			made.deleteIfExists()
		}
	}
} catch (e: IOException) {
	logger.debug(e) { "Could not tell how old the temporary files in $directory are" }
	null
}

/**
 * How long before [now] the plain file [candidate] was made, last written or last changed ([changeTimeOf]), whichever
 * is the latest, or `null` when it is no plain file or its attributes cannot be read.
 */
private fun ageOf(candidate: Path, now: Instant): Duration? = try {
	candidate.readAttributes<BasicFileAttributes>(LinkOption.NOFOLLOW_LINKS).takeIf { it.isRegularFile }
		?.let { listOfNotNull(it.creationTime(), it.lastModifiedTime(), changeTimeOf(candidate)).max() }
		?.let { now - Instant.fromEpochMilliseconds(it.toMillis()) }
} catch (_: IOException) {
	null
}

/**
 * When [file] or anything the file system says of it last changed, or `null` on Windows, where Java cannot tell.
 *
 * It is the one time that no program can set. macOS moves the time a file was made back along with the time it was last
 * written, and a file system that keeps no time of making shows that of writing for it. A file put here a moment ago
 * with the times of its original, as by a backup program, would so look as old as that original.
 */
private fun changeTimeOf(file: Path): FileTime? =
	if ("unix" in file.fileSystem.supportedFileAttributeViews()) {
		file.getAttribute("unix:ctime", LinkOption.NOFOLLOW_LINKS) as FileTime
	} else {
		null
	}
