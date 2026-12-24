package cz.pizavo.omnisign.ui.platform

/**
 * A way in which a browser can refuse the app its `sessionStorage`.
 */
internal enum class StorageRefusal {
	/** Any access throws, as in a browser set to block the data of sites. */
	ACCESS,

	/** The storage is there, but reading from it throws. */
	READING,

	/** The storage is there, but writing to it throws, as in a browser that has no room for more. */
	WRITING;

	/**
	 * Run [block] while the browser refuses the app its `sessionStorage` in this way, and let the app reach it again
	 * afterwards.
	 *
	 * @param block What to run while the storage is refused.
	 * @return What [block] answered.
	 */
	suspend fun <T> during(block: suspend () -> T): T = when (this) {
		ACCESS -> withStorageRefused("sessionStorage") { block() }
		READING -> withStorageCallsRefused("getItem", "SecurityError") { block() }
		WRITING -> withStorageCallsRefused("setItem", "QuotaExceededError") { block() }
	}
}
