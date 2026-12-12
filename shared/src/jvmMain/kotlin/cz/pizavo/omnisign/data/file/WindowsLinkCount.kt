package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.util.kernel32Function
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** The `dwShareMode` that lets other programs read, write and delete a file while `CreateFileW` has it open. */
private const val FILE_SHARE_ALL: Int = 7

/** The `dwCreationDisposition` that makes `CreateFileW` open a file only if it exists. */
private const val OPEN_EXISTING: Int = 3

/** The address of `INVALID_HANDLE_VALUE`, which `CreateFileW` returns when it cannot open a file. */
private const val INVALID_HANDLE_VALUE: Long = -1

/** The size of `BY_HANDLE_FILE_INFORMATION`, in bytes. */
private const val FILE_INFORMATION_SIZE: Long = 52

/** Where `nNumberOfLinks` lies in `BY_HANDLE_FILE_INFORMATION`, in bytes from its start. */
private const val NUMBER_OF_LINKS_OFFSET: Long = 40

/**
 * `HANDLE CreateFileW(LPCWSTR lpFileName, DWORD dwDesiredAccess, DWORD dwShareMode, LPSECURITY_ATTRIBUTES
 * lpSecurityAttributes, DWORD dwCreationDisposition, DWORD dwFlagsAndAttributes, HANDLE hTemplateFile)` from
 * `kernel32.dll`.
 */
private val createFile by lazy {
	kernel32Function(
		"CreateFileW",
		FunctionDescriptor.of(
			ValueLayout.ADDRESS,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
		),
	)
}

/**
 * `BOOL GetFileInformationByHandle(HANDLE hFile, LPBY_HANDLE_FILE_INFORMATION lpFileInformation)` from
 * `kernel32.dll`.
 */
private val getFileInformationByHandle by lazy {
	kernel32Function(
		"GetFileInformationByHandle",
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
	)
}

/** `BOOL CloseHandle(HANDLE hObject)` from `kernel32.dll`. */
private val closeHandle by lazy {
	kernel32Function("CloseHandle", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
}

/**
 * How many names (hard links) the file at [path] has, as Windows tells through `GetFileInformationByHandle`.
 *
 * @return The number, or `null` off Windows and where Windows cannot tell, as of a file that does not exist.
 */
internal fun windowsLinkCount(path: Path): Int? {
	if (!System.getProperty("os.name").startsWith("Windows")) return null
	return Arena.ofConfined().use { arena ->
		val handle = createFile.invokeExact(
			arena.allocateFrom(win32Name(path), StandardCharsets.UTF_16LE),
			0,
			FILE_SHARE_ALL,
			MemorySegment.NULL,
			OPEN_EXISTING,
			0,
			MemorySegment.NULL,
		) as MemorySegment
		if (handle.address() == INVALID_HANDLE_VALUE) return null
		try {
			val information = arena.allocate(FILE_INFORMATION_SIZE, Int.SIZE_BYTES.toLong())
			if (getFileInformationByHandle.invokeExact(handle, information) as Int == 0) {
				null
			} else {
				information.get(ValueLayout.JAVA_INT, NUMBER_OF_LINKS_OFFSET)
			}
		} finally {
			closeHandle.invokeExact(handle) as Int
		}
	}
}

/**
 * The name the Windows functions take for [path]: its absolute form, after `\\?\` where it starts with a drive
 * letter, so that it names the file even when it is longer than `MAX_PATH`.
 */
private fun win32Name(path: Path): String {
	val absolute = path.toAbsolutePath().normalize().toString()
	return if (absolute.getOrNull(1) == ':') """\\?\$absolute""" else absolute
}
