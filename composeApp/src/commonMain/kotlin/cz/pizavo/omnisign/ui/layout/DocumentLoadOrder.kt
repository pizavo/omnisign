package cz.pizavo.omnisign.ui.layout

/**
 * Keeps the loads that put a document into the viewer in order, so that the document the user asked for last is the
 * one that stays: documents are read off the UI thread, where a long one opened first can finish after a short one
 * opened later.
 *
 * Every load calls [start] as it begins, and shows its document or reports its failure only while it is still the
 * newest. The shell starts its loads and shows their documents on the UI thread, so nothing here is synchronized.
 */
class DocumentLoadOrder {

	/**
	 * The number of loads started so far.
	 */
	private var started = 0

	/**
	 * Starts a load, which is the newest one from now on.
	 *
	 * @return Tells, whenever it is called, whether no other load has started since.
	 */
	fun start(): () -> Boolean {
		val own = ++started
		return { own == started }
	}
}
