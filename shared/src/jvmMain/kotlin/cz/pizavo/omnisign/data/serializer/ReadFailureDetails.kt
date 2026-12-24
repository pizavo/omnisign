package cz.pizavo.omnisign.data.serializer

import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import org.snakeyaml.engine.v2.exceptions.Mark
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.ReaderException
import org.snakeyaml.engine.v2.scanner.StreamReader
import tools.jackson.core.JacksonException
import tools.jackson.core.TokenStreamLocation
import tools.jackson.core.exc.StreamConstraintsException
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.exc.MismatchedInputException
import javax.xml.stream.Location
import javax.xml.stream.XMLStreamException
import kotlin.jvm.optionals.getOrNull

/** Says why an error does not quote what stands at the place it names. */
private const val NOT_REPEATED = "What stands there is not repeated here, because it may be part of a password."

/**
 * What an error says of [failure], which parsing [text], a configuration document of [format], raised: the kind
 * of mistake and its place, in words of its own.
 *
 * The parsers quote what they stopped at, such as a line of the document, a word, or what stands behind a `&`
 * in XML, and that can be a part of the password in a URL without looking like one. So their words are never
 * passed on. Only a [YamlAliasException], whose words are OmniSign's own, is given as it is.
 */
internal fun parsingFailureDetails(failure: Throwable, format: ConfigFormat, text: String): String = when {
	failure is YamlAliasException -> failure.message.orEmpty()
	failure is StreamConstraintsException ->
		"The document is nested too deeply, or a name, a number or a text in it is too long."

	failure.cause is ReaderException ->
		"The document holds a character${at(text.placeOfUnreadableCharacter())} that a YAML file may not hold, such " +
			"as a control character. Delete it, or write it as an escape in double quotes, such as \\x01, and check " +
			"that the file is saved as UTF-8."

	failure is MismatchedInputException ->
		"The document goes on after its end${at(failure.location)}. It may hold one document only."

	else -> {
		val marks = failure.cause as? MarkedYamlEngineException
		val stopped = marks?.problemMark?.getOrNull()?.toLocation()
			?: (failure.cause as? XMLStreamException)?.location?.toLocation()
			?: (failure as? JacksonException)?.location
		val began = marks?.contextMark?.getOrNull()?.toLocation()?.takeIf { it.lineNr != stopped?.lineNr }
		invalidDocumentDetails(format, stopped, began)
	}
}

/**
 * What an error says of [failure], which binding a document that parses raised: the setting it is about, its
 * place, and the names it takes if it takes one of a few. The value there, which Jackson quotes, is left out.
 */
internal fun bindingFailureDetails(failure: Throwable): String {
	val setting = (failure as? JacksonException)?.path.orEmpty().toSetting()
	val place = (failure as? JacksonException)?.location
	if (failure is InvalidNullException) return missingValueDetails(setting, place)
	val accepted = (failure as? MismatchedInputException)?.targetType?.enumConstants?.map { (it as Enum<*>).name }
	return unfitValueDetails(setting, place, accepted.orEmpty())
}

/**
 * What an error says of a document that is not valid [format]: that the parser [stopped] there, in what
 * [began] at another line if that is known, and what to check.
 */
internal fun invalidDocumentDetails(
	format: ConfigFormat,
	stopped: TokenStreamLocation?,
	began: TokenStreamLocation? = null,
): String {
	val beginning = if (began == null) "" else ", in what begins${at(began)}"
	val check = when (format) {
		ConfigFormat.JSON -> "Check the quotes, the commas and the brackets."
		ConfigFormat.YAML -> "Check the indentation, the space after each colon, and the quotes, which a value with " +
			"special characters needs."

		ConfigFormat.XML ->
			"Check that every element is closed by its own name, and that & is written as &amp; and < as &lt;."
	}
	return "The document is not valid ${format.name}${at(stopped)}$beginning. $NOT_REPEATED $check"
}

/**
 * What an error says of a value at [place] that does not fit [setting], which takes one of [accepted] if that
 * is not empty. An empty [setting] stands for the whole document.
 */
internal fun unfitValueDetails(
	setting: String,
	place: TokenStreamLocation?,
	accepted: List<String> = emptyList(),
): String {
	if (setting.isEmpty()) return "The document holds no named settings: it is empty, a single value or a list."
	val expected = if (accepted.isEmpty()) "of the kind that belongs there" else "one of ${accepted.joinToString()}"
	return "The value of $setting${at(place)} is not $expected. $NOT_REPEATED"
}

/** What an error says of a document that holds, at [place], a setting its reader does not know. */
internal fun unknownSettingDetails(place: TokenStreamLocation?): String =
	"The document holds a setting${at(place)} that this version of OmniSign does not know."

/** What an error says of a document that has no value for [setting], whose block ends at [place]. */
internal fun missingValueDetails(setting: String, place: TokenStreamLocation?): String =
	"The document has no value for $setting${at(place)}, which needs one."

/**
 * These steps as the path of a setting, such as `profiles[...].validation.customTrustedLists[0]`. It holds only
 * names that a class of the configuration declares: what the document names an entry of a map is left out.
 */
private fun List<JacksonException.Reference>.toSetting(): String = joinToString("") { step ->
	when {
		step.propertyName == null -> "[${step.index}]"
		step.isKeyOfMap() -> "[...]"
		else -> ".${step.propertyName}"
	}
}.removePrefix(".")

/** Whether this step leads to an entry of a map, whose name the document chooses and no class declares. */
private fun JacksonException.Reference.isKeyOfMap(): Boolean {
	val holder = from()
	return Map::class.java.isAssignableFrom(holder as? Class<*> ?: holder.javaClass)
}

/** The line and the column of the character at [offset] in this text, both counted from one. */
internal fun String.placeAt(offset: Int): TokenStreamLocation {
	val lines = take(offset).lines()
	return TokenStreamLocation(null, offset.toLong(), lines.size, lines.last().length + 1)
}

/**
 * Where this text first holds a character that YAML does not take, or `null` when it holds none. The YAML parser
 * refuses it while it reads ahead and gives no line, and the place Jackson gives instead is the one it had parsed
 * up to, which may be many lines before. Surrogates are passed over: YAML takes every character that a pair of
 * them makes, and one alone cannot come from a file.
 */
private fun String.placeOfUnreadableCharacter(): TokenStreamLocation? =
	indices.firstOrNull { !this[it].isSurrogate() && !StreamReader.isPrintable(this[it].code) }?.let { placeAt(it) }

/** This mark, which counts lines and columns from zero, as a location, which counts them from one. */
private fun Mark.toLocation(): TokenStreamLocation = TokenStreamLocation(null, -1, line + 1, column + 1)

/**
 * This place of the XML parser, which counts lines from one and columns from zero, as a location, which counts
 * both from one. Jackson gives none for a mistake before the first element.
 */
private fun Location.toLocation(): TokenStreamLocation = TokenStreamLocation(null, -1, lineNumber, columnNumber + 1)

/** [place] as words to append, or nothing when it is not known. */
private fun at(place: TokenStreamLocation?): String =
	if (place == null || place.lineNr < 1) "" else " at line ${place.lineNr}, column ${place.columnNr}"
