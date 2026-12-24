@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsString
import kotlin.js.Promise
import kotlinx.coroutines.await
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_pdf_document
import org.jetbrains.compose.resources.getString
import org.khronos.webgl.Int8Array
import org.khronos.webgl.toInt8Array

/** Whether the browser exposes the File System Access API save picker (Chromium; not Firefox/Safari). */
private fun hasFileSystemAccess(): Boolean = js("typeof window.showSaveFilePicker === 'function'")

/**
 * Save [bytes] through `showSaveFilePicker`, resolving to a `"<status>:<name>"` string where status
 * is `saved` (with the chosen file name), `cancelled`, or `error`. Encoded as a single string rather
 * than a JS object so the Wasm↔JS boundary stays a plain `Promise<JsString>`. The picker shows
 * [typeDescription] as the name of the one file type it offers.
 */
internal fun saveWithPicker(bytes: Int8Array, suggestedName: String, typeDescription: String): Promise<JsString> =
	js("(async () => { try { const h = await window.showSaveFilePicker({ suggestedName: suggestedName, types: [{ description: typeDescription, accept: { 'application/pdf': ['.pdf'] } }] }); const w = await h.createWritable(); await w.write(bytes); await w.close(); return 'saved:' + h.name; } catch (e) { return (e && e.name === 'AbortError') ? 'cancelled:' : 'error:'; } })()")

/**
 * What the save picker calls the PDF file type: [readText], by default the app's text in its language, or `PDF`
 * where that cannot be read, as when the server the texts come from is out of reach, so that the document is saved
 * all the same.
 */
internal suspend fun pdfTypeDescription(
	readText: suspend () -> String = { getString(Res.string.label_pdf_document) },
): String =
	try {
		readText()
	} catch (e: CancellationException) {
		throw e
	} catch (_: Throwable) {
		"PDF"
	}

/**
 * Wasm/JS implementation.
 *
 * When the browser supports the File System Access API, `showSaveFilePicker` opens a real "Save As"
 * dialog and reports the chosen file name ([SaveOutcome.Saved]) — so the app can reopen the result.
 * Otherwise (Firefox / Safari / mobile) it degrades to a plain browser download whose final name and
 * location the page cannot observe ([SaveOutcome.SavedNameUnknown]). A cancelled picker is
 * [SaveOutcome.Cancelled]; any picker error (including a missing user gesture) also degrades to a
 * download so the file is never lost.
 */
actual suspend fun saveDocument(
	bytes: ByteArray,
	suggestedName: String,
	extension: String,
	initialDirectory: String?,
): SaveOutcome {
	val fileName = "$suggestedName.$extension"
	if (!hasFileSystemAccess()) return downloadBytes(bytes, fileName)
	val result: JsString = saveWithPicker(bytes.toInt8Array(), fileName, pdfTypeDescription()).await()
	val raw = result.toString()
	return when {
		raw.startsWith("saved:") -> SaveOutcome.Saved(raw.substringAfter(':'))
		raw.startsWith("cancelled:") -> SaveOutcome.Cancelled
		else -> downloadBytes(bytes, fileName)
	}
}

/**
 * Save as a browser download ([startBrowserDownload]), whose final name / location the page cannot observe: the
 * fallback of [saveDocument], and how the web exports a configuration archive or a report. A cancelled caller gets its
 * [CancellationException] rather than a [SaveOutcome.Failed], since nothing went wrong with the save.
 */
internal suspend fun downloadBytes(bytes: ByteArray, fileName: String): SaveOutcome =
	try {
		startBrowserDownload(bytes, fileName)
		SaveOutcome.SavedNameUnknown(fileName)
	} catch (e: CancellationException) {
		throw e
	} catch (e: Throwable) {
		SaveOutcome.Failed(e.message ?: "Browser download failed")
	}
