package cz.pizavo.omnisign.data

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.Path
import kotlin.io.path.notExists

/**
 * Run [block] while the file system does not say that the file at [path] is missing, though it is, as Linux and macOS
 * do not where a file stands in place of one of its directories, and check that the block asked. The functions of
 * `kotlin.io.path` ask through the static ones of `java.nio.file.Files`, which are mocked here.
 */
internal inline fun <T> existenceUnknown(path: Path, block: () -> T): T {
	mockkStatic("java.nio.file.Files")
	try {
		every { path.notExists() } returns false
		val result = block()
		verify(atLeast = 1) { path.notExists() }
		return result
	} finally {
		unmockkStatic("java.nio.file.Files")
	}
}
