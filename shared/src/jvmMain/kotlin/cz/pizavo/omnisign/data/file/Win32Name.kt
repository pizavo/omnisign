package cz.pizavo.omnisign.data.file

import java.nio.file.Path

/**
 * The name the Windows functions take for [path]: its absolute form, after `\\?\` where it starts with a drive
 * letter, so that it names the file even when it is longer than `MAX_PATH`.
 */
internal fun win32Name(path: Path): String {
	val absolute = path.toAbsolutePath().normalize().toString()
	return if (absolute.getOrNull(1) == ':') """\\?\$absolute""" else absolute
}
