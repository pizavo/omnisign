package cz.pizavo.omnisign.data.service

/**
 * Stand-in for the JDK's `sun.security.smartcardio.PCSCTerminals` with the static members that
 * [PcscContextRecovery.resetContext] reaches by reflection, so that its specs never touch the real
 * smart-card stack.
 *
 * As in the JDK, the context field, the reader cache and `initContext()` are private statics of
 * the class, which the recovery can reach only after making them accessible; the specs use the
 * companion's accessors. The state is static, so a spec sets it before each test.
 */
class FakePcscTerminals {

	/**
	 * A reader cache that records, when it is emptied, whether the emptying thread held the
	 * monitor of the [FakePcscTerminals] class, which the JDK's `static synchronized
	 * implGetTerminal` takes before it caches a reader.
	 */
	class RecordingCache : HashMap<String, Any>() {

		/**
		 * Whether the last [clear] ran under the class monitor; `null` until the cache is emptied.
		 */
		@Volatile
		var clearedUnderClassMonitor: Boolean? = null

		override fun clear() {
			clearedUnderClassMonitor = Thread.holdsLock(FakePcscTerminals::class.java)
			super.clear()
		}
	}

	/**
	 * Stand-in for a `PCSCTerminals` without a reader cache, for the case in which the recovery
	 * cannot reach the cache after it has reset the context.
	 */
	class WithoutCache {

		companion object {

			/**
			 * The context handle, kept in a private static field of [WithoutCache].
			 */
			@Volatile
			var contextId: Long = 0L

			/**
			 * Establish the handle `9` when [contextId] is zero.
			 */
			@JvmStatic
			private fun initContext() {
				if (contextId == 0L) contextId = 9L
			}
		}
	}

	companion object {

		/**
		 * The context handle, kept in a private static field as `PCSCTerminals.contextId`; zero while
		 * no context is established.
		 */
		@Volatile
		var contextId: Long = 0L

		/**
		 * The handle the next `initContext()` establishes; zero makes it fail, as when the
		 * smart-card service is down.
		 */
		@Volatile
		var nextContextId: Long = 0L

		/**
		 * The reader cache, kept in a private static field as `PCSCTerminals.terminals`.
		 */
		val terminals: RecordingCache = RecordingCache()

		/**
		 * Establish [nextContextId] when [contextId] is zero, as the JDK's `initContext()` does, or
		 * fail when [nextContextId] is zero.
		 */
		@JvmStatic
		private fun initContext() {
			if (contextId != 0L) return
			check(nextContextId != 0L) { "SCARD_E_NO_SERVICE" }
			contextId = nextContextId
		}
	}
}
