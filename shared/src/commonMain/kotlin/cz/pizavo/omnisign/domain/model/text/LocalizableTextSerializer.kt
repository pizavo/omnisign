package cz.pizavo.omnisign.domain.model.text

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure

/**
 * Serializes a [LocalizableText] so that a reader which does not know a message's [MessageKey]
 * still shows the message, in English, rather than failing to read everything around it.
 *
 * The server and the web app are released apart, so a server may send a key that the web app it
 * serves was built without, and an enum constant a reader does not know fails the whole response
 * it is part of. A [LocalizableText.Keyed] message therefore travels with its English rendering
 * beside its key and arguments, and a reader that does not know the key reads the message as a
 * [LocalizableText.Literal] of that English. A keyed message without English, as a server built
 * before this serializer sends it, reads as its key followed by its arguments when the key is
 * unknown too.
 *
 * The form is the one the generated serializer of the sealed hierarchy gave it, a `type` that
 * names the subclass beside the subclass's properties, with `english` added to a keyed message.
 * A reader built before this serializer, which ignores the properties it does not know, therefore
 * reads each message it knows the key of as before.
 */
class LocalizableTextSerializer : KSerializer<LocalizableText> {

	override val descriptor: SerialDescriptor =
		buildClassSerialDescriptor("cz.pizavo.omnisign.domain.model.text.LocalizableText") {
			element<String>(TYPE)
			element<String>(KEY, isOptional = true)
			element<List<String>>(ARGS, isOptional = true)
			element<String>(ENGLISH, isOptional = true)
			element<String>(VALUE, isOptional = true)
		}

	override fun serialize(encoder: Encoder, value: LocalizableText) {
		encoder.encodeStructure(descriptor) {
			when (value) {
				is LocalizableText.Keyed -> {
					encodeStringElement(descriptor, TYPE_INDEX, KEYED_TYPE)
					encodeStringElement(descriptor, KEY_INDEX, value.key.name)
					encodeSerializableElement(descriptor, ARGS_INDEX, ARGS_SERIALIZER, value.args)
					encodeStringElement(descriptor, ENGLISH_INDEX, value.english())
				}

				is LocalizableText.Literal -> {
					encodeStringElement(descriptor, TYPE_INDEX, LITERAL_TYPE)
					encodeStringElement(descriptor, VALUE_INDEX, value.value)
				}
			}
		}
	}

	override fun deserialize(decoder: Decoder): LocalizableText = decoder.decodeStructure(descriptor) {
		var type: String? = null
		var key: String? = null
		var args = emptyList<String>()
		var english: String? = null
		var value: String? = null
		while (true) {
			when (val index = decodeElementIndex(descriptor)) {
				TYPE_INDEX -> type = decodeStringElement(descriptor, index)
				KEY_INDEX -> key = decodeStringElement(descriptor, index)
				ARGS_INDEX -> args = decodeSerializableElement(descriptor, index, ARGS_SERIALIZER)
				ENGLISH_INDEX -> english = decodeStringElement(descriptor, index)
				VALUE_INDEX -> value = decodeStringElement(descriptor, index)
				CompositeDecoder.DECODE_DONE -> break
				else -> throw SerializationException("Unexpected element $index in a LocalizableText")
			}
		}
		when (type) {
			KEYED_TYPE -> keyed(
				key ?: throw SerializationException("A keyed LocalizableText has no key"),
				args,
				english,
			)

			LITERAL_TYPE -> LocalizableText.Literal(
				value ?: throw SerializationException("A literal LocalizableText has no value"),
			)

			else -> english?.let { LocalizableText.Literal(it) }
				?: throw SerializationException("A LocalizableText of unknown type $type carries no English")
		}
	}

	/**
	 * The message named [name] with [args], or, when no [MessageKey] has that name, a literal of
	 * the [english] the writer rendered it in, or of the name and the arguments when it sent none.
	 */
	private fun keyed(name: String, args: List<String>, english: String?): LocalizableText =
		MessageKey.entries.firstOrNull { it.name == name }?.let { LocalizableText.Keyed(it, args) }
			?: LocalizableText.Literal(english ?: (listOf(name) + args).joinToString(", "))

	companion object {
		/** The property naming the subclass, as the generated serializer's class discriminator did. */
		private const val TYPE = "type"

		/** The property holding a keyed message's [MessageKey] name. */
		private const val KEY = "key"

		/** The property holding a keyed message's arguments. */
		private const val ARGS = "args"

		/** The property holding a keyed message's English rendering. */
		private const val ENGLISH = "english"

		/** The property holding a literal's text. */
		private const val VALUE = "value"

		/** The [TYPE] of a keyed message: the serial name the generated serializer gave [LocalizableText.Keyed]. */
		private const val KEYED_TYPE = "cz.pizavo.omnisign.domain.model.text.LocalizableText.Keyed"

		/** The [TYPE] of a literal: the serial name the generated serializer gave [LocalizableText.Literal]. */
		private const val LITERAL_TYPE = "cz.pizavo.omnisign.domain.model.text.LocalizableText.Literal"

		/** The index of [TYPE] in the descriptor. */
		private const val TYPE_INDEX = 0

		/** The index of [KEY] in the descriptor. */
		private const val KEY_INDEX = 1

		/** The index of [ARGS] in the descriptor. */
		private const val ARGS_INDEX = 2

		/** The index of [ENGLISH] in the descriptor. */
		private const val ENGLISH_INDEX = 3

		/** The index of [VALUE] in the descriptor. */
		private const val VALUE_INDEX = 4

		/** The serializer of a keyed message's arguments. */
		private val ARGS_SERIALIZER = ListSerializer(String.serializer())
	}
}
