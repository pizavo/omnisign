package cz.pizavo.omnisign.data.secret

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.file.Path

/** The extended attribute in which Linux keeps the part of a file's ACL beyond its mode bits. */
private const val POSIX_ACL_ACCESS = "system.posix_acl_access"

/** Linux's `ENODATA`, which `getxattr` sets when the file lacks the attribute. */
private const val LINUX_ENODATA = 61

/** Linux's `EOPNOTSUPP`, which `getxattr` sets when the file system keeps no such attributes. */
private const val LINUX_EOPNOTSUPP = 95

/** macOS's `ACL_TYPE_EXTENDED`, the only type of ACL its `acl_get_file` reads. */
private const val MAC_ACL_TYPE_EXTENDED = 0x100

/** macOS's `ACL_FIRST_ENTRY`, which asks `acl_get_entry` for the first entry of an ACL. */
private const val MAC_ACL_FIRST_ENTRY = 0

/** macOS's `ENOENT`, which `acl_get_file` sets when a file that exists has no ACL. */
private const val MAC_ENOENT = 2

/** macOS's `ENOTSUP`, which `acl_get_file` sets when the file system keeps no ACLs. */
private const val MAC_ENOTSUP = 45

/**
 * Tell whether the file at [path] carries an extended access control list, one that may give access its
 * mode bits do not show.
 *
 * On Linux that is a file with the `system.posix_acl_access` attribute, which a file keeps only while its
 * ACL holds more than the entries its mode bits stand for; on macOS a file whose ACL has at least one
 * entry. Both are asked of the C library through the foreign function API, by calls that only read. Any
 * other system, Windows among them, reads no secret file, so the answer there is `false`.
 *
 * @param path The file, with every symbolic link resolved.
 * @param osName The name of the operating system, as the `os.name` property gives it.
 * @throws IOException When the C library cannot tell, as when the file cannot be read, or lacks the
 *   function. The foreign function API may throw other exceptions where it cannot call the function.
 */
internal fun hasExtendedAcl(path: Path, osName: String = System.getProperty("os.name").orEmpty()): Boolean =
	when {
		osName.startsWith("Linux") -> linuxHasAccessAcl(path)
		osName.startsWith("Mac") -> macHasExtendedAcl(path)
		else -> false
	}

/** Whether the file at [path] has the `system.posix_acl_access` attribute, as `getxattr` tells. */
private fun linuxHasAccessAcl(path: Path): Boolean {
	val getxattr = libcFunction(
		"getxattr",
		FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG),
		capturesErrno = true,
	)
	Arena.ofConfined().use { arena ->
		val state = arena.allocate(Linker.Option.captureStateLayout())
		val file = arena.allocateFrom(path.toString())
		val attribute = arena.allocateFrom(POSIX_ACL_ACCESS)
		val size = getxattr.invokeWithArguments(state, file, attribute, MemorySegment.NULL, 0L) as Long
		if (size >= 0) return true
		val code = errno(state)
		if (code == LINUX_ENODATA || code == LINUX_EOPNOTSUPP) return false
		throw IOException("getxattr failed with errno $code")
	}
}

/** Whether the file at [path] has an ACL of at least one entry, as `acl_get_file` and `acl_get_entry` tell. */
private fun macHasExtendedAcl(path: Path): Boolean {
	val aclGetFile = libcFunction(
		"acl_get_file",
		FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
		capturesErrno = true,
	)
	val aclGetEntry = libcFunction("acl_get_entry", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))
	val aclFree = libcFunction("acl_free", FunctionDescriptor.of(JAVA_INT, ADDRESS))
	Arena.ofConfined().use { arena ->
		val state = arena.allocate(Linker.Option.captureStateLayout())
		val acl = aclGetFile.invokeWithArguments(state, arena.allocateFrom(path.toString()), MAC_ACL_TYPE_EXTENDED)
			as MemorySegment
		if (acl.address() == 0L) {
			val code = errno(state)
			if (code == MAC_ENOENT || code == MAC_ENOTSUP) return false
			throw IOException("acl_get_file failed with errno $code")
		}
		try {
			return aclGetEntry.invokeWithArguments(acl, MAC_ACL_FIRST_ENTRY, arena.allocate(ADDRESS)) as Int == 0
		} finally {
			aclFree.invokeWithArguments(acl)
		}
	}
}

/**
 * A handle on the C library's function [name], called as [descriptor] says. With [capturesErrno], the
 * handle takes a segment of [Linker.Option.captureStateLayout] first, into which it copies the `errno`
 * the call set.
 *
 * @throws IOException When the C library has no such function.
 */
private fun libcFunction(name: String, descriptor: FunctionDescriptor, capturesErrno: Boolean = false): MethodHandle {
	val linker = Linker.nativeLinker()
	val function = linker.defaultLookup().find(name).orElseThrow { IOException("The C library lacks $name") }
	return if (capturesErrno) {
		linker.downcallHandle(function, descriptor, Linker.Option.captureCallState("errno"))
	} else {
		linker.downcallHandle(function, descriptor)
	}
}

/** The `errno` a call copied into [state], a segment of [Linker.Option.captureStateLayout]. */
private fun errno(state: MemorySegment): Int =
	Linker.Option.captureStateLayout().varHandle(MemoryLayout.PathElement.groupElement("errno")).get(state, 0L) as Int
