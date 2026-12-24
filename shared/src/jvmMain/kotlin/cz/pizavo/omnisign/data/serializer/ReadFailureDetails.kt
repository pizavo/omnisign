package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.text.shownInMessage
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import tools.jackson.core.JacksonException
import tools.jackson.core.TokenStreamLocation
import kotlin.jvm.optionals.getOrNull

/**
 * What an error says of [failure], which reading a configuration document raised, or `null` when it carries
 * no message.
 *
 * It is the message of [failure], unless that quotes a part of the document that may hold the credentials of
 * a URL. The YAML parser quotes the line it stopped at, so its error is given by the problem and the line
 * and column alone. Jackson quotes the value that does not fit its setting, so a message that holds a URL or
 * an `@` is replaced by one that names the setting and the place.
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
		else -> {
			val jackson = failure as? JacksonException
			"The value${settingOf(jackson)}${placeOf(jackson?.location)} is not of the kind that belongs there. It is " +
					"not repeated here, because a URL may hold a password."
		}
	}
}

/** The path of the setting [failure] is about, as words to append, or nothing when it names none. */
private fun settingOf(failure: JacksonException?): String {
	val path = failure?.path.orEmpty()
		.joinToString("") { step -> step.propertyName?.let { ".$it" } ?: "[${step.index}]" }
		.removePrefix(".")
	return if (path.isEmpty()) "" else " of ${shownInMessage(path)}"
}

/** [location] as words to append, or nothing when it is not known. */
private fun placeOf(location: TokenStreamLocation?): String =
	if (location == null || location.lineNr < 1) "" else " at line ${location.lineNr}, column ${location.columnNr}"
