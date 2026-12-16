package cz.pizavo.omnisign.ui.platform

import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.io.path.writeBytes

/**
 * Verifies that [loadPdfFromPlatformFile] reads a document the user chose with its name, content, page count and
 * path, and that it counts the pages away from the thread that opens the document, as the UI thread does.
 */
class PdfLoaderTest : FunSpec({

	val root = tempdir().toPath()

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

	test("reads a chosen document with its name, content, page count and path") {
		val bytes = pdfBytes(pages = 3)
		val file = root.resolve("chosen.pdf").also { it.writeBytes(bytes) }

		val document = loadPdfFromPlatformFile(PlatformFile(file.toFile()))

		document.name shouldBe "chosen.pdf"
		document.data shouldBe bytes
		document.pageCount shouldBe 3
		document.filePath shouldBe file.toFile().absolutePath
	}

	test("counts the pages away from the thread that opens the document") {
		val file = root.resolve("off-thread.pdf").also { it.writeBytes(pdfBytes(pages = 1)) }
		var parsedOn: String? = null
		mockkStatic(::getPdfPageCount)
		try {
			every { getPdfPageCount(any()) } answers {
				parsedOn = Thread.currentThread().name
				1
			}

			Executors.newSingleThreadExecutor { Thread(it, "omnisign-caller") }.asCoroutineDispatcher().use { caller ->
				withContext(caller) { loadPdfFromPlatformFile(PlatformFile(file.toFile())) }
			}
		} finally {
			unmockkStatic(::getPdfPageCount)
		}

		parsedOn.shouldNotBeNull() shouldNotStartWith "omnisign-caller"
	}
})
