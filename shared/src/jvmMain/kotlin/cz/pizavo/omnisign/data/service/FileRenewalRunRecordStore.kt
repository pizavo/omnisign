package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceStateFile
import cz.pizavo.omnisign.data.serializer.decodeDocument
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * [RenewalRunRecordStore] backed by a small JSON file in the OmniSign config directory.
 *
 * Reads and writes are best-effort: a missing or unparseable file yields `null` from [load]
 * (treated as "no history") and a write failure is logged rather than propagated, so status
 * bookkeeping can never break a renewal run.
 *
 * Both files are replaced in one step ([replaceStateFile]) rather than rewritten in place, so that a
 * run killed while it saves, as by a restart at the scheduled time, or a power cut leaves the former
 * contents, and a status that reads a file meanwhile reads either those or the new ones. A record cut
 * short could not be parsed, and the history it holds, the last success and the count of interrupted
 * runs among it, would be gone. Only where Windows goes on refusing that step, as another program has
 * the file open, is the file rewritten in place, and a status that reads a part of it in that instant
 * takes it for no history until it looks again.
 *
 * [RenewalRunRecord.firstRunAt] is kept in a file of its own as well, [firstRunFile], which versions
 * that predate the field never touch. The CLI and the desktop app share the record, and such a version
 * drops the field whenever its run rewrites the record, so while it runs renewal beside a newer one, the
 * newer one would take each of those runs for the first and restart the clock the staleness alert
 * measures from while no run has succeeded. The file is written by the first save that carries the
 * time, and again only when it holds no time that can be read, and [load] takes its time over the
 * record's own. The first save of a record with a [RenewalRunRecord.lastSuccessAt] deletes it, as the
 * alert then measures from that success, which every version carries forward.
 *
 * @param file Path to the JSON record file.
 * @param firstRunFile Path to the file that keeps the first run's time, beside [file] by default.
 */
class FileRenewalRunRecordStore(
	private val file: Path,
	private val firstRunFile: Path = file.resolveSibling(FIRST_RUN_FILE_NAME),
) : RenewalRunRecordStore {

	override fun load(): RenewalRunRecord? {
		if (!file.exists()) return null
		val record = try {
			JSON.decodeDocument(RenewalRunRecord.serializer(), file.readText())
		} catch (e: Exception) {
			logger.warn(e) { "Could not read the renewal run record at $file" }
			return null
		}
		return record.copy(firstRunAt = loadFirstRunAt() ?: record.firstRunAt)
	}

	override fun save(record: RenewalRunRecord) {
		try {
			replaceStateFile(file, JSON.encodeToString(RenewalRunRecord.serializer(), record))
		} catch (e: Exception) {
			logger.warn(e) { "Could not write the renewal run record at $file" }
		}
		saveFirstRunAt(record)
	}

	/**
	 * The first run's time [firstRunFile] keeps, or `null` when it keeps none or cannot be read. The log does not
	 * repeat what the file holds instead.
	 */
	private fun loadFirstRunAt(): Instant? {
		if (!firstRunFile.exists()) return null
		return try {
			val firstRunAt = Instant.parseOrNull(firstRunFile.readText().trim())
			if (firstRunAt == null) {
				logger.warn { "$firstRunFile, which should keep the time of the first renewal run, holds no time" }
			}
			firstRunAt
		} catch (e: Exception) {
			logger.warn(e) { "Could not read the first renewal run's time at $firstRunFile" }
			null
		}
	}

	/**
	 * Keep [record]'s first-run time in [firstRunFile] while the file holds none that can be read, or
	 * delete the file once [record] has a success, after which nothing needs it.
	 */
	private fun saveFirstRunAt(record: RenewalRunRecord) {
		val firstRunAt = record.firstRunAt
		try {
			if (record.lastSuccessAt != null) {
				firstRunFile.deleteIfExists()
			} else if (firstRunAt != null && loadFirstRunAt() == null) {
				replaceStateFile(firstRunFile, firstRunAt.toString())
			}
		} catch (e: Exception) {
			logger.warn(e) { "Could not keep the first renewal run's time at $firstRunFile" }
		}
	}

	companion object {
		/** Name of the file, beside the record, that keeps the first run's time. */
		const val FIRST_RUN_FILE_NAME: String = "first-renewal-run.txt"

		/**
		 * JSON format for the record file: pretty-printed and tolerant of unknown keys. The file is read through
		 * [decodeDocument], whose errors, which the log keeps, repeat nothing of it: the messages an earlier version
		 * recorded hold the whole URL of a timestamp server, and with it the credentials in that URL.
		 */
		@OptIn(ExperimentalSerializationApi::class)
		private val JSON = Json {
			prettyPrint = true
			ignoreUnknownKeys = true
			encodeDefaults = true
			exceptionsWithDebugInfo = false
		}
	}
}
