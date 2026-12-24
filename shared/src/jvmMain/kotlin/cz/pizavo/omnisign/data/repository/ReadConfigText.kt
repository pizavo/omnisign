package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.serializer.withoutByteOrderMark
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * The text of the configuration file at this path, without the byte order mark that a Windows editor
 * may have written at its start.
 *
 * A JSON decoder refuses the mark, so every reader of the configuration file goes through here: a
 * reader that kept the mark would find no configuration in a file the others read and save. The
 * server reads `signing.yml`, or its JSON equivalent, and the profile files it names here too.
 */
fun Path.readConfigText(): String = readText().withoutByteOrderMark()
