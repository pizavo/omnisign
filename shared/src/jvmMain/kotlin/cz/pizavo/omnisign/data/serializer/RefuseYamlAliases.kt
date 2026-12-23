package cz.pizavo.omnisign.data.serializer

import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLParser

/**
 * Refuse [text] when this mapper reads it as YAML that holds an alias (`*name`), the value of a
 * merge key (`<<: *name`) among them, before anything is bound from it.
 *
 * Jackson's YAML parser does not put the value an anchor marks where an alias refers to it: it hands
 * over the anchor's name as a string. Bound as it is, a timestamp server's `url: *tsa` would set the
 * URL `tsa`, a shared timestamp-server block would fail to bind with an error that says nothing of
 * the alias, and a merge key would be read as a key named `<<`. An anchor that no alias refers to
 * marks its value harmlessly and reads as before, and so does a document this mapper reads in another
 * format.
 *
 * The message says where the alias stands and repeats neither it nor the key before it: a password that
 * starts with `*` is an alias too when it is written without quotes, and what the parser takes for a key
 * can be a part of a password, such as `b` in `{password: a,b: *c}`.
 *
 * @param text The document to check.
 * @param source What [text] was read from, named at the start of the message.
 * @throws YamlAliasException with the line and the column of the first alias.
 */
fun ObjectMapper.refuseYamlAliases(text: String, source: String) {
	createParser(text).use { parser ->
		if (parser !is YAMLParser) return
		while (parser.nextToken() != null) {
			if (parser.isCurrentAlias) {
				val at = parser.currentTokenLocation()
				throw YamlAliasException(
					"$source uses a YAML alias at line ${at.lineNr}, column ${at.columnNr}. " +
						"Aliases, merge keys (<<: *name) among them, are not supported: write the value out " +
						"wherever it is needed. A value that is meant to start with * needs quotes around it.",
				)
			}
		}
	}
}
