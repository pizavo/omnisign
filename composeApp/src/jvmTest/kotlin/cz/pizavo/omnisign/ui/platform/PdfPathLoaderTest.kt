package cz.pizavo.omnisign.ui.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotStartWith
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * Verifies that the desktop's [loadPdfFromPath] reads a document with its name, content, page count and path; that a
 * file that is not there, one that is not a PDF, one another program holds locked and a path that names a folder give
 * `null` and a warning in the log rather than a failure, so that the shell falls back to the document it holds; that
 * the cancellation of the caller still reaches it; and that the read and the parse happen away from the thread that
 * asks for them.
 *
 * The spec on a locked file runs only on Windows, where a lock keeps other handles from reading the file.
 */
class PdfPathLoaderTest : FunSpec({

	val root = tempdir().toPath()

	val windows = System.getProperty("os.name").startsWith("Windows")

	/**
	 * Returns a PDF of [pages] blank pages.
	 */
	fun pdfBytes(pages: Int): ByteArray =
		ByteArrayOutputStream().also { output ->
			PDDocument().use { document ->
				repeat(pages) { document.addPage(PDPage()) }
				document.save(output)
			}
		}.toByteArray()

	/**
	 * Runs [block] and returns the warnings the loader logged meanwhile.
	 */
	suspend fun warningsDuring(block: suspend () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.ui.platform.PdfPathLoader") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("reads a document with its name, content, page count and path") {
		val bytes = pdfBytes(pages = 2)
		val file = root.resolve("contract.pdf").also { it.writeBytes(bytes) }

		val document = loadPdfFromPath(file.toString()).shouldNotBeNull()

		document.name shouldBe "contract.pdf"
		document.data shouldBe bytes
		document.pageCount shouldBe 2
		document.filePath shouldBe file.toString()
	}

	test("gives null for a file that is not there") {
		loadPdfFromPath(root.resolve("missing.pdf").toString()).shouldBeNull()
	}

	test("gives null for a file that is not a PDF, and logs a warning") {
		val file = root.resolve("damaged.pdf").also { it.writeText("not a PDF") }

		warningsDuring { loadPdfFromPath(file.toString()).shouldBeNull() } shouldContain
			"Reading the document back from disk failed"
	}

	test("gives null for a path that names a folder") {
		val folder = root.resolve("folder.pdf").createDirectories()

		loadPdfFromPath(folder.toString()).shouldBeNull()
	}

	test("gives null for a file another program holds locked, where Windows keeps others from reading it").config(
		enabledIf = { windows },
	) {
		val file = root.resolve("locked.pdf").also { it.writeBytes(pdfBytes(pages = 1)) }

		RandomAccessFile(file.toFile(), "rw").use { held ->
			held.channel.lock().use {
				loadPdfFromPath(file.toString()).shouldBeNull()
			}
		}
	}

	test("lets the cancellation of the caller through") {
		val file = root.resolve("cancelled.pdf").also { it.writeBytes(pdfBytes(pages = 1)) }
		mockkStatic(::getPdfPageCount)
		try {
			every { getPdfPageCount(any()) } throws CancellationException("cancelled")

			shouldThrow<CancellationException> { loadPdfFromPath(file.toString()) }
		} finally {
			unmockkStatic(::getPdfPageCount)
		}
	}

	test("reads and parses away from the thread that asks for the document") {
		val file = root.resolve("off-thread.pdf").also { it.writeBytes(pdfBytes(pages = 1)) }
		var parsedOn: String? = null
		mockkStatic(::getPdfPageCount)
		try {
			every { getPdfPageCount(any()) } answers {
				parsedOn = Thread.currentThread().name
				1
			}

			Executors.newSingleThreadExecutor { Thread(it, "omnisign-caller") }.asCoroutineDispatcher().use { caller ->
				withContext(caller) { loadPdfFromPath(file.toString()) }.shouldNotBeNull()
			}
		} finally {
			unmockkStatic(::getPdfPageCount)
		}

		parsedOn.shouldNotBeNull() shouldNotStartWith "omnisign-caller"
	}
})
