package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.util.kernel32Function
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** The address of `INVALID_HANDLE_VALUE`, which `FindFirstFileW` returns when it finds no file. */
private const val INVALID_HANDLE_VALUE: Long = -1

/** The size of `WIN32_FIND_DATAW`, in bytes. */
private const val FIND_DATA_SIZE: Long = 592

/** Where `dwReserved0`, which holds the tag of a reparse point, lies in `WIN32_FIND_DATAW`, in bytes from its start. */
private const val RESERVED0_OFFSET: Long = 36

/** The bit of `dwFileAttributes` that says a file is a reparse point, `FILE_ATTRIBUTE_REPARSE_POINT`. */
private const val FILE_ATTRIBUTE_REPARSE_POINT: Int = 0x400

/** The bit of a reparse tag that says the reparse point names another file, as a link does: a name surrogate. */
private const val NAME_SURROGATE: Int = 0x20000000

/**
 * The tags of the reparse points that stand for special files rather than hold data: `IO_REPARSE_TAG_AF_UNIX`, a Unix
 * domain socket; `IO_REPARSE_TAG_LX_FIFO`, `IO_REPARSE_TAG_LX_CHR` and `IO_REPARSE_TAG_LX_BLK`, a FIFO and the devices
 * of WSL; `IO_REPARSE_TAG_NFS`, a special file of the NFS server; and `IO_REPARSE_TAG_APPEXECLINK`, an alias that
 * starts an app. Java cannot read the attributes of such an alias, so [replaceFileContents] takes one for a file that
 * does not exist rather than look up its tag.
 */
private val SPECIAL_FILE_TAGS: Set<Int> =
	longArrayOf(0x80000023, 0x80000024, 0x80000025, 0x80000026, 0x80000014, 0x8000001B).map { it.toInt() }.toSet()

/**
 * `HANDLE FindFirstFileW(LPCWSTR lpFileName, LPWIN32_FIND_DATAW lpFindFileData)` from `kernel32.dll`.
 */
private val findFirstFile by lazy {
	kernel32Function(
		"FindFirstFileW",
		FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
	)
}

/** `BOOL FindClose(HANDLE hFindFile)` from `kernel32.dll`. */
private val findClose by lazy {
	kernel32Function("FindClose", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
}

/**
 * The tag of the reparse point that the file at [path] is, as Windows tells through `FindFirstFileW` from the entry of
 * the file in its directory, without opening the file, which could bring the data of a placeholder from the cloud or
 * of a file that a storage manager moved elsewhere.
 *
 * @return The tag, or `null` for a file that is no reparse point, where Windows cannot tell, and off Windows.
 */
internal fun windowsReparseTag(path: Path): Int? {
	if (!System.getProperty("os.name").startsWith("Windows")) return null
	return Arena.ofConfined().use { arena ->
		val data = arena.allocate(FIND_DATA_SIZE, Int.SIZE_BYTES.toLong())
		val handle = findFirstFile.invokeExact(
			arena.allocateFrom(win32Name(path), StandardCharsets.UTF_16LE),
			data,
		) as MemorySegment
		if (handle.address() == INVALID_HANDLE_VALUE) return null
		findClose.invokeExact(handle) as Int
		val reparsePoint = (data.get(ValueLayout.JAVA_INT, 0) and FILE_ATTRIBUTE_REPARSE_POINT) != 0
		if (reparsePoint) data.get(ValueLayout.JAVA_INT, RESERVED0_OFFSET) else null
	}
}

/**
 * Whether a reparse point with [tag] holds the data of a file, which a new file can then replace as it can a regular
 * one: a placeholder whose data a filter of Windows reads from elsewhere, as OneDrive and other cloud storage keep
 * their files, and a file that deduplication or a storage manager moved. A reparse point that names another file, as
 * a link does, holds none, and neither does one of the special files in [SPECIAL_FILE_TAGS].
 */
internal fun holdsFileData(tag: Int): Boolean = !namesAnotherFile(tag) && !standsForSpecialFile(tag)

/**
 * Whether a reparse point with [tag] names another file or folder that opening it leads to, as a symbolic link, a
 * junction and a folder that a volume is mounted at do. A folder of OneDrive or other cloud storage may be a reparse
 * point too, but holds its files itself.
 */
internal fun namesAnotherFile(tag: Int): Boolean = (tag and NAME_SURROGATE) != 0

/**
 * Whether the folder at [path] is a junction, or a folder that a volume is mounted at, which leads to another folder
 * as a symbolic link does, but which Java takes for a plain folder. Always `false` off Windows.
 */
internal fun isJunction(path: Path): Boolean = windowsReparseTag(path)?.let { namesAnotherFile(it) } == true

/**
 * Whether a reparse point with [tag] stands for one of the special files in [SPECIAL_FILE_TAGS], such as a socket or an
 * alias that starts an app, rather than for a file with data or a link to one.
 */
internal fun standsForSpecialFile(tag: Int): Boolean = tag in SPECIAL_FILE_TAGS
