package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.client.http.MemoryDataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File

/**
 * Verifies that [TrustedListCacheLoader] stores what a list's address supplies over the cached copy,
 * unless that copy is a trusted list and the download is none, which fails and leaves the copy as it was.
 * A web page, half a list, other XML, a document with a DTD and one of an unreasonable size are no
 * trusted lists. A list whose signature cannot be right is one, as is a list of trusted lists. The failure
 * names the list without the credentials its address may hold.
 *
 * Every download comes from memory and every copy lies in a directory of the test's own.
 */
class TrustedListCacheLoaderTest : FunSpec({

	val address = "https://tl.omnisign.test/list.xml"
	val namespace = "http://uri.etsi.org/02231/v2#"

	/** A trusted list, as far as a loader can tell, that holds [content]. */
	fun trustedList(content: String = "") =
		"<TrustServiceStatusList xmlns=\"$namespace\">$content</TrustServiceStatusList>"

	/** Download the list at [url] again into [cacheDir] while its address supplies [supplied]. */
	fun download(cacheDir: File, supplied: ByteArray, url: String = address): ByteArray =
		TrustedListCacheLoader().run {
			setDataLoader(MemoryDataLoader(mapOf(url to supplied)))
			setFileCacheDirectory(cacheDir)
			setCacheExpirationTime(0)
			DSSUtils.toByteArray(getDocument(url))
		}

	/** The content of the one copy in [cacheDir]. */
	fun copyIn(cacheDir: File): String = cacheDir.listFiles().orEmpty().single().readText()

	/** What is no trusted list, by what it is. */
	val noLists = mapOf(
		"a web page" to "<!DOCTYPE html><html><body>Sign in<br></body></html>",
		"a well-formed web page" to "<html><body>Moved</body></html>",
		"no XML" to "Service Unavailable",
		"half a list" to trustedList("<SchemeInformation/>").dropLast(30),
		"another element of a list" to "<SchemeInformation xmlns=\"$namespace\"/>",
		"a list's element in no namespace" to "<TrustServiceStatusList/>",
		"a list's element in another namespace" to "<TrustServiceStatusList xmlns=\"https://omnisign.test/\"/>",
		"a list with a DTD" to "<!DOCTYPE TrustServiceStatusList [<!ENTITY name \"value\">]>${trustedList("&name;")}",
		"a list after a blank line, which DSS does not read" to "\n${trustedList()}",
	)

	test("a download that is no trusted list fails and leaves the copy of one as it was") {
		noLists.forEach { (what, supplied) ->
			withClue(what) {
				val cacheDir = tempdir()
				download(cacheDir, trustedList("good").encodeToByteArray())

				val failure = shouldThrow<DSSExternalResourceException> {
					download(cacheDir, supplied.encodeToByteArray())
				}

				failure.message shouldBe
					"What was downloaded is no trusted list, so the last copy of the list stays in use: $address"
				copyIn(cacheDir) shouldBe trustedList("good")
			}
		}
	}

	test("the failure leaves the credentials out of the address it names") {
		val cacheDir = tempdir()
		val url = "https://user:secret@tl.omnisign.test/list.xml?key=token"
		download(cacheDir, trustedList().encodeToByteArray(), url)

		val message = shouldThrow<DSSExternalResourceException> {
			download(cacheDir, "Forbidden".encodeToByteArray(), url)
		}.message.toString()

		message.substringAfterLast(": ") shouldBe "https://...@tl.omnisign.test/list.xml?..."
		message shouldNotContain "secret"
		message shouldNotContain "token"
	}

	test("a trusted list replaces the copy, whatever it says and whatever its signature") {
		val euType = "<TSLType>http://uri.etsi.org/TrstSvc/TrustedList/TSLType/EUlistofthelists</TSLType>"
		val lists = mapOf(
			"a list with a signature that cannot be right" to
				trustedList("<Signature xmlns=\"http://www.w3.org/2000/09/xmldsig#\">wrong</Signature>"),
			"a list of trusted lists" to trustedList("<SchemeInformation>$euType</SchemeInformation>"),
			"a list with a prefix and an XML declaration" to
				"<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tl:TrustServiceStatusList xmlns:tl=\"$namespace\"/>",
			"a list with a byte order mark" to "\uFEFF${trustedList()}",
		)

		lists.forEach { (what, supplied) ->
			withClue(what) {
				val cacheDir = tempdir()
				download(cacheDir, trustedList("before").encodeToByteArray())

				download(cacheDir, supplied.encodeToByteArray()).decodeToString() shouldBe supplied
				copyIn(cacheDir) shouldBe supplied
			}
		}
	}

	test("whatever the address supplies is stored where there is no copy, or one that is no trusted list") {
		noLists.forEach { (what, supplied) ->
			withClue(what) {
				val cacheDir = tempdir()

				download(cacheDir, supplied.encodeToByteArray()).decodeToString() shouldBe supplied
				download(cacheDir, "Bad Gateway".encodeToByteArray()).decodeToString() shouldBe "Bad Gateway"
				copyIn(cacheDir) shouldBe "Bad Gateway"
				download(cacheDir, trustedList().encodeToByteArray()).decodeToString() shouldBe trustedList()
			}
		}
	}

	test("a list may have the most bytes a trusted list can have, but no more") {
		/** A trusted list of [size] bytes, most of them the blanks after it. */
		fun listOf(size: Int): ByteArray =
			trustedList().encodeToByteArray().let { list ->
				list.copyOf(size).apply { fill(' '.code.toByte(), fromIndex = list.size) }
			}
		val cacheDir = tempdir()

		download(cacheDir, listOf(TrustedListCacheLoader.MAX_LIST_BYTES)).size shouldBe
			TrustedListCacheLoader.MAX_LIST_BYTES
		shouldThrow<DSSExternalResourceException> {
			download(cacheDir, listOf(TrustedListCacheLoader.MAX_LIST_BYTES + 1))
		}

		cacheDir.listFiles().orEmpty().single().length() shouldBe TrustedListCacheLoader.MAX_LIST_BYTES.toLong()
	}
})
