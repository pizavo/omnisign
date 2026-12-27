package cz.pizavo.omnisign.data.repository

/**
 * What is known of the servers that made the document timestamps of a document.
 *
 * @property untrusted The timestamps that do harm, as nobody trusts their servers ([UntrustedTimestamp]).
 * @property isSettled Whether it is known of every timestamp who trusts its server. Nobody can tell while a certificate
 *   above the server is missing that could not be downloaded, and in a configuration that trusts nothing
 *   ([TrustSearch.Finding.Open]). Such a timestamp counts for now, but what is found out about the document meanwhile
 *   may be wrong tomorrow.
 * @property proofs The timestamps from before a certificate expired, for each signature of the document that verifies
 *   and whose certificate has expired by now, unless it has none. Signatures and timestamps go by their DSS
 *   identifiers.
 * @property lackOnlySeal Whether a signature needs the [untrusted] timestamps ([signaturesInNeedOf]), and an archive
 *   timestamp is all that they lack: the signatures of the document have, taken together, the revocation data about
 *   their servers, and an extension with all of them in sight gives it to each. The archive timestamp keeps what
 *   proves the signature beyond the end of their servers' certificates, as somebody may trust the servers only then.
 * @property leaveUndated Whether a signature, sound or not, has no timestamp but the [untrusted] ones. An extension
 *   that passes them over gives it one by the configured server first, and seals that one.
 */
internal data class TimestampTrust(
	val untrusted: List<UntrustedTimestamp>,
	val isSettled: Boolean,
	private val proofs: Map<String, Set<String>> = emptyMap(),
	val lackOnlySeal: Boolean = false,
	val leaveUndated: Boolean = false,
) {
	/**
	 * The signatures that need the timestamps [passedOver], by their DSS identifiers: their certificates have expired,
	 * and no other timestamp is from before that. Nobody can add one any more, so without these such a signature is
	 * lost for good, while with them it may be saved yet, once somebody trusts their servers.
	 */
	fun signaturesInNeedOf(passedOver: Set<String>): Set<String> = proofs.filterValues(passedOver::containsAll).keys

	/**
	 * The [untrusted] timestamps that an extension passes over which gives up the signatures [lost]: all of them, or
	 * none when another signature needs them ([signaturesInNeedOf]). Nor any when a signature needs them, given up or
	 * not, and they lack only the archive timestamp that a renewal adds ([lackOnlySeal]). Without them in sight, DSS
	 * would take that signature for one without a timestamp, and add another one for its sake.
	 */
	fun passedOverWith(lost: Set<String>): List<UntrustedTimestamp> =
		if (!lackOnlySeal && lost.containsAll(signaturesInNeedOf(untrusted.ids()))) untrusted else emptyList()

	companion object {

		/** What is known while nobody can tell whom the configuration trusts, so that every timestamp counts. */
		val UNKNOWN = TimestampTrust(emptyList(), isSettled = false)
	}
}
