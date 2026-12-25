package cz.pizavo.omnisign.api

import java.io.File

/**
 * The uploads in the temporary directory whose document begins with [start].
 *
 * Every server on the machine keeps its uploads there, those of other specs and other builds too, so a spec that counts
 * its own gives its documents a beginning that no other has.
 */
fun storedUploads(start: String): List<File> = File(System.getProperty("java.io.tmpdir"))
	.listFiles { file -> file.name.startsWith("omnisign-upload-") }
	.orEmpty()
	.filter { file ->
		runCatching { file.inputStream().use { it.readNBytes(start.length) }.decodeToString() == start }
			.getOrDefault(false)
	}
