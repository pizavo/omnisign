package cz.pizavo.omnisign.data.file

import cz.pizavo.omnisign.data.util.kernel32Function
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteIfExists

/** The tag of a junction, `IO_REPARSE_TAG_MOUNT_POINT`, which a folder that a volume is mounted at has as well. */
internal val JUNCTION_TAG: Int = 0xA0000003.toInt()

/** The `dwDesiredAccess` that lets `CreateFileW` open a folder to change its reparse point, `GENERIC_WRITE`. */
private const val GENERIC_WRITE: Int = 0x40000000

/** The `dwCreationDisposition` that makes `CreateFileW` open a file only if it exists. */
private const val OPEN_EXISTING: Int = 3

/** `FILE_FLAG_BACKUP_SEMANTICS` and `FILE_FLAG_OPEN_REPARSE_POINT`, to open a folder itself, not where it leads. */
private const val OPEN_FOLDER_ITSELF: Int = 0x02000000 or 0x00200000

/** The control code that gives a file its reparse point, `FSCTL_SET_REPARSE_POINT`. */
private const val FSCTL_SET_REPARSE_POINT: Int = 0x000900A4

/** The size of a `REPARSE_DATA_BUFFER` of a junction up to `SubstituteNameOffset`, in bytes. */
private const val BUFFER_HEADER_SIZE: Int = 8

/** The size of the offsets and lengths of the two names of a junction in its `REPARSE_DATA_BUFFER`, in bytes. */
private const val NAMES_HEADER_SIZE: Int = 8

/**
 * Run [block] while the folder [link] is a junction that leads to [target], as `mklink /J` makes one, and remove the
 * junction afterwards, so that nothing that clears a temporary folder goes through it. Windows alone has junctions, and
 * lets any account make one. [target] need not exist.
 */
internal inline fun <T> withJunction(link: Path, target: Path, block: (Path) -> T): T {
	createJunction(link, target)
	try {
		return block(link)
	} finally {
		link.deleteIfExists()
	}
}

/**
 * Make the folder [link], and give it the reparse point of a junction to [target] through `DeviceIoControl`, without
 * starting a process.
 */
internal fun createJunction(link: Path, target: Path) {
	link.createDirectory()
	var made = false
	try {
		setJunctionPoint(link, target.toAbsolutePath().normalize().toString())
		made = true
	} finally {
		if (!made) link.deleteIfExists()
	}
}

/** Give the empty folder [link] the reparse point of a junction to the folder with the absolute path [target]. */
private fun setJunctionPoint(link: Path, target: String): Unit = Arena.ofConfined().use { arena ->
	val substitute = """\??\$target"""
	val names = "$substitute\u0000$target\u0000".toByteArray(StandardCharsets.UTF_16LE)
	val buffer = arena.allocate((BUFFER_HEADER_SIZE + NAMES_HEADER_SIZE + names.size).toLong(), Int.SIZE_BYTES.toLong())
	buffer.set(ValueLayout.JAVA_INT, 0, JUNCTION_TAG)
	listOf(
		NAMES_HEADER_SIZE + names.size,
		0,
		0,
		substitute.length * Char.SIZE_BYTES,
		(substitute.length + 1) * Char.SIZE_BYTES,
		target.length * Char.SIZE_BYTES,
	).forEachIndexed { index, value ->
		buffer.set(ValueLayout.JAVA_SHORT, Int.SIZE_BYTES + index.toLong() * Short.SIZE_BYTES, value.toShort())
	}
	MemorySegment.copy(
		names, 0, buffer, ValueLayout.JAVA_BYTE, (BUFFER_HEADER_SIZE + NAMES_HEADER_SIZE).toLong(), names.size,
	)
	val folder = createFile.invokeExact(
		arena.allocateFrom(win32Name(link), StandardCharsets.UTF_16LE),
		GENERIC_WRITE,
		0,
		MemorySegment.NULL,
		OPEN_EXISTING,
		OPEN_FOLDER_ITSELF,
		MemorySegment.NULL,
	) as MemorySegment
	folder.address() shouldNotBe -1L
	try {
		val done = deviceIoControl.invokeExact(
			folder,
			FSCTL_SET_REPARSE_POINT,
			buffer,
			buffer.byteSize().toInt(),
			MemorySegment.NULL,
			0,
			arena.allocate(ValueLayout.JAVA_INT),
			MemorySegment.NULL,
		) as Int
		(done != 0) shouldBe true
	} finally {
		closeHandle.invokeExact(folder) as Int
	}
}

/** `CreateFileW` from `kernel32.dll`, whose parameters `WindowsLinkCount.kt` names. */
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
 * `BOOL DeviceIoControl(HANDLE hDevice, DWORD dwIoControlCode, LPVOID lpInBuffer, DWORD nInBufferSize, LPVOID
 * lpOutBuffer, DWORD nOutBufferSize, LPDWORD lpBytesReturned, LPOVERLAPPED lpOverlapped)` from `kernel32.dll`.
 */
private val deviceIoControl by lazy {
	kernel32Function(
		"DeviceIoControl",
		FunctionDescriptor.of(
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.ADDRESS,
		),
	)
}

/** `BOOL CloseHandle(HANDLE hObject)` from `kernel32.dll`. */
private val closeHandle by lazy {
	kernel32Function("CloseHandle", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
}
