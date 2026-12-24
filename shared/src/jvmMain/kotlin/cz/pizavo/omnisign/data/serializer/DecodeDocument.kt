package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecodingException
import tools.jackson.core.TokenStreamLocation

/** What kotlinx.serialization writes for the key of a map in a path when its errors do not quote the document. */
private const val KEY_LEFT_OUT = "<debug info disabled>"

/** How kotlinx.serialization begins its message for a name that the class it reads does not have. */
private const val UNKNOWN_KEY = "Encountered an unknown key '"

/**
 * The value that [text], a file OmniSign wrote, holds, as [Json.decodeFromString] reads it with [deserializer].
 *
 * An error of kotlinx.serialization quotes the value that does not fit its setting, and the word or the
 * character it stopped at, which may be a part of the password in a URL. This throws an exception in its place
 * that says what is wrong and where in words of its own, and carries no cause, so that a caller may show it or
 * log it with its stack trace. The setting it names leaves out what the file names an entry of a map, for which
 * this [Json] must have [exceptionsWithDebugInfo][kotlinx.serialization.json.JsonBuilder.exceptionsWithDebugInfo]
 * turned off.
 *
 * @throws SerializationException when [text] is not valid JSON or holds something else than [deserializer] reads.
 */
internal fun <T> Json.decodeDocument(deserializer: DeserializationStrategy<T>, text: String): T = try {
	decodeFromString(deserializer, text)
} catch (e: SerializationException) {
	throw SerializationException(failureDetails(e, text))
}

/**
 * What an error says of [failure], which decoding [text] raised. The same exception stands for a text that is not
 * valid JSON and for a value of another kind than its setting takes, so [text] is parsed once more to tell them
 * apart.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun Json.failureDetails(failure: SerializationException, text: String): String {
	val syntaxError = runCatching { parseToJsonElement(text) }.exceptionOrNull()
	val setting = failure.setting()
	return when {
		syntaxError != null -> invalidDocumentDetails(ConfigFormat.JSON, text.placeOf(syntaxError))
		(failure as? JsonDecodingException)?.shortMessage.orEmpty().startsWith(UNKNOWN_KEY) ->
			unknownSettingDetails(text.placeOf(failure))

		failure is MissingFieldException -> {
			val missing = failure.missingFields.joinToString()
			missingValueDetails(if (setting.isEmpty()) missing else "$setting.$missing", place = null)
		}

		else -> unfitValueDetails(setting, text.placeOf(failure))
	}
}

/**
 * The path to the setting that this failure is about, such as `profiles[...].hashAlgorithm`, or nothing when it
 * is about the whole document. An exception without a property for it ends its message with the path, after
 * the value it quotes: `... with name '...' at path $.global.defaultHashAlgorithm`.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun SerializationException.setting(): String {
	val path = (this as? JsonDecodingException)?.path
		?: message.orEmpty().substringAfterLast(" at path", missingDelimiterValue = "")
	return path.substringAfter('$', missingDelimiterValue = "").removePrefix(".").replace(KEY_LEFT_OUT, LEFT_OUT_OF_URL)
}

/** The line and the column of this text at which [failure] was raised, or `null` when it does not say. */
@OptIn(ExperimentalSerializationApi::class)
private fun String.placeOf(failure: Throwable): TokenStreamLocation? {
	val offset = (failure as? JsonDecodingException)?.offset ?: return null
	return if (offset < 0) null else placeAt(offset)
}
