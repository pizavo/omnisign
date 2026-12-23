package cz.pizavo.omnisign.ui.platform

import io.github.vinceglb.filekit.PlatformFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.NoSuchFileException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * Verifies that the desktop's [readCertificateFileBytes] and [readCertificateFileBytesFromPath] return a file's
 * content, report a missing file to the caller, and read away from the thread that asks, as the UI thread does, which
 * a file on a slow network share would otherwise hold up.
 */
class CertificateFileReaderTest : FunSpec({

	val dir = tempdir()

	/**
	 * Runs [block] from a thread of its own and returns all threads it ran on, that one included.
	 */
	suspend fun threadsRunning(block: suspend () -> Unit): Set<Thread> {
		val threads = ConcurrentHashMap.newKeySet<Thread>()
		val recorder = object : ThreadContextElement<Unit> {
			override val key = object : CoroutineContext.Key<ThreadContextElement<Unit>> {}

			override fun updateThreadContext(context: CoroutineContext) {
				threads += Thread.currentThread()
			}

			override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) = Unit
		}
		Executors.newSingleThreadExecutor { Thread(it, "omnisign-caller") }.asCoroutineDispatcher().use { caller ->
			withContext(caller + recorder) { block() }
		}
		return threads
	}

	test("reads a picked file and a typed path") {
		val file = File(dir, "ca.pem").apply { writeBytes(byteArrayOf(1, 2, 3)) }

		readCertificateFileBytes(PlatformFile(file)) shouldBe byteArrayOf(1, 2, 3)
		readCertificateFileBytesFromPath(file.path) shouldBe byteArrayOf(1, 2, 3)
	}

	test("a missing file is reported to the caller") {
		val missing = File(dir, "missing.pem")

		shouldThrow<NoSuchFileException> { readCertificateFileBytes(PlatformFile(missing)) }
		shouldThrow<NoSuchFileException> { readCertificateFileBytesFromPath(missing.path) }
	}

	test("reads away from the thread that asks") {
		val file = File(dir, "ca.der").apply { writeBytes(byteArrayOf(1)) }

		for (threads in listOf(
			threadsRunning { readCertificateFileBytes(PlatformFile(file)) },
			threadsRunning { readCertificateFileBytesFromPath(file.path) },
		)) {
			threads shouldHaveSize 2
		}
	}
})
