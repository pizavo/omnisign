package cz.pizavo.omnisign.domain.model.text

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * [LocalizableText] as the generated serializer of its sealed hierarchy wrote and read it before
 * [LocalizableTextSerializer], under the same serial names. It is the form a web app built before
 * that serializer reads, and the form a server built before it writes, which
 * [LocalizableTextSerializerTest] holds the new form to.
 */
@Serializable
sealed interface LegacyLocalizableText {

	/** A keyed message, as such a reader decodes it and such a writer encodes it. */
	@Serializable
	@SerialName("cz.pizavo.omnisign.domain.model.text.LocalizableText.Keyed")
	data class Keyed(val key: MessageKey, val args: List<String> = emptyList()) : LegacyLocalizableText

	/** A literal, as such a reader decodes it and such a writer encodes it. */
	@Serializable
	@SerialName("cz.pizavo.omnisign.domain.model.text.LocalizableText.Literal")
	data class Literal(val value: String) : LegacyLocalizableText
}
