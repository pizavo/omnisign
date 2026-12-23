package cz.pizavo.omnisign.data

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.moveTo

/**
 * Run [block] as on a file system that refuses to move a file atomically and makes any other move, and check that the
 * block asked for an atomic one first. The functions of `kotlin.io.path` are inlined into calls of the static ones of
 * `java.nio.file.Files`, which are mocked here.
 */
internal inline fun <T> withoutAtomicMoves(block: () -> T): T {
	mockkStatic("java.nio.file.Files")
	try {
		every {
			any<Path>().moveTo(any<Path>(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		} throws AtomicMoveNotSupportedException(null, null, "This file system moves no file atomically")
		val result = block()
		verify(atLeast = 1) {
			any<Path>().moveTo(any<Path>(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		}
		return result
	} finally {
		unmockkStatic("java.nio.file.Files")
	}
}
