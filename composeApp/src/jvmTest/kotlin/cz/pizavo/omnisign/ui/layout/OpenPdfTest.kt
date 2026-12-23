package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Tests for [openPdf]: a loaded document is shown, a file that cannot be loaded is named, an open cancelled while it
 * loads does neither, even when its load runs to the end, and does not return to its caller, and one that a newer open
 * overtook does neither as well, but returns.
 */
class OpenPdfTest : FunSpec({

	val file = PlatformFile(File("contract.pdf"))
	val document = PdfDocumentInfo(name = "contract.pdf", data = byteArrayOf(1), pageCount = 1)

	test("shows the loaded document and reports nothing") {
		val shown = mutableListOf<PdfDocumentInfo>()
		val failed = mutableListOf<PlatformFile>()

		runTest {
			openPdf(file, DocumentLoadOrder(), load = { document }, show = { shown += it }, reportFailure = { failed += it })
		}

		shown shouldBe listOf(document)
		failed.shouldBeEmpty()
	}

	test("names the file that could not be loaded and shows nothing") {
		val shown = mutableListOf<PdfDocumentInfo>()
		val failed = mutableListOf<PlatformFile>()

		runTest {
			openPdf(
				file,
				DocumentLoadOrder(),
				load = { throw IOException("unreadable") },
				show = { shown += it },
				reportFailure = { failed += it },
			)
		}

		shown.shouldBeEmpty()
		failed shouldBe listOf(file)
	}

	test("an open cancelled while it loads neither shows nor reports, and does not return to its caller") {
		val shown = mutableListOf<PdfDocumentInfo>()
		val failed = mutableListOf<PlatformFile>()
		var returned = false

		runTest {
			val open = launch {
				openPdf(
					file,
					DocumentLoadOrder(),
					load = { awaitCancellation() },
					show = { shown += it },
					reportFailure = { failed += it },
				)
				returned = true
			}
			runCurrent()
			open.cancel()
			open.join()
		}

		shown.shouldBeEmpty()
		failed.shouldBeEmpty()
		returned shouldBe false
	}

	test("an open cancelled while a load that cannot be interrupted runs does not show the document it loads") {
		val shown = mutableListOf<PdfDocumentInfo>()
		val failed = mutableListOf<PlatformFile>()
		val read = CompletableDeferred<Unit>()

		runTest {
			val open = launch {
				openPdf(
					file,
					DocumentLoadOrder(),
					load = {
						withContext(NonCancellable) { read.await() }
						document
					},
					show = { shown += it },
					reportFailure = { failed += it },
				)
			}
			runCurrent()
			open.cancel()
			read.complete(Unit)
			open.join()
		}

		shown.shouldBeEmpty()
		failed.shouldBeEmpty()
	}

	mapOf(
		"loads its document" to { document },
		"cannot load its document" to { throw IOException("unreadable") },
	).forEach { (kind, end) ->
		test("an open that $kind after a newer one began leaves the newer document in place and says nothing") {
			val order = DocumentLoadOrder()
			val newer = PdfDocumentInfo(name = "newer.pdf", data = byteArrayOf(2), pageCount = 1)
			val shown = mutableListOf<PdfDocumentInfo>()
			val failed = mutableListOf<PlatformFile>()
			val read = CompletableDeferred<Unit>()
			var returned = false

			runTest {
				val older = launch {
					openPdf(
						file,
						order,
						load = {
							read.await()
							end()
						},
						show = { shown += it },
						reportFailure = { failed += it },
					)
					returned = true
				}
				runCurrent()
				openPdf(file, order, load = { newer }, show = { shown += it }, reportFailure = { failed += it })
				read.complete(Unit)
				older.join()
			}

			shown shouldBe listOf(newer)
			failed.shouldBeEmpty()
			returned shouldBe true
		}
	}
})
