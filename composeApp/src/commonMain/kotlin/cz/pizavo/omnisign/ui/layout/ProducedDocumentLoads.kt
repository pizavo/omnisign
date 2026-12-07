package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs the loads of the documents the Sign and Timestamp dialogs produce, which the shell loads into the viewer once
 * a dialog closes, and tells whether one is under way, so that a document the operating system asks to open waits
 * until the produced one is in rather than being replaced by it.
 *
 * @param scope The scope the loads run in, one that outlives the dialogs.
 */
class ProducedDocumentLoads(private val scope: CoroutineScope) {

	/**
	 * The number of loads started and not yet ended.
	 */
	private var running by mutableIntStateOf(0)

	/**
	 * Whether a load is under way: `true` from the moment [load] is called, before the load starts, until every load
	 * has ended, whether it finished, failed or was cancelled, even before it started.
	 */
	val loading: Boolean
		get() = running > 0

	/**
	 * Starts [block], the load of a produced document, in [scope], and counts it in [loading] until it ends.
	 *
	 * @param block Loads the produced document into the viewer and the panels.
	 */
	fun load(block: suspend () -> Unit) {
		running++
		scope.launch { block() }.invokeOnCompletion { running-- }
	}
}
