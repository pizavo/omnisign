package cz.pizavo.omnisign.data.file

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteIfExists

/** The tag of a placeholder that OneDrive keeps, `IO_REPARSE_TAG_CLOUD_6`. */
internal val CLOUD_PLACEHOLDER_TAG: Int = 0x9000601A.toInt()

/** The tag of an alias that starts an app, `IO_REPARSE_TAG_APPEXECLINK`. */
internal val APP_ALIAS_TAG: Int = 0x8000001B.toInt()

/** The class that holds [windowsReparseTag]. */
private const val REPARSE_TAG_FILE: String = "cz.pizavo.omnisign.data.file.WindowsReparseTagKt"

/**
 * Run [block] on a file called [name], in a folder of its own, that stands for a placeholder of cloud storage without
 * one ever being made: the file of a Unix domain socket, which Java counts as no regular file on any system, just as
 * it counts a placeholder on Windows, while the lookup of its reparse tag answers that it is a placeholder's
 * ([withReparseTag]). Its contents cannot be read, as those of a placeholder whose download fails cannot. Java on
 * Windows cannot read the attributes of such a file through a symbolic link to it, as it can those of a placeholder, so
 * specs on links to one run elsewhere.
 */
internal inline fun <T> withPlaceholder(name: String, block: (Path) -> T): T =
	withSocketFile(name) { file -> withReparseTag(file, CLOUD_PLACEHOLDER_TAG) { block(file) } }

/** Run [block] on the file of a Unix domain socket called [name], in a folder of its own. */
internal inline fun <T> withSocketFile(name: String, block: (Path) -> T): T {
	val dir = createTempDirectory("os").toRealPath()
	val file = dir.resolve(name)
	try {
		return ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
			server.bind(UnixDomainSocketAddress.of(file))
			block(file)
		}
	} finally {
		file.deleteIfExists()
		dir.deleteIfExists()
	}
}

/** Run [block] while the lookup of a reparse tag answers [tag] for [file] alone, and that any other file has none. */
internal inline fun <T> withReparseTag(file: Path, tag: Int, block: () -> T): T {
	fakeReparseTag(file, tag)
	try {
		return block()
	} finally {
		restoreReparseTags()
	}
}

/**
 * Have [windowsReparseTag] answer [tag] for [file], by whatever folder it is reached, and `null` for any other path, a
 * symbolic link to [file] included, until [restoreReparseTags].
 */
internal fun fakeReparseTag(file: Path, tag: Int) {
	val entry = file.directoryEntry()
	mockkStatic(REPARSE_TAG_FILE)
	every { windowsReparseTag(any()) } answers { tag.takeIf { firstArg<Path>().directoryEntry() == entry } }
}

/** This path with the links on the way to its last name followed, but not one that this name is. */
private fun Path.directoryEntry(): Path = toAbsolutePath().let { it.parent.toRealPath().resolve(it.fileName) }

/** Have [windowsReparseTag] ask Windows again. */
internal fun restoreReparseTags(): Unit = unmockkStatic(REPARSE_TAG_FILE)
