package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.data.serializer.YamlAliasException
import cz.pizavo.omnisign.data.serializer.refuseYamlAliases
import cz.pizavo.omnisign.domain.model.value.Sensitive
import org.snakeyaml.engine.v2.exceptions.Mark
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonPointer
import tools.jackson.core.JsonToken
import tools.jackson.core.TokenStreamLocation
import tools.jackson.core.exc.InputCoercionException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.dataformat.yaml.YAMLFactory
import kotlin.jvm.optionals.getOrNull

/**
 * A document of the server's configuration, which [ServerConfigLoader] and [SigningConfigLoader] read
 * to a tree and bind to a class through it.
 *
 * Everything that goes wrong on the way is reported by a [ConfigLoadException] in words of its own. The
 * exceptions of Jackson and of its YAML parser quote the text they stopped at: the line of a syntax
 * error, or the value that does not fit its key, which by then may have come from the environment. They
 * are never passed on, not as a cause either. The message in their place names the file, the line and
 * the column and says what is expected there, and holds no value.
 *
 * What the parser takes for a key can be a part of a secret too, as `b` in `{password: a,b: c}`, whose
 * quotes are forgotten. So a message names only keys that the class the document is bound to has. An
 * unknown key, and one the file is free to choose, such as the name of a claim, is described by its
 * place and the block it stands in, and while the document is being parsed, before its keys are held
 * against that class, every key is.
 *
 * @param mapper The strict mapper the document is read with, a YAML or a JSON one.
 * @param text The document.
 * @param source What [text] was read from, named at the start of every message.
 */
internal class ConfigDocument(
	private val mapper: ObjectMapper,
	private val text: String,
	private val source: String,
) {

	/** Whether [mapper] reads YAML rather than JSON. */
	private val isYaml = mapper.tokenStreamFactory() is YAMLFactory

	/**
	 * Parse the document to a tree, whose `${NAME}` placeholders are as they stand in the file.
	 *
	 * @return The tree, or one that is null or missing when the document holds no configuration.
	 * @throws YamlAliasException when the document holds a YAML alias.
	 * @throws ConfigLoadException when it is not valid YAML or JSON, gives a key twice in one mapping,
	 *   or holds more than one document.
	 */
	fun readTree(): JsonNode? = try {
		mapper.refuseYamlAliases(text, source)
		mapper.readTree(text)
	} catch (e: YamlAliasException) {
		throw e
	} catch (e: RuntimeException) {
		throw ConfigLoadException(describeParsingFailure(e))
	}

	/**
	 * Bind [tree], the document with its placeholders expanded, to [type].
	 *
	 * @throws ConfigLoadException when it holds a key that [type] does not have, lacks a value that
	 *   [type] needs, or holds one that does not fit its key.
	 */
	fun <T> bind(tree: JsonNode, type: Class<T>): T = try {
		mapper.treeToValue(tree, type)
	} catch (e: RuntimeException) {
		throw ConfigLoadException(describeBindingFailure(e))
	}

	/**
	 * Say what [failure], thrown while the document was parsed, is about. A key given twice and a second
	 * document are the only failures Jackson reports there as a [MismatchedInputException], the second
	 * one outside every key.
	 */
	private fun describeParsingFailure(failure: RuntimeException): String {
		if (failure !is MismatchedInputException) return describeSyntaxError(failure)
		val key = (failure.processor() as? JsonParser)?.streamReadContext()?.pathAsPointer() ?: JsonPointer.empty()
		if (key.matches()) {
			return "$source goes on after its end${at(failure.location)}. It may hold one document only."
		}
		val places = placesOf(key).joinToString(" and ") { at(it).trim() }
		return "$source holds a key twice in one block, $places. Merge the two, or remove one."
	}

	/**
	 * Say where the document stops being YAML or JSON. The YAML parser marks where it stopped, and where
	 * the text began that it could not finish, such as a value whose quotes are not closed. Its words are
	 * left out, since they quote both.
	 */
	private fun describeSyntaxError(failure: RuntimeException): String {
		val marks = failure.cause as? MarkedYamlEngineException
		val stopped = marks?.problemMark?.getOrNull()?.toLocation() ?: (failure as? JacksonException)?.location
		val began = marks?.contextMark?.getOrNull()?.toLocation()?.takeIf { it.lineNr != stopped?.lineNr }
		return buildString {
			append(source).append(if (isYaml) " is not valid YAML" else " is not valid JSON").append(at(stopped))
			if (began != null) append(", in what begins").append(at(began))
			append(". ").append(NOT_REPEATED)
			append(
				if (isYaml) {
					" Check the indentation, the space after each colon, and the quotes, which a value with special " +
						"characters needs."
				} else {
					" Check the quotes, the commas and the brackets."
				},
			)
		}
	}

	/**
	 * Say what [failure], thrown while the tree was bound, is about. A message that OmniSign's own part
	 * of the binding worded, a [ConfigLoadException], is kept.
	 */
	private fun describeBindingFailure(failure: RuntimeException): String {
		val steps = (failure as? JacksonException)?.path.orEmpty()
		val place = at(placesOf(steps.toPointer()).firstOrNull())
		if (failure is UnrecognizedPropertyException) {
			val block = steps.dropLast(1).toKeyPath()
			val accepted = failure.knownPropertyIds.orEmpty().map { it.toString() }.sorted().joinToString()
			return "$source holds an unknown key$place${if (block.isEmpty()) "" else ", in $block"}. The keys " +
				"accepted there are $accepted. $NOT_REPEATED The space after a colon may be missing, or the quotes " +
				"around a value with a comma."
		}
		val key = steps.toKeyPath()
		val own = generateSequence<Throwable>(failure) { it.cause }.firstNotNullOfOrNull { it as? ConfigLoadException }
		if (own != null) return "$source cannot be used, see $key$place: ${own.message}"
		if (failure is InvalidNullException) return "$source has no value for $key$place, which needs one."
		val expected = expectedFor(
			(failure as? MismatchedInputException)?.targetType ?: (failure as? InputCoercionException)?.targetType,
		)
		return "$source cannot be used, because ${if (key.isEmpty()) "the document" else "the value of $key"}$place " +
			"is not $expected. $NOT_REPEATED"
	}

	/** Whether this step leads to an entry of a map, whose key the file chooses and no class declares. */
	private fun JacksonException.Reference.isKeyOfMap(): Boolean {
		val holder = from()
		return Map::class.java.isAssignableFrom(holder as? Class<*> ?: holder.javaClass)
	}

	/**
	 * These steps as the guides write the path of a key, such as `auth.providers[0].name`, or as a key in the
	 * map they lead into, since that key is not named.
	 */
	private fun List<JacksonException.Reference>.toKeyPath(): String {
		val named = takeWhile { !it.isKeyOfMap() }
		val path = named.joinToString("") { step -> step.propertyName?.let { ".$it" } ?: "[${step.index}]" }
		return (if (named.size == size) "" else "a key in ") + path.removePrefix(".")
	}

	/** These steps as a pointer into the document. */
	private fun List<JacksonException.Reference>.toPointer(): JsonPointer = fold(JsonPointer.empty()) { parent, step ->
		step.propertyName?.let(parent::appendProperty) ?: parent.appendIndex(step.index)
	}

	/** What a value bound to [type] has to be, in the words of the format the document is written in. */
	private fun expectedFor(type: Class<*>?): String = when {
		type == null -> "of the kind this key takes"
		type.isEnum -> "one of ${type.enumConstants.joinToString()}"
		type == String::class.java || type == Sensitive::class.java -> "text"
		type.kotlin == Boolean::class -> "true or false"
		type.kotlin == Int::class || type.kotlin == Long::class -> "a whole number in the range this key takes"
		Collection::class.java.isAssignableFrom(type) -> "a list"
		isYaml -> "a block of keys, each followed by a colon and a space"
		else -> "an object"
	}

	/**
	 * The places at which the document gives the key [path], in their order, or the place of the nearest
	 * block around it when the document does not give it. None is found in a document whose parsing
	 * fails before it.
	 */
	private fun placesOf(path: JsonPointer): List<TokenStreamLocation> {
		val places = mutableMapOf<JsonPointer, MutableList<TokenStreamLocation>>()
		mapper.createParser(text).use { parser ->
			while (true) {
				val token = parser.nextTokenOrNull() ?: break
				val found = places.getOrPut(parser.streamReadContext().pathAsPointer()) { mutableListOf() }
				if (found.isEmpty() || token == JsonToken.PROPERTY_NAME) found += parser.currentTokenLocation()
			}
		}
		return generateSequence(path) { it.head() }.firstNotNullOfOrNull { places[it] }.orEmpty()
	}

	/** The next token, or `null` at the end of the document and where it is no longer valid. */
	private fun JsonParser.nextTokenOrNull(): JsonToken? = try {
		nextToken()
	} catch (_: JacksonException) {
		null
	}

	/** This mark, which counts lines and columns from zero, as a location, which counts them from one. */
	private fun Mark.toLocation(): TokenStreamLocation = TokenStreamLocation(null, -1, line + 1, column + 1)

	/** [place] as words to append, or nothing when it is not known. */
	private fun at(place: TokenStreamLocation?): String =
		if (place == null || place.lineNr < 1) "" else " at line ${place.lineNr}, column ${place.columnNr}"

	/** Holds the sentence below. */
	companion object {
		/** Says why a message does not quote the text it is about. */
		private const val NOT_REPEATED = "What stands there is not repeated here, because it may be a secret."
	}
}
