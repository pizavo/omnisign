@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsString
import kotlin.js.Promise
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Replaces what a download goes through: `URL.createObjectURL` and `URL.revokeObjectURL`, the click on a link, and
 * `window.setTimeout`, with functions that only record their calls, keeping the originals for [restoreDownloads].
 * Nothing is downloaded, and no timer runs until [runTimers].
 */
private fun recordDownloads(): Unit = js(
	"""{
	const record = {
		events: [], blobs: [], timers: [],
		createObjectURL: URL.createObjectURL, revokeObjectURL: URL.revokeObjectURL, setTimeout: window.setTimeout,
	};
	window.omnisignDownloads = record;
	URL.createObjectURL = function (blob) {
		record.blobs.push(blob);
		return 'blob:omnisign/' + record.blobs.length;
	};
	URL.revokeObjectURL = function (url) { record.events.push('revoke ' + url); };
	HTMLAnchorElement.prototype.click = function () {
		record.events.push('click ' + this.href + ' as ' + this.download);
	};
	window.setTimeout = function (callback, delay) {
		record.timers.push({ callback: callback, delay: delay });
		return 0;
	};
}"""
)

/** Puts back everything [recordDownloads] replaced. */
private fun restoreDownloads(): Unit = js(
	"""{
	const record = window.omnisignDownloads;
	URL.createObjectURL = record.createObjectURL;
	URL.revokeObjectURL = record.revokeObjectURL;
	window.setTimeout = record.setTimeout;
	delete HTMLAnchorElement.prototype.click;
	delete window.omnisignDownloads;
}"""
)

/** The clicks on links and the revoked URLs since [recordDownloads], in their order, as a JSON array. */
private fun recordedEvents(): String = js("JSON.stringify(window.omnisignDownloads.events)")

/** The delays of the timers set since [recordDownloads], as a JSON array. */
private fun recordedDelays(): String = js("JSON.stringify(window.omnisignDownloads.timers.map((timer) => timer.delay))")

/** Runs the timers set since [recordDownloads], as if their time were up. */
private fun runTimers(): Unit = js("window.omnisignDownloads.timers.forEach((timer) => timer.callback())")

/** The text of the last `Blob` an object URL was created for. */
private fun lastBlobText(): Promise<JsString> = js("window.omnisignDownloads.blobs.at(-1).text()")

/**
 * Runs [block] with downloads recorded by [recordDownloads] rather than begun, and puts everything back afterwards.
 */
private suspend fun recordingDownloads(block: suspend () -> Unit) {
	recordDownloads()
	try {
		block()
	} finally {
		restoreDownloads()
	}
}

/**
 * What [save] returns to a coroutine that is cancelled before it calls it: nothing, when it throws instead.
 */
private suspend fun <T> returnedToCancelled(save: suspend () -> T): List<T> {
	val returned = mutableListOf<T>()
	coroutineScope {
		launch(start = CoroutineStart.UNDISPATCHED) {
			cancel()
			returned += save()
		}
	}
	return returned
}

/**
 * Checks in the browser that a saved file is offered as a download under its name with all of its bytes, that its
 * object URL is revoked once the download has had time to begin, so that the file does not stay in memory, and that a
 * cancelled save neither downloads anything nor reports a failure. Each test replaces the click on the link, the
 * object URLs and the timers with recorders, so nothing is downloaded.
 */
class BrowserDownloadTest : FunSpec({

	test("a saved document is downloaded under its name, with its bytes") {
		recordingDownloads {
			downloadBytes("signed %PDF".encodeToByteArray(), "contract-signed.pdf") shouldBe
				SaveOutcome.SavedNameUnknown("contract-signed.pdf")

			recordedEvents() shouldBe """["click blob:omnisign/1 as contract-signed.pdf"]"""
			lastBlobText().await().toString() shouldBe "signed %PDF"
		}
	}

	test("the memory a saved document takes is released a minute later") {
		recordingDownloads {
			downloadBytes(byteArrayOf(1), "contract-signed.pdf")
			recordedDelays() shouldBe "[60000]"

			runTimers()
			recordedEvents() shouldBe """["click blob:omnisign/1 as contract-signed.pdf","revoke blob:omnisign/1"]"""
		}
	}

	test("a file written to a path is downloaded under the last part of it, and released a minute later") {
		recordingDownloads {
			writeBytesToPath("C:\\exports/ca\\issuer.pem", "certificate".encodeToByteArray()) shouldBe null
			recordedDelays() shouldBe "[60000]"
			lastBlobText().await().toString() shouldBe "certificate"

			runTimers()
			recordedEvents() shouldBe """["click blob:omnisign/1 as issuer.pem","revoke blob:omnisign/1"]"""
		}
	}

	test("a cancelled save downloads nothing and reports no failure") {
		recordingDownloads {
			returnedToCancelled { downloadBytes(byteArrayOf(1), "contract-signed.pdf") }.shouldBeEmpty()

			recordedEvents() shouldBe "[]"
		}
	}

	test("a cancelled write to a path downloads nothing and reports no failure") {
		recordingDownloads {
			returnedToCancelled { writeBytesToPath("issuer.pem", byteArrayOf(1)) }.shouldBeEmpty()

			recordedEvents() shouldBe "[]"
		}
	}
})
