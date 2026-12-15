package cz.pizavo.omnisign.data.serializer

import com.ctc.wstx.io.WstxInputData
import tools.jackson.dataformat.xml.XmlNameProcessor
import kotlin.io.encoding.Base64

/**
 * Writes a configuration's map keys, such as profile, trusted-list draft and renewal job names, as
 * XML element names that the import reads back, whatever they hold.
 *
 * Jackson writes the key of a map as the name of the element that holds its value. A key the XML
 * reader refuses as an element name, one that starts with a digit or holds a space, `&`, `/`, `(`, or
 * a colon, which the namespace-aware reader takes for an undeclared prefix, used to give an export
 * that could not be imported. This processor writes such a name as [PREFIX] followed by its UTF-8
 * bytes in unpadded URL-safe Base64, which is always an element name, and reads it back. It is the
 * scheme of Jackson's own `XmlNameProcessors.newBase64Processor()`, which asks only for ASCII names
 * and lets a colon through.
 *
 * A name the reader accepts, which is how Woodstox reads an XML 1.0 document with namespaces, is
 * written as it is, so that an export imports into an older build unless it holds a name that no build
 * could read before. The exception is a name that itself starts with [PREFIX], which is encoded so
 * that it does not read back decoded. A name whose rest is not UTF-8 text in unpadded URL-safe Base64,
 * which this processor never writes, is read as it stands. One whose rest is, in an export written before
 * this processor existed, which wrote every name as it stood, reads back as the name its rest encodes.
 */
class ConfigXmlNameProcessor : XmlNameProcessor {

	override fun encodeName(name: XmlNameProcessor.XmlName) {
		val localPart = name.localPart
		if (!isElementName(localPart) || localPart.startsWith(PREFIX)) {
			name.localPart = PREFIX + BASE64.encode(localPart.encodeToByteArray())
		}
	}

	override fun decodeName(name: XmlNameProcessor.XmlName) {
		val localPart = name.localPart
		if (localPart.startsWith(PREFIX)) {
			name.localPart = runCatching {
				BASE64.decode(localPart.removePrefix(PREFIX)).decodeToString(throwOnInvalidSequence = true)
			}.getOrDefault(localPart)
		}
	}

	/**
	 * Whether the reader the import uses, Woodstox reading an XML 1.0 document with namespaces, accepts
	 * [name] as the local name of an element.
	 */
	private fun isElementName(name: String): Boolean =
		name.isNotEmpty() &&
			WstxInputData.isNameStartChar(name.first(), true, false) &&
			name.drop(1).all { WstxInputData.isNameChar(it, true, false) }

	private companion object {
		/** What an encoded name starts with: the prefix Jackson's own Base64 name processor uses. */
		const val PREFIX = "base64_tag_"

		/** The encoding of the name after [PREFIX]. */
		val BASE64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
	}
}
