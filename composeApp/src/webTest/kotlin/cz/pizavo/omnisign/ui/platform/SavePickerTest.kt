@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.ExperimentalWasmJsInterop
import kotlinx.coroutines.await
import org.khronos.webgl.toInt8Array

/**
 * Replaces the browser's save picker with a function that records what it is called with, picks `chosen.pdf` at once
 * and records what is written to it, keeping the original for [restorePicker]. No dialog opens and no file is written.
 */
private fun recordPicker(): Unit = js(
	"""{
	const record = { original: window.showSaveFilePicker, calls: [], written: [], closed: 0 };
	window.omnisignPicker = record;
	window.showSaveFilePicker = async function (options) {
		record.calls.push(options);
		return {
			name: 'chosen.pdf',
			createWritable: async function () {
				return {
					write: async function (bytes) { record.written.push(Array.from(bytes)); },
					close: async function () { record.closed++; },
				};
			},
		};
	};
}"""
)

/** Puts back the save picker [recordPicker] replaced, or takes the stand-in away where the browser has none. */
private fun restorePicker(): Unit = js(
	"""{
	if (window.omnisignPicker.original) window.showSaveFilePicker = window.omnisignPicker.original;
	else delete window.showSaveFilePicker;
	delete window.omnisignPicker;
}"""
)

/** What the picker was called with since [recordPicker], as a JSON array. */
private fun recordedCalls(): String = js("JSON.stringify(window.omnisignPicker.calls)")

/** The bytes written since [recordPicker], a list for each write, and the number of files closed, as JSON. */
private fun recordedWrites(): String =
	js("JSON.stringify([window.omnisignPicker.written, window.omnisignPicker.closed])")

/**
 * Checks what the browser's save picker is asked for: a file of the suggested name and of the one type offered, whose
 * name in the picker is the text it is given, so that it reads in the app's language. Where that text cannot be read
 * the type is called PDF, so that a save never fails over it. A stand-in replaces the picker, so none opens.
 */
class SavePickerTest : FunSpec({

	test("the picker offers the document under its name, as a file type described in the words it is given") {
		recordPicker()
		try {
			val outcome = saveWithPicker(byteArrayOf(1, 2, 3).toInt8Array(), "smlouva.pdf", "Dokument PDF")
				.await<kotlin.js.JsString>()

			outcome.toString() shouldBe "saved:chosen.pdf"
			recordedCalls() shouldBe """[{"suggestedName":"smlouva.pdf",""" +
				""""types":[{"description":"Dokument PDF","accept":{"application/pdf":[".pdf"]}}]}]"""
			recordedWrites() shouldBe "[[[1,2,3]],1]"
		} finally {
			restorePicker()
		}
	}

	test("the file type is described in the app's text, and as PDF where that cannot be read") {
		pdfTypeDescription { "Dokument PDF" } shouldBe "Dokument PDF"
		pdfTypeDescription { error("The server is out of reach") } shouldBe "PDF"
	}

	test("a save cancelled while the text is read stays cancelled") {
		shouldThrow<CancellationException> { pdfTypeDescription { throw CancellationException("The page is closed") } }
	}
})
