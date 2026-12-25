package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.windowsShortPath
import cz.pizavo.omnisign.data.util.windowsAnsiCodePage
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the name by which the JDK can load a PKCS#11 library.
 *
 * On Windows, SunPKCS#11 hands the path of the library to the system as UTF-8, to a function that reads it in the
 * code page of the process (`LoadLibraryA`). Where that code page is not UTF-8, which it is only where the user has
 * turned that on, every character outside ASCII becomes other ones, so that a library under `C:\Users\Jiří` is not
 * found, though discovery, which hands paths over in Unicode, has found it. Where it is UTF-8, only a character that
 * Java writes as a surrogate pair, such as an emoji, is not read back, as the JDK writes each half on its own. The
 * short name that Windows may keep for such a folder, `JI10BB~1`, has none of these characters and names the same
 * file.
 *
 * The name is meant for the configuration of SunPKCS#11 alone. Everything that shows a library or keeps something
 * by its path, such as the token list, the crash blacklist and the probe cache, uses the path as it was found.
 *
 * @property onWindows Whether the process runs on Windows. Elsewhere every library is loaded by its path.
 * @property ansiCodePage Reads the code page of the process, on Windows only.
 * @property shortPath Reads the short path of an existing file, or `null` when Windows cannot tell it.
 */
class SunPkcs11LibraryNames(
	private val onWindows: Boolean = System.getProperty("os.name").startsWith("Windows"),
	private val ansiCodePage: () -> Int = ::windowsAnsiCodePage,
	private val shortPath: (File) -> String? = { file ->
		runCatching { file.toPath() }.getOrNull()?.let(::windowsShortPath)
	},
) {

	/** The libraries that have no name the JDK can load, which the log has named already. */
	private val reportedPaths = ConcurrentHashMap.newKeySet<String>()

	/**
	 * The name by which the JDK can load the library at [path]: [path] itself, wherever the JDK can hand it over, and
	 * otherwise the short path of the file.
	 *
	 * @return The name, which is [path] for a file that does not exist, or `null` when the JDK can load the library
	 *   by neither. The log then says so, once for each library.
	 */
	fun loadableName(path: String): String? {
		if (!onWindows || isReadBack(path)) return path
		val file = File(path)
		if (!file.exists()) return path
		val name = shortPath(file)?.takeIf(::isReadBack)
		if (name == null && reportedPaths.add(path)) {
			logger.warn {
				"The PKCS#11 library '$path' cannot be used: its path has characters outside ASCII, which Java cannot " +
					"hand to Windows here, and Windows keeps no short name for it. Move the library to another folder."
			}
		}
		return name
	}

	/**
	 * The [loadableName] of the library at [path], for the moment the JDK is told to load it. Whoever opens a token
	 * has looked for that name before, but it can be gone by now, as after the library was moved while the PIN was
	 * typed. The JDK is not given [path] in its place then, which Windows could read as the path of another file.
	 *
	 * @throws IllegalStateException when the JDK can load the library by no name any more.
	 */
	fun requireLoadableName(path: String): String =
		checkNotNull(loadableName(path)?.takeIf { !onWindows || isReadBack(it) }) {
			"The PKCS#11 library '$path' can no longer be loaded: it is gone, or Windows keeps no short name for it"
		}

	/** Whether Windows reads [name] back unchanged from what the JDK hands it. */
	private fun isReadBack(name: String): Boolean =
		name.all { it.code <= LAST_ASCII } || (ansiCodePage() == UTF_8 && name.none { it.isSurrogate() })

	private companion object {
		val logger = KotlinLogging.logger {}

		/** The code of the last ASCII character, which every code page of Windows reads as itself. */
		const val LAST_ASCII = 0x7F

		/** The number of the code page that is UTF-8, `CP_UTF8`. */
		const val UTF_8 = 65001
	}
}
