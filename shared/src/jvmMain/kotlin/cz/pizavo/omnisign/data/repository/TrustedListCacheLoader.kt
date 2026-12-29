package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.file.replaceCachedCopy
import cz.pizavo.omnisign.domain.model.text.shownUrl
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.xml.utils.DomUtils
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.Path

private val logger = KotlinLogging.logger {}

/**
 * The [FileCacheDataLoader] a trusted list is refreshed with, which keeps the last good copy of each list
 * whatever the list's address supplies later.
 *
 * DSS stores whatever it downloads over the cached copy, and only then looks at it. So the login page
 * of a network, an error page sent as a success or half a list would replace the last good copy, and
 * with it the trust of every later start that cannot refresh the list. DSS also empties the copy before
 * it writes the new one, so a full disk would leave neither, and whoever reads the copy at that moment
 * would find half a list.
 *
 * Here only a trusted list is stored, and in one step ([replaceCachedCopy]), so that whoever reads the
 * copy finds the old list or the new one:
 *
 * - While the copy is a trusted list, a download that is none, or that cannot be stored, fails, as one that
 *   reaches no server does: DSS goes on with the copy, and the list is reported as not refreshed. A list
 *   that is not stored is not used either, because every later refresh and start reads the copy again and
 *   would go back to it without a word. A copy that cannot be read, as while another program has it locked,
 *   counts as a trusted list, since it may be one.
 * - Where no copy is one, DSS gets the download all the same: a trusted list that cannot be stored is used,
 *   and DSS says what is wrong with anything else. That is not stored, because DSS would take it for a young
 *   copy and not ask the address again until the refresh interval has passed.
 *
 * A list is not judged by its signature, which DSS verifies afterwards: a list with a bad one replaces the
 * copy and is reported as such. A list of trusted lists, such as the EU LOTL, and its pivots are trusted
 * lists too.
 *
 * @param cacheDirectory The directory of the copies, which is created if it does not exist.
 * @param store Puts a file with the given bytes in the place of the copy at the given path, in one step or not
 *   at all, as [replaceCachedCopy] does; specs pass one that fails.
 */
internal class TrustedListCacheLoader(
	private val cacheDirectory: File,
	private val store: (Path, ByteArray) -> Unit = { copy, bytes -> replaceCachedCopy(copy, bytes) },
) : FileCacheDataLoader() {

	init {
		setFileCacheDirectory(cacheDirectory)
	}

	/**
	 * The document at [url], downloaded again as [FileCacheDataLoader] decides, and held in memory when it
	 * was not stored.
	 *
	 * @throws DSSExternalResourceException also when the download is no trusted list or cannot be stored
	 *   while the cached copy is a trusted list or cannot be read, with a message for the log that says what is
	 *   wrong with the download and names the list as [shownUrl] shows it.
	 */
	override fun getDocument(url: String, refresh: Boolean): DSSDocument =
		try {
			super.getDocument(url, refresh)
		} catch (e: CopyKeptException) {
			throw DSSExternalResourceException("${e.message}: ${shownUrl(url)}", e)
		} catch (e: NotStoredException) {
			e.failure?.let { failure ->
				logger.warn { "The trusted list at ${shownUrl(url)} is used but could not be cached: ${failure.reason()}" }
			}
			InMemoryDocument(e.bytes)
		}

	/**
	 * Store [bytes] in one step as the copy of the list at [urlString], if they are a trusted list.
	 *
	 * @throws CopyKeptException when they are none or cannot be stored, and the copy is to be kept.
	 * @throws NotStoredException when they are none or cannot be stored, and no copy is to be kept.
	 */
	override fun createFile(urlString: String, bytes: ByteArray): File {
		if (!isTrustedList(bytes)) {
			throw if (isCopyToBeKept(urlString)) CopyKeptException("What was downloaded is no trusted list")
			else NotStoredException(bytes)
		}
		val file = copyOf(urlString)
		try {
			store(file.toPath(), bytes)
		} catch (e: IOException) {
			throw if (isCopyToBeKept(urlString)) CopyKeptException("The new trusted list could not be cached (${e.reason()})")
			else NotStoredException(bytes, e)
		}
		return file
	}

	/**
	 * Whether the copy of the list at [urlString] is a trusted list, or a file that cannot be read and so may be
	 * one.
	 */
	private fun isCopyToBeKept(urlString: String): Boolean {
		val copy = getDocumentFromCache(urlString) ?: return false
		val bytes = try {
			DSSUtils.toByteArray(copy)
		} catch (_: DSSException) {
			return copyOf(urlString).isFile
		}
		return isTrustedList(bytes)
	}

	/** The file a copy of the list at [urlString] is stored in. */
	private fun copyOf(urlString: String): File = File(cacheDirectory, DSSUtils.getNormalizedString(urlString))

	/**
	 * Whether [bytes] are a trusted list, as far as that shows without its schema and its signature: a
	 * well-formed XML document of at most [MAX_LIST_BYTES] whose root is the element of a trusted list.
	 *
	 * Whatever DSS refuses to read as a list is none here either: what does not start with the first
	 * element or the XML declaration, or has a DTD. DSS's parser also resolves no external entity.
	 */
	private fun isTrustedList(bytes: ByteArray): Boolean {
		if (bytes.size > MAX_LIST_BYTES || !DomUtils.startsWithXmlPreamble(bytes)) return false
		val root = try {
			DomUtils.buildDOM(bytes).documentElement
		} catch (_: DSSException) {
			return false
		}
		return root.localName == LIST_ELEMENT && root.namespaceURI == LIST_NAMESPACE
	}

	/**
	 * Why a copy could not be stored, for the log. The path of the copy is left out, since its name spells the
	 * address of the list, credentials included.
	 */
	private fun IOException.reason(): String =
		(if (this is FileSystemException) reason else message) ?: javaClass.simpleName

	/**
	 * Signals that a download was not stored, for the reason [reason] gives, and that the copy it would have
	 * replaced is kept (see [isCopyToBeKept]). It has no cause, since the message of a file system's failure
	 * names the path of the copy (see [reason]).
	 */
	private class CopyKeptException(reason: String) :
		DSSExternalResourceException("$reason, so the last copy of the list is kept")

	/**
	 * Signals that a download was not stored though it is to be used, as no copy is a trusted list.
	 *
	 * @property bytes What was downloaded.
	 * @property failure Why the trusted list could not be stored, or `null` when the download is none.
	 */
	private class NotStoredException(val bytes: ByteArray, val failure: IOException? = null) :
		DSSExternalResourceException("What was downloaded was not stored", failure)

	companion object {
		/**
		 * The most bytes a trusted list can have. The largest of the EU's have a few million. DSS takes in no more
		 * than 20 MB over `http`, so this counts for a list from any other address and for one in a local file.
		 */
		internal const val MAX_LIST_BYTES = 64 * 1024 * 1024

		/** The name of a trusted list's root element (ETSI TS 119 612). */
		private const val LIST_ELEMENT = "TrustServiceStatusList"

		/** The namespace of a trusted list's root element (ETSI TS 119 612). */
		private const val LIST_NAMESPACE = "http://uri.etsi.org/02231/v2#"
	}
}
