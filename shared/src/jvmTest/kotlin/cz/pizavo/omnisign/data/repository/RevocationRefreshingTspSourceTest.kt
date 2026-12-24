package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException

/**
 * Verifies that a [RevocationRefreshingTspSource] passes on the timestamps of its source, and has revocation data
 * fetched again after each, but not after a request that brought none.
 */
class RevocationRefreshingTspSourceTest : FunSpec({

	val url = "http://ca.example/list.crl"
	val digest = byteArrayOf(1, 2, 3)

	test("a timestamp is passed on, and revocation data is fetched again after it") {
		val downloads = RevocationDownloadBudget()
		val timestamp = TimestampBinary(byteArrayOf(4, 5, 6))
		val source = TSPSource { algorithm, bytes ->
			algorithm shouldBe DigestAlgorithm.SHA512
			bytes shouldBeSameInstanceAs digest
			timestamp
		}
		downloads.fetch(url) { byteArrayOf(1) }

		RevocationRefreshingTspSource(source, downloads)
			.getTimeStampResponse(DigestAlgorithm.SHA512, digest) shouldBeSameInstanceAs timestamp

		downloads.fetch(url) { byteArrayOf(2) } shouldBe byteArrayOf(2)
	}

	test("a timestamp server that fails leaves the revocation data as it was") {
		val downloads = RevocationDownloadBudget()
		downloads.fetch(url) { byteArrayOf(1) }

		shouldThrow<IOException> {
			RevocationRefreshingTspSource({ _, _ -> throw IOException("busy") }, downloads)
				.getTimeStampResponse(DigestAlgorithm.SHA256, digest)
		}

		downloads.fetch(url) { error("asked again") } shouldBe byteArrayOf(1)
	}
})
