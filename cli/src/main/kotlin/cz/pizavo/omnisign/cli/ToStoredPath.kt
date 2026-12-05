package cz.pizavo.omnisign.cli

import java.nio.file.Path

/**
 * This path as the configuration stores it: made absolute against the working directory and
 * normalized.
 *
 * A command reads the path the user gives in the directory it runs in, but the configuration that
 * keeps the path is read later by other runs, the desktop app and scheduled renewals, each in a
 * directory of its own, where a relative path would name another file or none.
 */
internal fun Path.toStoredPath(): String = toAbsolutePath().normalize().toString()
