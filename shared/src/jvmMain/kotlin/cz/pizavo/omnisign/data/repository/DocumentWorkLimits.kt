package cz.pizavo.omnisign.data.repository

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * How much computing time one document operation may take; see [DocumentWork].
 *
 * `jvmRepositoryModule` binds [FOR_OWN_DOCUMENTS], for the desktop app and the CLI. The server overrides the
 * binding with [FOR_ANYONES_DOCUMENTS], because it checks several documents at once at most, and one of them
 * must not keep a place for long.
 *
 * Both leave an honest document room. A signature takes about a tenth of a second to check, and a contract with
 * twenty signatures and ten archive timestamps, which carries about a hundred certificates and sixty revocation
 * lists and answers, less than twenty seconds.
 *
 * @property maxTime Limit on the computing time.
 */
data class DocumentWorkLimits(val maxTime: Duration) {

	companion object {
		/**
		 * The limits for the user's own documents: they only end an operation that would not come to an end in a
		 * reasonable time.
		 */
		val FOR_OWN_DOCUMENTS = DocumentWorkLimits(15.minutes)

		/** The limits for documents that anyone may send, three times what the contract described above takes. */
		val FOR_ANYONES_DOCUMENTS = DocumentWorkLimits(1.minutes)
	}
}
