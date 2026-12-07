package cz.pizavo.omnisign.cli

import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isSameFileAs

/**
 * The name of the option, among [inputs], whose file [output] names, so that a command writing its result to
 * [output] would overwrite that input; `null` when [output] names none of them, or is `null` itself.
 *
 * [output] names an input when both lead to the same file, however each is written: as the same path or another
 * spelling of it, such as one through `.` or `..` or, where the file system ignores case, one in other letters;
 * through a symbolic link; or as another hard link to it. Where the file system cannot tell, as for an output that
 * does not exist yet, the two paths are compared as written, once made absolute and normalized, which still finds an
 * output that would reach an input through a directory the command is to create.
 *
 * @param output The path the command is to write its result to, or `null` when it writes none.
 * @param inputs The files the command reads, each under the name of the option that gives it, and `null` for an
 *   option not given.
 * @param sameFile Tells whether two paths lead to the same file, as [isSameFileAs] does, throwing an [IOException]
 *   when it cannot tell.
 */
internal fun overwrittenInput(
	output: Path?,
	inputs: Map<String, Path?>,
	sameFile: (Path, Path) -> Boolean = Path::isSameFileAs,
): String? {
	if (output == null) return null
	return inputs.entries.firstOrNull { (_, input) -> input != null && output.leadsTo(input, sameFile) }?.key
}

/**
 * Whether this path and [other] lead to the same file, as [sameFile] tells, or, when it cannot tell, whether the two
 * are the same path once made absolute and normalized.
 */
private fun Path.leadsTo(other: Path, sameFile: (Path, Path) -> Boolean): Boolean = try {
	sameFile(this, other)
} catch (_: IOException) {
	toAbsolutePath().normalize() == other.toAbsolutePath().normalize()
}
