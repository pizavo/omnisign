package cz.pizavo.omnisign.config

/**
 * Says what is wrong with a file of the server's configuration.
 *
 * It leaves `main` and stops the server, so the messages of its whole chain end up in the server's
 * log. It takes no cause on purpose: the exceptions of Jackson and of its YAML parser quote the text
 * they stopped at, which may be a secret.
 *
 * @param message Names the file and the place, and says what is expected there. Whoever throws this
 *   keeps every secret out of it, and every key the configuration does not know.
 */
class ConfigLoadException(message: String) : IllegalArgumentException(message)
