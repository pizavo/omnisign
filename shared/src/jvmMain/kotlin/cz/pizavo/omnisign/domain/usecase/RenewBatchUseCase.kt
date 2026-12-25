package cz.pizavo.omnisign.domain.usecase

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.ContentsChangedException
import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.isDataFile
import cz.pizavo.omnisign.data.file.isJunction
import cz.pizavo.omnisign.data.file.isSpecialFile
import cz.pizavo.omnisign.data.file.moveOverRetrying
import cz.pizavo.omnisign.data.file.replaceFileContentsIfUnchanged
import cz.pizavo.omnisign.data.util.globRootAndTail
import cz.pizavo.omnisign.data.util.isParseableGlob
import cz.pizavo.omnisign.data.util.renewalGlobMatcher
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.renewalGlobLiteralPath
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.error.isServerWide
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.RenewalRunError
import cz.pizavo.omnisign.domain.model.result.RenewalRunJobSummary
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.StalenessAlert
import cz.pizavo.omnisign.domain.model.result.renewedTag
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.port.RenewalAlertSink
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.port.RenewalLock
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.char
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import java.io.File
import java.io.IOError
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileSystemLoopException
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.createFile
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.isWritable
import kotlin.io.path.readAttributes
import kotlin.io.path.visitFileTree
import kotlin.io.path.writeBytes
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Executes all configured renewal jobs (or a single named job), checking each matched PDF and taking,
 * in place, the preservation step its level calls for ([RenewalReason]):
 *
 * - A B-B or B-T document, which holds no long-term validation material, is promoted to B-LTA, unless
 *   its job declines promotion ([RenewalJob.promoteBelowLt]), which leaves it skipped by policy.
 * - A B-LT document whose revocation data does not cover the signature is refreshed to B-LT, since an
 *   archival timestamp would seal that gap rather than close it. The refreshed document is sealed to
 *   B-LTA in the same run ([sealAfterRefresh]), or by the next run when that seal fails or the run
 *   has stopped calling the timestamp server.
 * - A B-LT document whose revocation data does cover the signature is sealed to B-LTA.
 * - A B-LTA document is re-timestamped, to B-LTA again, when its outermost document timestamp, or a
 *   signature timestamp not yet sealed by one, nears the expiry of its signing certificate or of one
 *   of its algorithms.
 *
 * The first three steps are due as soon as a run finds them, as the material they need is available
 * now and may not be later; only the last waits until the deadline falls within the job's renewal
 * buffer.
 *
 * A document with several signatures takes the step the lowest of them needs, with two exceptions. An
 * archive timestamp that is due comes first, whatever [RenewalJob.promoteBelowLt] says, since the
 * protection of the signatures it covers would end with it; only revocation data that can be refreshed
 * is refreshed before, in the same run. And a signature that is lost
 * ([LostSignature]), or that does not verify, counts for nothing: the document is renewed for the others, and
 * the run says once, in the log, with a notification and in the document's row, whose signature it is.
 *
 * A file is only overwritten once the extension is known to have delivered. Two independent checks
 * guard that, and either one leaves the original untouched and logs the reason rather than reporting
 * a renewal that did not happen: the cause, when the extension reports
 * [cz.pizavo.omnisign.domain.model.result.ArchivingResult.revocationDataMissing], and the effect,
 * when [cz.pizavo.omnisign.domain.model.result.ArchivingResult.achievedLevel] read back out of the
 * produced bytes is below the level the step extends to. Overwriting an archive with a weaker
 * document would not just lose ground — the fresh timestamp resets the renewal clock, hiding the gap
 * until it too ages. A renewal that helped some signatures is kept although others gained nothing, when it
 * took nothing from any and hides no gap a later run could close ([helpsOtherSignatures]).
 *
 * A renewed document replaces the original through [replaceFileContentsIfUnchanged], which writes as
 * [replaceFileContents], the writer the CLI and the desktop app save documents with, does. Where a new
 * file can take the original's place with its owner, group and permissions, or on Windows its access
 * control list, its hidden and system flags and the mark that it came from the internet, the renewed
 * bytes go into one and it is moved over the original in one step; where none can, as for a file with
 * other names (hard links) or one whose owner the renewing account cannot give a new file, the original
 * is written in place. A new file of the renewal's own would take the renewing account as its owner and
 * be readable by it alone, locking out everyone else who reads the archive.
 *
 * A document that may not be written to is reported before the timestamp server is called
 * ([documentWriteRefusal]), as the writer would refuse it after the timestamp had been paid for. Before
 * that call too, the original is copied beside it ([writeBackup]), so that a copy that cannot be
 * written costs no timestamp: as a backup the job keeps, or, in a job that keeps none, until the write
 * has succeeded, since a write in place that fails part way or is killed would otherwise leave nothing
 * to restore the document from. A renewal that ends before its write deletes the copy again, as the
 * original is then as it was, whether the job keeps backups or not. When the write fails all the same,
 * that copy is deleted again where the original still holds what it held before the write, and kept
 * otherwise, whatever the writer threw ([settleFailedWrite]). No copy ever replaces another file, so jobs
 * and runs that renew one document within the same second each have a copy of their own. The backups a job
 * keeps are counted per document, whichever job made them ([pruneBackups]).
 *
 * The timestamp call can take seconds, and another program may save the document meanwhile. So the
 * renewed bytes replace it only while it still holds the bytes renewal read, which
 * [replaceFileContentsIfUnchanged] checks at its last step before the one that replaces the file: once the
 * new file beside it has been written, just before that file is moved over it, or, for a document written
 * in place, just before it is opened and cut. A document that holds anything else, is gone or cannot be
 * read is left as it is and reported as an error, so that the run is not reported successful over a
 * document that is still due, and the next run checks it again; its copy is deleted as for a renewal that
 * ends before its write. The check and the step it guards are not one step, though: a save that lands
 * between them is still lost, and on Linux and macOS so is a write that a program holding the document
 * open makes after the renewed file has taken its place.
 *
 * An achieved level that could not be established at all counts as a failure too, for the same
 * reason [cz.pizavo.omnisign.domain.model.result.RenewalNeed] treats an unresolvable timestamp
 * certificate as undeterminable rather than safe: an archival job may only replace a file it has
 * confirmed is stronger, and "unknown" is not a confirmation.
 *
 * One failure is recorded as terminal rather than as an error: an extension whose purpose was to
 * obtain revocation data could not obtain any, and the document's deadline was a final one
 * ([cz.pizavo.omnisign.domain.model.result.RenewalAssessment.deadlineIsFinal]) that has already
 * passed. The assessment deliberately stops short of calling such a document hopeless, because it
 * runs offline and cannot see the trusted-list metadata that might still rescue it; the extension
 * attempt does load that metadata, so its failure is the confirmation. Recording it as an error
 * instead would leave every future run reporting itself as failing over a file nothing can repair.
 *
 * Both qualifiers are load-bearing. Keying on the deadline merely being in the past would treat an
 * ordinary stale revocation horizon as a closed window and drop a recoverable file from every future
 * run; letting the warning veto a seal would refuse to anchor a document whose existing material is
 * sound, because re-collection failed for a certificate that has since expired.
 *
 * A run stops calling a timestamp server that has failed [TSA_FAILURE_LIMIT] consecutive documents
 * with a [TimestampFailureKind] that [isServerWide], and fails immediately the remaining documents whose
 * step calls it. Reaching the TSA is the last step of an extension, so without this every document would
 * first parse the archive and collect revocation data, then wait out the connection timeout, before
 * failing.
 *
 * Only failures that would repeat count — the server was unreachable, was too busy for the request,
 * answered with something that is not a timestamp token, or refused the hash algorithm it is set to
 * with `badAlg`. Any other RFC 3161 rejection concerns one request and never trips the breaker, and
 * any extension that obtained a timestamp resets the count. Refreshing the revocation data of a
 * B-LT document obtains none, as the document already holds its timestamp, so it neither counts nor
 * resets, while sealing the refreshed document in the same run ([sealAfterRefresh]) counts like any
 * other call to the server; otherwise a refresh between failures would keep the breaker from
 * tripping during an outage. Once the breaker has tripped, a refresh still goes ahead, since it
 * needs no timestamp server and the revocation data it embeds may not be obtainable later, and only
 * its seal is left to the next run, as for a seal that fails. The count is kept per server and hash
 * algorithm, as a server that refuses one algorithm may accept the one another job sends it.
 * Skipped documents are recorded as errors rather than skips, because a run of skips would report
 * success, reset the last-success timestamp, and hold off the staleness alert over documents
 * nothing renewed.
 *
 * The same goes for documents a job cannot reach at all. A glob whose folder does not exist or cannot
 * be read, a search of that folder that stops early, and a listed file that is no longer there are
 * each recorded as an error against the job, while its other globs still run. An archive share that
 * went offline, or a folder that was renamed, therefore fails every run until it is back, instead of
 * letting each run report success over documents it never looked at.
 *
 * Renewing an aging document has to move its deadline later, not merely add a timestamp. A timestamp
 * server whose certificate expires inside the renewal buffer, or whose key or algorithms stop being
 * acceptable within it, issues seals that are due for renewal the moment they are made, and since it
 * normally signs with the same certificate and key, all of them fall due at the same instant.
 * Renewing a document through the server that sealed it would then change nothing but the file, on
 * every run, so a renewal whose new deadline is no later than the old one is refused, naming the
 * server and the cause. One that does reach further is kept, with a warning that its own seal is
 * already due. Once a job has seen such a seal, the rest of its run fails the aging documents the
 * server cannot help without calling it again, recording them as errors like the documents the
 * failure breaker passes over.
 *
 * No single document can end the run. Expected failures are already values rather than throws, and
 * the per-document step adds a `Throwable` guard on top, for whatever is thrown outside the DSS
 * layer, which returns even a JVM `Error` as a value. Whole documents are held in memory, so reading
 * or writing an oversized PDF can raise one. Unguarded, that would abort the remaining jobs and skip
 * the run record, leaving the scheduler looking healthy. Continuing after an `OutOfMemoryError` is
 * only partly sound, since the heap may stay degraded — the gain is that later failures are reported
 * rather than silent.
 * A [CancellationException] is re-thrown, since cancelling a run is not a document-level failure.
 *
 * This use case encapsulates the core batch logic shared by the CLI `renew`
 * command and the desktop app's headless renewal mode. Presentation concerns
 * (console output, JSON formatting) remain in the caller.
 *
 * @param checkRenewalUseCase Checks whether a single document needs renewal.
 * @param extendDocumentUseCase Extends a document to the target PAdES level.
 * @param configRepository Provides the current [AppConfig] with renewal jobs.
 * @param renewalLock Host-wide guard that prevents two renewal runs from re-timestamping the
 *   same documents at once.
 * @param runRecordStore Persists a summary of each run so the CLI and desktop can surface last-run
 *   status (when it ran, whether it succeeded, and any failures since the last success).
 * @param alertSink Receives the one alert that cannot travel in the result, because the run carrying
 *   it is being killed. `null` where nothing can notify, leaving the condition recorded but silent.
 * @param renewalCheckCache The cache in which [checkRenewalUseCase] keeps its verdicts. A run flushes it
 *   when it ends, whichever way. `null` where the verdicts are not cached.
 * @param clock Tells the time by which runs are recorded, deadlines judged and backups named. Specs pass
 *   one that stands still.
 */
class RenewBatchUseCase(
    private val checkRenewalUseCase: CheckArchivalRenewalUseCase,
    private val extendDocumentUseCase: ExtendDocumentUseCase,
    private val configRepository: ConfigRepository,
    private val renewalLock: RenewalLock,
    private val runRecordStore: RenewalRunRecordStore,
    private val alertSink: RenewalAlertSink? = null,
    private val renewalCheckCache: RenewalCheckCache? = null,
    private val clock: Clock = Clock.System,
) {

    /**
     * Run renewal jobs and return an aggregated [RenewBatchResult].
     *
     * The run is guarded by a host-wide [RenewalLock]: when another renewal process already holds
     * the lock, this call re-timestamps nothing and returns a result with
     * [RenewBatchResult.alreadyRunning] set, so two schedulers — or a manual run overlapping the
     * scheduled one — can never re-timestamp the same documents concurrently; it still evaluates
     * staleness, so a lock that stays held for too long is surfaced rather than silently skipped. If
     * the lock cannot be established at all, the run is **not** attempted and a result with
     * [RenewBatchResult.lockError] is returned. Nor is it when the configuration cannot be loaded:
     * the jobs are part of it, so a result with [RenewBatchResult.configError] is returned and the
     * run is recorded as failed, rather than as a successful run of no jobs on the defaults.
     *
     * Before the batch starts, the run is marked as in flight (see [markRunStarted]) and any marker a
     * previous run left behind is written up as an interrupted run. A run of a [jobName] the
     * configuration does not hold neither marks nor records anything: it ends before the run is
     * marked, so that a mistyped name leaves no run in the record that never happened.
     *
     * A dry-run neither marks nor records anything either, and that includes a dry-run that finds the
     * lock held, which evaluates no staleness, and one that cannot establish the lock, which is not
     * recorded as failed. Its result is marked [RenewBatchResult.dryRun] on every path, so that
     * nothing notifies of it: a dry-run that stamped the staleness alert as raised would hold off the
     * alert of the scheduled runs for a whole threshold window.
     *
     * Whether the run finishes, fails or is cancelled, and in a dry-run too, the verdicts it reached are
     * stored in the [renewalCheckCache] before the lock is released, so that the next run can use them.
     *
     * @param jobName Optional name of a single job to execute. When `null`, all
     *   configured jobs are processed.
     * @param dryRun When `true`, files that need renewal are reported but not
     *   modified.
     * @return A [RenewBatchResult] summarising every job and file outcome, or a result with
     *   [RenewBatchResult.alreadyRunning] when another run holds the lock, or a result with
     *   [RenewBatchResult.lockError] when the lock could not be acquired, or a result with
     *   [RenewBatchResult.configError] when the configuration could not be loaded, or `null` when the
     *   requested [jobName] does not exist. A completed run or a lock-skipped run that is not a dry-run
     *   additionally carries a [RenewBatchResult.stalenessAlert] when renewal has now gone too long
     *   without a successful run of every job.
     */
    suspend operator fun invoke(
        jobName: String? = null,
        dryRun: Boolean = false,
    ): RenewBatchResult? {
        val lock = try {
            renewalLock.tryAcquire()
        } catch (e: Exception) {
            val result = RenewBatchResult(
                dryRun = dryRun,
                lockError = e.message ?: "the renewal lock could not be acquired",
            )
            if (!dryRun) recordRun(BatchRun(result), emitStaleness = false)
            return result
        }
        if (lock == null) {
            return RenewBatchResult(
                dryRun = dryRun,
                alreadyRunning = true,
                stalenessAlert = if (dryRun) null else recordSkippedRun(),
            )
        }
        return try {
            val config = configRepository.loadConfig()
            if (jobName != null && config.getOrNull()?.renewalJobs?.containsKey(jobName) == false) return null
            if (!dryRun) markRunStarted()
            val run = runBatch(config, jobName, dryRun)
            if (dryRun) {
                run.result
            } else {
                run.result.copy(stalenessAlert = recordRun(run, emitStaleness = run.result.configError == null))
            }
        } finally {
            try {
                renewalCheckCache?.flush()
            } finally {
                lock.close()
            }
        }
    }

    /**
     * Stamp [RenewalRunRecord.runStartedAt] before the batch begins, and record any marker a previous
     * run left behind as an interrupted run.
     *
     * A marker that is already set means the previous run began and never reached [recordRun], so it
     * was killed. This is the one place that can be concluded safely, because the renewal lock is held
     * here and no other run can be in flight to explain the marker.
     *
     * The dead run is recorded as [RenewalRunOutcome.INTERRUPTED] with its counts zeroed, since nothing
     * is known about how far it got, and it adds one to the failures since the last success. That
     * count is what eventually lets the staleness alert fire on a machine interrupted every night.
     *
     * Four fields are carried forward: [RenewalRunRecord.lastSuccessAt] is the staleness clock,
     * [RenewalRunRecord.firstRunAt] the clock while no run has succeeded,
     * [RenewalRunRecord.unrecoverablePaths] keeps already-reported terminal documents from being
     * announced again, and [RenewalRunRecord.lastStaleNotifiedAt] keeps the alert from re-firing
     * inside its window. A record without [RenewalRunRecord.firstRunAt], new or written by an earlier
     * version, gets it here, so that clock starts with this run.
     *
     * On a fresh installation there is no record to stamp, so the marker goes into one that holds no run
     * ([RenewalRunRecord.holdsRun]), which a status shows as no run finished yet.
     *
     * Once [INTERRUPTION_ALERT_THRESHOLD] runs in a row have died, [alertSink] is told here and not
     * through the returned result, because a run that is about to be killed never returns one. The
     * staleness alert cannot serve this case for the same reason: it is only ever evaluated by a run
     * that finishes.
     *
     * A persistence failure is logged and otherwise ignored, so status bookkeeping can never break a
     * run.
     */
    private suspend fun markRunStarted() {
        try {
            val now = clock.now()
            val previous = runRecordStore.load()
            val deadRunStartedAt = previous?.runStartedAt
            if (previous == null) {
                runRecordStore.save(
                    RenewalRunRecord(
                        lastRunAt = now,
                        outcome = RenewalRunOutcome.INTERRUPTED,
                        firstRunAt = now,
                        runStartedAt = now,
                    )
                )
                return
            }
            val firstRunAt = previous.firstRunAt ?: now
            if (deadRunStartedAt == null) {
                runRecordStore.save(previous.copy(firstRunAt = firstRunAt, runStartedAt = now))
                return
            }
            val streak = previous.consecutiveInterruptions + 1
            logger.warn {
                "The renewal run started $deadRunStartedAt never finished — recording it as " +
                    "interrupted ($streak in a row)"
            }
            runRecordStore.save(
                previous.copy(
                    lastRunAt = deadRunStartedAt,
                    outcome = RenewalRunOutcome.INTERRUPTED,
                    checked = 0,
                    renewed = 0,
                    skipped = 0,
                    errors = 0,
                    unrecoverable = 0,
                    failureReason = "the run started $deadRunStartedAt did not finish",
                    errorDetails = emptyList(),
                    warnings = emptyList(),
                    jobs = emptyList(),
                    firstRunAt = firstRunAt,
                    failuresSinceSuccess = previous.failuresSinceSuccess + 1,
                    runStartedAt = now,
                    consecutiveInterruptions = streak,
                )
            )
            if (streak == INTERRUPTION_ALERT_THRESHOLD) {
                runCatching { alertSink?.runsKeepBeingInterrupted(streak) }
                    .onFailure { logger.warn(it) { "Could not raise the interrupted-run alert" } }
            }
        } catch (e: Exception) {
            logger.warn(e) { "Could not mark the renewal run as started" }
        }
    }

    /**
     * Persist a [RenewalRunRecord] summarising [run], carrying the last-success timestamp forward
     * and counting consecutive failures since it. Never called for dry-runs or for runs skipped
     * because another run held the lock. A persistence failure is logged and otherwise ignored, so
     * status bookkeeping can never break a run. A [CancellationException] is re-thrown instead, which
     * leaves the marker [markRunStarted] set, so that the next run records the cancelled one as
     * interrupted.
     *
     * Only a successful run of every job is a success here. A run of one job among several
     * ([BatchRun.partial]) is recorded as the last run, but when it succeeds it leaves
     * [RenewalRunRecord.lastSuccessAt], [RenewalRunRecord.failuresSinceSuccess] and
     * [RenewalRunRecord.lastStaleNotifiedAt] as they were, as it cannot tell whether the jobs it left
     * out still fail; when it fails, it counts as a failure like any other run.
     *
     * The terminal documents the previous record holds that this run did not check
     * ([BatchRun.assessedPaths]) are carried into the new one beside those the run found, so a
     * document already reported is not announced again after a run that never looked at it.
     *
     * Writing this record also clears [RenewalRunRecord.runStartedAt] and
     * [RenewalRunRecord.consecutiveInterruptions]. An interrupted run never reaches this point, so the
     * marker [markRunStarted] set survives only when the run died. A run that could not take the lock
     * carries both on instead: it never set a marker, so the one it finds belongs to another run, which
     * was killed or may still be going, and only the next run that gets the lock can tell.
     *
     * When [emitStaleness] is `true` — a run that actually executed, as opposed to a lock or
     * configuration failure reported separately — and renewal has now gone
     * [SchedulerConfig.stalenessThresholdDays] without a success, a [StalenessAlert] is returned (via
     * [decideStaleness]), naming the jobs this run left out, and [RenewalRunRecord.lastStaleNotifiedAt] is
     * stamped so the alert re-fires at most once per threshold window. Staleness is wall-clock time since
     * [RenewalRunRecord.lastSuccessAt], or since [RenewalRunRecord.firstRunAt] while no run has
     * succeeded — including time the machine was off, since the renewal buffer expires in real time —
     * yet a powered-off machine never trips it, because staleness is only evaluated when a run actually
     * executes and a successful run of every job resets the clock. Lock-skipped runs evaluate it too,
     * via [recordSkippedRun].
     *
     * The record keeps the previous [RenewalRunRecord.firstRunAt], or takes the current time when the
     * previous record lacks one, as [markRunStarted] normally has set it already. A run that could not
     * take the lock is recorded as a failed run and so may set it; a dry run never reaches this point.
     *
     * @param run The run to record.
     * @param emitStaleness Whether to evaluate and return the staleness alert for this run.
     * @return A [StalenessAlert] when one should be shown for this run, otherwise `null`.
     */
    private suspend fun recordRun(run: BatchRun, emitStaleness: Boolean): StalenessAlert? {
        val result = run.result
        return try {
            val now = clock.now()
            val previous = runRecordStore.load()
            val outcome = when {
                result.lockError != null || result.configError != null -> RenewalRunOutcome.FAILED
                result.errors > 0 -> RenewalRunOutcome.COMPLETED_WITH_ERRORS
                else -> RenewalRunOutcome.SUCCESS
            }
            val succeeded = outcome == RenewalRunOutcome.SUCCESS
            val advances = succeeded && !run.partial
            val lastSuccessAt = if (advances) now else previous?.lastSuccessAt
            val firstRunAt = previous?.firstRunAt ?: now
            val previousNotifiedAt = previous?.lastStaleNotifiedAt
            val staleAlert = if (!advances && emitStaleness) {
                decideStaleness(now, lastSuccessAt ?: firstRunAt, previousNotifiedAt)
                    ?.copy(jobsLeftOut = run.jobsLeftOut)
            } else {
                null
            }
            val nextNotifiedAt = when {
                advances -> null
                staleAlert != null -> now
                else -> previousNotifiedAt
            }
            val previousFailures = previous?.failuresSinceSuccess ?: 0
            val failuresSinceSuccess = when {
                advances -> 0
                succeeded -> previousFailures
                else -> previousFailures + 1
            }
            val carriedTerminal = previous?.unrecoverablePaths.orEmpty().filterNot { it in run.assessedPaths }
            val carriedLost = previous?.lostSignatures.orEmpty().filterKeys { it !in run.assessedPaths }
            val carriedMarker = previous.takeIf { result.lockError != null }

            val errorDetails = result.jobs.flatMap { job ->
                job.files
                    .filter { it.status == RenewFileStatus.Status.ERROR || it.status == RenewFileStatus.Status.CONFIG_ERROR }
                    .map { RenewalRunError(it.path, it.message ?: "unknown error", job.name) }
            }
            val warnings = result.jobs.flatMap { it.files }.flatMap { it.warnings }.distinct()
            val jobs = result.jobs.map {
                RenewalRunJobSummary(
                    name = it.name,
                    renewed = it.renewed,
                    errors = it.errors,
                    unrecoverable = it.unrecoverable,
                )
            }
            runRecordStore.save(
                RenewalRunRecord(
                    lastRunAt = now,
                    outcome = outcome,
                    checked = result.checked,
                    renewed = result.renewed,
                    skipped = result.skipped,
                    errors = result.errors,
                    unrecoverable = result.unrecoverable,
                    unrecoverablePaths = result.unrecoverablePaths + carriedTerminal,
                    failureReason = result.lockError ?: result.configError,
                    errorDetails = errorDetails,
                    warnings = warnings,
                    jobs = jobs,
                    lastSuccessAt = lastSuccessAt,
                    firstRunAt = firstRunAt,
                    failuresSinceSuccess = failuresSinceSuccess,
                    lastStaleNotifiedAt = nextNotifiedAt,
                    runStartedAt = carriedMarker?.runStartedAt,
                    consecutiveInterruptions = carriedMarker?.consecutiveInterruptions ?: 0,
                    lostSignatures = result.lostSignatures + carriedLost,
                )
            )
            staleAlert
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Could not persist the renewal run record" }
            null
        }
    }

    /**
     * Decide whether renewal is now stale enough to warn, given the instant its clock runs from
     * ([since]: the last success, or the first run while no run has succeeded; `null` when neither is
     * known, which never warns) and when the staleness alert was last raised ([previousNotifiedAt]).
     * Staleness is wall-clock time since [since], so a long absence counts toward it. Reads
     * the live [SchedulerConfig.stalenessNotificationEnabled] / [SchedulerConfig.stalenessThresholdDays];
     * a config-read failure falls back to defaults so bookkeeping never breaks a run, while a
     * [CancellationException] is re-thrown, as cancelling the run is no failure to read past.
     *
     * @return The [StalenessAlert] to raise, or `null` when renewal is not (yet) stale or was already
     *   warned about within the current threshold window.
     */
    private suspend fun decideStaleness(
        now: Instant,
        since: Instant?,
        previousNotifiedAt: Instant?,
    ): StalenessAlert? {
        if (since == null) return null
        val scheduler = try {
            configRepository.getCurrentConfig().schedulerConfig
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SchedulerConfig()
        }
        val thresholdDays = scheduler.stalenessThresholdDays
        val elapsed = now - since
        val staleEnough = scheduler.stalenessNotificationEnabled &&
            thresholdDays >= 1 &&
            elapsed >= thresholdDays.days
        val notifiedRecently = previousNotifiedAt != null &&
            now - previousNotifiedAt < thresholdDays.days
        return if (staleEnough && !notifiedRecently) {
            StalenessAlert(daysWithoutSuccess = elapsed.inWholeDays.toInt())
        } else {
            null
        }
    }

    /**
     * Evaluate staleness for a scheduled run that was skipped because another run already held the
     * lock, so a lock that stays held is surfaced rather than silently swallowed. Measures wall-clock
     * time since [RenewalRunRecord.lastSuccessAt], or since [RenewalRunRecord.firstRunAt] while there is
     * none, just like a completed run; when that now exceeds
     * [SchedulerConfig.stalenessThresholdDays] it returns a [StalenessAlert] and stamps
     * [RenewalRunRecord.lastStaleNotifiedAt] (the only field a skip ever writes, leaving the recorded
     * last-run status untouched). It never sets [RenewalRunRecord.firstRunAt], as a skip runs nothing
     * and the run holding the lock sets it. With no prior record, or one that holds neither instant,
     * there is nothing to measure against, so it does nothing. A persistence failure is logged and
     * otherwise ignored, so a skipped run can never break; a [CancellationException] is re-thrown.
     *
     * @return A [StalenessAlert] when renewal has now gone too long without a success, otherwise `null`.
     */
    private suspend fun recordSkippedRun(): StalenessAlert? {
        return try {
            val previous = runRecordStore.load() ?: return null
            val now = clock.now()
            val staleAlert = decideStaleness(
                now,
                previous.lastSuccessAt ?: previous.firstRunAt,
                previous.lastStaleNotifiedAt,
            )
            if (staleAlert != null) {
                runRecordStore.save(previous.copy(lastStaleNotifiedAt = now))
            }
            staleAlert
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Could not evaluate renewal staleness for a skipped run" }
            null
        }
    }

    /**
     * Execute the configured renewal jobs while the [RenewalLock] is held; see [invoke] for the
     * parameters.
     *
     * @param config The configuration as [ConfigRepository.loadConfig] loaded it, which holds
     *   [jobName] when it could be loaded and a job is named, as [invoke] has made sure.
     * @return The run's result, with what [recordRun] needs besides it.
     */
    private suspend fun runBatch(config: OperationResult<AppConfig>, jobName: String?, dryRun: Boolean): BatchRun {
        val appConfig = config.getOrElse { error ->
            val reason = error.message.removeSuffix(".") + error.details?.let { " ($it)" }.orEmpty()
            logger.error { "Renewal did not start — $reason" }
            return BatchRun(RenewBatchResult(dryRun = dryRun, configError = reason))
        }

        val jobsToRun = if (jobName != null) {
            mapOf(jobName to appConfig.renewalJobs.getValue(jobName))
        } else {
            appConfig.renewalJobs
        }

        var totalChecked = 0
        var totalRenewed = 0
        var totalSkipped = 0
        var totalErrors = 0
        var totalUnrecoverable = 0

        val previousRecord = runCatching { runRecordStore.load() }.getOrNull()
        val previouslyTerminal = previousRecord?.unrecoverablePaths?.toSet().orEmpty()
        val previouslyLost = previousRecord?.lostSignatures.orEmpty()
        val terminalPaths = mutableListOf<String>()
        val lostSignatures = mutableMapOf<String, List<String>>()
        val assessedPaths = mutableSetOf<String>()
        val jobResults = mutableListOf<RenewJobResult>()

        /**
         * Consecutive server-wide timestamp failures, per TSA URL and hash algorithm, within this run.
         * Keyed by URL so that jobs sharing a timestamp server share the verdict, while a job pointing
         * at a different server is unaffected, and by hash algorithm because a server that refuses one
         * may accept another. Any extension that obtained a timestamp from the server resets the entry.
         */
        val tsaServerFailures = mutableMapOf<Pair<String, HashAlgorithm>, Int>()

        /**
         * The kind of the most recent server-wide failure, per TSA URL and hash algorithm. Kept so the
         * reason recorded against each skipped document can name what went wrong; the breaker itself
         * treats all kinds alike, but an operator needs to tell them apart.
         */
        val tsaFailureKinds = mutableMapOf<Pair<String, HashAlgorithm>, TimestampFailureKind>()

        for ((_, job) in jobsToRun) {
            val globResult = resolveGlobs(job.globs, job.logFile)
            if (globResult.isLeft()) {
                totalErrors++
                jobResults.add(configErrorResult(job, globResult.leftOrNull()!!))
                continue
            }
            val (files, unreachable) = globResult.getOrNull()!!
            totalErrors += unreachable.size
            if (files.isEmpty()) {
                jobResults.add(
                    RenewJobResult(name = job.name, files = unreachable, errors = unreachable.size, notify = job.notify)
                )
                continue
            }
            if (!dryRun) deleteAbandonedReservations(files)

            val resolvedConfigResult = resolveJobConfig(appConfig, job)
            if (resolvedConfigResult.isLeft()) {
                val error = resolvedConfigResult.leftOrNull()!!
                logger.warn { "Renewal job '${job.name}' configuration error — ${error.message}" }
                totalErrors++
                jobResults.add(configErrorResult(job, error.message, unreachable))
                continue
            }
            val resolvedConfig = resolvedConfigResult.getOrNull()!!
            val tsaUrl = resolvedConfig.timestampServer?.url
            val tsaKey = resolvedConfig.timestampServer?.let { it.url to it.hashAlgorithm }

            var jobRenewed = 0
            var jobErrors = unreachable.size
            var jobUnrecoverable = 0
            var jobNewlyUnrecoverable = 0
            var jobNewlyLost = 0
            val fileStatuses = unreachable.toMutableList()

            /**
             * The assessment of the best seal this job's timestamp server issued in this run that was due
             * for renewal on arrival, because its certificate or key does not outlast the renewal buffer or
             * the validation policy refuses an algorithm of it. A server normally signs every request with
             * the same certificate and key, so its next seal would be no better; an aging document that
             * cannot gain from this one is failed without calling the server. `null` until the job has seen
             * such a seal.
             */
            var bestDueSeal: RenewalAssessment? = null

            /**
             * Whether the job's log already says that the custom validation policy file of the job's
             * configuration could not be read ([noteUnreadPolicy]).
             */
            var unreadPolicyNoted = false

            /**
             * The copy of the document being renewed that [processFile] made before calling the timestamp
             * server ([writeBackup]), until it is about to write the renewed bytes, and again once the write
             * has found the document changed since it was read; `null` otherwise. A renewal that ends before
             * then leaves the original as it was, so the copy, which only repeats it, is deleted again when
             * the document is done with, whether the job keeps backups or not: a document whose renewal keeps
             * failing, as while the timestamp server cannot be reached, would otherwise gain a copy with
             * every run. A document another program saved meanwhile is that program's to keep, not renewal's
             * to restore, so its copy goes the same way.
             */
            var unwrittenCopy: File? = null

            /**
             * Note a seal the job's timestamp server has just issued, assessed as [seal], when it was
             * already due for renewal on arrival. Only the best such seal is kept, by the rule
             * [renewalShortfall] judges a renewal by, so a document is passed over only when no seal seen
             * so far would have extended its protection.
             */
            fun learnDueSeal(seal: RenewalAssessment) {
                if (seal.need != RenewalNeed.NEEDED || !ages(seal.reason)) return
                if (seal.dueAt == null && !seal.algorithmRefused) return
                val best = bestDueSeal
                if (best == null || renewalShortfall(best, seal, tsaUrl, job.renewalBufferDays) == null) {
                    bestDueSeal = seal.copy(signaturesBelowLt = emptySet())
                }
            }

            /**
             * The warnings about the lost signatures of the document [processFile] is at that no earlier run
             * told of ([noteLostSignatures]), for the document's row, whatever becomes of the document.
             */
            var lostWarnings = emptyList<String>()

            /**
             * Say once that the signatures [lost] of the document at [path] can no longer be preserved, though
             * the document is renewed for its others: in the application log, in the job's log and in
             * [lostWarnings]. One that an earlier run told of is only carried on to the run record.
             */
            fun noteLostSignatures(path: String, lost: List<LostSignature>) {
                if (lost.isEmpty()) return
                lostSignatures[path] = lost.map { it.id }
                lostWarnings = lost.filter { it.id !in previouslyLost[path].orEmpty() }.map { lostWarning(path, it) }
                jobNewlyLost += lostWarnings.size
                lostWarnings.forEach { warning ->
                    logger.warn { "[WARN] $path — $warning" }
                    appendLog(job.logFile, "[WARN] $path — $warning")
                }
            }

            /**
             * Why another seal from the job's timestamp server cannot extend the protection of a document
             * assessed as [assessment], going by the best of the due seals it issued earlier in this run
             * ([learnDueSeal]), or `null` when it may, or when the document lacks more than a new seal.
             */
            fun noGainFromSeals(assessment: RenewalAssessment): String? {
                val seal = bestDueSeal ?: return null
                if (renewalShortfall(assessment, seal, tsaUrl, job.renewalBufferDays) == null) return null
                val dueAt = assessment.dueAt
                val sealDueAt = seal.dueAt
                val (until, cause) = when {
                    dueAt != null && sealDueAt != null ->
                        ", which lasts until $dueAt" to "fall due for renewal by $sealDueAt"

                    seal.algorithmRefused -> "" to refusedCause()

                    else -> return null
                }
                return "renewing through ${timestampServer(tsaUrl)} cannot extend this document's protection$until: " +
                    "the timestamps it issued earlier in this run $cause, so this run did not call it again; the " +
                    "original was left unchanged"
            }

            /**
             * Say in the job's log, once in a run, that the custom validation policy [file] of the job's
             * configuration could not be read. A document reported as current is so by the default policy
             * alone then, which no other line of the log tells.
             */
            fun noteUnreadPolicy(file: String) {
                if (unreadPolicyNoted) return
                unreadPolicyNoted = true
                appendLog(
                    job.logFile,
                    "[WARN] The custom validation policy file '$file' could not be read, so this run judged the " +
                        "documents by the algorithm dates of the default policy alone",
                )
            }

            /**
             * Count [error], the failure of an extension that may have called the job's timestamp server,
             * towards the breaker when it [isServerWide]. Any other failure says nothing about the next
             * document and leaves the count as it is.
             */
            fun countTimestampFailure(error: OperationError) {
                val kind = (error as? ArchivingError.TimestampFailed)?.kind
                if (tsaKey != null && kind?.isServerWide == true) {
                    tsaServerFailures[tsaKey] = (tsaServerFailures[tsaKey] ?: 0) + 1
                    tsaFailureKinds[tsaKey] = kind
                }
            }

            /**
             * Reset the breaker's count for the job's timestamp server once an extension has obtained a
             * timestamp from it, which shows the server answers again.
             */
            fun resetTimestampFailures() {
                if (tsaKey != null) tsaServerFailures[tsaKey] = 0
            }

            /**
             * The job's timestamp server, keyed as in [tsaServerFailures], once this run has stopped
             * calling it after [TSA_FAILURE_LIMIT] server-wide failures in a row; `null` while the run
             * still calls it, and for a job without one.
             */
            fun givenUpTimestampServer(): Pair<String, HashAlgorithm>? =
                tsaKey?.takeIf { (tsaServerFailures[it] ?: 0) >= TSA_FAILURE_LIMIT }

            /**
             * Record [path] as a document nothing can preserve any more: counted apart from errors, logged and
             * announced only the first time, and never retried into a permanent run failure.
             */
            fun recordTerminal(path: String, message: String, reason: RenewalReason?) {
                totalUnrecoverable++
                jobUnrecoverable++
                terminalPaths += path
                if (path !in previouslyTerminal) {
                    jobNewlyUnrecoverable++
                    logger.warn { "[TERMINAL] $path — $message" }
                    appendLog(job.logFile, "[TERMINAL] $path — $message")
                }
                fileStatuses.add(
                    RenewFileStatus(
                        path = path,
                        status = RenewFileStatus.Status.UNRECOVERABLE,
                        message = message,
                        reason = reason,
                    )
                )
            }

            /**
             * The whole per-document step: assess [file] and, when something is due, extend it and
             * write it back. Updates the enclosing job's counters and file statuses in place.
             *
             * @param file The matched document.
             * @param path [file]'s absolute path. Passed in because the caller resolves it anyway, to
             *   report a failure of this function itself.
             */
            suspend fun processFile(file: File, path: String) {
                checkRenewalUseCase(path, job.renewalBufferDays, resolvedConfig).fold(
                    ifLeft = { error ->
                        totalErrors++
                        jobErrors++
                        logFileError(job.logFile, path, error.message)
                        fileStatuses.add(
                            RenewFileStatus(path = path, status = RenewFileStatus.Status.ERROR, message = error.message)
                        )
                    },
                    ifRight = { assessment ->
                        assessedPaths += path
                        assessment.unreadPolicyFile?.let(::noteUnreadPolicy)
                        noteLostSignatures(path, assessment.lostSignatures)
                        when (assessment.need) {
                            RenewalNeed.NOT_NEEDED -> {
                                totalSkipped++
                                appendLog(job.logFile, "[SKIP]  $path — protection is current, nothing due yet")
                                fileStatuses.add(
                                    RenewFileStatus(path = path, status = RenewFileStatus.Status.SKIPPED)
                                )
                                return@fold
                            }
                            RenewalNeed.NO_SIGNATURE -> {
                                totalSkipped++
                                logger.info { "[SKIP] $path — no signature to renew; renewal applies to signed documents" }
                                appendLog(job.logFile, "[SKIP]  $path — no signature to renew")
                                fileStatuses.add(RenewFileStatus(path = path, status = RenewFileStatus.Status.SKIPPED, message = "No signature to renew"))
                                return@fold
                            }
                            RenewalNeed.UNRECOVERABLE -> {
                                recordTerminal(path, unrecoverableMessage(assessment), assessment.reason)
                                return@fold
                            }
                            RenewalNeed.NEEDED -> { }
                        }

                        if (assessment.reason == RenewalReason.BELOW_LT && !job.promoteBelowLt) {
                            totalSkipped++
                            val message = "below B-LT and this job does not promote such documents"
                            appendLog(job.logFile, "[SKIP]  $path — $message")
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.SKIPPED_BY_POLICY,
                                    message = message,
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val targetLevel = targetLevelFor(assessment.reason)

                        if (dryRun) {
                            totalRenewed++
                            jobRenewed++
                            appendLog(
                                job.logFile,
                                "[DRY-RUN] ${assessment.reason.renewedTag()} $path — would be extended to " +
                                    targetLevel.name,
                            )
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.DRY_RUN,
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val givenUp = givenUpTimestampServer()
                        if (targetLevel == SignatureLevel.PADES_BASELINE_LTA && givenUp != null) {
                            totalErrors++
                            jobErrors++
                            val reason = "${timestampServer(tsaUrl)} " +
                                "${tsaFailureDescription(tsaFailureKinds[givenUp], givenUp.second)} on the last " +
                                "$TSA_FAILURE_LIMIT attempts, so this run stopped calling it; " +
                                tsaBreakerOutlook(tsaFailureKinds[givenUp])
                            logFileError(job.logFile, path, reason)
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.ERROR,
                                    message = reason,
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val noGain = noGainFromSeals(assessment)
                        if (noGain != null) {
                            totalErrors++
                            jobErrors++
                            logFileError(job.logFile, path, noGain)
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.ERROR,
                                    message = noGain,
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val writabilityError = documentWriteRefusal(file) ?: probeDirectoryWritable(file)
                        if (writabilityError != null) {
                            totalErrors++
                            jobErrors++
                            logFileError(job.logFile, path, writabilityError)
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.ERROR,
                                    message = writabilityError,
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val inputBytes = runCatching { file.readBytes() }.getOrNull()
                        if (inputBytes == null) {
                            totalErrors++
                            jobErrors++
                            logFileError(job.logFile, path, "renewal failed: could not read file")
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.ERROR,
                                    message = "Could not read file",
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }

                        val originalCopy = runCatching { writeBackup(file, inputBytes) }.getOrElse { copyError ->
                            totalErrors++
                            jobErrors++
                            val cause = if (job.backupRetention > 0) {
                                "backup failed: ${copyError.message}"
                            } else {
                                "could not copy the original to restore it from, should the write fail: " +
                                    "${copyError.message}"
                            }
                            val reason = "$cause; the timestamp server was not called and the original was left " +
                                "unchanged"
                            logFileError(job.logFile, path, reason)
                            fileStatuses.add(
                                RenewFileStatus(
                                    path = path,
                                    status = RenewFileStatus.Status.ERROR,
                                    message = reason.replaceFirstChar { it.uppercaseChar() },
                                    reason = assessment.reason,
                                )
                            )
                            return@fold
                        }
                        unwrittenCopy = originalCopy

                        extendDocumentUseCase(
                            ArchivingParameters(
                                inputBytes = inputBytes,
                                inputName = file.name,
                                targetLevel = targetLevel,
                                resolvedConfig = resolvedConfig,
                                lostSignatures = assessment.lostIds(),
                                stopsForMissingData = assessment.reason == RenewalReason.BELOW_LT,
                            )
                        ).fold(
                            ifLeft = { error ->
                                countTimestampFailure(error)
                                totalErrors++
                                jobErrors++
                                logFileError(job.logFile, path, "renewal failed: ${error.message}")
                                fileStatuses.add(
                                    RenewFileStatus(
                                        path = path,
                                        status = RenewFileStatus.Status.ERROR,
                                        message = error.message,
                                        reason = assessment.reason,
                                    )
                                )
                            },
                            ifRight = { result ->
                                if (targetLevel == SignatureLevel.PADES_BASELINE_LTA) resetTimestampFailures()
                                val achieved = result.achievedLevel
                                val fallsShort = result.fallsShortOf(targetLevel)
                                val lacksData = result.revocationDataMissing && obtainsMaterial(assessment)
                                val renewed = if (
                                    !fallsShort && !lacksData ||
                                    assessment.unpreserved.isNotEmpty() || result.missingDataUnobtainable
                                ) {
                                    assessRenewedOutput(file, result.outputBytes, resolvedConfig, job.renewalBufferDays)
                                } else {
                                    null
                                }
                                val keptForOthers = (fallsShort || lacksData) && renewed?.getOrNull()
                                    ?.let { helpsOtherSignatures(assessment, it, result, fallsShort) } == true
                                if (lacksData && !keptForOthers) {
                                    val deadline = assessment.dueAt
                                    if (assessment.deadlineIsFinal && deadline != null && deadline <= clock.now()) {
                                        recordTerminal(
                                            path,
                                            "the attempt confirmed no usable revocation data can be obtained: the " +
                                                "deadline passed $deadline and the original was left unchanged",
                                            assessment.reason,
                                        )
                                        return@fold
                                    }
                                    totalErrors++
                                    jobErrors++
                                    val reason = "renewal could not embed the revocation data " +
                                        "${targetLevel.name} requires; the original was left unchanged"
                                    logFileError(job.logFile, path, reason)
                                    fileStatuses.add(
                                        RenewFileStatus(
                                            path = path,
                                            status = RenewFileStatus.Status.ERROR,
                                            message = reason,
                                            reason = assessment.reason,
                                            warnings = warningsOf(result),
                                        )
                                    )
                                    return@fold
                                }
                                if (renewed == null || fallsShort && !keptForOthers) {
                                    totalErrors++
                                    jobErrors++
                                    val reason = if (achieved == null) {
                                        "the level of the renewed document could not be established, so it was not " +
                                            "confirmed to have reached ${targetLevel.name}; " +
                                            "the original was left unchanged"
                                    } else {
                                        "renewal produced a ${achieved.name} document rather than " +
                                            "${targetLevel.name}; the original was left unchanged"
                                    }
                                    logFileError(job.logFile, path, reason)
                                    fileStatuses.add(
                                        RenewFileStatus(
                                            path = path,
                                            status = RenewFileStatus.Status.ERROR,
                                            message = reason,
                                            reason = assessment.reason,
                                            warnings = warningsOf(result),
                                        )
                                    )
                                    return@fold
                                }
                                if (targetLevel == SignatureLevel.PADES_BASELINE_LTA) renewed.onRight(::learnDueSeal)
                                val shortfall = renewed.fold(
                                    ifLeft = { it },
                                    ifRight = { renewalShortfall(assessment, it, tsaUrl, job.renewalBufferDays) },
                                )
                                if (shortfall != null) {
                                    totalErrors++
                                    jobErrors++
                                    logFileError(job.logFile, path, shortfall)
                                    fileStatuses.add(
                                        RenewFileStatus(
                                            path = path,
                                            status = RenewFileStatus.Status.ERROR,
                                            message = shortfall,
                                            reason = assessment.reason,
                                        )
                                    )
                                    return@fold
                                }
                                val renewedAssessment = renewed.getOrNull()!!

                                val sealing = if (
                                    assessment.reason == RenewalReason.LT_REFRESH_NEEDED &&
                                    renewedAssessment.reason == RenewalReason.LT_NOT_SEALED &&
                                    givenUpTimestampServer() == null
                                ) {
                                    sealAfterRefresh(
                                        file, renewedAssessment, result.outputBytes, resolvedConfig, job.renewalBufferDays,
                                    )
                                } else {
                                    null
                                }
                                sealing?.fold(
                                    ifLeft = { countTimestampFailure(it) },
                                    ifRight = { resetTimestampFailures() },
                                )
                                val sealed = sealing?.getOrNull()
                                sealed?.let { learnDueSeal(it.assessment) }
                                val finalBytes = sealed?.bytes ?: result.outputBytes
                                val completedReason = if (sealed != null) {
                                    RenewalReason.LT_NOT_SEALED
                                } else {
                                    assessment.reason
                                }
                                val newSeal = sealed?.assessment
                                    ?: renewedAssessment.takeIf { targetLevel == SignatureLevel.PADES_BASELINE_LTA }
                                val bornDue = newSeal?.let { bornDueWarning(it, tsaUrl, job.renewalBufferDays) }
                                unwrittenCopy = null
                                val writeError = runCatching {
                                    replaceFileContentsIfUnchanged(file.toPath(), finalBytes, inputBytes)
                                }.exceptionOrNull()
                                if (writeError is ContentsChangedException) {
                                    unwrittenCopy = originalCopy
                                    totalErrors++
                                    jobErrors++
                                    val reason = "the document was changed after renewal read it, as when another " +
                                        "program saves it, or could no longer be read, so the renewed document was " +
                                        "not written over it; the document was left as it is now, and the next run " +
                                        "will check it again"
                                    logFileError(job.logFile, path, reason)
                                    fileStatuses.add(
                                        RenewFileStatus(
                                            path = path,
                                            status = RenewFileStatus.Status.ERROR,
                                            message = reason,
                                            reason = assessment.reason,
                                        )
                                    )
                                    return@fold
                                }
                                if (writeError != null) {
                                    totalErrors++
                                    jobErrors++
                                    val reason = settleFailedWrite(
                                        file, writeError, originalCopy, inputBytes, job.backupRetention,
                                    )
                                    logFileError(job.logFile, path, reason)
                                    fileStatuses.add(
                                        RenewFileStatus(
                                            path = path,
                                            status = RenewFileStatus.Status.ERROR,
                                            message = reason,
                                            reason = assessment.reason,
                                        )
                                    )
                                    return@fold
                                }
                                if (job.backupRetention > 0) {
                                    runCatching { pruneBackups(file, job.backupRetention, originalCopy) }
                                        .onFailure { logger.warn(it) { "Could not prune old backups for $path" } }
                                } else {
                                    runCatching { originalCopy.toPath().deleteIfExists() }
                                        .onFailure { logger.warn(it) { "Could not delete the copy $originalCopy" } }
                                }
                                totalRenewed++
                                jobRenewed++
                                val reachedLevel = when {
                                    sealed != null -> SignatureLevel.PADES_BASELINE_LTA
                                    fallsShort || achieved == null -> targetLevel
                                    else -> achieved
                                }
                                val left = (sealed?.assessment ?: renewedAssessment).unpreserved.size
                                appendLog(
                                    job.logFile,
                                    "${completedReason.renewedTag()} $path — now ${reachedLevel.name}" +
                                        if (left > 0) ", except for $left signature(s) still below B-LT" else "",
                                )
                                val told = result.warnings.toSet() - warningsOf(result).toSet()
                                result.rawWarnings.filterNot { it in told }.forEach { w ->
                                    appendLog(job.logFile, "[WARN] $path — $w")
                                }
                                if (bornDue != null) {
                                    logger.warn { "[WARN] $path — $bornDue" }
                                    appendLog(job.logFile, "[WARN] $path — $bornDue")
                                }
                                fileStatuses.add(
                                    RenewFileStatus(
                                        path = path,
                                        status = RenewFileStatus.Status.RENEWED,
                                        warnings = warningsOf(result) + listOfNotNull(bornDue),
                                        reason = completedReason,
                                    )
                                )
                            }
                        )
                    }
                )
            }

            for (file in files) {
                totalChecked++
                val path = file.absolutePath
                lostWarnings = emptyList()
                try {
                    processFile(file, path)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    totalErrors++
                    jobErrors++
                    val reason = "renewal failed unexpectedly: ${e.message ?: e::class.simpleName}"
                    logFileError(job.logFile, path, reason)
                    fileStatuses.add(
                        RenewFileStatus(
                            path = path,
                            status = RenewFileStatus.Status.ERROR,
                            message = reason,
                        )
                    )
                } finally {
                    unwrittenCopy?.let { copy ->
                        runCatching { copy.toPath().deleteIfExists() }
                            .onFailure { logger.warn(it) { "Could not delete the copy $copy" } }
                    }
                    unwrittenCopy = null
                }
                if (lostWarnings.isNotEmpty()) {
                    val row = fileStatuses.last()
                    fileStatuses[fileStatuses.lastIndex] = row.copy(warnings = lostWarnings + row.warnings)
                }
            }

            jobResults.add(
                RenewJobResult(
                    name = job.name,
                    files = fileStatuses,
                    renewed = jobRenewed,
                    errors = jobErrors,
                    unrecoverable = jobUnrecoverable,
                    newlyUnrecoverable = jobNewlyUnrecoverable,
                    newlyLostSignatures = jobNewlyLost,
                    notify = job.notify,
                )
            )
        }

        return BatchRun(
            result = RenewBatchResult(
                checked = totalChecked,
                renewed = totalRenewed,
                skipped = totalSkipped,
                errors = totalErrors,
                unrecoverable = totalUnrecoverable,
                unrecoverablePaths = terminalPaths,
                lostSignatures = lostSignatures,
                dryRun = dryRun,
                jobs = jobResults,
            ),
            assessedPaths = assessedPaths,
            jobsLeftOut = (appConfig.renewalJobs.keys - jobsToRun.keys).toList(),
        )
    }

    /**
     * How to describe a TSA the breaker has given up on. An unreachable server is an outage to wait
     * out, and so is one that is too busy; one that answers without producing a timestamp is
     * usually a URL pointing somewhere that does not speak RFC 3161, and one that refuses the hash
     * algorithm needs another one set for it, both configuration changes instead.
     *
     * @param kind The kind of the most recent failure, or `null` if none was recorded.
     * @param hashAlgorithm The hash algorithm the requests digested with.
     */
    private fun tsaFailureDescription(kind: TimestampFailureKind?, hashAlgorithm: HashAlgorithm): String =
        when (kind) {
            TimestampFailureKind.UNREACHABLE -> "could not be reached"
            TimestampFailureKind.BUSY -> "was too busy to make a timestamp"
            TimestampFailureKind.MALFORMED_RESPONSE -> "did not return a valid timestamp"
            TimestampFailureKind.UNSUPPORTED_ALGORITHM -> "refused the hash algorithm ${hashAlgorithm.name}"
            else -> "failed"
        }

    /**
     * What becomes of a document the breaker passed over. The original is kept and the next run tries
     * again whatever the failure, but a server that refused the hash algorithm refuses it again until
     * the timestamp server is set to another, so for that failure the message names the change to make
     * rather than leave the user to wait.
     *
     * @param kind The kind of the most recent failure, or `null` if none was recorded.
     */
    private fun tsaBreakerOutlook(kind: TimestampFailureKind?): String =
        if (kind == TimestampFailureKind.UNSUPPORTED_ALGORITHM) {
            "the original was left unchanged, and the next run will be refused the same way until the " +
                "timestamp server is set to a hash algorithm it accepts"
        } else {
            "the original was left unchanged and the next run will try again"
        }

    /**
     * The [RenewJobResult] reporting [job] as unrunnable because of the configuration problem
     * [message] describes — an unresolvable profile, or a glob the platform cannot parse — followed by
     * the [unreachable] rows of the folders and files its globs could not reach.
     *
     * Counted as one error, and one more per unreachable path, so that a job which never ran cannot
     * leave the run reporting success, which would reset the last-success timestamp and hold off the
     * staleness alert.
     */
    private fun configErrorResult(
        job: RenewalJob,
        message: String,
        unreachable: List<RenewFileStatus> = emptyList(),
    ): RenewJobResult =
        RenewJobResult(
            name = job.name,
            files = listOf(
                RenewFileStatus(
                    path = "",
                    status = RenewFileStatus.Status.CONFIG_ERROR,
                    message = message,
                )
            ) + unreachable,
            errors = 1 + unreachable.size,
            notify = job.notify,
        )

    /**
     * Whether the step a document assessed as [assessment] needs is one whose *purpose* is to obtain
     * revocation data, so that failing to obtain any means the step achieved nothing.
     *
     * For [RenewalReason.LT_NOT_SEALED] and the two aging reasons the document already holds usable
     * material and the step is to seal or re-timestamp it. Those operations re-collect revocation
     * data as a side effect, and that collection can fail — an expired signing certificate makes
     * every freshly fetched response unusable — without the operation itself having failed. Letting
     * that warning veto the write would refuse to seal exactly the documents whose existing material
     * most needs anchoring before it ages out. Beside a signature that is still below B-LT they do obtain
     * some, for that signature.
     */
    private fun obtainsMaterial(assessment: RenewalAssessment): Boolean =
        obtainsMaterial(assessment.reason) || assessment.signaturesBelowLt.isNotEmpty()

    /** Whether [reason] alone calls for a step whose purpose is to obtain revocation data. */
    private fun obtainsMaterial(reason: RenewalReason?): Boolean =
        reason == RenewalReason.BELOW_LT || reason == RenewalReason.LT_REFRESH_NEEDED

    /**
     * Whether [result], which lacks revocation data or [fallsShort] of the level it was to bring every
     * signature to, is worth keeping all the same for the signatures it did help. [before] and [after] are
     * the assessments of the document and of what the step made of it.
     *
     * An extension covers all signatures of a document, but it brings nothing to one that is lost
     * ([LostSignature]), and one whose revocation data cannot be had today has to wait. Neither may cost the
     * others their renewal, as long as two things hold. The step took no signature below B-LT that was not
     * there before. And data a later run may still obtain is not missing from a signature below B-LT that is
     * sealed now, as no later run would look for it any more. One that was at B-LT already may be sealed with
     * the data it has when an archive timestamp of another is due. [renewalShortfall] then judges whether the step moved the
     * document on; where it was to obtain data, it did only when it no longer reports the same need.
     */
    private fun helpsOtherSignatures(
        before: RenewalAssessment,
        after: RenewalAssessment,
        result: ArchivingResult,
        fallsShort: Boolean,
    ): Boolean {
        val waitsForData = result.revocationDataMissing && !result.missingDataUnobtainable
        return when {
            after.need != RenewalNeed.NEEDED && after.need != RenewalNeed.NOT_NEEDED -> false
            fallsShort && after.unpreserved.isEmpty() -> false
            !before.unpreserved.containsAll(after.unpreserved) -> false
            obtainsMaterial(before.reason) -> !waitsForData && after.reason != before.reason
            else -> !waitsForData || after.signaturesBelowLt.containsAll(before.signaturesBelowLt)
        }
    }

    /**
     * What a run says of [signature], found lost in the document at [path], the first time. It names the
     * document, as the status of the last run shows the warnings without their documents.
     */
    private fun lostWarning(path: String, signature: LostSignature): String {
        val signer = signature.signer?.let { "the signature of $it" } ?: "a signature"
        val cause = when {
            signature.isBroken ->
                "cannot be preserved, as it does not verify: the document or the signature was changed after it was " +
                    "made"

            signature.isUnproven ->
                "cannot be preserved, as its signing certificate expired on ${signature.expiredAt} and no timestamp " +
                    "that counts proves that it was made before: its timestamp is later than that, or the " +
                    "certificate of the timestamp server is not trusted or could not be checked for revocation"

            else ->
                "can no longer be preserved, as its signing certificate expired on ${signature.expiredAt} before " +
                    "revocation data that counts for it was embedded"
        }
        return "${File(path).name}: $signer $cause; the document is still renewed for its other signatures"
    }

    /** The DSS identifiers of the signatures this assessment gives up, which an extension passes over. */
    private fun RenewalAssessment.lostIds(): Set<String> = lostSignatures.mapTo(mutableSetOf()) { it.id }

    /**
     * The warnings of [result] for the document's row and the job's log, without those about signatures that do
     * not verify, as [lostWarning] says once of each what every renewal would repeat.
     */
    private fun warningsOf(result: ArchivingResult): List<String> =
        result.annotatedWarnings.map { it.summary }
            .filterNot { it is LocalizableText.Keyed && it.key == MessageKey.WARNING_SIGNATURE_BROKEN }
            .map { it.english() }

    /**
     * Whether [reason] is one of the two aging reasons, for which the protection is complete and a
     * renewal achieves something only by moving the document's deadline later.
     *
     * Every other step adds something the document lacked — revocation data, or a seal over it — and
     * counts as progress even when its new timestamp is itself close to its own deadline. An aging
     * document already has all of that, so a fresh timestamp that ages out no later than the one it
     * covers changes nothing but the file.
     */
    private fun ages(reason: RenewalReason?): Boolean =
        reason == RenewalReason.TIMESTAMP_EXPIRING || reason == RenewalReason.ALGORITHM_WEAKENING

    /**
     * The level a document has to be extended to in order to close the gap [reason] names.
     *
     * [RenewalReason.LT_REFRESH_NEEDED] deliberately targets B-LT rather than B-LTA: its revocation
     * data does not cover the signature, and an archival timestamp would seal that gap rather than
     * close it. Refreshing first leaves the document at B-LT with data that does cover it, which the
     * same run seals as [RenewalReason.LT_NOT_SEALED] ([sealAfterRefresh]), or the next run when that
     * seal fails. Every other reason is closed by reaching B-LTA, which embeds revocation data and
     * anchors it in one operation.
     */
    private fun targetLevelFor(reason: RenewalReason?): SignatureLevel =
        if (reason == RenewalReason.LT_REFRESH_NEEDED) {
            SignatureLevel.PADES_BASELINE_LT
        } else {
            SignatureLevel.PADES_BASELINE_LTA
        }

    /**
     * A human-readable explanation of why nothing can be done for a document any more, naming the
     * deadline that has passed, if one has, so the operator can see how long ago the chance was lost.
     */
    private fun unrecoverableMessage(assessment: RenewalAssessment): String {
        val deadline = assessment.dueAt?.let { " (expired $it)" } ?: ""
        return when (assessment.reason) {
            RenewalReason.BELOW_LT ->
                "the signing certificate expired$deadline before revocation data was embedded, so this " +
                    "document can no longer reach ${SignatureLevel.PADES_BASELINE_LT.name}"

            RenewalReason.SIGNATURES_BROKEN ->
                "none of its signatures verifies: the document or the signatures were changed after they were made, " +
                    "so there is nothing to preserve"

            else -> "the deadline for the required preservation step has passed$deadline"
        }
    }

    /**
     * Expand a list of glob patterns to a deduplicated, sorted list of existing
     * PDF files.
     *
     * Both forward-slash and backslash separators are accepted in [globs].
     * Matching uses the relative tail of the glob pattern against the relative
     * path from the root directory, avoiding platform-specific backslash
     * escaping issues with [java.nio.file.PathMatcher] on Windows. The tail is matched through
     * [renewalGlobMatcher], in which a `**` segment followed by a separator matches zero or more
     * directories, so a recursive PDF pattern also selects the PDFs directly in the root directory.
     *
     * Wildcard matches are restricted to `.pdf` files (case-insensitive), since renewal handles PDFs
     * only; any non-PDF files a wildcard happens to match are counted and logged rather than silently
     * dropped. A literal (wildcard-free) path is taken as-is, and so is one written as
     * [cz.pizavo.omnisign.domain.model.config.literalRenewalGlob] writes the path of a file whose name
     * holds a wildcard character, such as `Faktura [[]2024-01].pdf`, whose one-character classes are
     * read back as the characters they match, so that it names that file and no other, without a walk.
     * A pattern the platform cannot parse that, as written, names an existing file is taken as that
     * file too, as earlier versions added such a file to a job without writing it so.
     *
     * The walk is fault-tolerant: a directory below the root that cannot be read is skipped rather
     * than aborting the whole batch, so a single permission problem cannot stop every job from
     * renewing. Each skipped path is logged to the application log and appended to [logFile] when
     * one is configured, so the gap is never silent.
     *
     * The walk follows symbolic links, to folders and to files, so that a root that is a link, and an
     * archive put together from links, are searched through them, and a document reached by two paths
     * is taken once where the file system tells files apart ([fileIdentity]). It follows each link
     * where it comes to one, and the links below it from there on, rather than following links
     * throughout: to find loops, Java then compares every folder with each folder above it, which on
     * Windows, where files have no key to compare, means opening both, a cost that a large archive on
     * a network share would pay with every run. A link that leads back to a folder the search is
     * already in, or whose target is gone, is logged and skipped like an unreadable folder.
     *
     * A Windows junction is followed as a symbolic link to a folder is, though Java takes it for a plain
     * folder ([isJunction]): entered as one, a junction that leads to a folder above it would be searched
     * again and again, and each document below that folder be listed once for every time.
     *
     * A file that OneDrive or other cloud storage keeps as a placeholder is a document like any other
     * ([isDataFile]), although Java counts it as no regular file: left out, it would lose its protection
     * without a word. Finding it reads nothing of it; the renewal check does, and Windows then downloads
     * what is only in the cloud. When that fails, the document is reported as failed. Java 25 searches a
     * folder kept so as it does any other. A device, a pipe, a socket and an app execution alias hold no
     * document, so a wildcard passes over them.
     *
     * What a pattern cannot reach at all is reported instead, as an error row in
     * [ResolvedGlobs.unreachable]: a root that does not exist or is not a directory, which is how a
     * share that went offline or a renamed folder looks; a root that cannot be read; a walk that
     * stops early; and a literal path that is not a file, or that names one which holds no document
     * ([isSpecialFile]). Each is logged like a skipped path. The caller counts these rows as errors, so a
     * job that could not look at its documents never lets the run report success.
     *
     * Any other pattern the platform cannot parse at all is reported as a configuration error for the
     * job, which the caller surfaces like an unresolvable profile. Both the root
     * ([kotlin.io.path.Path], which rejects characters illegal in a path) and the wildcard tail
     * ([java.nio.file.FileSystem.getPathMatcher], which rejects an unclosed `[` or `{`) raise
     * unchecked exceptions, while add-time validation inspects only the root. A root relative to a
     * Windows drive that is not there, such as `Z:docs`, which a hand-edited configuration may hold,
     * fails too: making it absolute raises an [IOError], an `Error` rather than an exception.
     * Unguarded, such a pattern would escape the whole batch, skipping every remaining job and writing
     * no run record, so a single typo would stop renewal indefinitely and leave no record of why.
     *
     * @return the matched files and the paths that could not be reached, or a description of the
     *   pattern that could not be parsed.
     */
    internal fun resolveGlobs(globs: List<String>, logFile: String? = null): Either<String, ResolvedGlobs> {
        val seen = LinkedHashSet<Any>()
        val results = mutableListOf<File>()
        val unreachable = mutableListOf<RenewFileStatus>()

        for (glob in globs) {
            val split = globRootAndTail(glob)
            if (split == null || (!isParseableGlob(glob) && File(glob).isFile)) {
                val file = File(if (split == null) renewalGlobLiteralPath(glob) else glob).absoluteFile
                val special = runCatching { file.toPath().isSpecialFile() }.getOrDefault(false)
                if (special || !file.isFile) {
                    unreachable += unreachableGlobPath(
                        file.path,
                        if (special) {
                            "it is a device, a pipe, a socket or an app execution alias, which holds no document"
                        } else {
                            "the file does not exist or cannot be reached"
                        },
                        "it was not checked",
                        null,
                        logFile,
                    )
                    continue
                }
                val attributes = runCatching { file.toPath().readAttributes<BasicFileAttributes>() }.getOrNull()
                if (seen.add(fileIdentity(file.toPath(), attributes))) results.add(file)
                continue
            }

            val (rootStr, tail) = split
            val rootPath = try {
                Path(rootStr).toAbsolutePath().normalize()
            } catch (e: IOError) {
                return malformedGlob(glob, "its directory '$rootStr' cannot be made an absolute path", e, logFile)
            } catch (e: Exception) {
                return malformedGlob(glob, "its directory '$rootStr' is not a valid path", e, logFile)
            }
            if (!rootPath.isDirectory()) {
                unreachable += unreachableGlobPath(
                    rootPath.toString(),
                    "the folder does not exist or cannot be reached",
                    "renewal glob '$glob' checked none of its documents",
                    null,
                    logFile,
                )
                continue
            }

            val matcher = try {
                renewalGlobMatcher(rootPath.fileSystem, tail)
            } catch (e: Exception) {
                return malformedGlob(glob, "'$tail' is not a valid glob pattern", e, logFile)
            }

            val matched = mutableListOf<Pair<Path, Any>>()
            var nonPdfCount = 0
            val targetGone = "what it points to does not exist or cannot be reached"
            try {
                rootPath.visitFileTree(object : SimpleFileVisitor<Path>() {
                    /**
                     * Whether the search is behind a link it follows, where Java follows the links below
                     * that one too and finds those, junctions among them, that lead back.
                     */
                    private var behindLink = false

                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (behindLink || !attrs.isOther || !isJunction(dir)) return FileVisitResult.CONTINUE
                        followLink(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) {
                            followLink(file)
                        } else if (matcher.matches(rootPath.relativize(file)) && file.isDataFile(attrs)) {
                            if (file.fileName.toString().endsWith(".pdf", ignoreCase = true)) {
                                matched.add(file to fileIdentity(file, attrs))
                            } else {
                                nonPdfCount++
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    /**
                     * Follow [link], the symbolic link or junction the walk has come to: search the folder it
                     * names, following the links in it too, or take the file it names as if it stood where
                     * [link] does. A link whose target is gone is logged and skipped.
                     */
                    private fun followLink(link: Path) {
                        val target = try {
                            link.readAttributes<BasicFileAttributes>()
                        } catch (e: IOException) {
                            logSkippedLink(link, targetGone, e, logFile)
                            return
                        }
                        if (target.isDirectory) {
                            val wasBehindLink = behindLink
                            behindLink = true
                            try {
                                link.visitFileTree(this, followLinks = true)
                            } finally {
                                behindLink = wasBehindLink
                            }
                        } else {
                            visitFile(link, target)
                        }
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        when {
                            file == rootPath -> unreachable += unreachableGlobPath(
                                rootPath.toString(),
                                "the folder cannot be read",
                                "renewal glob '$glob' checked none of its documents",
                                exc,
                                logFile,
                            )
                            exc is FileSystemLoopException ->
                                logSkippedLink(file, "it leads back to a folder the search is already in", exc, logFile)
                            !file.exists() && isJunction(file) -> logSkippedLink(file, targetGone, exc, logFile)
                            else -> logSkippedGlobPath(file, exc, logFile)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (e: IOException) {
                unreachable += unreachableGlobPath(
                    rootPath.toString(),
                    "the search of the folder stopped early",
                    "renewal glob '$glob' may have missed some of its documents",
                    e,
                    logFile,
                )
            }
            matched.sortedBy { it.first }.forEach { (path, identity) ->
                if (seen.add(identity)) results.add(path.toFile())
            }
            if (nonPdfCount > 0) {
                logger.info { "Renewal glob '$glob' matched $nonPdfCount non-PDF file(s); renewal handles PDFs only, ignoring them" }
                appendLog(logFile, "[SKIP] $glob — ignored $nonPdfCount non-PDF file(s) (PDFs only)")
            }
        }
        return ResolvedGlobs(results, unreachable).right()
    }

    /**
     * Report [glob] as unparseable, logging it to the application log and to the job's [logFile]
     * before returning the message [resolveGlobs] fails with.
     *
     * @param glob The pattern as the user configured it.
     * @param reason Which half of the pattern the platform rejected.
     * @param cause What the path or matcher API raised.
     * @param logFile The job's optional audit-log file path.
     */
    private fun malformedGlob(
        glob: String,
        reason: String,
        cause: Throwable,
        logFile: String?,
    ): Either<String, ResolvedGlobs> {
        val message = "renewal glob '$glob' cannot be used: $reason"
        logger.warn(cause) { message }
        appendLog(logFile, "[ERROR] $message")
        return message.left()
    }

    /**
     * Log a glob-walk path that had to be skipped because it could not be read — once to the
     * application log and, when configured, to the job's [logFile] — so an unreadable directory
     * never silently excludes files from renewal.
     */
    private fun logSkippedGlobPath(path: Path, cause: Exception, logFile: String?) {
        logger.warn(cause) { "Renewal could not access $path — skipping it" }
        appendLog(logFile, "[WARN] skipped unreadable path: $path — ${cause.message}")
    }

    /**
     * Log a symbolic link or junction a glob walk could not follow — once to the application log and, when
     * configured, to the job's [logFile] — so a document behind it is never silently left out.
     *
     * @param link The link that was skipped.
     * @param problem Why it could not be followed.
     * @param cause What the file system raised; its type is named in the job's log.
     * @param logFile The job's optional audit-log file path.
     */
    private fun logSkippedLink(link: Path, problem: String, cause: IOException, logFile: String?) {
        logger.warn(cause) { "Renewal skipped the link $link — $problem" }
        appendLog(logFile, "[WARN] skipped link: $link — $problem (${cause::class.simpleName})")
    }

    /**
     * What tells the file at [path] apart from every other file, so that a document a job reaches by
     * two paths, through a symbolic link and directly, is checked once: the key the file system gives
     * the file in [attributes], as Linux and macOS do, or else [path] made absolute, as on Windows,
     * where files have no such key.
     *
     * @param path The path the glob reached the file by.
     * @param attributes The file's attributes, read through any links, or `null` when they could not be.
     */
    private fun fileIdentity(path: Path, attributes: BasicFileAttributes?): Any =
        attributes?.fileKey() ?: path.toAbsolutePath().normalize().toString()

    /**
     * Report [path], a folder or file a renewal glob names, as out of reach: log it to the
     * application log and to the job's [logFile], and return the error row that counts it against
     * the job, so a job that could not look at its documents never lets the run report success.
     *
     * @param path The folder or file that could not be reached.
     * @param problem What went wrong with [path].
     * @param consequence What that means for the documents the glob covers.
     * @param cause The exception the file system raised, when there was one; its type is named in
     *   the message.
     * @param logFile The job's optional audit-log file path.
     */
    private fun unreachableGlobPath(
        path: String,
        problem: String,
        consequence: String,
        cause: IOException?,
        logFile: String?,
    ): RenewFileStatus {
        val message = "$problem${cause?.let { " (${it::class.simpleName})" }.orEmpty()}, so $consequence"
        logger.warn(cause) { "Renewal could not reach $path — $message" }
        appendLog(logFile, "[ERROR] $path — $message")
        return RenewFileStatus(path = path, status = RenewFileStatus.Status.ERROR, message = message)
    }

    /**
     * Write a timestamped copy of [originalBytes] beside [file] before the timestamp server is called for
     * it, so that a copy that cannot be written, as on a full disk, costs no timestamp, and a renewal can be
     * rolled back: a backup the job keeps, or, in a job that keeps none, a copy deleted once the write has
     * succeeded, as a write in place that fails part way or is killed would otherwise leave nothing to
     * restore the document from.
     *
     * The copy never replaces a file, as it takes a name nothing else has ([reserveBackupName]). Two jobs
     * can renew one document within a second, and so can two runs that do not share a [RenewalLock], as
     * those of two accounts or two computers on one archive. Each then has a copy of its own, and the one
     * a job without backups deletes again is never another job's backup. The backups belong to the document
     * all the same, whichever job made them, and are pruned together ([pruneBackups]).
     *
     * The bytes are written and flushed to a temporary file in the same directory, which is then moved over
     * the empty file that holds the name, so no copy is ever cut short: a run killed just between the two
     * leaves an empty file, which a later run deletes ([deleteAbandonedReservations]), while [file] is still
     * as it was. The move is tried again for a moment while another program, such as a virus scanner, has one
     * of the two open ([moveOverRetrying]). Both are removed again when a step fails.
     *
     * The copy belongs to the renewing account and is readable and writable by it alone, as a new temporary
     * file is, which keeps a backup of a confidential document from reaching anyone else. A renewed document
     * is written through [replaceFileContentsIfUnchanged] instead, which keeps the original's owner, group
     * and permissions.
     *
     * @param file The document about to be renewed.
     * @param originalBytes The pre-renewal content to preserve.
     * @return The copy that was written.
     */
    internal fun writeBackup(file: File, originalBytes: ByteArray): File {
        val directory = requireNotNull(file.absoluteFile.toPath().parent) {
            "Cannot resolve a parent directory for $file"
        }
        val tempFile = createTempFile(directory, ".${file.name}.backup.", ".tmp")
        try {
            FileChannel.open(tempFile, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(originalBytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            val backup = reserveBackupName(directory, file.name)
            try {
                moveOverRetrying(tempFile, backup)
            } catch (e: Throwable) {
                runCatching { backup.deleteIfExists() }.onFailure { e.addSuppressed(it) }
                throw e
            }
            return backup.toFile()
        } finally {
            tempFile.deleteIfExists()
        }
    }

    /**
     * Reserve the name of a new backup in [directory] by creating an empty file under it, which the file
     * system refuses in one step where the name is taken. So no two backups can end up with one name,
     * whichever jobs, runs or computers write them.
     *
     * The name is `<documentName>.<utc>.bak`, with the UTC time to the second in basic ISO form (no `:`, so
     * it is a valid filename on Windows). Where a file has that name already, the first free one
     * of `<documentName>.<utc>_2.bak`, `<documentName>.<utc>_3.bak` and so on is taken.
     *
     * @param directory The directory of the document.
     * @param documentName The file name of the document.
     * @return The empty file that holds the name.
     * @throws IOException when a file cannot be created there for another reason than a taken name.
     */
    private fun reserveBackupName(directory: Path, documentName: String): Path {
        val stem = "$documentName.${BACKUP_TIMESTAMP.format(clock.now().toLocalDateTime(TimeZone.UTC))}"
        return generateSequence(1) { it + 1 }
            .map { number -> directory / if (number == 1) "$stem.bak" else "${stem}_$number.bak" }
            .first { name ->
                try {
                    name.createFile()
                    true
                } catch (_: FileAlreadyExistsException) {
                    false
                }
            }
    }

    /**
     * Delete the oldest timestamped backups of [file], keeping [fresh], the backup this renewal has just
     * made, and the newest others up to [retention] in all. [fresh] is kept whatever its name: after the
     * clock has gone back, an older backup may bear a later instant, and keeping the newest names alone
     * would delete the backup of what the document held just before it was renewed. Only the backups
     * this class writes, named as [reserveBackupName] names them, are considered, so an unrelated `.bak`
     * file is never touched. They are ordered by the time in their name and, within one second, by the
     * number after it, the one without a number first.
     *
     * The backups are those of the document, not of one job: where two jobs renew it, the one that keeps
     * fewer deletes the older backups of the other too.
     *
     * An empty file is no backup, since no PDF is empty: it is a name that a run has reserved and has not moved
     * its copy to yet ([writeBackup]). So it is neither counted nor deleted here; a later run deletes the ones
     * that were abandoned ([deleteAbandonedReservations]).
     *
     * @param file The renewed document whose sibling backups should be pruned.
     * @param retention The number of backups to keep, [fresh] among them; at least 1.
     * @param fresh The backup this renewal made ([writeBackup]).
     */
    internal fun pruneBackups(file: File, retention: Int, fresh: File) {
        val backups = file.absoluteFile.parentFile
            ?.listFiles { candidate -> candidate.isFile && candidate.name != fresh.name }
            ?.mapNotNull { candidate -> BACKUP_NAME.matchEntire(candidate.name)?.let { candidate to it.groupValues } }
            ?.filter { (candidate, name) -> name[1] == file.name && !isKnownEmpty(candidate) }
            ?: return
        backups
            .sortedWith(compareBy({ it.second[2] }, { it.second[3].length }, { it.second[3] }))
            .dropLast(retention - 1)
            .forEach { (backup, _) -> backup.delete() }
    }

    /**
     * Delete the empty files beside [documents] that hold the name of a backup nobody will write any more: a run
     * that is killed between reserving the name and moving its copy there leaves one ([writeBackup]).
     *
     * Each run does so for all the documents a job covers, before it checks them, and not only for the ones it
     * renews: a job that keeps no backups has none to prune, and where the document was renewed within the hour
     * after the killed run, when the file has to be left alone, its next renewal may be years away.
     *
     * A run on another computer may be about to move its copy to such a name just now, so a file is left alone
     * until [RESERVATION_LIFETIME] after the time in its name. A file with contents is a backup and is never
     * deleted here, and neither is an empty one with a name [reserveBackupName] does not write, or that of a
     * document the job does not cover. A link is no reservation, whatever it points to ([isReservation]).
     *
     * @param documents The documents a job covers.
     */
    internal fun deleteAbandonedReservations(documents: List<File>) {
        documents.groupBy({ it.absoluteFile.parentFile }, { it.name }).forEach { (directory, names) ->
            val covered = names.toSet()
            directory
                ?.listFiles { candidate ->
                    val name = BACKUP_NAME.matchEntire(candidate.name)?.groupValues
                    name != null && name[1] in covered && isLongPast(name[2])
                }
                ?.forEach { candidate -> if (isReservation(candidate)) candidate.delete() }
        }
    }

    /**
     * Whether [candidate] can be what [reserveBackupName] wrote: a file that holds nothing. The entry itself is
     * looked at and no link is followed, since a name is never reserved with a link, so one with such a name is
     * somebody else's. An entry whose attributes cannot be read is no reservation either.
     */
    private fun isReservation(candidate: File): Boolean =
        try {
            val path = candidate.toPath()
            val attributes = path.readAttributes<BasicFileAttributes>(LinkOption.NOFOLLOW_LINKS)
            !attributes.isSymbolicLink && attributes.size() == 0L && path.isDataFile(attributes)
        } catch (_: IOException) {
            false
        }

    /** Whether [backup] is found to hold nothing. One whose size cannot be read counts as a backup. */
    private fun isKnownEmpty(backup: File): Boolean =
        try {
            backup.toPath().fileSize() == 0L
        } catch (_: IOException) {
            false
        }

    /**
     * Whether [stamp], the time in a backup's name, lies more than [RESERVATION_LIFETIME] back. Digits that
     * name no time do not.
     */
    private fun isLongPast(stamp: String): Boolean {
        val reservedAt = BACKUP_TIMESTAMP.parseOrNull(stamp)?.toInstant(TimeZone.UTC) ?: return false
        return clock.now() - reservedAt > RESERVATION_LIFETIME
    }

    /**
     * Confirm [file]'s directory accepts writes before the expensive timestamp call, by creating and
     * immediately deleting a probe file there. Returns an error message when the directory cannot be
     * written (so the renewal is skipped without a wasted TSA round-trip), or `null` when it is
     * writable. The probe file is always removed — even if anything fails — so none is left behind.
     *
     * @param file The document about to be renewed.
     * @return `null` when the directory is writable, or a human-readable reason it is not.
     */
    internal fun probeDirectoryWritable(file: File): String? {
        val directory = file.absoluteFile.toPath().parent
            ?: return "could not resolve a directory for $file"
        var probe: Path? = null
        return try {
            probe = createTempFile(directory, ".${file.name}.probe.", ".tmp")
            null
        } catch (e: Exception) {
            "cannot write to $directory (check permissions and free space): ${e.message}"
        } finally {
            probe?.let { p ->
                runCatching { p.deleteIfExists() }
                    .onFailure { logger.warn(it) { "Could not delete writability-probe file $p" } }
            }
        }
    }

    /**
     * Say why [file], a document due for renewal, may not be written to, before the expensive timestamp
     * call: it is read-only, as the read-only attribute makes a file on Windows, or this account may not
     * write to it. [replaceFileContents] refuses such a file, so without this check every run would pay
     * for a timestamp it cannot keep for as long as the document stays so.
     *
     * @param file The document about to be renewed.
     * @return `null` when [file] may be written to, or a human-readable reason it may not.
     */
    private fun documentWriteRefusal(file: File): String? =
        if (file.toPath().isWritable()) {
            null
        } else {
            "the document is read-only, or this account may not write to it, so the timestamp server " +
                "was not called; the original was left unchanged"
        }

    /**
     * Settle a renewal whose bytes could not replace [file], and say why. The [originalCopy] written of
     * [file] just before is deleted again only when [file] still holds [originalBytes]: it then only
     * repeats the original, and a document that cannot be written to would otherwise gain a copy with
     * every run. Otherwise [file] may be incomplete, so the copy to restore it from is kept and named: a
     * write in place that failed part way says so ([IncompleteWriteException]), but what the writer does
     * not wrap, such as an [OutOfMemoryError] after the file was cut, can leave it incomplete as well, so
     * the type of the failure alone cannot tell that [file] is unchanged. The copy is a backup the job
     * keeps, or, in a job that keeps no backups, the one copy there is. No backup is pruned after a
     * failed write, so that none of those that may be needed, the copy least of all, is deleted.
     *
     * @param file The document that was being renewed.
     * @param error What [replaceFileContentsIfUnchanged] threw.
     * @param originalCopy The copy of [file] written before the write ([writeBackup]).
     * @param originalBytes What [file] held before the write.
     * @param retention How many backups of each document the job keeps.
     * @return Why the document was not renewed and what became of it, for the job's log and its row.
     */
    private fun settleFailedWrite(
        file: File,
        error: Throwable,
        originalCopy: File,
        originalBytes: ByteArray,
        retention: Int,
    ): String {
        val reason = writeFailureReason(error)
        if (file.holds(originalBytes)) {
            runCatching { originalCopy.toPath().deleteIfExists() }
                .onFailure { logger.warn(it) { "Could not delete $originalCopy, a copy of an unchanged document" } }
            return "the renewed document could not replace the original: $reason; the original was left unchanged"
        }
        val restore = if (retention > 0) {
            "restore it from its backup ${originalCopy.name}"
        } else {
            "restore it from ${originalCopy.name}, the copy of it made before the write"
        }
        val damage = if (error is IncompleteWriteException) {
            "the renewed document was being written over the original in place and the write failed part " +
                "way: $reason, so the original may be incomplete"
        } else {
            "the renewed document could not replace the original: $reason, and the original may have been changed"
        }
        return "$damage; $restore"
    }

    /**
     * Whether this file can be read and holds exactly [bytes], the sign [settleFailedWrite] takes that a
     * failed write left it as it was.
     */
    private fun File.holds(bytes: ByteArray): Boolean =
        runCatching { readBytes().contentEquals(bytes) }.getOrDefault(false)

    /**
     * Why writing a renewed document failed, as the CLI words a failed write: the reason the file system
     * gave, or, for a failure it gives none for, what the type of the exception tells, and then that
     * type, which the bare message of a failed move, the two paths it moved between, leaves out.
     *
     * @param error What [replaceFileContentsIfUnchanged] threw; of an [IncompleteWriteException], the failure
     *   inside it.
     */
    private fun writeFailureReason(error: Throwable): String {
        val failure = (error as? IncompleteWriteException)?.failure ?: error
        val reason = (failure as? FileSystemException)?.reason ?: when (failure) {
            is AccessDeniedException -> "this account may not replace it, or a program has it open"
            is FileSystemException -> "the file system refused the change"
            else -> failure.message ?: "an input or output error occurred"
        }
        return "$reason (${failure::class.simpleName})"
    }

    /**
     * Re-run the coverage-aware renewal check on the just-produced [outputBytes] before they
     * overwrite [file]. A sound step must parse, and its assessment is what [renewalShortfall] judges
     * to decide whether the step moved the document on.
     *
     * The bytes are checked through a short-lived verify file in [file]'s own directory — the same
     * path that decides renewal in the first place — which is always deleted afterwards. That
     * directory is used rather than the system temp directory because it is already known to be
     * writable ([probeDirectoryWritable] has just checked it) and to have room for these bytes, which
     * are about to be written there anyway. Neither holds for a shared temp location that may be small
     * or memory-backed.
     *
     * The check judges the level under [resolvedConfig]'s trust anchors, the ones the job's
     * extension validated under, so that a step is not mistaken for one that moved nothing on
     * merely because other anchors read the result at a lower level.
     *
     * The suffix is deliberately not `.pdf`. A run killed before the `finally` below — a crash, a
     * reboot, power loss — leaves the verify file behind, and [resolveGlobs] admits a wildcard match
     * only when it ends in `.pdf` (see its `nonPdfCount` branch). That check is what keeps every other
     * temporary file this class writes invisible to the next run. A `.pdf` verify file would step
     * around it and be picked up as a document of the job: counted, re-validated, and possibly
     * re-timestamped on every run from then on.
     *
     * A [CancellationException] raised during the check is re-thrown rather than turned into a reason,
     * so that cancelling the run stops it instead of failing one document and moving on to the next.
     *
     * @return the renewed document's assessment, or a human-readable reason it could not be assessed.
     */
    private suspend fun assessRenewedOutput(
        file: File,
        outputBytes: ByteArray,
        resolvedConfig: ResolvedConfig,
        bufferDays: Int,
    ): Either<String, RenewalAssessment> {
        val directory = file.absoluteFile.toPath().parent
            ?: return "could not resolve a directory to validate the renewed document".left()
        val verifyFile = try {
            createTempFile(directory, ".${file.name}.verify.", ".tmp")
        } catch (e: Exception) {
            return "could not stage the renewed document for validation: ${e.message}".left()
        }
        return try {
            verifyFile.writeBytes(outputBytes)
            checkRenewalUseCase(verifyFile.absolutePathString(), bufferDays, resolvedConfig)
                .mapLeft { "the renewed document failed validation: ${it.message}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "could not validate the renewed document: ${e.message}".left()
        } finally {
            verifyFile.deleteIfExists()
        }
    }

    /**
     * Why a step that took a document assessed as [before] to one assessed as [after] did not move it
     * on, or `null` when it did. The test is progress, not that nothing is due any more.
     *
     * The distinction matters once a step can be partial. Refreshing stale revocation data leaves a
     * document at B-LT that legitimately still needs sealing, and demanding "needs nothing" would
     * reject that progress and preserve the weaker original for ever. Re-reporting the very same
     * reason, on the other hand, means the extension changed nothing that mattered.
     *
     * For the two aging reasons the reason alone cannot tell, because a fresh timestamp from a server
     * whose certificate or key does not outlast the renewal buffer reports the very reason of the
     * timestamp it covers. The deadlines decide instead: the step counts only when it moves the
     * deadline later. Judged by reason, a document such a server sealed would be renewed through it
     * on every run, growing each time and gaining nothing; and a step that does reach further, but
     * not past the buffer, would be thrown away although it extends the protection.
     *
     * An algorithm the validation policy refuses already ([RenewalAssessment.algorithmRefused]) may have
     * no date to compare. A new timestamp the policy accepts is always progress where it seals one the
     * policy refuses, whatever the dates of the two, and one it refuses is none, unless both timestamps
     * have a date and the new one's is later.
     *
     * A renewal that also brought up a signature that was below B-LT added what the document lacked, so it
     * is progress whatever its deadline.
     *
     * @param tsaUrl The timestamp server the step used, named in the explanation.
     * @param bufferDays The job's renewal buffer, named in the explanation.
     */
    private fun renewalShortfall(
        before: RenewalAssessment,
        after: RenewalAssessment,
        tsaUrl: String?,
        bufferDays: Int,
    ): String? {
        if (after.need != RenewalNeed.NEEDED) return null
        val beforeDue = before.dueAt
        val afterDue = after.dueAt
        val aging = ages(before.reason) && ages(after.reason)
        val noGain = "${bornDueCause(after, tsaUrl, bufferDays)}, so renewing through it cannot extend the " +
            "protection; the original was left unchanged"
        return when {
            aging && !after.unpreserved.containsAll(before.signaturesBelowLt) -> null

            aging && before.algorithmRefused && !after.algorithmRefused -> null

            aging && beforeDue != null && afterDue != null ->
                if (afterDue > beforeDue) {
                    null
                } else {
                    "the new timestamp would be due for renewal by $afterDue, no later than the document's " +
                        "current deadline ($beforeDue): $noGain"
                }

            aging && after.algorithmRefused -> "the new timestamp would be due for renewal at once: $noGain"

            after.reason == before.reason ->
                "the renewed document still reports the same need (${before.reason?.name})"

            else -> null
        }
    }

    /**
     * The warning for a kept step whose new timestamp, assessed as [seal], is itself already due for
     * renewal, or `null` when it is not.
     *
     * Such a step was kept because it moved the document on, but the next run will find the document
     * due again and unable to gain through the same server, and that renewal will be refused. Nothing
     * the scheduler does can change that; the configuration has to, so the operator is told now rather
     * than when the refusals start.
     */
    private fun bornDueWarning(seal: RenewalAssessment, tsaUrl: String?, bufferDays: Int): String? {
        if (seal.need != RenewalNeed.NEEDED || !ages(seal.reason)) return null
        if (seal.dueAt == null && !seal.algorithmRefused) return null
        val due = seal.dueAt?.let { "by $it" } ?: "at once"
        val remedy = if (seal.algorithmRefused) {
            "use a timestamp server, and a hash algorithm for it, that the validation policy accepts"
        } else {
            "use a timestamp server whose certificate and signing key outlast the renewal buffer"
        }
        return "the new timestamp is itself due for renewal $due: ${bornDueCause(seal, tsaUrl, bufferDays)}, so the " +
            "next run cannot extend the protection through it; $remedy"
    }

    /**
     * Why a timestamp from [tsaUrl], assessed as [seal], is due for renewal as soon as it is issued.
     *
     * [RenewalReason.ALGORITHM_WEAKENING] is worded without blaming the server alone: besides the
     * server's signature algorithm and key size it covers the message-imprint digest, which the
     * requester chooses.
     */
    private fun bornDueCause(seal: RenewalAssessment, tsaUrl: String?, bufferDays: Int): String = when {
        seal.algorithmRefused -> "the timestamps from ${timestampServer(tsaUrl)} ${refusedCause()}"

        seal.reason == RenewalReason.ALGORITHM_WEAKENING ->
            "the timestamps from ${timestampServer(tsaUrl)} rely on an algorithm or key size that stops " +
                "being acceptable within the $bufferDays-day renewal buffer"

        else ->
            "${timestampServer(tsaUrl)} signs with a certificate that expires within the " +
                "$bufferDays-day renewal buffer"
    }

    /** What a message says of timestamps the validation policy refuses, for their algorithms or key size. */
    private fun refusedCause(): String =
        "rely on an algorithm or key size that the validation policy does not accept"

    /**
     * How a message names the timestamp server at [tsaUrl], which is unknown when `null`. The messages reach the
     * job's log and the run's record, so the URL is written as [shownUrl] shows it, without its credentials.
     */
    private fun timestampServer(tsaUrl: String?): String =
        tsaUrl?.let { "the timestamp server ${shownUrl(it)}" } ?: "the timestamp server"

    /**
     * Seal a document that has just been refreshed, in the same run.
     *
     * Refreshing stale revocation data leaves the document at B-LT with material that now covers the
     * signature but has nothing anchoring it — the state the next run would seal anyway. Doing it
     * here spares the document a day in the one state that carries no proof of existence at all,
     * without weakening the rule that produced the two steps: the seal happens only after the
     * refreshed bytes have been re-assessed and found to need exactly sealing, so stale material can
     * still never be frozen under a timestamp.
     *
     * A failure is not an error. The refresh itself succeeded and is worth keeping; the caller writes
     * the refreshed document and the next run seals it, which is precisely the behaviour this
     * optimisation shortcuts. The seal is the one step of the two that calls the timestamp server,
     * though, so the caller still counts its failure towards the breaker, and its success resets the
     * count, as for any other document; once the breaker has tripped, the caller does not seal at all.
     *
     * @param refreshed The assessment of [refreshedBytes], which the seal has to move on from.
     * @return the error the extension that seals failed with; or the sealed document with its
     *   assessment, or `null` when the timestamp server answered but the seal does not stand, so that
     *   the refreshed bytes do.
     */
    private suspend fun sealAfterRefresh(
        file: File,
        refreshed: RenewalAssessment,
        refreshedBytes: ByteArray,
        resolvedConfig: ResolvedConfig,
        bufferDays: Int,
    ): OperationResult<RenewedOutput?> {
        val sealed = extendDocumentUseCase(
            ArchivingParameters(
                inputBytes = refreshedBytes,
                inputName = file.name,
                targetLevel = SignatureLevel.PADES_BASELINE_LTA,
                resolvedConfig = resolvedConfig,
                lostSignatures = refreshed.lostIds(),
            )
        ).getOrElse { return it.left() }

        val fallsShort = sealed.fallsShortOf(SignatureLevel.PADES_BASELINE_LTA)
        if (fallsShort && refreshed.unpreserved.isEmpty()) return null.right()
        val assessment = assessRenewedOutput(file, sealed.outputBytes, resolvedConfig, bufferDays).getOrNull()
            ?: return null.right()
        if (fallsShort && !helpsOtherSignatures(refreshed, assessment, sealed, fallsShort = true)) return null.right()
        if (renewalShortfall(refreshed, assessment, resolvedConfig.timestampServer?.url, bufferDays) != null) {
            return null.right()
        }
        return RenewedOutput(sealed.outputBytes, assessment).right()
    }

    /**
     * A document produced by a step that has been checked to move the original on, together with
     * the assessment that check made of it — which the caller still needs, to learn when the new seal
     * falls due.
     *
     * @property bytes The produced document.
     * @property assessment The renewal assessment of [bytes].
     */
    private class RenewedOutput(val bytes: ByteArray, val assessment: RenewalAssessment)

    /**
     * Build a [ResolvedConfig] for a renewal job, under the job's own profile or, when it names
     * none, the active one.
     *
     * A profile that does not exist, named by the job or active, is a configuration error rather
     * than no profile: resolving without it would renew the job's documents under the global
     * timestamp server and trust settings, which the job was never set up to use.
     */
    private fun resolveJobConfig(
        appConfig: AppConfig,
        job: RenewalJob,
    ): Either<ConfigurationError.InvalidConfiguration, ResolvedConfig> {
        val profileName = job.profile ?: appConfig.activeProfile
        val profileConfig = profileName?.let { name ->
            appConfig.profiles[name] ?: return ConfigurationError.profileNotFound(name).left()
        }
        return ResolvedConfig.resolve(
            global = appConfig.global,
            profile = profileConfig,
            operationOverrides = null,
        )
    }

    /**
     * Append a single structured log line to [logFile], prefixed with an
     * ISO-8601 timestamp. A write failure is reported to the application log and otherwise
     * ignored, so a broken job log file never aborts a renewal run.
     */
    private fun appendLog(logFile: String?, message: String) {
        if (logFile == null) return
        try {
            File(logFile).apply { parentFile?.mkdirs() }
                .appendText("${clock.now()} $message\n")
        } catch (e: Exception) {
            logger.warn(e) { "Could not write to renewal log file $logFile" }
        }
    }

    /**
     * Record a per-file renewal failure both to the application log — so it is captured even when
     * no job [logFile] is configured — and to the job's [logFile] audit trail, mirroring
     * [logSkippedGlobPath] for the error case. The caller still updates its counters and the
     * [RenewFileStatus] list.
     *
     * @param logFile The job's optional audit-log file path.
     * @param path The document that failed renewal.
     * @param reason A human-readable description of the failure.
     */
    private fun logFileError(logFile: String?, path: String, reason: String) {
        logger.warn { "Renewal failed for $path — $reason" }
        appendLog(logFile, "[ERROR] $path — $reason")
    }

    /**
     * What [resolveGlobs] found for a job's patterns.
     *
     * @property files The existing documents the patterns match, without duplicates.
     * @property unreachable One [RenewFileStatus.Status.ERROR] row for each folder or file the patterns
     *   name that could not be reached or searched, which the job counts as an error.
     */
    internal data class ResolvedGlobs(
        val files: List<File>,
        val unreachable: List<RenewFileStatus>,
    )

    /**
     * What a run of [runBatch] did, as [recordRun] needs it to write the run record.
     *
     * @property result What the run reports to its caller.
     * @property assessedPaths The documents whose renewal check answered in this run. A terminal
     *   document reported before that is not among them was not looked at, by a run of another job, a
     *   job that could not run or a run that could not start, so it stays in the record.
     * @property jobsLeftOut The configured jobs the run did not run, as a run of one job among several
     *   does, which a [StalenessAlert] names.
     */
    private data class BatchRun(
        val result: RenewBatchResult,
        val assessedPaths: Set<String> = emptySet(),
        val jobsLeftOut: List<String> = emptyList(),
    ) {

        /** Whether the run left configured jobs out: its success then says nothing about those. */
        val partial: Boolean
            get() = jobsLeftOut.isNotEmpty()
    }

    companion object {
        /**
         * How many consecutive documents may fail against the same TSA before a run stops calling it.
         *
         * A threshold above one keeps the breaker from making things worse. Without a breaker, a brief
         * outage costs only the documents attempted while it lasted; tripping on the first failure
         * would turn that same outage into a lost batch.
         *
         * The attempts are spent on successive documents rather than on retrying one, so that a server
         * which is merely flaky still makes progress: three separate documents may partly succeed
         * where three retries of the same one would not.
         */
        internal const val TSA_FAILURE_LIMIT: Int = 3

        /**
         * How many runs in a row must be killed before the user is told about it.
         *
         * One interruption is an ordinary restart landing on the nightly batch, and saying so would
         * be noise. Three in a row is a pattern, and reaching it takes about as many days — far
         * sooner than the staleness alert's default fortnight, which in any case never fires for
         * interrupted runs because it is only evaluated by a run that finishes.
         */
        internal const val INTERRUPTION_ALERT_THRESHOLD: Int = 3

        /**
         * Formats the UTC date and time embedded in a backup file name, in basic ISO-8601
         * (e.g. `20260614T020000Z`) so the name is a valid filename on Windows (no `:`).
         */
        private val BACKUP_TIMESTAMP: DateTimeFormat<LocalDateTime> = LocalDateTime.Format {
            date(LocalDate.Formats.ISO_BASIC)
            char('T')
            hour()
            minute()
            second()
            char('Z')
        }

        /**
         * The name [reserveBackupName] gives a backup: the name of the document, the time in the form of
         * [BACKUP_TIMESTAMP], and the number that follows it where the name without one was taken.
         */
        private val BACKUP_NAME = Regex("""(.+)\.(\d{8}T\d{6}Z)(?:_([2-9]|[1-9]\d+))?\.bak""")

        /**
         * How long an empty file under a backup's name is taken for the name a renewal running now has
         * reserved, which it holds for no more than a moment. Computers that share an archive need not agree
         * on the time to the minute, so the wait is far longer than that.
         */
        private val RESERVATION_LIFETIME: Duration = 1.hours
    }
}






