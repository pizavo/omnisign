@file:OptIn(ExperimentalSerializationApi::class)

package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.text.LEFT_OUT_OF_URL
import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInMessage
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonDecodingException
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import tools.jackson.core.JacksonException
import kotlin.jvm.optionals.getOrNull

/** What kotlinx.serialization writes for the key of a map in a path when its errors do not quote the document. */
private const val KEY_LEFT_OUT = "<debug info disabled>"

/**
 * What an error says of [failure], which reading a configuration document raised, or `null` when it carries
 * no message.
 *
 * It is the message of [failure], unless that quotes a part of the document that may hold the credentials of
 * a URL. The YAML parser quotes the line it stopped at, so its error is given by the problem and the line
 * and column alone. Jackson and kotlinx.serialization quote the value that does not fit its setting, so a
 * message that holds a URL or an `@` is replaced by one that names the setting and the place.
 */
internal fun readFailureDetails(failure: Throwable): String? {
	val message = failure.message
	val yaml = generateSequence(failure) { it.cause }.firstNotNullOfOrNull { it as? MarkedYamlEngineException }
	return when {
		yaml != null -> {
			val mark = yaml.problemMark.getOrNull() ?: yaml.contextMark.getOrNull()
			listOfNotNull(yaml.problem ?: yaml.context, mark?.let { "line ${it.line + 1}, column ${it.column + 1}" })
				.joinToString(" at ")
		}

		message == null || ("://" !in message && '@' !in message) -> message
		else -> "The value${settingOf(failure)}${placeOf(failure)} is not of the kind that belongs there. It is " +
				"not repeated here, because a URL may hold a password."
	}
}

/**
 * The path of the setting [failure] is about, as words to append, or nothing when it names none. A name in the
 * path that holds a URL is shown without its credentials ([shownCredentialKey]).
 */
private fun settingOf(failure: Throwable): String {
	val path = when (failure) {
		is JacksonException -> failure.path.orEmpty()
			.joinToString("") { step -> step.propertyName?.let { ".${shownCredentialKey(it)}" } ?: "[${step.index}]" }
			.removePrefix(".")

		is SerializationException -> failure.jsonPath()
		else -> ""
	}
	return if (path.isEmpty()) "" else " of ${shownInMessage(path)}"
}

/**
 * The path to the setting that this failure of kotlinx.serialization is about, or nothing when it is about
 * the whole document. Only the message holds it, after the value it quotes, where an enum has no such name:
 * `... with name '...' at path $.global.defaultHashAlgorithm`.
 */
private fun SerializationException.jsonPath(): String =
	message.orEmpty().substringAfterLast(" at path", missingDelimiterValue = "")
		.lineSequence().first()
		.substringAfter("$.", missingDelimiterValue = "")
		.replace(KEY_LEFT_OUT, LEFT_OUT_OF_URL)

/** Where in the document [failure] was raised, as words to append, or nothing when it is not known. */
private fun placeOf(failure: Throwable): String {
	val location = (failure as? JacksonException)?.location
	return when {
		location != null && location.lineNr >= 1 -> " at line ${location.lineNr}, column ${location.columnNr}"
		failure is JsonDecodingException && failure.offset >= 0 -> " at offset ${failure.offset}"
		else -> ""
	}
}
