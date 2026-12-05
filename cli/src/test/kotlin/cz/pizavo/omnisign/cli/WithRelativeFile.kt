package cz.pizavo.omnisign.cli

import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

/**
 * Create a file named [name] in a new folder under the working directory's `build` folder, run
 * [block] with the path a user would type for it, relative and through a `..` segment, and with the
 * absolute, normalized path the configuration should store for it, then delete the folder.
 */
inline fun <T> withRelativeFile(name: String, block: (typed: String, stored: String) -> T): T {
	val folder = createTempDirectory(Path("build").createDirectories(), "relative-path-")
	try {
		val file = folder.resolve(name).apply { writeText("placeholder") }
		val typed = folder.resolve("..").resolve(folder.fileName).resolve(name)
		check(!typed.isAbsolute) { "The typed path $typed should be relative" }
		return block(typed.toString(), file.toAbsolutePath().normalize().toString())
	} finally {
		folder.toFile().deleteRecursively()
	}
}
