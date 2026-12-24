package cz.pizavo.omnisign.data.repository

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * How much revocation data [DssServiceFactory]'s verifiers fetch for one document operation; see
 * [RevocationDownloadBudget].
 *
 * `jvmRepositoryModule` binds [FOR_OWN_DOCUMENTS], for the desktop app and the CLI. The server overrides the
 * binding with [FOR_ANYONES_DOCUMENTS], because one operation of its callers must not keep it, and the servers
 * of the certificate authorities, busy for long.
 *
 * Both leave an honest document room. A contract with forty signatures, each with a timestamp, and yearly
 * archive timestamps on top names about fifty signers and timestamp servers and a dozen authorities, which share
 * their revocation lists. DSS asks an OCSP responder for each certificate first and falls back to the list, so
 * such a contract takes about a hundred requests, twice that where half of the responders fail. A public
 * responder answers in a fraction of a second, a slow one in two or three. A list is a few kilobytes to a few
 * megabytes, the largest in public use some tens of them.
 *
 * @property maxTime Limit on the time spent on requests in all.
 * @property maxRequests Limit on the number of requests.
 * @property maxBytes Limit on the size of everything the servers send in answer. The answers are kept in memory
 *   while the operation runs.
 */
data class RevocationDownloadLimits(val maxTime: Duration, val maxRequests: Int, val maxBytes: Long) {

	companion object {
		private const val MEBIBYTE = 1024L * 1024

		/**
		 * The limits for the user's own documents: many times what the largest contract takes. They only end an
		 * operation that would not come to an end in a reasonable time.
		 */
		val FOR_OWN_DOCUMENTS = RevocationDownloadLimits(15.minutes, maxRequests = 2_000, maxBytes = 256 * MEBIBYTE)

		/**
		 * The limits for documents that anyone may send: a hundred requests to responders that take three
		 * seconds each fit into the time, and ten lists of twelve megabytes into the size.
		 */
		val FOR_ANYONES_DOCUMENTS = RevocationDownloadLimits(5.minutes, maxRequests = 500, maxBytes = 128 * MEBIBYTE)
	}
}
