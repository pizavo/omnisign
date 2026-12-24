package cz.pizavo.omnisign.data

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.FileSystemException
import java.nio.file.Path
import kotlin.io.path.inputStream

/**
 * Run [block] while the first read of the file at [path] is refused and every later one works, as when another
 * program that held the file lets go of it, and check that the block read the file. The functions of
 * `kotlin.io.path` open a file through the static ones of `java.nio.file.Files`, which are mocked here.
 */
internal inline fun <T> firstReadRefused(path: Path, block: () -> T): T {
	mockkStatic("java.nio.file.Files")
	try {
		var reads = 0
		every { path.inputStream() } answers {
			if (++reads == 1) throw FileSystemException("$path", null, "Another program is using the file")
			callOriginal()
		}
		val result = block()
		verify(atLeast = 1) { path.inputStream() }
		return result
	} finally {
		unmockkStatic("java.nio.file.Files")
	}
}
