package cz.pizavo.omnisign.data.serializer

/**
 * Refuses a YAML document that holds an alias, as [refuseYamlAliases] does.
 *
 * @param message Says what the document was read from and where the alias stands. It leaves out the
 *   alias and the key before it, so whoever catches this may show or log the message as it is.
 */
class YamlAliasException(message: String) : IllegalArgumentException(message)
