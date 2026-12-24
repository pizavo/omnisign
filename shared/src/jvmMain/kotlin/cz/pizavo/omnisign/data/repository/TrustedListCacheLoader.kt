package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.text.shownUrl
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.xml.utils.DomUtils
import java.io.File

/**
 * The [FileCacheDataLoader] a trusted list is refreshed with, which keeps the cached copy of a list
 * when what its address supplies is no trusted list.
 *
 * DSS stores whatever it downloads over the cached copy, and only then looks at it. So the login page
 * of a network, an error page sent as a success or half a list would replace the last good copy, and
 * with it the trust of every later start that cannot refresh the list. Here such a download fails, as
 * one that reaches no server does: the copy stays as it was, DSS goes on with it, and the list is
 * reported as not refreshed.
 *
 * Only a trusted list is protected so. Where there is no copy, or one that is no trusted list, whatever
 * the address supplies is stored, as DSS does. Nor is a list judged by its signature, which DSS verifies
 * afterwards: a list with a bad one replaces the copy and is reported as such. A list of trusted lists,
 * such as the EU LOTL, and its pivots are trusted lists too.
 */
internal class TrustedListCacheLoader : FileCacheDataLoader() {

	/**
	 * The document at [url], downloaded again as [FileCacheDataLoader] decides.
	 *
	 * @throws DSSExternalResourceException also when the download is no trusted list while the cached copy
	 *   is one, with a message for the log that names the list as [shownUrl] shows it.
	 */
	override fun getDocument(url: String, refresh: Boolean): DSSDocument =
		try {
			super.getDocument(url, refresh)
		} catch (e: CopyKeptException) {
			throw DSSExternalResourceException("${e.message}: ${shownUrl(url)}", e)
		}

	/**
	 * Store [bytes] as the copy of the list at [urlString], unless they are no trusted list and the copy
	 * there is one.
	 */
	override fun createFile(urlString: String, bytes: ByteArray): File {
		val copy = getDocumentFromCache(urlString)
		if (copy != null && !isTrustedList(bytes) && isTrustedList(DSSUtils.toByteArray(copy))) {
			throw CopyKeptException()
		}
		return super.createFile(urlString, bytes)
	}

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

	/** Signals that a download was not stored because the copy it would have replaced is a trusted list. */
	private class CopyKeptException : DSSExternalResourceException(
		"What was downloaded is no trusted list, so the last copy of the list stays in use"
	)

	companion object {
		/** The most bytes a trusted list can have. The largest of the EU's have a few million. */
		internal const val MAX_LIST_BYTES = 64 * 1024 * 1024

		/** The name of a trusted list's root element (ETSI TS 119 612). */
		private const val LIST_ELEMENT = "TrustServiceStatusList"

		/** The namespace of a trusted list's root element (ETSI TS 119 612). */
		private const val LIST_NAMESPACE = "http://uri.etsi.org/02231/v2#"
	}
}
