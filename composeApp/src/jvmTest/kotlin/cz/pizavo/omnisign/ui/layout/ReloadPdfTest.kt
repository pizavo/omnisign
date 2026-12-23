package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File

/**
 * Tests for [reloadPdf]: the document read from the written file is shown, the one in memory when the file cannot be
 * read, and nothing when there is neither. Of a reload and an open that overlap, the one started last is shown,
 * whichever ends first.
 */
class ReloadPdfTest : FunSpec({

	/** A document named [name]. */
	fun documentNamed(name: String) = PdfDocumentInfo(name = name, data = byteArrayOf(1), pageCount = 1)

	val written = documentNamed("written.pdf")
	val inMemory = documentNamed("in memory.pdf")
	val opened = documentNamed("opened.pdf")
	val openedFile = PlatformFile(File("opened.pdf"))

	test("shows the document read from the written file") {
		val paths = mutableListOf<String>()
		val shown = mutableListOf<PdfDocumentInfo>()

		runTest {
			reloadPdf("signed.pdf", inMemory, DocumentLoadOrder(), load = { paths += it; written }, show = { shown += it })
		}

		paths shouldBe listOf("signed.pdf")
		shown shouldBe listOf(written)
	}

	test("shows the document in memory when the written file cannot be read") {
		val shown = mutableListOf<PdfDocumentInfo>()

		runTest { reloadPdf("signed.pdf", inMemory, DocumentLoadOrder(), load = { null }, show = { shown += it }) }

		shown shouldBe listOf(inMemory)
	}

	test("shows nothing when the file cannot be read and no document is in memory") {
		val shown = mutableListOf<PdfDocumentInfo>()

		runTest { reloadPdf("signed.pdf", null, DocumentLoadOrder(), load = { null }, show = { shown += it }) }

		shown.shouldBeEmpty()
	}

	test("a reload does not replace a document opened while it loads") {
		val order = DocumentLoadOrder()
		val shown = mutableListOf<PdfDocumentInfo>()
		val read = CompletableDeferred<PdfDocumentInfo?>()

		runTest {
			val reload = launch { reloadPdf("signed.pdf", null, order, load = { read.await() }, show = { shown += it }) }
			runCurrent()
			openPdf(openedFile, order, load = { opened }, show = { shown += it }, reportFailure = {})
			read.complete(written)
			reload.join()
		}

		shown shouldBe listOf(opened)
	}

	test("a document whose open began before a reload does not replace the reloaded one") {
		val order = DocumentLoadOrder()
		val shown = mutableListOf<PdfDocumentInfo>()
		val read = CompletableDeferred<PdfDocumentInfo>()

		runTest {
			val open = launch {
				openPdf(openedFile, order, load = { read.await() }, show = { shown += it }, reportFailure = {})
			}
			runCurrent()
			reloadPdf("signed.pdf", null, order, load = { written }, show = { shown += it })
			read.complete(opened)
			open.join()
		}

		shown shouldBe listOf(written)
	}
})
