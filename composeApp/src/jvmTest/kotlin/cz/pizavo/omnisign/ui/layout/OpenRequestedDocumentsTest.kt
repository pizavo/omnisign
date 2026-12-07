package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.platform.OsDocumentOpenController
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import java.io.File

/**
 * UI tests for [OpenRequestedDocuments]: a document the operating system asks to open is opened and its request
 * taken, nothing opens where the platform makes no requests, a request waits while held and the newest one opens
 * once the hold lifts, and an open that is cut short, by a newer request, by the hold or by leaving the
 * composition, takes no request, even when the open swallows its cancellation the way the shell's open once did.
 * The shell holds the requests while the Sign or the Timestamp dialog is open and while a document one of them
 * produced loads.
 */
@OptIn(ExperimentalTestApi::class)
class OpenRequestedDocumentsTest : FunSpec({

	val first = PlatformFile(File("first.pdf"))
	val second = PlatformFile(File("second.pdf"))

	test("a requested document opens and its request is taken") {
		val controller = OsDocumentOpenController()
		val opened = mutableListOf<PlatformFile>()
		runComposeUiTest {
			setContent { OpenRequestedDocuments(controller, held = false) { opened += it } }

			controller.offer(first)
			waitForIdle()
		}

		opened shouldBe listOf(first)
		controller.request.value.shouldBeNull()
	}

	test("a document the platform requests at launch, before the shell shows, opens as soon as it does") {
		val controller = OsDocumentOpenController(initial = first)
		val opened = mutableListOf<PlatformFile>()
		runComposeUiTest {
			setContent { OpenRequestedDocuments(controller, held = false) { opened += it } }
			waitForIdle()
		}

		opened shouldBe listOf(first)
		controller.request.value.shouldBeNull()
	}

	test("where the platform makes no requests, nothing opens") {
		val opened = mutableListOf<PlatformFile>()
		runComposeUiTest {
			setContent { OpenRequestedDocuments(controller = null, held = false) { opened += it } }
			waitForIdle()
		}

		opened.shouldBeEmpty()
	}

	test("a newer request replaces an older one still opening, which takes nothing, so the newer one opens") {
		val controller = OsDocumentOpenController()
		val loads = mapOf(first to CompletableDeferred<Unit>(), second to CompletableDeferred<Unit>())
		val opened = mutableListOf<PlatformFile>()
		runComposeUiTest {
			setContent {
				OpenRequestedDocuments(controller, held = false) { file ->
					runCatching { loads.getValue(file).await() }.onSuccess { opened += file }
				}
			}

			controller.offer(first)
			waitForIdle()
			controller.offer(second)
			waitForIdle()
			loads.getValue(second).complete(Unit)
			waitForIdle()
		}

		opened shouldBe listOf(second)
		controller.request.value.shouldBeNull()
	}

	test("an open cut short by leaving the composition takes no request, though the open swallows the cut") {
		val controller = OsDocumentOpenController()
		val load = CompletableDeferred<Unit>()
		var shown by mutableStateOf(true)
		runComposeUiTest {
			setContent {
				if (shown) {
					OpenRequestedDocuments(controller, held = false) { runCatching { load.await() } }
				}
			}

			controller.offer(first)
			waitForIdle()
			runOnIdle { shown = false }
			waitForIdle()
		}

		controller.request.value shouldBe first
	}

	test("a document requested while held waits, still requested, and opens once the hold lifts") {
		val controller = OsDocumentOpenController()
		val opened = mutableListOf<PlatformFile>()
		var held by mutableStateOf(true)
		runComposeUiTest {
			setContent { OpenRequestedDocuments(controller, held) { opened += it } }

			controller.offer(first)
			waitForIdle()
			opened.shouldBeEmpty()
			controller.request.value shouldBe first

			runOnIdle { held = false }
			waitForIdle()
		}

		opened shouldBe listOf(first)
		controller.request.value.shouldBeNull()
	}

	test("of the documents requested while held, only the newest opens when the hold lifts") {
		val controller = OsDocumentOpenController()
		val opened = mutableListOf<PlatformFile>()
		var held by mutableStateOf(true)
		runComposeUiTest {
			setContent { OpenRequestedDocuments(controller, held) { opened += it } }

			controller.offer(first)
			waitForIdle()
			controller.offer(second)
			waitForIdle()
			runOnIdle { held = false }
			waitForIdle()
		}

		opened shouldBe listOf(second)
		controller.request.value.shouldBeNull()
	}

	test("a hold that starts while a document opens cuts the open short, and it opens once the hold lifts") {
		val controller = OsDocumentOpenController()
		val load = CompletableDeferred<Unit>()
		val opened = mutableListOf<PlatformFile>()
		var held by mutableStateOf(false)
		runComposeUiTest {
			setContent {
				OpenRequestedDocuments(controller, held) { file ->
					runCatching { load.await() }.onSuccess { opened += file }
				}
			}

			controller.offer(first)
			waitForIdle()
			runOnIdle { held = true }
			waitForIdle()
			load.complete(Unit)
			waitForIdle()
			opened.shouldBeEmpty()
			controller.request.value shouldBe first

			runOnIdle { held = false }
			waitForIdle()
		}

		opened shouldBe listOf(first)
		controller.request.value.shouldBeNull()
	}

	test("the shell holds the requests while the Sign or the Timestamp dialog is open or a produced document loads") {
		openRequestsHeld(false, false, false) shouldBe false
		openRequestsHeld(true, false, false) shouldBe true
		openRequestsHeld(false, true, false) shouldBe true
		openRequestsHeld(false, false, true) shouldBe true
	}

	test("a document requested while a produced document loads opens once that load has ended") {
		val controller = OsDocumentOpenController()
		val produced = CompletableDeferred<Unit>()
		val opened = mutableListOf<PlatformFile>()
		lateinit var loads: ProducedDocumentLoads
		runComposeUiTest {
			setContent {
				val scope = rememberCoroutineScope()
				loads = remember(scope) { ProducedDocumentLoads(scope) }
				val held = openRequestsHeld(false, false, loads.loading)
				OpenRequestedDocuments(controller, held) { opened += it }
			}

			runOnIdle { loads.load { produced.await() } }
			controller.offer(first)
			waitForIdle()
			opened.shouldBeEmpty()

			produced.complete(Unit)
			waitForIdle()
		}

		opened shouldBe listOf(first)
	}
})
