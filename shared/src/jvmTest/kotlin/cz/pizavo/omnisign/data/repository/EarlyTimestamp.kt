package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.spi.DSSUtils

/**
 * [document] with a document timestamp that [server] made for it and for [next], which is not in there. So it does not
 * verify, unless somebody writes just that at the end of the document.
 */
internal fun RevocationLab.withEarlyTimestamp(document: ByteArray, server: TestPki.Leaf, next: String): ByteArray {
	val source = timestampsBy(server, day(0))
	val text = timestamped(document, source, alone = true).withClaimedLength(more = next.length)
		.toString(Charsets.ISO_8859_1)
	val token = Regex("(?<=/Contents <)[0-9A-Fa-f]+").findAll(text).last().range
	val covered = text.removeRange(token.first - 1..token.last + 1) + next
	val digest = DSSUtils.digest(DigestAlgorithm.SHA256, covered.toByteArray(Charsets.ISO_8859_1))
	val early = source.getTimeStampResponse(DigestAlgorithm.SHA256, digest).bytes.toHexString()
	return text.replaceRange(token, early.padEnd(token.count(), '0')).toByteArray(Charsets.ISO_8859_1)
}
