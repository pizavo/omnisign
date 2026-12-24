package cz.pizavo.omnisign.data.serializer

/**
 * This text of a file without the byte order mark that some Windows editors, Windows PowerShell 5.1 and older
 * Notepad among them, write at the start of a UTF-8 file. The JSON parsers refuse the mark, which nobody sees in
 * the file; those of YAML and XML skip it.
 */
internal fun String.withoutByteOrderMark(): String = removePrefix("\uFEFF")
