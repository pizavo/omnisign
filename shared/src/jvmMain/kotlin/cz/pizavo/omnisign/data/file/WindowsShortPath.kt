package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.util.kernel32Function
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** The most characters a path can have in Windows, its final null character included. */
private const val LONGEST_PATH: Int = 32_768

/** What [win32Name] puts before a path that starts with a drive letter, and `GetShortPathNameW` keeps. */
private const val LONG_PATH_PREFIX = """\\?\"""

/**
 * `DWORD GetShortPathNameW(LPCWSTR lpszLongPath, LPWSTR lpszShortPath, DWORD cchBuffer)` from `kernel32.dll`.
 */
private val getShortPathName by lazy {
	kernel32Function(
		"GetShortPathNameW",
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
	)
}

/**
 * The path of the file at [path] in which Windows writes each folder, and the file, by its short name, such as
 * `JI10BB~1` for `Jiří`, as `GetShortPathNameW` tells it. A volume need not keep short names, and one that does need
 * not have made one for every file, so a folder or file without one stands in it under its own name.
 *
 * @return The path, or `null` off Windows and where Windows cannot tell, as of a file that does not exist.
 */
internal fun windowsShortPath(path: Path): String? {
	if (!System.getProperty("os.name").startsWith("Windows")) return null
	return Arena.ofConfined().use { arena ->
		val shortPath = arena.allocate(ValueLayout.JAVA_CHAR, LONGEST_PATH.toLong())
		val length = getShortPathName.invokeExact(
			arena.allocateFrom(win32Name(path), StandardCharsets.UTF_16LE),
			shortPath,
			LONGEST_PATH,
		) as Int
		if (length !in 1..<LONGEST_PATH) return null
		shortPath.getString(0, StandardCharsets.UTF_16LE).removePrefix(LONG_PATH_PREFIX)
	}
}
