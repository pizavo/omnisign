@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.set
import kotlin.time.Duration.Companion.minutes
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.khronos.webgl.toInt8Array
import org.w3c.dom.HTMLAnchorElement
import org.w3c.dom.url.URL
import org.w3c.files.Blob

/** How long a download has to begin before the object URL it reads from is revoked. */
private val OBJECT_URL_LIFETIME = 1.minutes

/**
 * Have the browser download [bytes] as a file named [fileName], through a click on a link to a `Blob` that holds them.
 *
 * The browser keeps the `Blob` in memory for as long as its object URL is valid, which without a call to
 * `URL.revokeObjectURL` is until the page is closed. The URL is therefore revoked after [OBJECT_URL_LIFETIME]. The page
 * cannot learn when the browser has begun to read the `Blob`, and a download that has not begun by then fails, so the
 * wait is far longer than even a slow browser takes; a download under way when it ends carries on. It is a timer of the
 * page, not of the caller's coroutine, which may be cancelled as soon as its dialog closes.
 *
 * A caller that is cancelled already gets its `CancellationException`, and no download begins.
 */
internal suspend fun startBrowserDownload(bytes: ByteArray, fileName: String) {
	currentCoroutineContext().ensureActive()
	val parts = JsArray<JsAny?>().also { it[0] = bytes.toInt8Array() }
	val url = URL.createObjectURL(Blob(parts))
	window.setTimeout({ URL.revokeObjectURL(url); null }, OBJECT_URL_LIFETIME.inWholeMilliseconds.toInt())
	val link = document.createElement("a") as HTMLAnchorElement
	link.href = url
	link.download = fileName
	link.click()
}
