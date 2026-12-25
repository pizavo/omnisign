package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.canMarkFiles
import cz.pizavo.omnisign.data.file.isMarked
import cz.pizavo.omnisign.data.file.mark
import cz.pizavo.omnisign.data.loggedText
import cz.pizavo.omnisign.domain.model.result.RenewalRunError
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Round-trip, missing-file and upgrade tests for [FileRenewalRunRecordStore].
 *
 * The upgrade case matters because the record survives an update in place: every existing
 * installation has a `last-renewal.json` written before the interrupted-run fields existed, and a
 * record that failed to parse would be read as "no history" — silently resetting the last-success
 * timestamp and the failure counters the scheduler's whole reporting rests on. The first run's time is
 * kept in a file of its own as well, so that a run of an older version, which drops it from the record,
 * cannot restart the clock the staleness alert measures from while no run has succeeded.
 *
 * The log entry about a record that cannot be read quotes no part of it, since the messages an earlier
 * version recorded hold the whole URL of a timestamp server.
 */
class FileRenewalRunRecordStoreTest : FunSpec({

	val firstRun = Instant.fromEpochSeconds(1_700_000_000)

	/** A record of a run that failed, in a setup whose first run began at [firstRunAt]. */
	fun failedRun(firstRunAt: Instant?) = RenewalRunRecord(
		lastRunAt = firstRun,
		outcome = RenewalRunOutcome.FAILED,
		firstRunAt = firstRunAt,
		failuresSinceSuccess = 1,
	)

	test("load returns null when no record file exists") {
		val store = FileRenewalRunRecordStore(tempdir().resolve("last-renewal.json").toPath())
		store.load().shouldBeNull()
	}

	test("save then load round-trips the record, creating parent directories") {
		val file = tempdir().resolve("nested/last-renewal.json").toPath()
		val store = FileRenewalRunRecordStore(file)
		val record = RenewalRunRecord(
			lastRunAt = Instant.fromEpochSeconds(1_700_000_000),
			outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
			checked = 5,
			renewed = 2,
			skipped = 2,
			errors = 1,
			errorDetails = listOf(
				RenewalRunError(path = "/docs/a.pdf", message = "tsa down", job = "nightly"),
				RenewalRunError(path = "", message = "Profile 'archive' does not exist", job = "weekly"),
			),
			warnings = listOf("weak digest algorithm"),
			lastSuccessAt = Instant.fromEpochSeconds(1_600_000_000),
			firstRunAt = Instant.fromEpochSeconds(1_500_000_000),
			failuresSinceSuccess = 1,
			lostSignatures = mapOf("/docs/b.pdf" to listOf("S-1", "S-2")),
		)

		store.save(record)

		store.load() shouldBe record
	}

	test("a save puts new files in place of the record and the first run's time, which a kill cannot leave cut short")
		.config(enabled = tempdir().toPath().canMarkFiles()) {
			val folder = tempdir().toPath()
			val file = folder.resolve("last-renewal.json")
			val firstRunFile = folder.resolve(FileRenewalRunRecordStore.FIRST_RUN_FILE_NAME)
			val store = FileRenewalRunRecordStore(file)
			store.save(failedRun(firstRun))
			firstRunFile.writeText("no time")
			file.mark()
			firstRunFile.mark()

			store.save(failedRun(firstRun).copy(failuresSinceSuccess = 2))

			file.isMarked().shouldBeFalse()
			firstRunFile.isMarked().shouldBeFalse()
			store.load() shouldBe failedRun(firstRun).copy(failuresSinceSuccess = 2)
			firstRunFile.readText() shouldBe firstRun.toString()
			folder.listDirectoryEntries() shouldContainExactlyInAnyOrder listOf(file, firstRunFile)
		}

	test("a record written before the interrupted-run fields, the first run and the errors' jobs existed still loads") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		file.writeText(
			"""
			{
				"lastRunAt": "2023-11-14T22:13:20Z",
				"outcome": "COMPLETED_WITH_ERRORS",
				"checked": 5,
				"renewed": 2,
				"skipped": 2,
				"errors": 1,
				"unrecoverable": 0,
				"unrecoverablePaths": [],
				"errorDetails": [{ "path": "/docs/a.pdf", "message": "tsa down" }],
				"warnings": [],
				"jobs": [],
				"lastSuccessAt": "2020-09-13T12:26:40Z",
				"failuresSinceSuccess": 1
			}
			""".trimIndent()
		)

		val record = FileRenewalRunRecordStore(file).load().shouldNotBeNull()

		record.outcome shouldBe RenewalRunOutcome.COMPLETED_WITH_ERRORS
		record.lastSuccessAt shouldBe Instant.fromEpochSeconds(1_600_000_000)
		record.failuresSinceSuccess shouldBe 1
		record.errorDetails shouldBe listOf(RenewalRunError(path = "/docs/a.pdf", message = "tsa down", job = null))
		record.runStartedAt.shouldBeNull()
		record.consecutiveInterruptions shouldBe 0
		record.firstRunAt.shouldBeNull()
		record.lostSignatures shouldBe emptyMap()
	}

	test("a record carrying unknown fields from a newer version, in an error too, still loads") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		file.writeText(
			"""
			{
				"lastRunAt": "2023-11-14T22:13:20Z",
				"outcome": "COMPLETED_WITH_ERRORS",
				"errorDetails": [{ "path": "/docs/a.pdf", "message": "tsa down", "somethingAddedLater": "ignore me" }],
				"somethingAddedLater": "ignore me"
			}
			""".trimIndent()
		)

		val record = FileRenewalRunRecordStore(file).load().shouldNotBeNull()

		record.outcome shouldBe RenewalRunOutcome.COMPLETED_WITH_ERRORS
		record.errorDetails shouldBe listOf(RenewalRunError(path = "/docs/a.pdf", message = "tsa down"))
	}

	test("the log says where a record cannot be read, without quoting the messages in it, which may hold a URL") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		file.writeText(
			"""{"errorDetails": [{"path": "a.pdf", "message": "https://user:secret@tsa.example.org/tsr?key=token is"""
		)

		val logged = loggedText(FileRenewalRunRecordStore::class) {
			FileRenewalRunRecordStore(file).load().shouldBeNull()
		}

		logged shouldContain "Could not read the renewal run record at $file"
		logged shouldContain "The document is not valid JSON at line 1, column 54. What stands there is not"
		listOf("user:", "secret", "key=", "tsa.example.org").forEach { logged shouldNotContain it }
	}

	test("the log names the setting in a record that holds something else than belongs there, but not what it holds") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		val url = "https://user:secret@tsa.example.org/tsr?key=token"
		listOf(
			"""{"lastRunAt": "2030-01-01T00:00:00Z", "outcome": "$url"}""" to "The value of outcome is not of the kind",
			"""{"lastRunAt": "$url", "outcome": "SUCCESS"}""" to "The value of lastRunAt is not of the kind",
			"""{"lastRunAt": "2030-01-01T00:00:00Z"}""" to "The document has no value for outcome, which needs one.",
		).forEach { (record, reason) ->
			file.writeText(record)

			val logged = loggedText(FileRenewalRunRecordStore::class) {
				FileRenewalRunRecordStore(file).load().shouldBeNull()
			}

			logged shouldContain "Could not read the renewal run record at $file"
			logged shouldContain reason
			listOf("user:", "secret", "key=", "tsa.example.org").forEach { logged shouldNotContain it }
		}
	}

	test("a file of the first run's time that holds no time is ignored, and the log does not repeat what it holds") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		val firstRunFile = file.resolveSibling(FileRenewalRunRecordStore.FIRST_RUN_FILE_NAME)
		FileRenewalRunRecordStore(file).save(failedRun(firstRunAt = null))
		firstRunFile.writeText("https://user:secret@tsa.example.org/tsr?key=token")

		val logged = loggedText(FileRenewalRunRecordStore::class) {
			FileRenewalRunRecordStore(file).load().shouldNotBeNull().firstRunAt.shouldBeNull()
		}

		logged shouldContain "$firstRunFile, which should keep the time of the first renewal run, holds no time"
		listOf("user:", "secret", "key=", "tsa.example.org").forEach { logged shouldNotContain it }
	}

	test("the first run's time outlives a run of an older version, which rewrites the record without it") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		val store = FileRenewalRunRecordStore(file)
		store.save(failedRun(firstRunAt = firstRun))
		file.writeText(
			"""
			{
				"lastRunAt": "2023-11-15T22:13:20Z",
				"outcome": "FAILED",
				"failuresSinceSuccess": 2
			}
			""".trimIndent()
		)

		store.load().shouldNotBeNull().firstRunAt shouldBe firstRun
	}

	test("a later first-run time never replaces the one kept") {
		val store = FileRenewalRunRecordStore(tempdir().resolve("last-renewal.json").toPath())
		store.save(failedRun(firstRunAt = firstRun))

		store.save(failedRun(firstRunAt = firstRun + 3.days))

		store.load().shouldNotBeNull().firstRunAt shouldBe firstRun
	}

	test("a record without a first-run time keeps no file for it") {
		val file = tempdir().resolve("last-renewal.json").toPath()

		FileRenewalRunRecordStore(file).save(failedRun(firstRunAt = null))

		file.resolveSibling(FileRenewalRunRecordStore.FIRST_RUN_FILE_NAME).exists() shouldBe false
	}

	test("the file that keeps the first run's time is deleted once a run has succeeded") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		val firstRunFile = file.resolveSibling(FileRenewalRunRecordStore.FIRST_RUN_FILE_NAME)
		val store = FileRenewalRunRecordStore(file)
		store.save(failedRun(firstRunAt = firstRun))
		firstRunFile.exists() shouldBe true

		store.save(failedRun(firstRunAt = firstRun).copy(lastSuccessAt = firstRun + 1.days))

		firstRunFile.exists() shouldBe false
		store.load().shouldNotBeNull().firstRunAt shouldBe firstRun
	}

	test("a first-run file that cannot be read gives way to the record's own time, which replaces it") {
		val file = tempdir().resolve("last-renewal.json").toPath()
		val firstRunFile = file.resolveSibling(FileRenewalRunRecordStore.FIRST_RUN_FILE_NAME)
		firstRunFile.writeText("not a time")
		val store = FileRenewalRunRecordStore(file)

		store.save(failedRun(firstRunAt = firstRun))

		firstRunFile.readText() shouldBe firstRun.toString()
		store.load().shouldNotBeNull().firstRunAt shouldBe firstRun
	}
})
