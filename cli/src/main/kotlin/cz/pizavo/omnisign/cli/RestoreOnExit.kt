package cz.pizavo.omnisign.cli

/**
 * Runs [restore] once: when closed, or from a shutdown hook if the JVM exits first, as it does on Ctrl+C while a read
 * that [restore] is to follow is still waiting.
 *
 * @param restore What to run, such as turning the echo of a terminal back on.
 */
internal class RestoreOnExit(private val restore: AutoCloseable) : AutoCloseable {

	/** Whether [restore] has run. */
	private var restored = false

	/** The shutdown hook that runs [restore] if the JVM exits before this is closed. */
	internal val hook = Thread { restoreOnce() }

	init {
		Runtime.getRuntime().addShutdownHook(hook)
	}

	/**
	 * Run [restore] unless the shutdown hook has, and remove the hook.
	 */
	override fun close() {
		restoreOnce()
		try {
			Runtime.getRuntime().removeShutdownHook(hook)
		} catch (_: IllegalStateException) {
		}
	}

	/**
	 * Run [restore] unless it has run already.
	 */
	@Synchronized
	private fun restoreOnce() {
		if (restored) return
		restored = true
		restore.close()
	}
}
