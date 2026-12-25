package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.client.http.MemoryDataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/**
 * Verifies that [TrustedListCacheLoader] caches trusted lists and nothing else. A download that is none fails
 * where the copy is a trusted list, and is handed on where no copy is one; either way the cache stays as it
 * was. A web page, half a list, other XML, a document with a DTD and one of an unreasonable size are no
 * trusted lists. A list whose signature cannot be right is one, as is a list of trusted lists. The failure
 * names the list without the credentials its address may hold.
 *
 * A list takes the place of the copy in one step, so a program that is reading the copy meanwhile reads the old
 * list to its end. A list that cannot be stored fails too where the copy is a trusted list, which stays as it was,
 * and is handed on where no copy is one. Either way the reason is told without the credentials, which the path of
 * the copy spells out. A copy that cannot be read counts as a trusted list.
 *
 * Every download comes from memory and every copy lies in a directory of the test's own.
 */
class TrustedListCacheLoaderTest : FunSpec({

	val address = "https://tl.omnisign.test/list.xml"
	val namespace = "http://uri.etsi.org/02231/v2#"
	val windows = System.getProperty("os.name").startsWith("Windows")

	/** A trusted list, as far as a loader can tell, that holds [content]. */
	fun trustedList(content: String = "") =
		"<TrustServiceStatusList xmlns=\"$namespace\">$content</TrustServiceStatusList>"

	/** Download the list at [url] again through [loader] while its address supplies [supplied]. */
	fun download(loader: TrustedListCacheLoader, supplied: ByteArray, url: String = address): ByteArray =
		loader.run {
			setDataLoader(MemoryDataLoader(mapOf(url to supplied)))
			setCacheExpirationTime(0)
			DSSUtils.toByteArray(getDocument(url))
		}

	/** Download the list at [url] again into [cacheDir] while its address supplies [supplied]. */
	fun download(cacheDir: File, supplied: ByteArray, url: String = address): ByteArray =
		download(TrustedListCacheLoader(cacheDir), supplied, url)

	/** A loader over [cacheDir] that cannot store a list there: [failure] makes what is thrown of the copy's path. */
	fun loaderThatCannotStore(cacheDir: File, failure: (String) -> IOException) =
		TrustedListCacheLoader(cacheDir) { copy: Path, _: ByteArray -> throw failure("$copy") }

	/** A loader over [cacheDir], which holds what it can, that finds no room to store a list there. */
	fun loaderWithoutRoom(cacheDir: File) = loaderThatCannotStore(cacheDir) { copy ->
		FileSystemException(copy, null, "No space left on device")
	}

	/** The one copy in [cacheDir]. */
	fun copyFileIn(cacheDir: File): File = cacheDir.listFiles().orEmpty().single()

	/** The content of the one copy in [cacheDir]. */
	fun copyIn(cacheDir: File): String = copyFileIn(cacheDir).readText()

	/**
	 * Run [block] while [file] cannot be read: another program has it locked on Windows, and it has no read permission
	 * elsewhere, where a lock keeps nobody from reading.
	 */
	fun whileUnreadable(file: File, block: () -> Unit) {
		if (windows) {
			RandomAccessFile(file, "rw").use { it.channel.lock().use { block() } }
		} else {
			file.setReadable(false) shouldBe true
			try {
				block()
			} finally {
				file.setReadable(true)
			}
		}
	}

	/** Run [block] and return the messages [TrustedListCacheLoader] logged meanwhile. */
	fun messagesLoggedDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(TrustedListCacheLoader::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.map { it.formattedMessage }
	}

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
					"What was downloaded is no trusted list, so the last copy of the list is kept: $address"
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

	test("a download that is no trusted list is handed on, but not stored, where no copy is a trusted list") {
		noLists.forEach { (what, supplied) ->
			withClue(what) {
				val cacheDir = tempdir()

				download(cacheDir, supplied.encodeToByteArray()).decodeToString() shouldBe supplied
				cacheDir.listFiles().orEmpty().toList().shouldBeEmpty()

				FileCacheDataLoader().apply { setFileCacheDirectory(cacheDir) }
					.createFile(address, "Bad Gateway".encodeToByteArray())
				download(cacheDir, supplied.encodeToByteArray()).decodeToString() shouldBe supplied
				copyIn(cacheDir) shouldBe "Bad Gateway"

				download(cacheDir, trustedList().encodeToByteArray()).decodeToString() shouldBe trustedList()
				copyIn(cacheDir) shouldBe trustedList()
			}
		}
	}

	test("a program that is reading the copy while a list takes its place reads the old list to its end") {
		val cacheDir = tempdir()
		download(cacheDir, trustedList("before").encodeToByteArray())
		val copy = copyFileIn(cacheDir).inputStream()
		val read = CompletableFuture.supplyAsync {
			Thread.sleep(100)
			copy.use { it.readBytes().decodeToString() }
		}

		download(cacheDir, trustedList("after").encodeToByteArray())

		read.join() shouldBe trustedList("before")
		copyIn(cacheDir) shouldBe trustedList("after")
	}

	test("a list that cannot be stored fails and leaves the copy of a trusted list as it was") {
		val cacheDir = tempdir()
		val url = "https://user:secret@tl.omnisign.test/list.xml?key=token"
		download(cacheDir, trustedList("before").encodeToByteArray(), url)
		val failures = mapOf<String, (String) -> IOException>(
			"No space left on device" to { copy -> FileSystemException(copy, null, "No space left on device") },
			"AccessDeniedException" to { copy -> AccessDeniedException(copy) },
			"Stream closed" to { IOException("Stream closed") },
		)

		failures.forEach { (reason, failure) ->
			val messages = messagesLoggedDuring {
				shouldThrow<DSSExternalResourceException> {
					download(loaderThatCannotStore(cacheDir, failure), trustedList("after").encodeToByteArray(), url)
				}.message shouldBe "The new trusted list could not be cached ($reason), " +
					"so the last copy of the list is kept: https://...@tl.omnisign.test/list.xml?..."
			}

			messages.shouldBeEmpty()
			copyIn(cacheDir) shouldBe trustedList("before")
		}
	}

	test("a copy that cannot be read counts as a trusted list, so nothing is used in its place").config(
		enabledIf = { windows || System.getProperty("user.name") != "root" },
	) {
		val cacheDir = tempdir()
		download(cacheDir, trustedList("before").encodeToByteArray())

		whileUnreadable(copyFileIn(cacheDir)) {
			shouldThrow<IOException> { copyIn(cacheDir) }

			shouldThrow<DSSExternalResourceException> {
				download(cacheDir, "<html><body>Sign in</body></html>".encodeToByteArray())
			}.message shouldBe
				"What was downloaded is no trusted list, so the last copy of the list is kept: $address"
			shouldThrow<DSSExternalResourceException> {
				download(loaderWithoutRoom(cacheDir), trustedList("after").encodeToByteArray())
			}.message shouldBe "The new trusted list could not be cached (No space left on device), " +
				"so the last copy of the list is kept: $address"
		}

		copyIn(cacheDir) shouldBe trustedList("before")
	}

	test("a list that cannot be stored is handed on where no copy is a trusted list, and the log says why") {
		val url = "https://user:secret@tl.omnisign.test/list.xml?key=token"
		val copies = mapOf<String, (File) -> Unit>(
			"no copy" to {},
			"a copy that is no trusted list" to { it.writeText("Bad Gateway") },
			"a directory where the copy belongs" to { it.mkdirs() },
		)

		copies.forEach { (what, prepare) ->
			withClue(what) {
				val cacheDir = tempdir()
				prepare(File(cacheDir, DSSUtils.getNormalizedString(url)))

				messagesLoggedDuring {
					download(loaderWithoutRoom(cacheDir), trustedList().encodeToByteArray(), url)
						.decodeToString() shouldBe trustedList()
				} shouldBe listOf(
					"The trusted list at https://...@tl.omnisign.test/list.xml?... is used but could not be cached: " +
						"No space left on device"
				)
			}
		}
	}

	test("a list may have the most bytes a trusted list can have, but no more") {
		val cacheDir = tempdir()

		/**
		 * Download a trusted list of [size] bytes, most of them the blanks after it, without reading the copy: a
		 * list this large more than once in memory leaves little of what the test process has.
		 */
		fun downloadListOf(size: Int) {
			val list = trustedList().encodeToByteArray()
			val filled = list.copyOf(size).apply { fill(' '.code.toByte(), fromIndex = list.size) }
			TrustedListCacheLoader(cacheDir).run {
				setDataLoader(MemoryDataLoader(mapOf(address to filled)))
				setCacheExpirationTime(0)
				getDocument(address)
			}
		}

		downloadListOf(TrustedListCacheLoader.MAX_LIST_BYTES)
		shouldThrow<DSSExternalResourceException> { downloadListOf(TrustedListCacheLoader.MAX_LIST_BYTES + 1) }

		cacheDir.listFiles().orEmpty().single().length() shouldBe TrustedListCacheLoader.MAX_LIST_BYTES.toLong()
	}
})
