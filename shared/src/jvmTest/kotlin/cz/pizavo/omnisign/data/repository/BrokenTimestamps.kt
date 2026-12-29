package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.x509.tsp.TSPSource

/**
 * The ways to put a document timestamp on a document that does not verify, although it brings the certificate of
 * [server], by what is wrong with it. Each says that it was made [age] days ago. Nobody needs the key of the server for
 * any of them:
 *
 * - The server made it for something else.
 * - Somebody else signed it.
 * - The server made it for no data at all, and it says that it covers more than there is. DSS takes such a timestamp
 *   for one of the empty document.
 * - The server made it for this document, and it says that it covers a byte more than it does.
 */
internal fun RevocationLab.brokenTimestamps(server: TestPki.Leaf, age: Int = 0): Map<String, (ByteArray) -> ByteArray> {
	val genuine = timestampsBy(server, day(-age))

	/** A document with a timestamp on it that the server made for [data]. */
	fun ByteArray.withTimestampOf(data: ByteArray): ByteArray = timestamped(
		this,
		TSPSource { algorithm, _ -> genuine.getTimeStampResponse(algorithm, DSSUtils.digest(algorithm, data)) },
		alone = true,
	)

	return mapOf(
		"made for something else" to { it.withTimestampOf("something else".encodeToByteArray()) },
		"signed by somebody else" to
			{ timestamped(it, timestampsBy(server.copy(privateKey = newKey().private), day(-age)), alone = true) },
		"made for no data" to { it.withTimestampOf(ByteArray(0)).withClaimedLength(more = 1_000_000) },
		"with another length" to { timestamped(it, genuine, alone = true).withClaimedLength(more = 1) },
	)
}

/**
 * [document] with a document timestamp that came without the certificate of its server, says that this is the one of
 * [named], and was not signed with the key of that. It says that it was made [age] days ago.
 */
internal fun RevocationLab.withMisnamedTimestamp(document: ByteArray, named: TestPki.Leaf, age: Int = 0): ByteArray =
	timestamped(document, timestampsBy(named.copy(privateKey = newKey().private), day(-age)), alone = true)
		.withoutCertificates()
