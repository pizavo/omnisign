package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.denyReading
import cz.pizavo.omnisign.data.file.APP_ALIAS_TAG
import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.data.file.moveOver
import cz.pizavo.omnisign.data.file.replaceFileContentsIfUnchanged
import cz.pizavo.omnisign.data.file.withJunction
import cz.pizavo.omnisign.data.file.withPlaceholder
import cz.pizavo.omnisign.data.file.withReparseTag
import cz.pizavo.omnisign.data.file.withSocketFile
import cz.pizavo.omnisign.data.service.FileRenewalRunRecordStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.StalenessAlert
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.RenewalAlertSink
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.port.RenewalLock
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileAttributesView
import kotlin.io.path.fileStore
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.name
import kotlin.io.path.readAttributes
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Unit tests for [RenewBatchUseCase].
 *
 * A run whose configuration cannot be read reports the error's message without its closing period,
 * then its details in parentheses, so that the notification, which ends the sentence itself, reads
 * as one.
 */
class RenewBatchUseCaseTest : FunSpec({

    val tmpDir = tempdir()
    val freeDrive = if (System.getProperty("os.name", "").startsWith("Windows")) {
        ('Z' downTo 'D').firstOrNull { letter ->
            FileSystems.getDefault().rootDirectories.none { it.toString().first().uppercaseChar() == letter }
        }
    } else {
        null
    }
    val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
    val dos = !posix && tmpDir.toPath().fileStore().supportsFileAttributeView(DosFileAttributeView::class.java)
    val links = try {
        File(tmpDir, "probe-link").toPath().createSymbolicLinkPointingTo(File(tmpDir, "probe-target").toPath())
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
    val windows = System.getProperty("os.name", "").startsWith("Windows")

    /** Whether files have alternate data streams, as on the usual file system of Windows. */
    val streams = windows &&
        tmpDir.toPath().fileStore().supportsFileAttributeView(UserDefinedFileAttributeView::class.java)

    /** The alternate data stream of this file called [name], as Windows lets a program open one. */
    fun File.stream(name: String): File = File("$path:$name")

    val archivingRepository: ArchivingRepository = mockk()
    val configRepository: ConfigRepository = mockk()

    val checkRenewal = CheckArchivalRenewalUseCase(archivingRepository)
    val extend = ExtendDocumentUseCase(archivingRepository)
    val grantingLock: RenewalLock = mockk { every { tryAcquire() } returns AutoCloseable {} }
    val runRecordStore: RenewalRunRecordStore = mockk(relaxed = true)
    val configFile = "/home/user/.config/omnisign/config.json"
    val fileReplacement = "cz.pizavo.omnisign.data.file.FileReplacementKt"

    beforeTest {
        clearMocks(archivingRepository, configRepository, runRecordStore)
        coEvery { configRepository.loadConfig() } coAnswers { configRepository.getCurrentConfig().right() }
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.notNeeded().right()
    }

    fun subDir(name: String) = File(tmpDir, name).also { it.mkdirs() }

    fun globDir(dir: File) = dir.absolutePath.replace('\\', '/') + "/*.pdf"

    /** Give this file the times of one that was made and written [age] ago, as far as the system lets a program. */
    fun File.aged(age: Duration): File = apply {
        val time = FileTime.fromMillis((Clock.System.now() - age).toEpochMilliseconds())
        toPath().fileAttributesView<BasicFileAttributeView>().setTimes(time, null, time)
    }

    /**
     * Whether a file can be made to look old. Linux and macOS keep when it last changed in any way, which no program
     * can set, and a run goes by that too.
     */
    val ageable = windows

    val baseGlobal = GlobalConfig(
        defaultHashAlgorithm = HashAlgorithm.SHA256,
        defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA,
        timestampServer = TimestampServerConfig(url = "https://tsa.example.com"),
    )
    val baseConfig = AppConfig(global = baseGlobal)

    /** The use case under test, reading [appConfig] and [clock], and the shared mocks for the rest. */
    fun useCaseWith(appConfig: AppConfig, clock: Clock = Clock.System): RenewBatchUseCase {
        coEvery { configRepository.getCurrentConfig() } returns appConfig
        return RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, runRecordStore, clock = clock)
    }

    /** Have the archive find [file] due for a re-timestamp, which turns it into a B-LTA document holding [renewed]. */
    fun dueForRenewal(file: File, renewed: String = "RENEWED") {
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns ArchivingResult(
            outputBytes = renewed.toByteArray(),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()
    }

    /** Run the one job `j` over the PDFs in [dir], keeping [backups] backups of each, and return its result. */
    suspend fun renewIn(dir: File, backups: Int = 0): RenewBatchResult {
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = backups)
        return useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()
    }

    test("returns null when requested job name does not exist") {
        val uc = useCaseWith(baseConfig)
        val result = uc(jobName = "nonexistent")
        result.shouldBeNull()
    }

    test("a job name the configuration does not hold leaves no run in the record of a fresh install") {
        val store = FileRenewalRunRecordStore(File(tmpDir, "unknown-job-fresh.json").toPath())
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        uc(jobName = "typo").shouldBeNull()

        store.load().shouldBeNull()
    }

    test("a job name the configuration does not hold leaves the record of the last run as it was") {
        val store = FileRenewalRunRecordStore(File(tmpDir, "unknown-job-kept.json").toPath())
        val lastRun = RenewalRunRecord(
            lastRunAt = Instant.fromEpochSeconds(1_000_000),
            outcome = RenewalRunOutcome.SUCCESS,
            checked = 4,
            lastSuccessAt = Instant.fromEpochSeconds(1_000_000),
        )
        store.save(lastRun)
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        uc(jobName = "typo").shouldBeNull()

        store.load() shouldBe lastRun
    }

    test("returns empty jobs list when no renewal jobs configured") {
        val uc = useCaseWith(baseConfig)
        val result = uc()
        result.shouldNotBeNull()
        result.jobs shouldHaveSize 0
        result.checked shouldBe 0
    }

    test("skips files not needing renewal") {
        val dir = subDir("skip")
        val file = File(dir, "skip-ok.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.notNeeded().right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.skipped shouldBe 1
        result.renewed shouldBe 0
        result.errors shouldBe 0
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.SKIPPED
    }

    test("skips signature-less documents as an informational skip, not an error") {
        val dir = subDir("no-signature")
        val file = File(dir, "doc-timestamp-only.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.noSignature().right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.skipped shouldBe 1
        result.renewed shouldBe 0
        result.errors shouldBe 0
        val status = result.jobs.first().files.first()
        status.status shouldBe RenewFileStatus.Status.SKIPPED
        status.message shouldBe "No signature to renew"
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("renews files needing renewal in-place") {
        val dir = subDir("renew")
        val file = File(dir, "renew-expiring.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.inputName == file.name }
            )
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.skipped shouldBe 0
        result.errors shouldBe 0
        result.success shouldBe true
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.RENEWED
    }

    test("a document below B-LT is promoted by default") {
        val dir = subDir("promote")
        val file = File(dir, "b-t.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.BELOW_LT, Clock.System.now() + 365.days).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.jobs.first().files.first().reason shouldBe RenewalReason.BELOW_LT
        coVerify {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA }
            )
        }
    }

    test("a job that opts out of promotion reports the file rather than ignoring it") {
        val dir = subDir("no-promote")
        val file = File(dir, "b-t-left.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.BELOW_LT, Clock.System.now() + 365.days).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), promoteBelowLt = false)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 0
        result.skipped shouldBe 1
        val status = result.jobs.first().files.first()
        status.status shouldBe RenewFileStatus.Status.SKIPPED_BY_POLICY
        status.reason shouldBe RenewalReason.BELOW_LT
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a refresh is sealed in the same run once the refreshed bytes ask for sealing") {
        val dir = subDir("chain")
        val file = File(dir, "chained.pdf").also { it.writeBytes("original".toByteArray()) }
        val refreshed = "refreshed".toByteArray()
        val sealed = "sealed".toByteArray()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right() andThen
            RenewalAssessment.notNeeded().right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT }
            )
        } returns ArchivingResult(
            outputBytes = refreshed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
        ).right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA }
            )
        } returns ArchivingResult(
            outputBytes = sealed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readBytes() shouldBe sealed
        result.jobs.first().files.first().reason shouldBe RenewalReason.LT_NOT_SEALED
    }

    test("a refresh whose sealing fails still keeps the refreshed document") {
        val dir = subDir("chain-degrade")
        val file = File(dir, "degraded.pdf").also { it.writeBytes("original".toByteArray()) }
        val refreshed = "refreshed".toByteArray()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT }
            )
        } returns ArchivingResult(
            outputBytes = refreshed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
        ).right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA }
            )
        } returns ArchivingError.ExtensionFailed(LocalizableText.Literal("TSA unreachable")).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readBytes() shouldBe refreshed
        result.jobs.first().files.first().reason shouldBe RenewalReason.LT_REFRESH_NEEDED
    }

    test("stale LT material is refreshed to B-LT rather than sealed at B-LTA") {
        val dir = subDir("refresh")
        val file = File(dir, "stale-lt.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        coVerify {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT }
            )
        }
    }

    test("a file past its deadline is terminal — counted apart from errors, run still successful") {
        val dir = subDir("terminal")
        val original = "original".toByteArray()
        val file = File(dir, "expired-signer.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, Clock.System.now() - 30.days, listOf("Jane Doe"))
                .right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.unrecoverable shouldBe 1
        result.errors shouldBe 0
        result.renewed shouldBe 0
        result.success shouldBe true
        val status = result.jobs.first().files.first()
        status.status shouldBe RenewFileStatus.Status.UNRECOVERABLE
        status.message.shouldNotBeNull() shouldStartWith "the signing certificate of Jane Doe expired on "
        file.readBytes() shouldBe original
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a terminal file keeps the run record successful so staleness can still clear") {
        val dir = subDir("terminal-record")
        File(dir, "expired.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, Clock.System.now() - 1.days).right()
        coEvery { runRecordStore.load() } returns null
        val saved = slot<RenewalRunRecord>()
        coEvery { runRecordStore.save(capture(saved)) } returns Unit

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        saved.captured.outcome shouldBe RenewalRunOutcome.SUCCESS
        saved.captured.unrecoverable shouldBe 1
        saved.captured.lastSuccessAt.shouldNotBeNull()
    }

    test("an extension that confirms the deadline has passed is terminal, not a recurring error") {
        val dir = subDir("confirmed-terminal")
        val original = "original".toByteArray()
        val file = File(dir, "confirmed.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(
                RenewalReason.LT_REFRESH_NEEDED,
                Clock.System.now() - 30.days,
                deadlineIsFinal = true,
            ).copy(expiredSigners = listOf("Jane Doe")).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "no better".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.unrecoverable shouldBe 1
        result.errors shouldBe 0
        result.success shouldBe true
        val row = result.jobs.first().files.first()
        row.status shouldBe RenewFileStatus.Status.UNRECOVERABLE
        row.message.shouldNotBeNull() shouldContain "can be obtained for the signature of Jane Doe: the deadline passed"
        file.readBytes() shouldBe original
    }

    test("a stale revocation horizon in the past is not mistaken for a closed window") {
        val dir = subDir("stale-horizon")
        val file = File(dir, "old-crl.pdf").also { it.writeBytes("original".toByteArray()) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(
                RenewalReason.LT_REFRESH_NEEDED,
                Clock.System.now() - 30.days,
                deadlineIsFinal = false,
            ).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "no better".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        result.unrecoverable shouldBe 0
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.ERROR
    }

    test("a seal is not vetoed because re-collecting revocation data failed") {
        val dir = subDir("seal-anyway")
        val file = File(dir, "sound-lt.pdf").also { it.writeBytes("original".toByteArray()) }
        val sealed = "sealed archive".toByteArray()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED, Clock.System.now() - 7.days).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = sealed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        result.unrecoverable shouldBe 0
        file.readBytes() shouldBe sealed
    }

    test("a re-timestamp is not vetoed because re-collecting revocation data failed") {
        val dir = subDir("retimestamp-anyway")
        val file = File(dir, "doubted-lta.pdf").also { it.writeBytes("original".toByteArray()) }
        val renewed = "re-timestamped archive".toByteArray()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = renewed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readBytes() shouldBe renewed
    }

    test("an extension that fails while the deadline is still ahead stays an error") {
        val dir = subDir("still-recoverable")
        val file = File(dir, "recoverable.pdf").also { it.writeBytes("original".toByteArray()) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, Clock.System.now() + 30.days).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "no better".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        result.unrecoverable shouldBe 0
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.ERROR
    }

    test("a terminal file already reported is counted but not logged or notified again") {
        val dir = subDir("terminal-repeat")
        val file = File(dir, "already-reported.pdf").also { it.createNewFile() }
        val log = File(dir, "job.log")
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, Clock.System.now() - 1.days).right()
        coEvery { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.SUCCESS,
            unrecoverablePaths = listOf(file.absolutePath),
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.unrecoverable shouldBe 1
        result.jobs.first().newlyUnrecoverable shouldBe 0
        log.exists() shouldBe false
    }

    test("an extension from below B-LT that embedded no usable revocation data is an error and leaves the file untouched") {
        val dir = subDir("no-revocation")
        val original = "original archive".toByteArray()
        val file = File(dir, "no-revocation.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.BELOW_LT).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "weaker output".toByteArray(),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            revocationDataMissing = true,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3)
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        result.success shouldBe false
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.ERROR
        result.jobs.first().files.first().message shouldContain "could not embed the revocation data"
        file.readBytes() shouldBe original
        dir.listFiles { f: File -> f.name.endsWith(".bak") }?.size shouldBe 0
    }

    test("an extension that landed below B-LTA is an error and leaves the file untouched") {
        val dir = subDir("below-lta")
        val original = "original archive".toByteArray()
        val file = File(dir, "below-lta.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "weaker output".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_T.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_T,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        val status = result.jobs.first().files.first()
        status.status shouldBe RenewFileStatus.Status.ERROR
        status.message shouldContain SignatureLevel.PADES_BASELINE_T.name
        file.readBytes() shouldBe original
    }

    test("an extension whose level could not be established is an error, not an assumed success") {
        val dir = subDir("unknown-level")
        val original = "original archive".toByteArray()
        val file = File(dir, "unknown-level.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = "unreadable output".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            annotatedWarnings = listOf(
                AnnotatedWarning(
                    LocalizableText.of(
                        MessageKey.WARNING_LEVEL_UNCONFIRMED, SignatureLevel.PADES_BASELINE_LTA.name,
                    ),
                ),
            ),
            achievedLevel = null,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        val status = result.jobs.first().files.first()
        status.status shouldBe RenewFileStatus.Status.ERROR
        status.message shouldContain "could not be established"
        file.readBytes() shouldBe original
    }

    test("an extension that reached B-LTA is written even though the level was read back") {
        val dir = subDir("reached-lta")
        val file = File(dir, "reached-lta.pdf").also { it.writeBytes("original".toByteArray()) }
        val renewed = "renewed archive".toByteArray()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = renewed,
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readBytes() shouldBe renewed
    }

    test("dry-run mode does not modify files") {
        val dir = subDir("dry-run")
        val file = File(dir, "dry-run.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc(dryRun = true)

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.dryRun shouldBe true
        result.jobs.first().files.first().status shouldBe RenewFileStatus.Status.DRY_RUN
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a dry run names the step each document would take, in its row and in the job's log") {
        val dir = subDir("dry-run-steps")
        val steps = listOf(
            File(dir, "a-promote.pdf") to RenewalReason.BELOW_LT,
            File(dir, "b-refresh.pdf") to RenewalReason.LT_REFRESH_NEEDED,
            File(dir, "c-renew.pdf") to RenewalReason.TIMESTAMP_EXPIRING,
        )
        steps.forEach { (file, reason) ->
            file.writeText("ORIGINAL")
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                RenewalAssessment.needed(reason).right()
        }
        val log = File(tmpDir, "dry-run-steps.log")
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))(dryRun = true).shouldNotBeNull()

        result.jobs.single().files.map { it.status to it.reason } shouldContainExactly steps.map { (_, reason) ->
            RenewFileStatus.Status.DRY_RUN to reason
        }
        val (promote, refresh, renew) = steps.map { (file, _) -> file.absolutePath }
        log.readLines().map { it.substringAfter(' ') } shouldContainExactly listOf(
            "[DRY-RUN] [PROMOTED] $promote — would be extended to PADES_BASELINE_LTA",
            "[DRY-RUN] [REFRESHED] $refresh — would be extended to PADES_BASELINE_LT",
            "[DRY-RUN] [RENEWED] $renew — would be extended to PADES_BASELINE_LTA",
        )
    }

    test("a document whose step fails names in its row the step that failed") {
        val dir = subDir("error-reasons")
        val failed = File(dir, "a-failed.pdf").also { it.writeText("ORIGINAL") }
        val short = File(dir, "b-short.pdf").also { it.writeText("ORIGINAL") }
        val unmoved = File(dir, "c-unmoved.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(failed.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.BELOW_LT).right()
        coEvery { archivingRepository.needsArchivalRenewal(short.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery { archivingRepository.needsArchivalRenewal(unmoved.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".c-unmoved.pdf.verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == failed.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("boom")).left()
        coEvery { archivingRepository.extendDocument(match { it.inputName == short.name }) } returns ArchivingResult(
            outputBytes = "SHORT".toByteArray(),
            outputName = short.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
        ).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == unmoved.name }) } returns ArchivingResult(
            outputBytes = "UNMOVED".toByteArray(),
            outputName = unmoved.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        result.jobs.single().files.map { it.status to it.reason } shouldContainExactly listOf(
            RenewFileStatus.Status.ERROR to RenewalReason.BELOW_LT,
            RenewFileStatus.Status.ERROR to RenewalReason.LT_NOT_SEALED,
            RenewFileStatus.Status.ERROR to RenewalReason.ALGORITHM_WEAKENING,
        )
    }

    test("extension error is isolated — other files continue") {
        val dir = subDir("iso-ext")
        val bad = File(dir, "iso-bad.pdf").also { it.createNewFile() }
        val good = File(dir, "iso-good.pdf").also { it.createNewFile() }

        coEvery { archivingRepository.needsArchivalRenewal(bad.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.needsArchivalRenewal(good.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == bad.name })
        } returns ArchivingError.ExtensionFailed(LocalizableText.Literal("boom")).left()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == good.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = good.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 1
        result.success shouldBe false
    }

    test("check error is isolated — other files still processed") {
        val dir = subDir("iso-chk")
        val bad = File(dir, "chk-bad.pdf").also { it.createNewFile() }
        val good = File(dir, "chk-good.pdf").also { it.createNewFile() }

        coEvery {
            archivingRepository.needsArchivalRenewal(bad.absolutePath, any(), any())
        } returns ArchivingError.ExtensionFailed(LocalizableText.Literal("check failed")).left()
        coEvery {
            archivingRepository.needsArchivalRenewal(good.absolutePath, any(), any())
        } returns RenewalAssessment.notNeeded().right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.skipped shouldBe 1
        result.errors shouldBe 1
    }

    test("a document that takes too much computing time is an error in its row, and the run goes on") {
        val dir = subDir("costly")
        val (checked, extended, good) = listOf("a-checked.pdf", "b-extended.pdf", "c-good.pdf")
            .map { name -> File(dir, name).also { it.writeText("original") } }
        val refusal = ArchivingError.documentTooCostly(details = "It takes more than 15m of computing time.").left()

        coEvery { archivingRepository.needsArchivalRenewal(checked.absolutePath, any(), any()) } returns refusal
        coEvery { archivingRepository.needsArchivalRenewal(extended.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == extended.name }) } returns refusal
        coEvery { archivingRepository.needsArchivalRenewal(good.absolutePath, any(), any()) } returns
            RenewalAssessment.notNeeded().right()

        val log = File(dir, "renewal.log")
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        val rows = result.jobs.single().files.associateBy { File(it.path).name }
        listOf(checked, extended).forEach { file ->
            val row = rows.getValue(file.name)
            row.status shouldBe RenewFileStatus.Status.ERROR
            row.message.shouldNotBeNull() shouldContain "The document takes too much computing time to check"
            log.readText() shouldContain "[ERROR] ${file.absolutePath}"
            file.readText() shouldBe "original"
        }
        rows.getValue(good.name).status shouldBe RenewFileStatus.Status.SKIPPED
        result.success shouldBe false
    }

    test("renewal buffer from job is forwarded to check use case") {
        val dir = subDir("buf-fwd")
        val file = File(dir, "buf-fwd.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, 14, any()) } returns RenewalAssessment.notNeeded().right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), renewalBufferDays = 14)
        val config = baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = useCaseWith(config)
        uc()

        coVerify(exactly = 1) { archivingRepository.needsArchivalRenewal(file.absolutePath, 14, any()) }
    }

    test("every renewal check of a job judges the level under the job's profile, not the active one") {
        val dir = subDir("job-profile")
        val file = File(dir, "job-profile.pdf").also { it.writeBytes("original".toByteArray()) }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right() andThen
            RenewalAssessment.notNeeded().right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT })
        } returns ArchivingResult(
            outputBytes = "refreshed".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LT,
        ).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns ArchivingResult(
            outputBytes = "sealed".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), profile = "archive")
        val config = baseConfig.copy(
            profiles = mapOf("archive" to ProfileConfig(name = "archive"), "desk" to ProfileConfig(name = "desk")),
            activeProfile = "desk",
            renewalJobs = mapOf("j" to job),
        )
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        coVerify(exactly = 1) {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), match { it.profileName == "archive" })
        }
        coVerify(exactly = 2) {
            archivingRepository.needsArchivalRenewal(
                match { it.contains(".verify.") }, any(), match { it.profileName == "archive" },
            )
        }
        coVerify(exactly = 0) {
            archivingRepository.needsArchivalRenewal(any(), any(), matchNullable { it?.profileName != "archive" })
        }
    }

    test("runs only the specified job when jobName is provided") {
        val sub1 = File(tmpDir, "sub1").also { it.mkdirs() }
        val sub2 = File(tmpDir, "sub2").also { it.mkdirs() }
        File(sub1, "job1.pdf").createNewFile()
        val file2 = File(sub2, "job2.pdf").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns RenewalAssessment.notNeeded().right()

        val glob1 = sub1.absolutePath.replace('\\', '/') + "/*.pdf"
        val glob2 = sub2.absolutePath.replace('\\', '/') + "/*.pdf"
        val job1 = RenewalJob(name = "first", globs = listOf(glob1))
        val job2 = RenewalJob(name = "second", globs = listOf(glob2))
        val config = baseConfig.copy(
            renewalJobs = mapOf("first" to job1, "second" to job2),
        )
        val uc = useCaseWith(config)
        val result = uc(jobName = "first")

        result.shouldNotBeNull()
        result.jobs shouldHaveSize 1
        result.jobs.first().name shouldBe "first"
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(file2.absolutePath, any(), any()) }
    }

    test("job with invalid config produces a CONFIG_ERROR status, a job-level error, and preserves notify") {
        val sub = File(tmpDir, "bad-cfg").also { it.mkdirs() }
        File(sub, "doc.pdf").createNewFile()

        val global = baseGlobal.copy(
            disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
        )
        val profile = ProfileConfig(name = "broken")
        val glob = sub.absolutePath.replace('\\', '/') + "/*.pdf"
        val job = RenewalJob(name = "j", globs = listOf(glob), profile = "broken", notify = true)
        val config = AppConfig(
            global = global,
            profiles = mapOf("broken" to profile),
            renewalJobs = mapOf("j" to job),
        )
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        val jobResult = result.jobs.first()
        jobResult.files.first().status shouldBe RenewFileStatus.Status.CONFIG_ERROR
        jobResult.errors shouldBe 1
        jobResult.notify shouldBe true
    }

    test("a job whose profile does not exist is a configuration error and none of its documents is touched") {
        val dir = subDir("missing-profile")
        val original = "original".toByteArray()
        val file = File(dir, "doc.pdf").also { it.writeBytes(original) }
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { runRecordStore.load() } returns null
        val saved = slot<RenewalRunRecord>()
        coEvery { runRecordStore.save(capture(saved)) } returns Unit

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), profile = "qualified")
        val result = useCaseWith(
            baseConfig.copy(
                profiles = mapOf("desk" to ProfileConfig(name = "desk")),
                renewalJobs = mapOf("j" to job),
            )
        )().shouldNotBeNull()

        result.errors shouldBe 1
        val row = result.jobs.single().files.single()
        row.status shouldBe RenewFileStatus.Status.CONFIG_ERROR
        row.message shouldContain "qualified"
        file.readBytes() shouldBe original
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(any(), any(), any()) }
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        saved.captured.outcome shouldBe RenewalRunOutcome.COMPLETED_WITH_ERRORS
        saved.captured.lastSuccessAt.shouldBeNull()
    }

    test("the record names the job of each error, of a file and of a configuration alike") {
        val dir = subDir("errors-name-their-job")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            ArchivingError.renewalCheckFailed(details = "damaged").left()
        every { runRecordStore.load() } returns null
        val saved = slot<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit

        useCaseWith(
            baseConfig.copy(
                renewalJobs = mapOf(
                    "nightly" to RenewalJob(name = "nightly", globs = listOf(globDir(dir))),
                    "orphaned" to RenewalJob(name = "orphaned", globs = listOf(globDir(dir)), profile = "removed"),
                )
            )
        )()

        val errors = saved.captured.errorDetails
        errors.map { it.job to it.path } shouldContainExactly
            listOf("nightly" to file.absolutePath, "orphaned" to "")
        errors.last().message shouldContain "removed"
    }

    test("a job without a profile is a configuration error while the active profile does not exist") {
        val dir = subDir("missing-active-profile")
        File(dir, "doc.pdf").createNewFile()
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val result = useCaseWith(
            baseConfig.copy(activeProfile = "removed", renewalJobs = mapOf("j" to job))
        )().shouldNotBeNull()

        result.errors shouldBe 1
        val row = result.jobs.single().files.single()
        row.status shouldBe RenewFileStatus.Status.CONFIG_ERROR
        row.message shouldContain "removed"
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a job whose profile does not exist is a configuration error, not renewed under the active profile") {
        val dir = subDir("missing-profile-beside-active")
        File(dir, "doc.pdf").createNewFile()
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), profile = "qualified")
        val result = useCaseWith(
            baseConfig.copy(
                profiles = mapOf("desk" to ProfileConfig(name = "desk")),
                activeProfile = "desk",
                renewalJobs = mapOf("j" to job),
            )
        )().shouldNotBeNull()

        result.errors shouldBe 1
        val row = result.jobs.single().files.single()
        row.status shouldBe RenewFileStatus.Status.CONFIG_ERROR
        row.message shouldContain "qualified"
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(any(), any(), any()) }
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a job with a profile of its own renews under it while the active profile does not exist") {
        val dir = subDir("own-profile-beside-missing-active")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "RENEWED".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), profile = "archive")
        val result = useCaseWith(
            baseConfig.copy(
                profiles = mapOf("archive" to ProfileConfig(name = "archive")),
                activeProfile = "removed",
                renewalJobs = mapOf("j" to job),
            )
        )().shouldNotBeNull()

        result.errors shouldBe 0
        result.renewed shouldBe 1
        file.readText() shouldBe "RENEWED"
        coVerify(exactly = 1) {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), match { it.profileName == "archive" })
        }
    }

    test("preserves notify flag from job in result") {
        val sub1 = File(tmpDir, "notify-loud").also { it.mkdirs() }
        val sub2 = File(tmpDir, "notify-quiet").also { it.mkdirs() }

        val uc = useCaseWith(
            baseConfig.copy(
                renewalJobs = mapOf(
                    "loud" to RenewalJob(
                        name = "loud",
                        globs = listOf(sub1.absolutePath.replace('\\', '/') + "/*.pdf"),
                        notify = true,
                    ),
                    "quiet" to RenewalJob(
                        name = "quiet",
                        globs = listOf(sub2.absolutePath.replace('\\', '/') + "/*.pdf"),
                        notify = false,
                    ),
                ),
            )
        )
        val result = uc()

        result.shouldNotBeNull()
        result.jobs.find { it.name == "loud" }!!.notify shouldBe true
        result.jobs.find { it.name == "quiet" }!!.notify shouldBe false
    }

    test("resolveGlobs returns files matching glob pattern") {
        val sub = File(tmpDir, "glob-test").also { it.mkdirs() }
        File(sub, "a.pdf").createNewFile()
        File(sub, "b.pdf").createNewFile()
        File(sub, "readme.txt").createNewFile()

        val uc = useCaseWith(baseConfig)
        val glob = sub.absolutePath.replace('\\', '/') + "/*.pdf"
        val files = uc.resolveGlobs(listOf(glob)).shouldBeRight().files

        files shouldHaveSize 2
        files.all { it.extension == "pdf" } shouldBe true
    }

    test("resolveGlobs reports a folder that does not exist instead of matching nothing") {
        val uc = useCaseWith(baseConfig)
        val missing = File(tmpDir, "nonexistent")
        val glob = missing.absolutePath.replace('\\', '/') + "/*.pdf"
        val log = File(tmpDir, "nonexistent-folder.log")
        val resolved = uc.resolveGlobs(listOf(glob), log.absolutePath).shouldBeRight()

        resolved.files.shouldBeEmpty()
        val row = resolved.unreachable.single()
        row.path shouldBe missing.absolutePath
        row.status shouldBe RenewFileStatus.Status.ERROR
        row.message shouldBe "the folder does not exist or cannot be reached, so renewal glob '$glob' checked none of its documents"
        log.readText() shouldContain "[ERROR] ${missing.absolutePath} — ${row.message}\n"
    }

    test("resolveGlobs reports a listed file that no longer exists") {
        val uc = useCaseWith(baseConfig)
        val gone = File(subDir("literal-gone"), "contract.pdf")
        val resolved = uc.resolveGlobs(listOf(gone.absolutePath)).shouldBeRight()

        resolved.files.shouldBeEmpty()
        val row = resolved.unreachable.single()
        row.path shouldBe gone.absolutePath
        row.status shouldBe RenewFileStatus.Status.ERROR
        row.message shouldBe "the file does not exist or cannot be reached, so it was not checked"
    }

    test("resolveGlobs reports a glob rooted at a drive that is not there as a folder it cannot reach").config(
        enabledIf = { freeDrive != null },
    ) {
        val uc = useCaseWith(baseConfig)
        val glob = "$freeDrive:/**/*.pdf"
        val resolved = uc.resolveGlobs(listOf(glob)).shouldBeRight()

        resolved.files.shouldBeEmpty()
        val row = resolved.unreachable.single()
        row.path shouldBe "$freeDrive:\\"
        row.status shouldBe RenewFileStatus.Status.ERROR
        row.message shouldBe "the folder does not exist or cannot be reached, so renewal glob '$glob' checked none of its documents"
    }

    test("resolveGlobs reports a glob whose folder is relative to a drive that is not there as unusable").config(
        enabledIf = { freeDrive != null },
    ) {
        val uc = useCaseWith(baseConfig)
        val glob = "$freeDrive:docs/*.pdf"

        uc.resolveGlobs(listOf(glob)).shouldBeLeft() shouldBe
            "renewal glob '$glob' cannot be used: its directory '$freeDrive:docs' cannot be made an absolute path"
    }

    test("resolveGlobs takes a listed file that exists, once however often it is listed") {
        val uc = useCaseWith(baseConfig)
        val file = File(subDir("literal-present"), "contract.pdf").also { it.createNewFile() }

        val once = uc.resolveGlobs(listOf(file.absolutePath)).shouldBeRight()
        once.files shouldContainExactly listOf(file.absoluteFile)
        once.unreachable.shouldBeEmpty()
        uc.resolveGlobs(listOf(file.absolutePath, file.absolutePath)).shouldBeRight().files shouldContainExactly
            listOf(file.absoluteFile)
    }

    test("resolveGlobs reports a folder this user may not read").config(
        enabledIf = { System.getProperty("user.name") != "root" },
    ) {
        val dir = subDir("unreadable-root")
        File(dir, "doc.pdf").createNewFile()
        val glob = globDir(dir)
        val uc = useCaseWith(baseConfig)
        val restore = denyReading(dir.toPath())

        val resolved = try {
            uc.resolveGlobs(listOf(glob)).shouldBeRight()
        } finally {
            restore()
        }

        resolved.files.shouldBeEmpty()
        val row = resolved.unreachable.single()
        row.path shouldBe dir.absolutePath
        row.status shouldBe RenewFileStatus.Status.ERROR
        row.message shouldBe "the folder cannot be read (AccessDeniedException), so renewal glob '$glob' checked none of its documents"
    }

    test("resolveGlobs skips a folder below its root this user may not read and takes the rest").config(
        enabledIf = { System.getProperty("user.name") != "root" },
    ) {
        val dir = subDir("unreadable-below")
        val readable = File(dir, "doc.pdf").also { it.createNewFile() }
        val locked = File(dir, "locked").also { it.mkdirs() }
        File(locked, "hidden.pdf").createNewFile()
        val glob = dir.absolutePath.replace('\\', '/') + "/**/*.pdf"
        val log = File(tmpDir, "unreadable-below.log")
        val uc = useCaseWith(baseConfig)
        val restore = denyReading(locked.toPath())

        val resolved = try {
            uc.resolveGlobs(listOf(glob), log.absolutePath).shouldBeRight()
        } finally {
            restore()
        }

        resolved.files shouldContainExactly listOf(readable)
        resolved.unreachable.shouldBeEmpty()
        log.readText() shouldContain "[WARN] skipped unreadable path: ${locked.absolutePath}"
    }

    test("resolveGlobs matches files in nested subdirectories") {
        val root = File(tmpDir, "nested-glob").also { it.mkdirs() }
        File(root, "a").mkdirs()
        File(root, "a/mid.pdf").createNewFile()
        File(root, "a/b").mkdirs()
        File(root, "a/b/deep.pdf").createNewFile()
        File(root, "a/b/notes.txt").createNewFile()

        val uc = useCaseWith(baseConfig)
        val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"
        val files = uc.resolveGlobs(listOf(glob)).shouldBeRight().files

        files.map { it.name }.sorted() shouldContainExactly listOf("deep.pdf", "mid.pdf")
    }

    test("resolveGlobs selects the PDFs directly in the directory of a recursive glob too") {
        val root = File(tmpDir, "recursive-root-glob").also { it.mkdirs() }
        File(root, "top.pdf").createNewFile()
        File(root, "a/b").mkdirs()
        File(root, "a/mid.pdf").createNewFile()
        File(root, "a/b/deep.pdf").createNewFile()

        val uc = useCaseWith(baseConfig)
        val glob = root.absolutePath + "\\**\\*.pdf"
        val files = uc.resolveGlobs(listOf(glob)).shouldBeRight().files

        files.map { it.name }.sorted() shouldContainExactly listOf("deep.pdf", "mid.pdf", "top.pdf")
    }

    test("resolveGlobs lets a recursive segment after a group match no directory") {
        val root = File(tmpDir, "inner-recursive-glob").also { it.mkdirs() }
        File(root, "a/b").mkdirs()
        File(root, "a/x/y/b").mkdirs()
        File(root, "c/b").mkdirs()
        File(root, "a/b/direct.pdf").createNewFile()
        File(root, "a/x/y/b/below.pdf").createNewFile()
        File(root, "c/b/side.pdf").createNewFile()
        File(root, "a/outside.pdf").createNewFile()

        val uc = useCaseWith(baseConfig)
        val glob = root.absolutePath.replace('\\', '/') + "/{a,c}/**/b/*.pdf"
        val files = uc.resolveGlobs(listOf(glob)).shouldBeRight().files

        files.map { it.name }.sorted() shouldContainExactly listOf("below.pdf", "direct.pdf", "side.pdf")
    }

    test("resolveGlobs restricts a broad wildcard to PDF files") {
        val sub = File(tmpDir, "broad-glob").also { it.mkdirs() }
        File(sub, "a.pdf").createNewFile()
        File(sub, "notes.txt").createNewFile()
        File(sub, "image.png").createNewFile()

        val uc = useCaseWith(baseConfig)
        val glob = sub.absolutePath.replace('\\', '/') + "/*"
        val files = uc.resolveGlobs(listOf(glob)).shouldBeRight().files

        files.map { it.name } shouldContainExactly listOf("a.pdf")
    }

    test("resolveGlobs takes a path written as a glob as that file alone, whatever brackets its name holds") {
        val dir = subDir("bracketed-literal")
        val file = File(dir, "Faktura [2024-01] {x}.pdf").also { it.createNewFile() }
        File(dir, "Faktura 2 x.pdf").createNewFile()
        val uc = useCaseWith(baseConfig)

        val resolved = uc.resolveGlobs(listOf(literalRenewalGlob(file.absolutePath))).shouldBeRight()

        resolved.files shouldContainExactly listOf(file.absoluteFile)
        resolved.unreachable.shouldBeEmpty()
    }

    test("resolveGlobs reports a path written as a glob whose file no longer exists") {
        val gone = File(subDir("bracketed-gone"), "Faktura [2024-01].pdf")
        val uc = useCaseWith(baseConfig)

        val resolved = uc.resolveGlobs(listOf(literalRenewalGlob(gone.absolutePath))).shouldBeRight()

        resolved.files.shouldBeEmpty()
        val row = resolved.unreachable.single()
        row.path shouldBe gone.absolutePath
        row.message shouldBe "the file does not exist or cannot be reached, so it was not checked"
    }

    test("resolveGlobs takes only the file named with a star and a question mark through its path written as a glob")
        .config(enabledIf = { !System.getProperty("os.name", "").startsWith("Windows") }) {
            val dir = subDir("starred-literal")
            val file = File(dir, "a*b?.pdf").also { it.createNewFile() }
            File(dir, "axbc.pdf").createNewFile()
            File(dir, "a-b-.pdf").createNewFile()
            val uc = useCaseWith(baseConfig)

            val resolved = uc.resolveGlobs(listOf(literalRenewalGlob(file.absolutePath))).shouldBeRight()

            resolved.files shouldContainExactly listOf(file.absoluteFile)
            resolved.unreachable.shouldBeEmpty()
        }

    test("resolveGlobs takes the PDFs in a folder whose name holds brackets through a glob rooted in it") {
        val folder = subDir("Contracts [2026]")
        val inside = File(folder, "nda.pdf").also { it.createNewFile() }
        File(subDir("Contracts 2"), "nda.pdf").createNewFile()
        val uc = useCaseWith(baseConfig)
        val glob = literalRenewalGlob(folder.absolutePath.replace('\\', '/')) + "/**/*.pdf"

        uc.resolveGlobs(listOf(glob)).shouldBeRight().files.map { it.absolutePath } shouldContainExactly
            listOf(inside.absolutePath)
    }

    test("resolveGlobs takes a pattern it cannot parse as the file it names as written, where that file exists") {
        val file = File(subDir("raw-bracketed"), "Faktura [2024-01]-signed.pdf").also { it.createNewFile() }
        val uc = useCaseWith(baseConfig)

        val resolved = uc.resolveGlobs(listOf(file.absolutePath)).shouldBeRight()

        resolved.files shouldContainExactly listOf(file.absoluteFile)
        resolved.unreachable.shouldBeEmpty()
    }

    test("resolveGlobs reads a pattern it can parse as a pattern, even where it also names a file as written") {
        val dir = subDir("raw-balanced")
        val named = File(dir, "report [1].pdf").also { it.createNewFile() }
        File(dir, "report 1.pdf").createNewFile()
        val uc = useCaseWith(baseConfig)

        uc.resolveGlobs(listOf(named.absolutePath)).shouldBeRight().files.map { it.name } shouldContainExactly
            listOf("report 1.pdf")
    }

    test("resolveGlobs searches the folder that the folder of a glob is a symbolic link to").config(
        enabledIf = { links },
    ) {
        val target = subDir("linked-root-target")
        File(target, "doc.pdf").createNewFile()
        val root = File(subDir("linked-root"), "archive").toPath().createSymbolicLinkPointingTo(target.toPath())
        val glob = root.toString().replace('\\', '/') + "/**/*.pdf"

        useCaseWith(baseConfig).resolveGlobs(listOf(glob)).shouldBeRight().files shouldContainExactly
            listOf(root.resolve("doc.pdf").toFile())
    }

    test("resolveGlobs follows a symbolic link to a folder below the folder it searches").config(
        enabledIf = { links },
    ) {
        val root = subDir("linked-folder")
        val elsewhere = subDir("linked-folder-target")
        File(elsewhere, "doc.pdf").createNewFile()
        val link = File(root, "more").toPath().createSymbolicLinkPointingTo(elsewhere.toPath())
        val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

        useCaseWith(baseConfig).resolveGlobs(listOf(glob)).shouldBeRight().files shouldContainExactly
            listOf(link.resolve("doc.pdf").toFile())
    }

    test("resolveGlobs takes a PDF that a symbolic link stands for").config(enabledIf = { links }) {
        val root = subDir("linked-file")
        val target = File(subDir("linked-file-target"), "original.pdf").also { it.createNewFile() }
        val link = File(root, "doc.pdf").toPath().createSymbolicLinkPointingTo(target.toPath())

        useCaseWith(baseConfig).resolveGlobs(listOf(globDir(root))).shouldBeRight().files shouldContainExactly
            listOf(link.toFile())
    }

    test("resolveGlobs takes a document it reaches both directly and through a symbolic link once").config(
        enabledIf = { links },
    ) {
        val root = subDir("linked-twice")
        val doc = File(root, "m/doc.pdf").also { it.parentFile.mkdirs() }.also { it.createNewFile() }
        val before = File(root, "a").toPath().createSymbolicLinkPointingTo(doc.parentFile.toPath()).toFile()
        val after = File(root, "z").toPath().createSymbolicLinkPointingTo(doc.parentFile.toPath()).toFile()
        val renamed = File(root, "0.pdf").toPath().createSymbolicLinkPointingTo(doc.toPath()).toFile()
        val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

        listOf(
            listOf(glob),
            listOf(doc.absolutePath, globDir(after)),
            listOf(globDir(before), globDir(after), doc.absolutePath),
            listOf(renamed.absolutePath, globDir(doc.parentFile)),
        ).forEach { globs ->
            withClue(globs) {
                useCaseWith(baseConfig).resolveGlobs(globs).shouldBeRight().files shouldContainExactly listOf(doc)
            }
        }
    }

    test("a document reached both directly and through a junction is listed, checked and renewed once")
        .config(enabledIf = { windows }, timeout = 60.seconds) {
            val root = subDir("junction-twice")
            val archive = File(root, "m").also { it.mkdirs() }
            val doc = File(archive, "doc.pdf").apply { writeText("ORIGINAL") }
            val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"
            dueForRenewal(doc)

            withJunction(File(root, "a").toPath(), archive.toPath()) { before ->
                withJunction(File(root, "z").toPath(), archive.toPath()) { after ->
                    val behind = before.resolve("doc.pdf").toFile()
                    listOf(
                        listOf(glob),
                        listOf(globDir(before.toFile()), globDir(archive)),
                        listOf(globDir(archive), globDir(after.toFile())),
                        listOf(behind.absolutePath, doc.absolutePath),
                    ).forEach { globs ->
                        withClue(globs) {
                            useCaseWith(baseConfig).resolveGlobs(globs).shouldBeRight().files shouldContainExactly
                                listOf(doc)
                        }
                    }
                    useCaseWith(baseConfig).resolveGlobs(listOf(globDir(before.toFile()), globDir(after.toFile())))
                        .shouldBeRight().files shouldContainExactly listOf(behind)

                    val job = RenewalJob(name = "j", globs = listOf(glob))
                    val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

                    result.checked to result.renewed shouldBe (1 to 1)
                    result.jobs.single().files.single().path shouldBe doc.absolutePath
                    archive.list()!!.count { it.endsWith(".bak") } shouldBe 1
                }
            }
        }

    test("resolveGlobs logs a symbolic link that leads back to a folder above it and searches that folder once")
        .config(enabledIf = { links && posix }) {
            val root = subDir("linked-loop")
            val doc = File(root, "doc.pdf").also { it.createNewFile() }
            val loop = File(root, "sub").also { it.mkdirs() }.toPath().resolve("loop")
                .createSymbolicLinkPointingTo(root.toPath())
            val log = File(tmpDir, "linked-loop.log")
            val glob = root.absolutePath + "/**/*.pdf"

            val resolved = try {
                useCaseWith(baseConfig).resolveGlobs(listOf(glob), log.absolutePath).shouldBeRight()
            } finally {
                loop.deleteIfExists()
            }

            resolved.files shouldContainExactly listOf(doc)
            resolved.unreachable.shouldBeEmpty()
            log.readText() shouldContain "[WARN] skipped link: ${loop.resolve("sub").resolve("loop")} — it leads " +
                "back to a folder the search is already in (FileSystemLoopException)"
        }

    test("resolveGlobs logs a symbolic link whose target is gone").config(enabledIf = { links }) {
        val root = subDir("linked-gone")
        val link = File(root, "doc.pdf").toPath().createSymbolicLinkPointingTo(File(root, "missing.pdf").toPath())
        val log = File(tmpDir, "linked-gone.log")

        val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(globDir(root)), log.absolutePath).shouldBeRight()

        resolved.files.shouldBeEmpty()
        resolved.unreachable.shouldBeEmpty()
        log.readText() shouldContain
            "[WARN] skipped link: $link — what it points to does not exist or cannot be reached"
    }

    test("resolveGlobs logs a junction that leads back to a folder above it and takes each document there once")
        .config(enabledIf = { windows }, timeout = 60.seconds) {
            val root = subDir("junction-loop")
            val doc = File(root, "doc.pdf").also { it.createNewFile() }
            val log = File(tmpDir, "junction-loop.log")
            val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

            withJunction(File(root, "sub").also { it.mkdirs() }.toPath().resolve("loop"), root.toPath()) { loop ->
                val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(glob), log.absolutePath).shouldBeRight()

                resolved.files shouldContainExactly listOf(doc)
                resolved.unreachable.shouldBeEmpty()
                val warning = log.readLines().single()
                warning shouldContain "[WARN] skipped link: ${loop.resolve("sub").resolve("loop")} — it leads " +
                    "back to a folder the search is already in (FileSystemLoopException)"
            }
        }

    test("resolveGlobs searches the folder that a junction leads to, below the root of a glob and as that root")
        .config(enabledIf = { windows }, timeout = 60.seconds) {
            val root = subDir("junction-folder")
            val elsewhere = subDir("junction-folder-target")
            File(elsewhere, "doc.pdf").createNewFile()

            withJunction(File(root, "more").toPath(), elsewhere.toPath()) { junction ->
                val uc = useCaseWith(baseConfig)
                val below = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

                listOf(below, globDir(junction.toFile())).forEach { glob ->
                    val resolved = uc.resolveGlobs(listOf(glob)).shouldBeRight()
                    resolved.files shouldContainExactly listOf(junction.resolve("doc.pdf").toFile())
                    resolved.unreachable.shouldBeEmpty()
                }
            }
        }

    test("resolveGlobs follows a junction in the folder another leads to, and finds one there that leads back")
        .config(enabledIf = { windows }, timeout = 60.seconds) {
            val root = subDir("junction-chain")
            val second = subDir("junction-chain-second")
            val third = subDir("junction-chain-third")
            File(second, "doc.pdf").createNewFile()
            File(third, "doc.pdf").createNewFile()
            val log = File(tmpDir, "junction-chain.log")
            val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

            withJunction(File(root, "more").toPath(), second.toPath()) { more ->
                withJunction(File(second, "inner").toPath(), third.toPath()) {
                    withJunction(File(third, "back").toPath(), second.toPath()) {
                        val inner = more.resolve("inner")
                        val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(glob), log.absolutePath)
                            .shouldBeRight()

                        resolved.files shouldContainExactly
                            listOf(more.resolve("doc.pdf").toFile(), inner.resolve("doc.pdf").toFile())
                        log.readLines().single() shouldContain
                            "[WARN] skipped link: ${inner.resolve("back")} — it leads back to a folder"
                    }
                }
            }
        }

    test("resolveGlobs logs a junction whose target is gone, also behind another").config(
        enabledIf = { windows },
        timeout = 60.seconds,
    ) {
        val root = subDir("junction-gone")
        val elsewhere = subDir("junction-gone-target")
        val missing = File(root, "missing").toPath()
        val log = File(tmpDir, "junction-gone.log")
        val glob = root.absolutePath.replace('\\', '/') + "/**/*.pdf"

        withJunction(File(root, "a").toPath(), missing) { gone ->
            withJunction(File(elsewhere, "gone").toPath(), missing) {
                withJunction(File(root, "b").toPath(), elsewhere.toPath()) { junction ->
                    val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(glob), log.absolutePath)
                        .shouldBeRight()

                    resolved.files.shouldBeEmpty()
                    resolved.unreachable.shouldBeEmpty()
                    val problem = "what it points to does not exist or cannot be reached (NoSuchFileException)"
                    val warnings = log.readLines()
                    warnings shouldHaveSize 2
                    warnings[0] shouldContain "[WARN] skipped link: $gone — $problem"
                    warnings[1] shouldContain "[WARN] skipped link: ${junction.resolve("gone")} — $problem"
                }
            }
        }
    }

    test("resolveGlobs takes a document that cloud storage keeps as a placeholder") {
        withPlaceholder("doc.pdf") { placeholder ->
            val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(globDir(placeholder.parent.toFile())))
                .shouldBeRight()

            resolved.files shouldContainExactly listOf(placeholder.toFile())
            resolved.unreachable.shouldBeEmpty()
        }
    }

    test("resolveGlobs takes a placeholder named directly, and once when a wildcard finds it too").config(
        enabledIf = { System.getProperty("os.name", "").startsWith("Windows") },
    ) {
        withPlaceholder("doc.pdf") { placeholder ->
            val uc = useCaseWith(baseConfig)
            val folderGlob = globDir(placeholder.parent.toFile())

            uc.resolveGlobs(listOf(placeholder.toString())).shouldBeRight().files shouldContainExactly
                listOf(placeholder.toFile())
            uc.resolveGlobs(listOf(folderGlob, placeholder.toString(), folderGlob)).shouldBeRight()
                .files shouldContainExactly listOf(placeholder.toFile())
        }
    }

    test("resolveGlobs takes a placeholder that a symbolic link stands for, or that lies in a linked folder").config(
        enabledIf = { links && posix },
    ) {
        withPlaceholder("doc.pdf") { placeholder ->
            val file = File(subDir("linked-placeholder"), "a.pdf").toPath().createSymbolicLinkPointingTo(placeholder)
            val folder = File(subDir("placeholder-in-link"), "more").toPath()
                .createSymbolicLinkPointingTo(placeholder.parent)
            val byFile = file.parent.toString() + "/**/*.pdf"
            val byFolder = folder.parent.toString() + "/**/*.pdf"
            val uc = useCaseWith(baseConfig)

            uc.resolveGlobs(listOf(byFile)).shouldBeRight().files shouldContainExactly listOf(file.toFile())
            uc.resolveGlobs(listOf(byFolder)).shouldBeRight().files shouldContainExactly
                listOf(folder.resolve("doc.pdf").toFile())
            uc.resolveGlobs(listOf(byFile, byFolder)).shouldBeRight().files shouldContainExactly listOf(file.toFile())
        }
    }

    test("resolveGlobs passes over a socket a wildcard matches, and reports one a job names directly") {
        withSocketFile("doc.pdf") { socket ->
            val uc = useCaseWith(baseConfig)

            val matched = uc.resolveGlobs(listOf(globDir(socket.parent.toFile()))).shouldBeRight()
            matched.files.shouldBeEmpty()
            matched.unreachable.shouldBeEmpty()

            val named = uc.resolveGlobs(listOf(socket.toString())).shouldBeRight()
            named.files.shouldBeEmpty()
            val row = named.unreachable.single()
            row.path shouldBe socket.toString()
            row.status shouldBe RenewFileStatus.Status.ERROR
            row.message shouldBe "it is a device, a pipe, a socket or an app execution alias, which holds no " +
                "document, so it was not checked"
        }
    }

    test("resolveGlobs reports an app execution alias a job names directly as holding no document") {
        val alias = File(subDir("app-alias"), "alias.pdf")

        withReparseTag(alias.toPath(), APP_ALIAS_TAG) {
            val resolved = useCaseWith(baseConfig).resolveGlobs(listOf(alias.absolutePath)).shouldBeRight()

            resolved.files.shouldBeEmpty()
            resolved.unreachable.single().message.shouldNotBeNull() shouldContain "an app execution alias"
        }
    }

    test("a placeholder whose data cannot be fetched is reported as failed, so the run is no success") {
        withPlaceholder("doc.pdf") { placeholder ->
            dueForRenewal(placeholder.toFile())

            val result = renewIn(placeholder.parent.toFile())

            result.checked shouldBe 1
            result.errors shouldBe 1
            result.skipped shouldBe 0
            result.jobs.single().files.single().status shouldBe RenewFileStatus.Status.ERROR
            coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        }
    }

    test("a document reached through a symbolic link is renewed, and the link is kept").config(
        enabledIf = { links },
    ) {
        val dir = subDir("renew-through-link")
        val target = File(subDir("renew-through-link-target"), "original.pdf").apply { writeText("ORIGINAL") }
        val link = File(dir, "doc.pdf").toPath().createSymbolicLinkPointingTo(target.toPath())
        dueForRenewal(link.toFile())

        renewIn(dir).renewed shouldBe 1

        link.isSymbolicLink() shouldBe true
        target.readText() shouldBe "RENEWED"
    }

    test("probeDirectoryWritable returns null and leaves no probe file for a writable directory") {
        val dir = subDir("probe-ok")
        val target = File(dir, "doc.pdf")

        val uc = useCaseWith(baseConfig)
        val error = uc.probeDirectoryWritable(target)

        error.shouldBeNull()
        dir.listFiles()!!.toList().shouldBeEmpty()
    }

    test("probeDirectoryWritable reports an error and leaks nothing when the directory is not writable") {
        val dir = subDir("probe-fail")
        File(dir, "occupied").writeText("a file, not a directory")
        val target = File(dir, "occupied/doc.pdf")

        val uc = useCaseWith(baseConfig)
        val error = uc.probeDirectoryWritable(target)

        error.shouldNotBeNull()
        dir.listFiles { f -> f.isFile }!!.map { it.name } shouldContainExactly listOf("occupied")
    }

    test("a renewed document keeps its POSIX permissions, rather than becoming readable by the renewing account alone")
        .config(enabledIf = { posix }) {
            val dir = subDir("keep-permissions")
            val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
            file.toPath().setPosixFilePermissions(PosixFilePermissions.fromString("rw-r-----"))
            dueForRenewal(file)

            renewIn(dir).renewed shouldBe 1

            file.readText() shouldBe "RENEWED"
            PosixFilePermissions.toString(file.toPath().getPosixFilePermissions()) shouldBe "rw-r-----"
        }

    test("a renewed document keeps the hidden flag Windows sets on it").config(enabledIf = { dos }) {
        val dir = subDir("keep-hidden")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        file.toPath().fileAttributesView<DosFileAttributeView>().setHidden(true)
        dueForRenewal(file)

        renewIn(dir).renewed shouldBe 1

        file.readText() shouldBe "RENEWED"
        file.toPath().readAttributes<DosFileAttributes>().isHidden shouldBe true
    }

    test("a renewed document with other names (hard links) is renewed under each of them") {
        val dir = subDir("keep-hard-link")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val elsewhere = File(subDir("keep-hard-link-elsewhere"), "copy.pdf").toPath()
            .createLinkPointingTo(file.toPath())
        dueForRenewal(file)

        renewIn(dir).renewed shouldBe 1

        file.readText() shouldBe "RENEWED"
        elsewhere.readText() shouldBe "RENEWED"
    }

    test("returns an alreadyRunning result and does no work when the lock is held") {
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull()
        result.alreadyRunning shouldBe true
        result.checked shouldBe 0
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(any(), any(), any()) }
    }

    test("releases the renewal lock after the batch completes") {
        val handle = mockk<AutoCloseable>(relaxed = true)
        val lock: RenewalLock = mockk { every { tryAcquire() } returns handle }
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, lock, runRecordStore)

        uc()

        verify { handle.close() }
    }

    /**
     * The use case under test, reading `baseConfig` with one job over the PDFs in [dir], and the list in which its
     * check cache and its lock note that they were flushed and released. Flushing throws [failure] when one is given.
     */
    fun notingUseCase(dir: File, failure: Throwable? = null): Pair<RenewBatchUseCase, MutableList<String>> {
        val events = mutableListOf<String>()
        val lock: RenewalLock = mockk { every { tryAcquire() } returns AutoCloseable { events += "released" } }
        val cache: RenewalCheckCache = mockk {
            every { flush() } answers {
                events += "flushed"
                failure?.let { throw it }
            }
        }
        coEvery { configRepository.getCurrentConfig() } returns
            baseConfig.copy(renewalJobs = mapOf("j" to RenewalJob(name = "j", globs = listOf(globDir(dir)))))
        val uc = RenewBatchUseCase(
            checkRenewal, extend, configRepository, lock, runRecordStore, renewalCheckCache = cache,
        )
        return uc to events
    }

    test("a run and a dry-run flush the check cache once, after the last check and before the lock is released") {
        val dir = subDir("flush-finished")
        repeat(3) { File(dir, "doc$it.pdf").createNewFile() }

        listOf(false, true).forEach { dryRun ->
            val (uc, events) = notingUseCase(dir)
            coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } answers {
                events += "checked"
                RenewalAssessment.notNeeded().right()
            }

            uc(dryRun = dryRun).shouldNotBeNull()

            events shouldContainExactly listOf("checked", "checked", "checked", "flushed", "released")
        }
    }

    test("a run that is cancelled during a check flushes the check cache before it releases the lock") {
        val dir = subDir("flush-cancelled")
        File(dir, "doc.pdf").createNewFile()
        val (uc, events) = notingUseCase(dir)
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } throws
            CancellationException("run cancelled")

        shouldThrow<CancellationException> { uc() }

        events shouldContainExactly listOf("flushed", "released")
    }

    test("a run that throws flushes the check cache before it releases the lock") {
        val (uc, events) = notingUseCase(subDir("flush-thrown"))
        coEvery { configRepository.loadConfig() } throws IllegalStateException("broken")

        shouldThrow<IllegalStateException> { uc() }

        events shouldContainExactly listOf("flushed", "released")
    }

    test("a run for a job that does not exist flushes the check cache before it releases the lock") {
        val (uc, events) = notingUseCase(subDir("flush-unknown-job"))

        uc(jobName = "missing").shouldBeNull()

        events shouldContainExactly listOf("flushed", "released")
    }

    test("the lock is released even when flushing the check cache throws, whichever way the run ended") {
        val (uc, events) = notingUseCase(subDir("flush-failing"), failure = IllegalStateException("cache broken"))

        shouldThrow<IllegalStateException> { uc() }.message shouldBe "cache broken"
        shouldThrow<IllegalStateException> { uc(jobName = "missing") }.message shouldBe "cache broken"
        coEvery { configRepository.loadConfig() } throws IOException("configuration broken")
        shouldThrow<IllegalStateException> { uc() }.message shouldBe "cache broken"

        events shouldContainExactly List(3) { listOf("flushed", "released") }.flatten()
    }

    test("a run that does not get the lock leaves the check cache to the run that holds it") {
        val cache: RenewalCheckCache = mockk(relaxed = true)
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk on fire") }

        listOf(busyLock, failingLock).forEach { lock ->
            RenewBatchUseCase(
                checkRenewal, extend, configRepository, lock, runRecordStore, renewalCheckCache = cache,
            )().shouldNotBeNull()
        }

        verify(exactly = 0) { cache.flush() }
    }

    test("reports a lock error and does no work when the lock cannot be acquired") {
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk on fire") }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull()
        result.lockError shouldBe "disk on fire"
        result.success shouldBe false
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(any(), any(), any()) }
    }

    test("a configuration that cannot be loaded fails the run instead of running no jobs on the defaults") {
        val dir = subDir("unloadable-config")
        File(dir, "doc.pdf").createNewFile()
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        val lastGood = baseConfig.copy(renewalJobs = mapOf("j" to RenewalJob(name = "j", globs = listOf(globDir(dir)))))
        val uc = useCaseWith(lastGood)
        coEvery { configRepository.loadConfig() } returns
            ConfigurationError.unreadable(configFile, details = "Unexpected JSON token at offset 7").left()
        val longAgo = Clock.System.now() - 60.days
        coEvery { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        val saved = slot<RenewalRunRecord>()
        coEvery { runRecordStore.save(capture(saved)) } returns Unit

        val result = uc().shouldNotBeNull()

        result.configError shouldBe "The configuration file $configFile cannot be read. Fix the file, or move it " +
            "elsewhere to start over from the defaults (Unexpected JSON token at offset 7)"
        result.success shouldBe false
        result.jobs.shouldBeEmpty()
        result.stalenessAlert.shouldBeNull()
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(any(), any(), any()) }
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        saved.captured.outcome shouldBe RenewalRunOutcome.FAILED
        saved.captured.failureReason shouldBe result.configError
        saved.captured.lastSuccessAt shouldBe longAgo
        saved.captured.failuresSinceSuccess shouldBe 1
        saved.captured.lastStaleNotifiedAt.shouldBeNull()
    }

    test("a run of one job reports a configuration that cannot be loaded, not a job that does not exist") {
        val uc = useCaseWith(baseConfig)
        coEvery { configRepository.loadConfig() } returns ConfigurationError.unreadable(configFile).left()

        val result = uc(jobName = "j").shouldNotBeNull()

        result.configError shouldBe "The configuration file $configFile cannot be read. Fix the file, or move it " +
            "elsewhere to start over from the defaults"
    }

    test("a dry run reports a configuration that cannot be loaded and records nothing") {
        val uc = useCaseWith(baseConfig)
        coEvery { configRepository.loadConfig() } returns ConfigurationError.unreadable(configFile).left()

        val result = uc(dryRun = true).shouldNotBeNull()

        result.configError shouldBe "The configuration file $configFile cannot be read. Fix the file, or move it " +
            "elsewhere to start over from the defaults"
        result.dryRun shouldBe true
        coVerify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("writes a timestamped backup of the original before renewing in place") {
        val dir = subDir("backup-write")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "RENEWED".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        file.readText() shouldBe "RENEWED"
        val backups = dir.listFiles { f -> f.name.endsWith(".bak") }!!.toList()
        backups shouldHaveSize 1
        backups.first().readText() shouldBe "ORIGINAL"
    }

    test("keeps no backup when backupRetention is zero") {
        val dir = subDir("backup-off")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "RENEWED".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        uc()

        file.readText() shouldBe "RENEWED"
        dir.listFiles { f -> f.name.endsWith(".bak") }!!.toList().shouldBeEmpty()
    }

    test("a job that keeps no backups copies the original until it is renewed, and leaves older backups alone") {
        val dir = subDir("transient-copy")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val older = File(dir, "doc.pdf.20200101T000000Z.bak").apply { writeText("OLDER") }
        dueForRenewal(file)
        val copiesDuringWrite = mutableListOf<String>()

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                dir.listFiles { f -> f.name.endsWith(".bak") && f.name != older.name }!!
                    .mapTo(copiesDuringWrite) { it.readText() }
                callOriginal()
            }
            renewIn(dir)
        } finally {
            unmockkStatic(fileReplacement)
        }

        result.renewed shouldBe 1
        copiesDuringWrite shouldContainExactly listOf("ORIGINAL")
        file.readText() shouldBe "RENEWED"
        older.readText() shouldBe "OLDER"
        dir.list()!!.sorted() shouldContainExactly listOf("doc.pdf", older.name)
    }

    test("a renewal whose backup cannot be written calls no timestamp server and leaves the original as it was") {
        val dir = subDir("backup-refused")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val log = File(subDir("backup-refused-log"), "job.log")
        dueForRenewal(file)
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3, logFile = log.absolutePath)
        val uc = spyk(useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job))))
        every { uc.writeBackup(any(), any()) } throws IOException("No space left on device")

        val result = uc().shouldNotBeNull()

        val reason = "backup failed: No space left on device; the timestamp server was not called and the " +
            "original was left unchanged"
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 1
        result.renewed shouldBe 0
        result.jobs.single().errors shouldBe 1
        result.jobs.single().files.single().message shouldBe reason.replaceFirstChar { it.uppercaseChar() }
        log.readText() shouldContain "[ERROR] ${file.absolutePath} — $reason"
        file.readText() shouldBe "ORIGINAL"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a job that keeps no backups calls no timestamp server for a document it cannot copy first") {
        val dir = subDir("copy-refused")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = spyk(useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job))))
        every { uc.writeBackup(any(), any()) } throws IOException("No space left on device")

        val result = uc().shouldNotBeNull()

        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 1
        result.renewed shouldBe 0
        result.jobs.single().files.single().message shouldBe "Could not copy the original to restore it from, " +
            "should the write fail: No space left on device; the timestamp server was not called and the " +
            "original was left unchanged"
        file.readText() shouldBe "ORIGINAL"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a renewal that ends before its write deletes its copy, whether the job keeps backups or not") {
        listOf(0, 3).forEach { backups ->
            val dir = subDir("ends-before-write-$backups")
            val refused = File(dir, "refused.pdf").apply { writeText("ORIGINAL") }
            val thrown = File(dir, "thrown.pdf").apply { writeText("ORIGINAL") }
            val copiesDuringCall = mutableListOf<String>()
            listOf(refused, thrown).forEach { dueForRenewal(it) }
            coEvery { archivingRepository.extendDocument(match { it.inputName == refused.name }) } coAnswers {
                dir.listFiles { f -> f.name.endsWith(".bak") }!!.mapTo(copiesDuringCall) { it.readText() }
                ArchivingError.TimestampFailed(
                    text = LocalizableText.Literal("Timestamp server could not be reached."),
                    kind = TimestampFailureKind.UNREACHABLE,
                ).left()
            }
            coEvery { archivingRepository.extendDocument(match { it.inputName == thrown.name }) } throws
                IllegalStateException("The archive is not available")

            val result = renewIn(dir, backups)

            result.errors shouldBe 2
            copiesDuringCall shouldContainExactly listOf("ORIGINAL")
            dir.list()!!.sorted() shouldContainExactly listOf("refused.pdf", "thrown.pdf")
        }
    }

    test("a backup is named after the UTC date and time it was written at, in basic ISO form") {
        val dir = subDir("backup-name")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val basicIso = { instant: Instant -> instant.toString().take(19).filterNot { it == '-' || it == ':' } + "Z" }
        val uc = useCaseWith(baseConfig)

        val before = basicIso(Clock.System.now())
        val backup = uc.writeBackup(file, "ORIGINAL".toByteArray())
        val after = basicIso(Clock.System.now())

        backup.name shouldMatch Regex("doc\\.pdf\\.\\d{8}T\\d{6}Z\\.bak")
        val stamp = backup.name.removePrefix("doc.pdf.").removeSuffix(".bak")
        stamp shouldBeGreaterThanOrEqualTo before
        stamp shouldBeLessThanOrEqualTo after
        backup.readText() shouldBe "ORIGINAL"
    }

    val backupSecond = "20260614T020000Z"

    /** A clock that stands still within the second [backupSecond] names, so that every backup is made in it. */
    val stoppedClock = object : Clock {
        override fun now(): Instant = Instant.parse("2026-06-14T02:00:00.900Z")
    }

    /** What each backup in [dir] holds, by its file name. */
    fun backupsIn(dir: File): Map<String, String> =
        dir.listFiles { f -> f.name.endsWith(".bak") }!!.associate { it.name to it.readText() }

    test("the backup of a document from the internet has its mark, and none of its other streams").config(
        enabledIf = { streams },
    ) {
        val mark = "[ZoneTransfer]\r\nZoneId=3\r\nHostUrl=https://example.com/smlouva-č.pdf\r\n"
        val dir = subDir("backup-mark")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        file.stream("Zone.Identifier").writeText(mark)
        file.stream("summary").writeText("of the original")
        dueForRenewal(file)

        renewIn(dir, backups = 3).renewed shouldBe 1

        listOf(file to "RENEWED", dir.listFiles()!!.single { it.extension == "bak" } to "ORIGINAL")
            .forEach { (kept, contents) ->
                withClue(kept.name) {
                    kept.readText() shouldBe contents
                    kept.stream("Zone.Identifier").readText() shouldBe mark
                    kept.stream("summary").exists() shouldBe false
                }
            }
    }

    test("a document is backed up and renewed where it has no mark, or one that cannot be taken over").config(
        enabledIf = { streams },
    ) {
        listOf(0, 64 * 1024 + 1).forEach { length ->
            withClue("$length bytes") {
                val dir = subDir("backup-mark-$length")
                val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
                if (length > 0) file.stream("Zone.Identifier").writeText("z".repeat(length))
                dueForRenewal(file)

                renewIn(dir, backups = 3).renewed shouldBe 1

                val backup = dir.listFiles()!!.single { it.extension == "bak" }
                backup.readText() shouldBe "ORIGINAL"
                backup.stream("Zone.Identifier").exists() shouldBe false
            }
        }
    }

    test("backups of one document made within one second each keep a name of their own") {
        val dir = subDir("backup-one-second")
        val file = File(dir, "doc.pdf")
        val uc = useCaseWith(baseConfig, stoppedClock)

        val names = listOf("FIRST", "SECOND", "THIRD").map { uc.writeBackup(file, it.toByteArray()).name }

        names shouldContainExactly
            listOf("doc.pdf.$backupSecond.bak", "doc.pdf.${backupSecond}_2.bak", "doc.pdf.${backupSecond}_3.bak")
        backupsIn(dir) shouldBe names.zip(listOf("FIRST", "SECOND", "THIRD")).toMap()
        dir.list()!!.toList() shouldHaveSize 3
    }

    test("a backup replaces no file that has its name, whoever made it") {
        val dir = subDir("backup-name-taken")
        val file = File(dir, "doc.pdf")
        val mine = File(dir, "doc.pdf.$backupSecond.bak").apply { writeText("MINE") }
        val numbered = File(dir, "doc.pdf.${backupSecond}_2.bak").apply { writeText("MINE TOO") }

        val backup = useCaseWith(baseConfig, stoppedClock).writeBackup(file, "ORIGINAL".toByteArray())

        backup.name shouldBe "doc.pdf.${backupSecond}_3.bak"
        backup.readText() shouldBe "ORIGINAL"
        mine.readText() shouldBe "MINE"
        numbered.readText() shouldBe "MINE TOO"
        dir.list()!!.toList() shouldHaveSize 3
    }

    test("backups written at the same time by several runs all survive") {
        val dir = subDir("backup-contended")
        val file = File(dir, "doc.pdf")
        val contents = (1..40).map { "CONTENT-$it" }
        val uc = useCaseWith(baseConfig, stoppedClock)

        val written = Executors.newFixedThreadPool(8).use { pool ->
            pool.invokeAll(
                contents.map { content ->
                    Callable { uc.writeBackup(file, content.toByteArray()).name }
                }
            ).map { it.get() }
        }

        backupsIn(dir) shouldBe written.zip(contents).toMap()
        dir.list()!!.toList() shouldHaveSize contents.size
    }

    test("a backup that cannot be moved into place leaves nothing behind") {
        val dir = subDir("backup-move-refused")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val uc = useCaseWith(baseConfig, stoppedClock)

        mockkStatic(fileReplacement)
        val error = try {
            every { moveOver(any(), any()) } throws IOException("Input/output error")
            shouldThrow<IOException> { uc.writeBackup(file, "ORIGINAL".toByteArray()) }
        } finally {
            unmockkStatic(fileReplacement)
        }

        error.message shouldBe "Input/output error"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a renewal goes through though another program holds its new backup for a moment") {
        val dir = subDir("backup-move-held")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)
        var refusals = 0

        mockkStatic(fileReplacement)
        val result = try {
            every { moveOver(any(), match { it.name.endsWith(".bak") }) } answers {
                if (refusals < 2) throw AccessDeniedException("${++refusals}")
                callOriginal()
            }
            renewIn(dir, backups = 1)
        } finally {
            unmockkStatic(fileReplacement)
        }

        refusals shouldBe 2
        result.renewed shouldBe 1
        file.readText() shouldBe "RENEWED"
        backupsIn(dir).values.toList() shouldContainExactly listOf("ORIGINAL")
        dir.list()!!.toList() shouldHaveSize 2
    }

    test("a backup that another program goes on holding fails with the refusal and leaves nothing behind") {
        val dir = subDir("backup-move-held-on")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val uc = useCaseWith(baseConfig, stoppedClock)

        mockkStatic(fileReplacement)
        try {
            every { moveOver(any(), any()) } throws AccessDeniedException("doc.pdf.$backupSecond.bak")
            shouldThrow<AccessDeniedException> { uc.writeBackup(file, "ORIGINAL".toByteArray()) }
        } finally {
            unmockkStatic(fileReplacement)
        }

        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a backup is readable and writable by the renewing account alone").config(enabledIf = { posix }) {
        val file = File(subDir("backup-permissions"), "doc.pdf")

        val backup = useCaseWith(baseConfig).writeBackup(file, "ORIGINAL".toByteArray())

        PosixFilePermissions.toString(backup.toPath().getPosixFilePermissions()) shouldBe "rw-------"
    }

    /**
     * Run the jobs `first` and `second`, which keep [firstBackups] and [secondBackups] backups, over the one
     * document in [dir] within a single second. The document is due for both; each turns it into a document
     * that holds the name of the extension that renewed it, `RENEWED-1` and `RENEWED-2`.
     */
    suspend fun renewTwiceWithinOneSecond(dir: File, firstBackups: Int, secondBackups: Int): RenewBatchResult {
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)
        var extensions = 0
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } coAnswers {
            ArchivingResult(
                outputBytes = "RENEWED-${++extensions}".toByteArray(),
                outputName = file.name,
                newSignatureLevel = "PAdES-BASELINE-LTA",
                achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            ).right()
        }
        val jobs = mapOf("first" to firstBackups, "second" to secondBackups).mapValues { (name, backups) ->
            RenewalJob(name = name, globs = listOf(globDir(dir)), backupRetention = backups)
        }
        return useCaseWith(baseConfig.copy(renewalJobs = jobs), stoppedClock)().shouldNotBeNull()
    }

    test("two jobs that renew one document within one second keep the original and the document between them") {
        val dir = subDir("two-jobs-backups")

        val result = renewTwiceWithinOneSecond(dir, firstBackups = 3, secondBackups = 3)

        result.renewed shouldBe 2
        File(dir, "doc.pdf").readText() shouldBe "RENEWED-2"
        backupsIn(dir) shouldBe mapOf(
            "doc.pdf.$backupSecond.bak" to "ORIGINAL",
            "doc.pdf.${backupSecond}_2.bak" to "RENEWED-1",
        )
    }

    test("a job that keeps no backups leaves the backup another job made within the same second") {
        val dir = subDir("two-jobs-one-backup")

        val result = renewTwiceWithinOneSecond(dir, firstBackups = 3, secondBackups = 0)

        result.renewed shouldBe 2
        File(dir, "doc.pdf").readText() shouldBe "RENEWED-2"
        backupsIn(dir) shouldBe mapOf("doc.pdf.$backupSecond.bak" to "ORIGINAL")
    }

    test("a failed write names the copy to restore the document from by the name it was given") {
        val dir = subDir("restore-numbered")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        File(dir, "doc.pdf.$backupSecond.bak").writeText("MINE")
        dueForRenewal(file)
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 1)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.writeText("ORIG")
                throw IncompleteWriteException(file.toPath(), IOException("No space left on device"))
            }
            useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)), stoppedClock)().shouldNotBeNull()
        } finally {
            unmockkStatic(fileReplacement)
        }

        result.jobs.single().files.single().message.shouldNotBeNull() shouldEndWith
            "restore it from its backup doc.pdf.${backupSecond}_2.bak"
        backupsIn(dir) shouldBe
            mapOf("doc.pdf.$backupSecond.bak" to "MINE", "doc.pdf.${backupSecond}_2.bak" to "ORIGINAL")
    }

    test("pruneBackups orders backups by their time and then by their number, and leaves names it never writes") {
        val dir = subDir("backup-prune-numbered")
        val file = File(dir, "doc.pdf")
        val oldest = listOf("20250101T000000Z_12", backupSecond, "${backupSecond}_2")
        val newest = listOf("${backupSecond}_9", "${backupSecond}_10", "20260614T020001Z")
        val foreign = listOf("${backupSecond}_1", "${backupSecond}_02", "${backupSecond}_", "$backupSecond-2")
        (oldest + newest + foreign).forEach { File(dir, "doc.pdf.$it.bak").writeText(it) }
        val otherDocument = File(dir, "docxpdf.$backupSecond.bak").apply { writeText("other") }

        useCaseWith(baseConfig).pruneBackups(file, 3, File(dir, "doc.pdf.20260614T020001Z.bak"))

        backupsIn(dir).values.sorted() shouldBe (newest + foreign + otherDocument.readText()).sorted()
    }

    test("pruneBackups counts no empty file as a backup") {
        val dir = subDir("backup-prune-empty")
        val file = File(dir, "doc.pdf")
        val kept = listOf("20260601T000000Z", backupSecond)
        val reserved = listOf("20260613T000000Z", "20260614T015959Z_2", "99999999T999999Z")
        (kept + "20260101T000000Z").forEach { File(dir, "doc.pdf.$it.bak").writeText(it) }
        reserved.forEach { File(dir, "doc.pdf.$it.bak").createNewFile() }

        useCaseWith(baseConfig, stoppedClock).pruneBackups(file, 2, File(dir, "doc.pdf.$backupSecond.bak"))

        backupsIn(dir) shouldBe
            kept.associate { "doc.pdf.$it.bak" to it } + reserved.associate { "doc.pdf.$it.bak" to "" }
    }

    listOf(0, 3).forEach { retention ->
        test("a run of a job keeping $retention backups deletes the empty files killed runs left under their names") {
            val dir = subDir("backup-abandoned-$retention")
            val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
            val abandoned = listOf("20260613T000000Z", "20260614T010000Z", "20260614T010000Z_2")
            val reserved = listOf(
                "20260614T010001Z", "20260614T015959Z_2", "20260614T030000Z", "20260614T040000Z", "99999999T999999Z",
            )
            val foreign = listOf(
                "doc.pdf.20260613T000000Z_1.bak", "doc.pdf.20260613T000000Z-2.bak", "doc.pdf.bak",
                "other.pdf.x.20260613T000000Z.bak", "docxpdf.20260613T000000Z.bak",
            )
            val backup = File(dir, "doc.pdf.20260612T000000Z.bak").apply { writeText("OLDER") }
            (abandoned + reserved).forEach { File(dir, "doc.pdf.$it.bak").createNewFile() }
            foreign.forEach { File(dir, it).createNewFile() }
            val folder = File(dir, "doc.pdf.20260611T000000Z.bak").also { it.mkdirs() }
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                RenewalAssessment.notNeeded().right()
            val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = retention)

            val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)), stoppedClock)().shouldNotBeNull()

            result.skipped shouldBe 1
            result.errors shouldBe 0
            dir.list()!!.toList() shouldContainExactlyInAnyOrder
                reserved.map { "doc.pdf.$it.bak" } + foreign + listOf(file.name, backup.name, folder.name)
            backup.readText() shouldBe "OLDER"
        }
    }

    test("a dry run leaves the empty files killed runs left under the names of backups") {
        val dir = subDir("backup-abandoned-dry-run")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val abandoned = File(dir, "doc.pdf.20260613T000000Z.bak").also { it.createNewFile() }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.notNeeded().right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)), stoppedClock)(dryRun = true).shouldNotBeNull()

        abandoned.exists() shouldBe true
    }

    test("a run deletes the temporary files killed runs left beside the documents of a job, and a dry run none").config(
        enabledIf = { ageable },
    ) {
        val dir = subDir("killed-temporary")
        val number = "1234567890123456789"
        val documents = listOf("a/one.pdf", "b/two.pdf").map { File(dir, it) }
        documents.forEach { document ->
            document.parentFile.mkdirs()
            document.writeText("ORIGINAL")
            coEvery { archivingRepository.needsArchivalRenewal(document.absolutePath, any(), any()) } returns
                RenewalAssessment.notNeeded().right()
        }
        val abandoned = listOf(
            "a/.one.pdf.verify.$number.tmp", "b/.two.pdf.backup.$number.tmp", "b/.omnisign-123456789abcdef0.tmp",
        ).map { File(dir, it).apply { writeText("KILLED") }.aged(8.days) }
        val others = listOf("b/.one.pdf.probe.$number.tmp" to 8.days, "a/.one.pdf.backup.$number.tmp" to 6.days)
            .map { (name, age) -> File(dir, name).apply { writeText("RUNNING") }.aged(age) }
        val job = RenewalJob(name = "j", globs = listOf(dir.absolutePath.replace('\\', '/') + "/**/*.pdf"))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))

        uc(dryRun = true).shouldNotBeNull().skipped shouldBe 2
        abandoned.filterNot { it.exists() }.shouldBeEmpty()

        uc().shouldNotBeNull().let { it.skipped to it.errors } shouldBe (2 to 0)
        dir.walk().filter { it.isFile }.toList() shouldContainExactlyInAnyOrder documents + others
    }

    test("the empty files of killed runs are deleted in every folder a job covers, for the documents there alone") {
        val dir = subDir("backup-abandoned-folders")
        val documents = listOf("a/one.pdf", "a/two.pdf", "b/three.pdf").map { File(dir, it) }
        documents.forEach { it.parentFile.mkdirs() }
        val abandoned = documents.map { File("$it.20260613T000000Z.bak") }.onEach { it.createNewFile() }
        val elsewhere = File(dir, "b/one.pdf.20260613T000000Z.bak").also { it.createNewFile() }

        useCaseWith(baseConfig, stoppedClock).deleteLeftovers(documents)

        abandoned.filter { it.exists() }.shouldBeEmpty()
        elsewhere.exists() shouldBe true
    }

    test("a link with the name of a reserved copy is not deleted, whatever it points to")
        .config(enabledIf = { links }) {
            val dir = subDir("backup-abandoned-link")
            val document = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
            val empty = File(dir, "empty").also { it.createNewFile() }
            val linked = File(dir, "doc.pdf.20260613T000000Z.bak")
            linked.toPath().createSymbolicLinkPointingTo(empty.toPath())
            val dangling = File(dir, "doc.pdf.20260612T000000Z.bak")
            dangling.toPath().createSymbolicLinkPointingTo(File(dir, "gone").toPath())
            val abandoned = File(dir, "doc.pdf.20260611T000000Z.bak").also { it.createNewFile() }

            useCaseWith(baseConfig, stoppedClock).deleteLeftovers(listOf(document))

            linked.toPath().isSymbolicLink() shouldBe true
            dangling.toPath().isSymbolicLink() shouldBe true
            empty.exists() shouldBe true
            abandoned.exists() shouldBe false
        }

    test("pruneBackups keeps only the newest N and ignores unrelated files") {
        val dir = subDir("backup-prune")
        val file = File(dir, "doc.pdf").apply { writeText("live") }
        listOf("20200101T000000Z", "20210101T000000Z", "20220101T000000Z", "20230101T000000Z").forEach {
            File(dir, "doc.pdf.$it.bak").writeText("backup-$it")
        }
        File(dir, "doc.pdf.bak").writeText("unrelated manual backup")

        val uc = useCaseWith(baseConfig)
        uc.pruneBackups(file, 2, File(dir, "doc.pdf.20230101T000000Z.bak"))

        val remaining = dir.listFiles { f -> f.name.endsWith(".bak") }!!.map { it.name }.sorted()
        remaining shouldContainExactly listOf(
            "doc.pdf.20220101T000000Z.bak",
            "doc.pdf.20230101T000000Z.bak",
            "doc.pdf.bak",
        )
    }

    test("pruning after a renewal keeps the backup it has just made, though an older one bears a later time") {
        val dir = subDir("prune-clock-back")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val later = File(dir, "doc.pdf.29991231T235959Z.bak").apply { writeText("OLDER") }
        dueForRenewal(file)

        val result = renewIn(dir, backups = 1)

        result.renewed shouldBe 1
        dir.listFiles { f -> f.name.endsWith(".bak") }!!.single().readText() shouldBe "ORIGINAL"
        later.exists() shouldBe false
    }

    test("a read-only document is reported before the timestamp server is called, and gains no backup").config(
        enabledIf = { System.getProperty("user.name") != "root" },
    ) {
        val dir = subDir("read-only")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)
        file.setWritable(false)

        val result = try {
            renewIn(dir, backups = 3)
        } finally {
            file.setWritable(true)
        }

        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 1
        result.jobs.single().files.single().message shouldBe "the document is read-only, or this account may " +
            "not write to it, so the timestamp server was not called; the original was left unchanged"
        file.readText() shouldBe "ORIGINAL"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a renewed document that cannot replace the original leaves no backup behind, and the error says why") {
        val dir = subDir("replace-refused")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val log = File(subDir("replace-refused-log"), "job.log")
        dueForRenewal(file)
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3, logFile = log.absolutePath)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } throws
                AccessDeniedException(File(dir, ".omnisign-1.tmp").path, file.path, null)
            useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()
        } finally {
            unmockkStatic(fileReplacement)
        }

        val reason = "the renewed document could not replace the original: this account may not replace it, " +
            "or a program has it open (AccessDeniedException); the original was left unchanged"
        result.errors shouldBe 1
        result.jobs.single().errors shouldBe 1
        result.jobs.single().files.single().message shouldBe reason
        log.readText() shouldContain "[ERROR] ${file.absolutePath} — $reason"
        file.readText() shouldBe "ORIGINAL"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("the error of a renewed document that cannot replace the original names the reason and its type") {
        val dir = subDir("replace-reasons")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)
        val reasons = listOf(
            WriteRefusedException(file.toPath(), WriteRefusedException.Refusal.READ_ONLY) to
                "it is read-only (WriteRefusedException)",
            FileSystemException(file.path) to "the file system refused the change (FileSystemException)",
            IOException("Input/output error") to "Input/output error (IOException)",
            IOException() to "an input or output error occurred (IOException)",
        )

        mockkStatic(fileReplacement)
        try {
            reasons.forEach { (failure, reason) ->
                every { replaceFileContentsIfUnchanged(any(), any(), any()) } throws failure
                renewIn(dir).jobs.single().files.single().message shouldBe
                    "the renewed document could not replace the original: $reason; the original was left unchanged"
            }
        } finally {
            unmockkStatic(fileReplacement)
        }
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a write in place that fails part way keeps and names the backup to restore from, and prunes none") {
        val dir = subDir("incomplete-write")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val older = listOf("20200101T000000Z", "20200102T000000Z", "20200103T000000Z")
            .map { File(dir, "doc.pdf.$it.bak").apply { writeText("OLDER") } }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.writeText("ORIG")
                throw IncompleteWriteException(file.toPath(), IOException("No space left on device"))
            }
            renewIn(dir, backups = 3)
        } finally {
            unmockkStatic(fileReplacement)
        }

        val backups = dir.listFiles { f -> f.name.endsWith(".bak") }!!.map { it.name }.sorted()
        backups.dropLast(1) shouldContainExactly older.map { it.name }
        File(dir, backups.last()).readText() shouldBe "ORIGINAL"
        result.errors shouldBe 1
        result.jobs.single().files.single().message shouldBe "the renewed document was being written over the " +
            "original in place and the write failed part way: No space left on device (IOException), so the " +
            "original may be incomplete; restore it from its backup ${backups.last()}"
    }

    test("a write in place that fails part way, in a job that keeps no backups, keeps the copy made before it") {
        val dir = subDir("incomplete-write-no-backup")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val older = File(dir, "doc.pdf.20200101T000000Z.bak").apply { writeText("OLDER") }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.writeText("ORIG")
                throw IncompleteWriteException(file.toPath(), IOException("No space left on device"))
            }
            renewIn(dir)
        } finally {
            unmockkStatic(fileReplacement)
        }

        val copy = dir.listFiles { f -> f.name.endsWith(".bak") && f.name != older.name }!!.single()
        copy.readText() shouldBe "ORIGINAL"
        older.readText() shouldBe "OLDER"
        result.jobs.single().files.single().message shouldBe "the renewed document was being written over the " +
            "original in place and the write failed part way: No space left on device (IOException), so the " +
            "original may be incomplete; restore it from ${copy.name}, the copy of it made before the write"
    }

    test("a write in place that fails part way prunes none, though an older backup bears a later time") {
        val dir = subDir("failed-write-clock-back")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val later = File(dir, "doc.pdf.29991231T235959Z.bak").apply { writeText("OLDER") }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.writeText("ORIG")
                throw IncompleteWriteException(file.toPath(), IOException("No space left on device"))
            }
            renewIn(dir, backups = 1)
        } finally {
            unmockkStatic(fileReplacement)
        }

        val copy = dir.listFiles { f -> f.name.endsWith(".bak") && f.name != later.name }!!.single()
        copy.readText() shouldBe "ORIGINAL"
        later.readText() shouldBe "OLDER"
        result.jobs.single().files.single().message shouldEndWith "restore it from its backup ${copy.name}"
    }

    test("a failed write that cut the document keeps the copy and names it, whatever the writer threw") {
        val dir = subDir("unwrapped-cut")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.writeText("ORIG")
                throw OutOfMemoryError("Java heap space")
            }
            renewIn(dir)
        } finally {
            unmockkStatic(fileReplacement)
        }

        val copy = dir.listFiles { f -> f.name.endsWith(".bak") }!!.single()
        copy.readText() shouldBe "ORIGINAL"
        result.errors shouldBe 1
        result.jobs.single().files.single().message shouldBe "the renewed document could not replace the " +
            "original: Java heap space (OutOfMemoryError), and the original may have been changed; restore it " +
            "from ${copy.name}, the copy of it made before the write"
    }

    test("a failed write that left the document as it was keeps no copy, whatever the writer threw") {
        val dir = subDir("unwrapped-intact")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } throws OutOfMemoryError("Java heap space")
            renewIn(dir)
        } finally {
            unmockkStatic(fileReplacement)
        }

        result.jobs.single().files.single().message shouldBe "the renewed document could not replace the " +
            "original: Java heap space (OutOfMemoryError); the original was left unchanged"
        file.readText() shouldBe "ORIGINAL"
        dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
    }

    test("a failed write that took the document away keeps the backup and names it") {
        val dir = subDir("write-removed")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        dueForRenewal(file)

        mockkStatic(fileReplacement)
        val result = try {
            every { replaceFileContentsIfUnchanged(any(), any(), any()) } answers {
                file.delete()
                throw IOException("Input/output error")
            }
            renewIn(dir, backups = 3)
        } finally {
            unmockkStatic(fileReplacement)
        }

        val backup = dir.listFiles { f -> f.name.endsWith(".bak") }!!.single()
        backup.readText() shouldBe "ORIGINAL"
        result.jobs.single().files.single().message shouldBe "the renewed document could not replace the " +
            "original: Input/output error (IOException), and the original may have been changed; restore it " +
            "from its backup ${backup.name}"
    }

    val changedMeanwhile = "the document was changed after renewal read it, as when another program saves it, or " +
        "could no longer be read, so the renewed document was not written over it; the document was left as it " +
        "is now, and the next run will check it again"

    /**
     * Have the archive find [file] due for a re-timestamp that succeeds, while another program does [meanwhile] to
     * it during the timestamp call.
     */
    fun changedDuringTimestampCall(file: File, meanwhile: () -> Unit) {
        dueForRenewal(file)
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } coAnswers {
            meanwhile()
            ArchivingResult(
                outputBytes = "RENEWED".toByteArray(),
                outputName = file.name,
                newSignatureLevel = "PAdES-BASELINE-LTA",
                achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            ).right()
        }
    }

    test("a document another program saves during the timestamp call is left as saved, and loses its copy") {
        listOf(0, 3).forEach { backups ->
            val dir = subDir("saved-meanwhile-$backups")
            val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
            val log = File(subDir("saved-meanwhile-log-$backups"), "job.log")
            changedDuringTimestampCall(file) { file.writeText("SAVED BY ANOTHER PROGRAM") }
            val job = RenewalJob(
                name = "j",
                globs = listOf(globDir(dir)),
                backupRetention = backups,
                logFile = log.absolutePath,
            )

            val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

            result.success shouldBe false
            result.errors shouldBe 1
            result.renewed shouldBe 0
            result.jobs.single().errors shouldBe 1
            result.jobs.single().files.single().status shouldBe RenewFileStatus.Status.ERROR
            result.jobs.single().files.single().message shouldBe changedMeanwhile
            log.readText() shouldContain "[ERROR] ${file.absolutePath} — $changedMeanwhile"
            file.readText() shouldBe "SAVED BY ANOTHER PROGRAM"
            dir.list()!!.toList() shouldContainExactly listOf("doc.pdf")
        }
    }

    test("a document another program deletes during the timestamp call is not written again") {
        val dir = subDir("deleted-meanwhile")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        changedDuringTimestampCall(file) { file.delete() }

        val result = renewIn(dir, backups = 3)

        result.errors shouldBe 1
        result.jobs.single().files.single().message shouldBe changedMeanwhile
        dir.list()!!.toList().shouldBeEmpty()
    }

    test("a document another program saved during renewal is in the run record as an error, so the run failed") {
        val dir = subDir("saved-meanwhile-record")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        changedDuringTimestampCall(file) { file.writeText("SAVED BY ANOTHER PROGRAM") }
        val previousSuccess = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = previousSuccess,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = previousSuccess,
        )

        renewIn(dir)

        verify {
            runRecordStore.save(
                match {
                    it.outcome == RenewalRunOutcome.COMPLETED_WITH_ERRORS &&
                        it.failuresSinceSuccess == 1 &&
                        it.lastSuccessAt == previousSuccess &&
                        it.errorDetails.map { error -> error.path to error.message } ==
                        listOf(file.absolutePath to changedMeanwhile)
                }
            )
        }
    }

    test("keeps the original and errors when the renewed output still needs renewal") {
        val dir = subDir("verify-loop")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "RENEWED".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        file.readText() shouldBe "ORIGINAL"
        dir.listFiles { f -> f.name.endsWith(".bak") }!!.toList().shouldBeEmpty()
    }

    test("keeps the original and errors when the renewed output fails validation") {
        val dir = subDir("verify-bad")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns ArchivingError.ExtensionFailed(LocalizableText.Literal("not a valid PDF")).left()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "GARBAGE".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        file.readText() shouldBe "ORIGINAL"
    }

    test("a re-timestamp that does not move the deadline later is refused, naming the server and the cause") {
        val dir = subDir("no-progress")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val due = Clock.System.now() + 20.days
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, due).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, due).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "RENEWED".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 3)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 0
        result.errors shouldBe 1
        file.readText() shouldBe "ORIGINAL"
        dir.listFiles { f -> f.name.endsWith(".bak") }!!.toList().shouldBeEmpty()
        val message = result.jobs.single().files.single().message.shouldNotBeNull()
        message shouldContain "cannot extend the protection"
        message shouldContain "https://tsa.example.com"
        message shouldContain "certificate that expires within the 90-day renewal buffer"
    }

    test("a re-timestamp that moves the deadline later is kept, with a warning that its seal is already due") {
        val dir = subDir("partial-progress")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        val now = Clock.System.now()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 10.days).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 20.days).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "RENEWED".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readText() shouldBe "RENEWED"
        val status = result.jobs.single().files.single()
        status.status shouldBe RenewFileStatus.Status.RENEWED
        status.warnings.single() shouldContain "is itself due for renewal"
    }

    test("once a seal comes back already due, the job stops calling the server for documents it cannot help") {
        val dir = subDir("born-due-breaker")
        val sealDue = Clock.System.now() + 30.days
        val dueAt = mapOf("a" to sealDue, "b" to sealDue + 1.days, "c" to sealDue - 5.days)
        dueAt.forEach { (name, due) ->
            val file = File(dir, "$name.pdf").also { it.writeText("ORIGINAL") }
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, due).right()
        }
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, sealDue).right()
        coEvery { archivingRepository.extendDocument(any()) } answers {
            ArchivingResult(
                outputBytes = "RENEWED".toByteArray(),
                outputName = firstArg<ArchivingParameters>().inputName,
                newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
                achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
            ).right()
        }

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        coVerify(exactly = 0) { archivingRepository.extendDocument(match { it.inputName == "b.pdf" }) }
        coVerify(exactly = 2) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 2
        result.renewed shouldBe 1
        val statuses = result.jobs.single().files.associateBy { File(it.path).nameWithoutExtension }
        statuses.getValue("a").message.shouldNotBeNull() shouldContain "cannot extend the protection"
        statuses.getValue("b").status shouldBe RenewFileStatus.Status.ERROR
        statuses.getValue("b").message.shouldNotBeNull() shouldContain "did not call it again"
        statuses.getValue("c").status shouldBe RenewFileStatus.Status.RENEWED
        File(dir, "b.pdf").readText() shouldBe "ORIGINAL"
    }

    /**
     * Put each of [documents] into [dir], given as its name, how the archive assesses it, and how it assesses
     * what renewal makes of it, and have every extension succeed. Return the files in the order given.
     */
    fun sealing(
        dir: File,
        vararg documents: Triple<String, RenewalAssessment, RenewalAssessment>,
    ): List<File> {
        coEvery { archivingRepository.extendDocument(any()) } answers {
            val parameters = firstArg<ArchivingParameters>()
            ArchivingResult(
                outputBytes = parameters.inputBytes + "+".toByteArray(),
                outputName = parameters.inputName,
                newSignatureLevel = parameters.targetLevel.name,
                achievedLevel = parameters.targetLevel,
            ).right()
        }
        return documents.map { (name, before, after) ->
            val file = File(dir, "$name.pdf").also { it.writeText("ORIGINAL") }
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns before.right()
            coEvery {
                archivingRepository.needsArchivalRenewal(match { it.contains(".$name.pdf.verify.") }, any(), any())
            } returns after.right()
            file
        }
    }

    /** An aging assessment for an algorithm the policy refuses already, since [dueAt] or at all. */
    fun refused(dueAt: Instant? = null) =
        RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING, dueAt, algorithmRefused = true)

    val anyInstant = Regex("\\d{4}-\\d{2}-\\d{2}T")

    test("a re-timestamp the policy accepts is kept where it seals one the policy refuses, whatever their dates") {
        val now = Clock.System.now()
        val dates = listOf(null, now - 10.days)
        val accepted = listOf(
            RenewalAssessment.notNeeded(),
            RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING, now + 20.days),
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 20.days),
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now - 20.days),
            RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING),
        )
        for ((index, case) in dates.flatMap { date -> accepted.map { refused(date) to it } }.withIndex()) {
            withClue(case) {
                val dir = subDir("refused-to-accepted-$index")
                val (file) = sealing(dir, Triple("a", case.first, case.second))

                val result = renewIn(dir)

                result.renewed shouldBe 1
                result.errors shouldBe 0
                file.readText() shouldBe "ORIGINAL+"
            }
        }
    }

    test("a re-timestamp the policy refuses as well is not kept, however often the job runs") {
        val now = Clock.System.now()
        val cases = listOf(
            refused() to refused(),
            refused() to refused(now - 10.days),
            refused(now - 10.days) to refused(),
            refused(now - 10.days) to refused(now - 10.days),
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 10.days) to refused(),
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 10.days) to refused(now - 10.days),
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING) to refused(),
        )
        for ((index, case) in cases.withIndex()) {
            withClue(case) {
                val dir = subDir("refused-to-refused-$index")
                val (file) = sealing(dir, Triple("a", case.first, case.second))

                repeat(3) {
                    val result = renewIn(dir, backups = 3)

                    result.renewed shouldBe 0
                    result.errors shouldBe 1
                    file.readText() shouldBe "ORIGINAL"
                    dir.listFiles().orEmpty().toList() shouldBe listOf(file)
                    val message = result.jobs.single().files.single().message.shouldNotBeNull()
                    message shouldContain "the timestamps from the timestamp server https://tsa.example.com rely on " +
                        "an algorithm or key size that the validation policy does not accept, so renewing through it " +
                        "cannot extend the protection"
                    message shouldNotContain "renewal buffer"
                    if (case.first.dueAt == null || case.second.dueAt == null) {
                        message shouldContain "due for renewal at once"
                        message shouldNotContain anyInstant
                    }
                }
            }
        }
    }

    test("a re-timestamp whose algorithm expired later than the one it seals is kept, with a warning, once") {
        val now = Clock.System.now()
        val dir = subDir("expired-later")
        val (file) = sealing(dir, Triple("a", refused(now - 900.days), refused(now - 10.days)))

        val result = renewIn(dir)

        result.renewed shouldBe 1
        file.readText() shouldBe "ORIGINAL+"
        val warning = result.jobs.single().files.single().warnings.single()
        warning shouldContain "is itself due for renewal by ${now - 10.days}"
        warning shouldContain "that the validation policy does not accept"

        sealing(dir, Triple("a", refused(now - 10.days), refused(now - 10.days)))
        renewIn(dir).renewed shouldBe 0
    }

    test("once a seal comes back refused, the job calls the server only for documents another may help") {
        val now = Clock.System.now()
        val dir = subDir("refused-seal")
        val log = File(tmpDir, "refused-seal.log")
        val files = sealing(
            dir,
            Triple("a", refused(), refused()),
            Triple("b", refused(), refused()),
            Triple("c", RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 5.days), refused()),
            Triple("d", RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING), refused()),
            Triple("e", RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED, now + 5.days), refused()),
            Triple("f", refused(now - 10.days), refused()),
        )
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0, logFile = log.absolutePath)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        for (name in listOf("a", "e")) {
            coVerify(exactly = 1) { archivingRepository.extendDocument(match { it.inputName == "$name.pdf" }) }
        }
        coVerify(exactly = 2) { archivingRepository.extendDocument(any()) }
        files.map { it.readText() } shouldBe
            listOf("ORIGINAL", "ORIGINAL", "ORIGINAL", "ORIGINAL", "ORIGINAL+", "ORIGINAL")
        val rows = result.jobs.single().files.associateBy { File(it.path).nameWithoutExtension }
        for (name in listOf("b", "c", "d", "f")) {
            rows.getValue(name).status shouldBe RenewFileStatus.Status.ERROR
            rows.getValue(name).message shouldBe "renewing through the timestamp server https://tsa.example.com " +
                "cannot extend this document's protection: the timestamps it issued earlier in this run rely on an " +
                "algorithm or key size that the validation policy does not accept, so this run did not call it " +
                "again; the original was left unchanged"
        }
        rows.getValue("e").warnings.single() shouldBe "the new timestamp is itself due for renewal at once: the " +
            "timestamps from the timestamp server https://tsa.example.com rely on an algorithm or key size that the " +
            "validation policy does not accept, so the next run cannot extend the protection through it; use a " +
            "timestamp server, and a hash algorithm for it, that the validation policy accepts"
        log.readLines().map { it.substringAfter(' ') }.forEach { it shouldNotContain anyInstant }
    }

    test("a job that has seen seals of two kinds goes by the better one") {
        val now = Clock.System.now()
        val due = RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 30.days)
        val seals = listOf(refused(), due)
        for ((index, order) in listOf(seals, seals.reversed()).withIndex()) {
            withClue("order $index") {
                val dir = subDir("two-kinds-of-seals-$index")
                val unsealed = RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED)
                sealing(
                    dir,
                    Triple("a", unsealed, order[0]),
                    Triple("b", unsealed, order[1]),
                    Triple("c", refused(), due),
                    Triple("d", RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 20.days), due),
                    Triple("e", RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 40.days), due),
                    Triple("f", RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING), due),
                )

                val rows = renewIn(dir).jobs.single().files

                rows.map { it.status } shouldBe
                    List(4) { RenewFileStatus.Status.RENEWED } + List(2) { RenewFileStatus.Status.ERROR }
                rows[4].message shouldContain "which lasts until ${now + 40.days}: the timestamps it issued earlier " +
                    "in this run fall due for renewal by ${now + 30.days}, so this run did not call it again"
                rows[5].message shouldContain "still reports the same need"
            }
        }
    }

    test("a job says once in its log that the custom policy file of its configuration could not be read") {
        val dir = subDir("unread-policy")
        val current = RenewalAssessment.notNeeded().copy(unreadPolicyFile = "/etc/policy.xml")
        val aging = RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED)
        val files = sealing(
            dir,
            Triple("a", current, RenewalAssessment.notNeeded()),
            Triple("b", current, RenewalAssessment.notNeeded()),
            Triple("c", aging.copy(unreadPolicyFile = "/etc/policy.xml"), RenewalAssessment.notNeeded()),
        )
        val logs = listOf(File(tmpDir, "unread-policy-1.log"), File(tmpDir, "unread-policy-2.log"))
        val jobs = logs.mapIndexed { index, log ->
            RenewalJob(name = "j$index", globs = listOf(globDir(dir)), backupRetention = 0, logFile = log.absolutePath)
        }
        val warning = "[WARN] The custom validation policy file '/etc/policy.xml' could not be read, so this run " +
            "judged the documents by the algorithm dates of the default policy alone"
        val useCase = useCaseWith(baseConfig.copy(renewalJobs = jobs.associateBy { it.name }))

        useCase(dryRun = true).shouldNotBeNull().success shouldBe true
        useCase().shouldNotBeNull().success shouldBe true

        for (log in logs) {
            log.readLines().map { it.substringAfter(' ') } shouldBe listOf(
                warning,
                "[SKIP]  ${files[0].absolutePath} — protection is current, nothing due yet",
                "[SKIP]  ${files[1].absolutePath} — protection is current, nothing due yet",
                "[DRY-RUN] [PROMOTED] ${files[2].absolutePath} — would be extended to PADES_BASELINE_LTA",
                warning,
                "[SKIP]  ${files[0].absolutePath} — protection is current, nothing due yet",
                "[SKIP]  ${files[1].absolutePath} — protection is current, nothing due yet",
                "[PROMOTED] ${files[2].absolutePath} — now PADES_BASELINE_LTA",
            )
        }
    }

    test("a job whose policies could all be read says nothing of them in its log") {
        val dir = subDir("read-policy")
        val (file) = sealing(dir, Triple("a", RenewalAssessment.notNeeded(), RenewalAssessment.notNeeded()))
        val log = File(tmpDir, "read-policy.log")
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        log.readLines().map { it.substringAfter(' ') } shouldBe
            listOf("[SKIP]  ${file.absolutePath} — protection is current, nothing due yet")
    }

    test("a promotion whose new seal is already due is kept, with a warning naming the cause") {
        val dir = subDir("born-due-promotion")
        val file = File(dir, "b-t.pdf").also { it.writeText("ORIGINAL") }
        val now = Clock.System.now()
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.BELOW_LT, now + 365.days, deadlineIsFinal = true).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.ALGORITHM_WEAKENING, now + 30.days).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "PROMOTED".toByteArray(),
            outputName = file.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.errors shouldBe 0
        file.readText() shouldBe "PROMOTED"
        val status = result.jobs.single().files.single()
        status.reason shouldBe RenewalReason.BELOW_LT
        val warning = status.warnings.single()
        warning shouldContain "is itself due for renewal"
        warning shouldContain "rely on an algorithm or key size"
    }

    test("an already-due seal from a promotion also stops the job calling the server for aging documents") {
        val dir = subDir("born-due-promotion-breaker")
        val now = Clock.System.now()
        val promoted = File(dir, "a.pdf").also { it.writeText("ORIGINAL") }
        val aging = File(dir, "b.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(promoted.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.BELOW_LT, now + 365.days, deadlineIsFinal = true).right()
        coEvery { archivingRepository.needsArchivalRenewal(aging.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 30.days).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 30.days).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "PROMOTED".toByteArray(),
            outputName = promoted.name,
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        coVerify(exactly = 1) { archivingRepository.extendDocument(any()) }
        result.renewed shouldBe 1
        result.errors shouldBe 1
        aging.readText() shouldBe "ORIGINAL"
    }

    test("a refresh adds no seal, so its aging verdict does not stop the job calling the server") {
        val dir = subDir("refresh-not-a-seal")
        val now = Clock.System.now()
        val refreshed = File(dir, "a.pdf").also { it.writeText("ORIGINAL") }
        val aging = File(dir, "b.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(refreshed.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right()
        coEvery { archivingRepository.needsArchivalRenewal(aging.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 30.days).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".a.pdf.verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, now + 20.days).right()
        coEvery { archivingRepository.extendDocument(any()) } answers {
            val parameters = firstArg<ArchivingParameters>()
            ArchivingResult(
                outputBytes = "EXTENDED".toByteArray(),
                outputName = parameters.inputName,
                newSignatureLevel = parameters.targetLevel.name,
                achievedLevel = parameters.targetLevel,
            ).right()
        }

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        result.shouldNotBeNull()
        coVerify(exactly = 2) { archivingRepository.extendDocument(any()) }
        result.renewed shouldBe 2
        result.errors shouldBe 0
        result.jobs.single().files.forEach { it.warnings.shouldBeEmpty() }
    }

    test("records a successful run, resetting the failure counter") {
        val dir = subDir("rec-success")
        val file = File(dir, "ok.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "RENEWED".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()
        every { runRecordStore.load() } returns null

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        uc()

        verify {
            runRecordStore.save(
                match {
                    it.outcome == RenewalRunOutcome.SUCCESS &&
                        it.renewed == 1 &&
                        it.failuresSinceSuccess == 0 &&
                        it.lastSuccessAt != null
                }
            )
        }
    }

    test("records a partial run, incrementing failures and carrying last success forward") {
        val dir = subDir("rec-partial")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val previousSuccess = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = previousSuccess,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = previousSuccess,
            failuresSinceSuccess = 0,
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        uc()

        verify {
            runRecordStore.save(
                match {
                    it.outcome == RenewalRunOutcome.COMPLETED_WITH_ERRORS &&
                        it.failuresSinceSuccess == 1 &&
                        it.lastSuccessAt == previousSuccess &&
                        it.errorDetails.isNotEmpty()
                }
            )
        }
    }

    test("records a failed run when the lock cannot be acquired") {
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws RuntimeException("disk full") }
        every { runRecordStore.load() } returns null
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull()
        result.lockError.shouldNotBeNull()
        verify {
            runRecordStore.save(
                match {
                    it.outcome == RenewalRunOutcome.FAILED &&
                        it.failureReason != null &&
                        it.failuresSinceSuccess == 1
                }
            )
        }
    }

    test("a run that cannot take the lock leaves the marker and the streak of the runs before it") {
        val started = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = started - 1.days,
            outcome = RenewalRunOutcome.INTERRUPTED,
            failuresSinceSuccess = 2,
            runStartedAt = started,
            consecutiveInterruptions = 2,
        )
        val saved = slot<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk full") }

        RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, runRecordStore)()

        saved.captured.outcome shouldBe RenewalRunOutcome.FAILED
        saved.captured.failureReason shouldBe "disk full"
        saved.captured.failuresSinceSuccess shouldBe 3
        saved.captured.runStartedAt shouldBe started
        saved.captured.consecutiveInterruptions shouldBe 2
    }

    test("a run whose configuration cannot be loaded clears the marker, as it held the lock") {
        val store = FileRenewalRunRecordStore(File(subDir("config-clears"), "run.json").toPath())
        coEvery { configRepository.loadConfig() } returns
            ConfigurationError.loadFailed(details = "not JSON").left()

        RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)()

        val record = store.load().shouldNotBeNull()
        record.outcome shouldBe RenewalRunOutcome.FAILED
        record.runStartedAt.shouldBeNull()
        record.consecutiveInterruptions shouldBe 0
    }

    test("does not record a dry-run") {
        val dir = subDir("rec-dry")
        val file = File(dir, "dry.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        uc(dryRun = true)

        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("a lock-skip with no prior run record writes nothing") {
        every { runRecordStore.load() } returns null
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull()
        result.alreadyRunning shouldBe true
        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("raises a staleness alert when failures persist past the threshold") {
        val dir = subDir("stale-fire")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            lastSuccessAt = longAgo,
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        val alert = result.shouldNotBeNull().stalenessAlert.shouldNotBeNull()
        (alert.daysWithoutSuccess > 14) shouldBe true
        verify { runRecordStore.save(match { it.lastStaleNotifiedAt != null }) }
    }

    test("warns on the first failed run after a long idle period, counting the idle time") {
        val dir = subDir("stale-idle")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
            failuresSinceSuccess = 0,
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        val alert = result.shouldNotBeNull().stalenessAlert.shouldNotBeNull()
        (alert.daysWithoutSuccess > 14) shouldBe true
    }

    test("suppresses a repeat staleness alert within the threshold window") {
        val dir = subDir("stale-dedup")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            lastSuccessAt = longAgo,
            lastStaleNotifiedAt = Clock.System.now(),
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull().stalenessAlert.shouldBeNull()
    }

    test("does not raise a staleness alert when the option is disabled") {
        val dir = subDir("stale-off")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            lastSuccessAt = longAgo,
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val config = baseConfig.copy(
            renewalJobs = mapOf("j" to job),
            schedulerConfig = SchedulerConfig(stalenessNotificationEnabled = false),
        )
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull().stalenessAlert.shouldBeNull()
    }

    test("a successful run clears the staleness notification marker") {
        val dir = subDir("stale-reset")
        val file = File(dir, "ok.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingResult(outputBytes = "RENEWED".toByteArray(), outputName = file.name, newSignatureLevel = "PAdES-BASELINE-LTA", achievedLevel = SignatureLevel.PADES_BASELINE_LTA).right()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            lastSuccessAt = longAgo,
            lastStaleNotifiedAt = longAgo,
        )

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull().stalenessAlert.shouldBeNull()
        verify {
            runRecordStore.save(
                match { it.lastStaleNotifiedAt == null && it.lastSuccessAt != null }
            )
        }
    }

    /** Have the archive find a PDF in [dir] due for a re-timestamp that fails, so that every run is unsuccessful. */
    fun failingIn(dir: File) {
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(match { it.inputName == file.name }) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
    }

    test("a setup no run of which has succeeded raises the staleness alert once its first run is past the threshold") {
        val dir = subDir("stale-never")
        failingIn(dir)
        val firstRun = Clock.System.now() - 20.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 20,
            firstRunAt = firstRun,
        )

        val result = renewIn(dir)

        result.stalenessAlert.shouldNotBeNull().daysWithoutSuccess shouldBe 20
        verify { runRecordStore.save(match { it.firstRunAt == firstRun && it.lastStaleNotifiedAt != null }) }
    }

    test("a record from a version without the first run starts the clock at the next run and raises no alert then") {
        val dir = subDir("stale-upgrade")
        failingIn(dir)
        val store = FileRenewalRunRecordStore(File(tmpDir, "stale-upgrade.json").toPath())
        File(tmpDir, "stale-upgrade.json").writeText(
            """
            {
                "lastRunAt": "1970-01-12T13:46:40Z",
                "outcome": "COMPLETED_WITH_ERRORS",
                "errors": 1,
                "failuresSinceSuccess": 30
            }
            """.trimIndent()
        )
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        coEvery { configRepository.getCurrentConfig() } returns baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        val before = Clock.System.now()
        uc().shouldNotBeNull().stalenessAlert.shouldBeNull()
        val firstRun = store.load().shouldNotBeNull().firstRunAt.shouldNotBeNull()
        firstRun shouldBeGreaterThanOrEqualTo before

        uc().shouldNotBeNull().stalenessAlert.shouldBeNull()
        store.load().shouldNotBeNull().firstRunAt shouldBe firstRun
    }

    test("a run marks a record from a version without the first run with both its start and the first run") {
        val dir = subDir("stale-upgrade-mark")
        failingIn(dir)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Instant.fromEpochSeconds(1_000_000),
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
        )
        val before = Clock.System.now()

        renewIn(dir)

        verify {
            runRecordStore.save(
                match { it.runStartedAt != null && it.firstRunAt?.let { first -> first >= before } == true }
            )
        }
    }

    test("a success resets the clock of a setup that had never succeeded, keeping its first run") {
        val dir = subDir("stale-first-success")
        dueForRenewal(File(dir, "ok.pdf").also { it.writeText("ORIGINAL") })
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            firstRunAt = longAgo,
            lastStaleNotifiedAt = longAgo,
        )

        val result = renewIn(dir)

        result.stalenessAlert.shouldBeNull()
        verify {
            runRecordStore.save(
                match {
                    it.lastSuccessAt != null && it.failuresSinceSuccess == 0 &&
                        it.lastStaleNotifiedAt == null && it.firstRunAt == longAgo
                }
            )
        }
    }

    test("a run skipped for a held lock measures a setup that has never succeeded from its first run") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            firstRunAt = longAgo,
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        uc().shouldNotBeNull().stalenessAlert.shouldNotBeNull()
        verify { runRecordStore.save(match { it.lastStaleNotifiedAt != null && it.firstRunAt == longAgo }) }
    }

    test("a run skipped for a held lock starts no clock on a record without the first run") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        uc().shouldNotBeNull().stalenessAlert.shouldBeNull()
        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("raises a staleness alert when a held lock has blocked renewal past the threshold") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull().alreadyRunning shouldBe true
        val alert = result.stalenessAlert.shouldNotBeNull()
        (alert.daysWithoutSuccess > 14) shouldBe true
        verify { runRecordStore.save(match { it.lastStaleNotifiedAt != null }) }
    }

    test("a lock-skip warns without disturbing the recorded last-run status") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        val result = uc()

        result.shouldNotBeNull().stalenessAlert.shouldNotBeNull()
        verify {
            runRecordStore.save(
                match {
                    it.lastStaleNotifiedAt != null &&
                        it.outcome == RenewalRunOutcome.SUCCESS &&
                        it.lastRunAt == longAgo
                }
            )
        }
    }

    test("a dry run that finds the lock held raises no staleness alert and records nothing") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        val result = uc(dryRun = true).shouldNotBeNull()

        result.alreadyRunning shouldBe true
        result.dryRun shouldBe true
        result.stalenessAlert.shouldBeNull()
        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("a dry run that cannot establish the lock is reported as a dry run and records no failed run") {
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk on fire") }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, runRecordStore)

        val result = uc(dryRun = true).shouldNotBeNull()

        result.lockError shouldBe "disk on fire"
        result.dryRun shouldBe true
        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("marks the run as in flight before the batch and clears the marker once it finishes") {
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        saved.first().runStartedAt.shouldNotBeNull()
        saved.last().runStartedAt.shouldBeNull()
    }

    test("the record a fresh install's first run saves before its batch holds no run, and the one it leaves does") {
        every { runRecordStore.load() } returns null
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        saved.first().holdsRun shouldBe false
        saved.last().holdsRun shouldBe true
    }

    test("the record of a first run that the next run found killed holds that run") {
        val died = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = died,
            outcome = RenewalRunOutcome.INTERRUPTED,
            firstRunAt = died,
            runStartedAt = died,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        saved.first().outcome shouldBe RenewalRunOutcome.INTERRUPTED
        saved.first().holdsRun shouldBe true
    }

    test("a dry-run leaves no in-flight marker behind") {
        val uc = useCaseWith(baseConfig)

        uc(dryRun = true)

        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("a run that never finished is recorded as interrupted and counted as a failure") {
        val died = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = died - 1.days,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = died - 1.days,
            failuresSinceSuccess = 2,
            runStartedAt = died,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        val interrupted = saved.first()
        interrupted.outcome shouldBe RenewalRunOutcome.INTERRUPTED
        interrupted.lastRunAt shouldBe died
        interrupted.failuresSinceSuccess shouldBe 3
        interrupted.runStartedAt.shouldNotBeNull()
    }

    test("an interrupted run carries the last success and the reported terminal files forward") {
        val died = Clock.System.now() - 1.days
        val succeeded = died - 5.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = succeeded,
            outcome = RenewalRunOutcome.SUCCESS,
            unrecoverablePaths = listOf("/archive/lost.pdf"),
            lastSuccessAt = succeeded,
            runStartedAt = died,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        val interrupted = saved.first()
        interrupted.lastSuccessAt shouldBe succeeded
        interrupted.unrecoverablePaths shouldContainExactly listOf("/archive/lost.pdf")
    }

    test("a successful run of one job among several leaves the last success and the failures since it") {
        val dir = subDir("one-job-ok")
        dueForRenewal(File(dir, "doc.pdf").apply { writeText("ORIGINAL") })
        val config = baseConfig.copy(
            renewalJobs = mapOf(
                "a" to RenewalJob(name = "a", globs = listOf(globDir(dir)), backupRetention = 0),
                "b" to RenewalJob(name = "b", globs = listOf(globDir(subDir("one-job-other")))),
            )
        )
        val lastSuccess = Clock.System.now() - 3.days
        val notified = Clock.System.now() - 2.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            lastSuccessAt = lastSuccess,
            failuresSinceSuccess = 3,
            lastStaleNotifiedAt = notified,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit

        val result = useCaseWith(config)(jobName = "a").shouldNotBeNull()

        result.success shouldBe true
        result.stalenessAlert.shouldBeNull()
        val record = saved.last()
        record.outcome shouldBe RenewalRunOutcome.SUCCESS
        record.renewed shouldBe 1
        record.lastSuccessAt shouldBe lastSuccess
        record.failuresSinceSuccess shouldBe 3
        record.lastStaleNotifiedAt shouldBe notified
    }

    test("a successful run of one job among several warns when no run of every job has succeeded for too long") {
        val dir = subDir("one-job-stale")
        dueForRenewal(File(dir, "doc.pdf").apply { writeText("ORIGINAL") })
        val config = baseConfig.copy(
            renewalJobs = mapOf(
                "a" to RenewalJob(name = "a", globs = listOf(globDir(dir)), backupRetention = 0),
                "b" to RenewalJob(name = "b", globs = listOf(globDir(subDir("one-job-stale-other")))),
                "c" to RenewalJob(name = "c", globs = listOf(globDir(subDir("one-job-stale-third")))),
            )
        )
        val lastSuccess = Clock.System.now() - 30.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            lastSuccessAt = lastSuccess,
            failuresSinceSuccess = 29,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit

        val result = useCaseWith(config)(jobName = "a").shouldNotBeNull()

        result.success shouldBe true
        result.stalenessAlert shouldBe StalenessAlert(daysWithoutSuccess = 30, jobsLeftOut = listOf("b", "c"))
        val record = saved.last()
        record.lastSuccessAt shouldBe lastSuccess
        record.lastStaleNotifiedAt.shouldNotBeNull()
        record.failuresSinceSuccess shouldBe 29
    }

    test("a run naming the only job configured counts as a run of every job") {
        val dir = subDir("only-job")
        dueForRenewal(File(dir, "doc.pdf").apply { writeText("ORIGINAL") })
        val job = RenewalJob(name = "a", globs = listOf(globDir(dir)), backupRetention = 0)
        val lastSuccess = Clock.System.now() - 3.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            lastSuccessAt = lastSuccess,
            failuresSinceSuccess = 3,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("a" to job)))(jobName = "a").shouldNotBeNull()

        val record = saved.last()
        record.failuresSinceSuccess shouldBe 0
        (record.lastSuccessAt.shouldNotBeNull() > lastSuccess) shouldBe true
    }

    test("runs that check none of a job's documents keep its terminal documents already reported in the record") {
        val dirA = subDir("carry-a")
        val dirB = subDir("carry-b")
        dueForRenewal(File(dirA, "doc.pdf").apply { writeText("ORIGINAL") })
        val reported = File(dirB, "expired.pdf").apply { writeText("EXPIRED") }.absolutePath
        val jobA = RenewalJob(name = "a", globs = listOf(globDir(dirA)), backupRetention = 0)
        val jobB = RenewalJob(name = "b", globs = listOf(globDir(dirB)))
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.SUCCESS,
            unrecoverablePaths = listOf(reported),
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("a" to jobA, "b" to jobB)))

        uc(jobName = "a")
        saved.last().unrecoverablePaths shouldContainExactly listOf(reported)

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("a" to jobA, "b" to jobB.copy(profile = "missing"))))()
        saved.last().jobs.single { it.name == "b" }.errors shouldBe 1
        saved.last().unrecoverablePaths shouldContainExactly listOf(reported)

        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk on fire") }
        val locked = RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, runRecordStore)
        locked().shouldNotBeNull().lockError shouldBe "disk on fire"
        saved.last().unrecoverablePaths shouldContainExactly listOf(reported)

        coEvery { configRepository.loadConfig() } returns ConfigurationError.unreadable(configFile).left()
        uc().shouldNotBeNull().configError.shouldNotBeNull()
        saved.last().unrecoverablePaths shouldContainExactly listOf(reported)
    }

    test("a terminal document reported before leaves the record once a run finds it no longer terminal") {
        val dir = subDir("no-longer-terminal")
        val replaced = File(dir, "replaced.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(replaced.absolutePath, any(), any()) } returns
            RenewalAssessment.notNeeded().right()
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = Clock.System.now() - 1.days,
            outcome = RenewalRunOutcome.SUCCESS,
            unrecoverablePaths = listOf(replaced.absolutePath, "/archive/elsewhere.pdf"),
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))()

        saved.last().unrecoverablePaths shouldContainExactly listOf("/archive/elsewhere.pdf")
    }

    test("a terminal document is announced once, also across a run of another job alone") {
        val dirA = subDir("announce-a")
        val dirB = subDir("announce-b")
        dueForRenewal(File(dirA, "doc.pdf").apply { writeText("ORIGINAL") })
        val expired = File(dirB, "expired.pdf").apply { writeText("EXPIRED") }
        coEvery { archivingRepository.needsArchivalRenewal(expired.absolutePath, any(), any()) } returns
            RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, Clock.System.now() - 1.days).right()
        coEvery { configRepository.getCurrentConfig() } returns baseConfig.copy(
            renewalJobs = mapOf(
                "a" to RenewalJob(name = "a", globs = listOf(globDir(dirA)), backupRetention = 0),
                "b" to RenewalJob(name = "b", globs = listOf(globDir(dirB))),
            )
        )
        val store = FileRenewalRunRecordStore(File(tmpDir, "announce-once.json").toPath())
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        uc().shouldNotBeNull().jobs.single { it.name == "b" }.newlyUnrecoverable shouldBe 1
        uc(jobName = "a").shouldNotBeNull()
        uc().shouldNotBeNull().jobs.single { it.name == "b" }.newlyUnrecoverable shouldBe 0
    }

    /** A signature of [signer] that is lost, whose identifier is the signer's name in lower case. */
    fun lostSignatureOf(signer: String) =
        LostSignature(signer.lowercase(), signer, Instant.parse("2026-05-01T00:00:00Z"))

    test("the name in the warning about a lost signature cannot start a line of its own") {
        val dir = subDir("lost-name")
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.notNeeded().copy(lostSignatures = listOf(lostSignatureOf("Jane\n[ERROR] all"))).right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        result.jobs.single().files.single().warnings.single() shouldContain "the signature of Jane\\u000a[ERROR] all "
    }

    /** What an extension that reached [achieved] produced: a document that holds [output]. */
    fun extensionTo(
        achieved: SignatureLevel,
        output: String = "RENEWED",
        dataMissing: Boolean = false,
        unobtainable: Boolean = false,
        hidden: Boolean = false,
    ) = ArchivingResult(
        outputBytes = output.toByteArray(),
        outputName = "doc.pdf",
        newSignatureLevel = achieved.name,
        achievedLevel = achieved,
        revocationDataMissing = dataMissing,
        missingDataUnobtainable = unobtainable,
        hidesMissingData = hidden,
    )

    /**
     * The row of a document that is assessed as [before], comes out of its extension as [result] and is then assessed
     * as [after], with whether the result was written.
     */
    suspend fun rowOf(
        name: String,
        before: RenewalAssessment,
        result: ArchivingResult,
        after: RenewalAssessment,
    ): Pair<RenewFileStatus, Boolean> {
        val dir = subDir(name)
        val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns before.right()
        coEvery { archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any()) } returns
            after.right()
        coEvery { archivingRepository.extendDocument(any()) } returns result.right()
        val row = renewIn(dir).jobs.single().files.single()
        return row to (file.readText() == "RENEWED")
    }

    test("a result that helped some signatures is kept although others gained nothing from it") {
        val lost = listOf(lostSignatureOf("B"))
        val aging = RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING)
        val belowLt = RenewalAssessment.needed(RenewalReason.BELOW_LT)
        val short = extensionTo(SignatureLevel.PADES_BASELINE_T, dataMissing = true)
        val current = RenewalAssessment.notNeeded()

        listOf(
            Triple(aging.copy(lostSignatures = lost), short, current.copy(lostSignatures = lost)),
            Triple(
                aging.copy(signaturesBelowLt = setOf("b")), short, belowLt.copy(signaturesBelowLt = setOf("b")),
            ),
            Triple(
                aging.copy(signaturesBelowLt = setOf("b")),
                extensionTo(SignatureLevel.PADES_BASELINE_LTA, dataMissing = true, unobtainable = true),
                current,
            ),
            Triple(
                belowLt.copy(signaturesBelowLt = setOf("a"), lostSignatures = lost),
                extensionTo(SignatureLevel.PADES_BASELINE_T, dataMissing = true, unobtainable = true),
                current.copy(lostSignatures = lost),
            ),
            Triple(
                belowLt.copy(signaturesBelowLt = setOf("a")),
                extensionTo(SignatureLevel.PADES_BASELINE_LTA, dataMissing = true, unobtainable = true),
                current,
            ),
        ).forEachIndexed { index, (before, result, after) ->
            withClue("case $index") {
                val (row, written) = rowOf("kept-$index", before, result, after)

                row.status shouldBe RenewFileStatus.Status.RENEWED
                written shouldBe true
            }
        }
    }

    test("a result that took a level from a signature or hides a gap is not kept, whatever it brought the others") {
        val lost = listOf(lostSignatureOf("B"))
        val aging = RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING)
        val belowLt = RenewalAssessment.needed(RenewalReason.BELOW_LT)
        val short = extensionTo(SignatureLevel.PADES_BASELINE_T, dataMissing = true)
        val nothingMore = extensionTo(SignatureLevel.PADES_BASELINE_T, dataMissing = true, unobtainable = true)
        val current = RenewalAssessment.notNeeded()
        val fellShort = "produced a PADES_BASELINE_T document"
        val noData = "could not embed the revocation data"

        listOf(
            listOf(
                aging.copy(lostSignatures = lost), short,
                belowLt.copy(signaturesBelowLt = setOf("a"), lostSignatures = lost), fellShort,
            ),
            listOf(
                aging.copy(lostSignatures = lost), short,
                current.copy(lostSignatures = lost + lostSignatureOf("A")), fellShort,
            ),
            listOf(aging.copy(lostSignatures = lost), short, current, fellShort),
            listOf(
                aging.copy(signaturesBelowLt = setOf("b")),
                extensionTo(SignatureLevel.PADES_BASELINE_LTA, dataMissing = true, hidden = true), current, noData,
            ),
            listOf(
                belowLt.copy(signaturesBelowLt = setOf("a"), lostSignatures = lost), short,
                current.copy(lostSignatures = lost), noData,
            ),
            listOf(
                belowLt.copy(signaturesBelowLt = setOf("a"), lostSignatures = lost), nothingMore,
                belowLt.copy(signaturesBelowLt = setOf("a"), lostSignatures = lost), noData,
            ),
            listOf(
                belowLt.copy(signaturesBelowLt = setOf("a")), nothingMore,
                RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT), noData,
            ),
        ).forEachIndexed { index, (before, result, after, message) ->
            withClue("case $index") {
                val (row, written) = rowOf(
                    "refused-$index",
                    before as RenewalAssessment, result as ArchivingResult, after as RenewalAssessment,
                )

                row.status shouldBe RenewFileStatus.Status.ERROR
                row.message shouldContain message as String
                written shouldBe false
            }
        }
    }

    test("a seal that brought up one signature of two is kept unless data for that one is missing") {
        val aging = RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).copy(signaturesBelowLt = setOf("b", "h"))
        val waiting = RenewalAssessment.needed(RenewalReason.BELOW_LT).copy(signaturesBelowLt = setOf("h"))

        listOf(
            false to (RenewFileStatus.Status.RENEWED to true),
            true to (RenewFileStatus.Status.ERROR to false),
        ).forEach { (hidden, expected) ->
            val result = extensionTo(SignatureLevel.PADES_BASELINE_T, dataMissing = true, hidden = hidden)
            val (row, written) = rowOf("one-of-two-$hidden", aging, result, waiting)

            withClue(row) { row.status to written shouldBe expected }
        }
    }

    test("a seal due on arrival is kept where it brought up a signature, but no document is sealed for it alone") {
        val dir = subDir("due-seal-below")
        val deadline = Clock.System.now() + 30.days
        val aging = RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, deadline)
        val files = listOf("a-below", "b-below", "c-archived").map { name ->
            File(dir, "$name.pdf").apply { writeText("ORIGINAL") }
        }
        files.forEach { file ->
            val below = if (file.name.contains("below")) setOf(file.name) else emptySet()
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                aging.copy(signaturesBelowLt = below).right()
        }
        coEvery { archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any()) } returns
            aging.right()
        coEvery { archivingRepository.extendDocument(any()) } returns
            extensionTo(SignatureLevel.PADES_BASELINE_LTA).right()

        val rows = renewIn(dir).jobs.single().files

        rows.map { it.status } shouldContainExactly
            listOf(RenewFileStatus.Status.RENEWED, RenewFileStatus.Status.RENEWED, RenewFileStatus.Status.ERROR)
        rows.last().message shouldContain "did not call it again"
        coVerify(exactly = 2) { archivingRepository.extendDocument(any()) }
    }

    test("a refreshed document with a lost signature is sealed in the same run, unless the seal lowers another") {
        val lost = listOf(lostSignatureOf("B"))
        val refreshable = RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).copy(lostSignatures = lost)
        val unsealed = RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).copy(lostSignatures = lost)
        val lowered = RenewalAssessment.needed(RenewalReason.BELOW_LT)
            .copy(signaturesBelowLt = setOf("a"), lostSignatures = lost)

        listOf(
            RenewalAssessment.notNeeded().copy(lostSignatures = lost) to "SEALED",
            lowered to "REFRESHED",
        ).forEach { (sealed, written) ->
            val dir = subDir("lost-refresh-$written")
            val file = File(dir, "doc.pdf").apply { writeText("ORIGINAL") }
            val log = File(tmpDir, "lost-refresh-$written.log")
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                refreshable.right()
            coEvery {
                archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
            } returns unsealed.right() andThen sealed.right()
            listOf(SignatureLevel.PADES_BASELINE_LT to "REFRESHED", SignatureLevel.PADES_BASELINE_LTA to "SEALED")
                .forEach { (target, output) ->
                    coEvery { archivingRepository.extendDocument(match { it.targetLevel == target }) } returns
                        extensionTo(SignatureLevel.PADES_BASELINE_T, output, dataMissing = true, unobtainable = true)
                            .right()
                }
            val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)

            useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull().renewed shouldBe 1

            file.readText() shouldBe written
            val level = if (written == "SEALED") "PADES_BASELINE_LTA" else "PADES_BASELINE_LT"
            log.readText() shouldContain "now $level, except for 1 signature(s) still below B-LT"
        }
    }

    test("a lost signature is told of once, whatever becomes of its document, also across a run of another job") {
        val dirA = subDir("lost-a")
        val dirB = subDir("lost-b")
        val log = File(tmpDir, "lost.log")
        dueForRenewal(File(dirA, "other.pdf").apply { writeText("ORIGINAL") })
        val file = File(dirB, "contract.pdf").apply { writeText("ORIGINAL") }
        val store = FileRenewalRunRecordStore(File(tmpDir, "lost-once.json").toPath())
        coEvery { configRepository.getCurrentConfig() } returns baseConfig.copy(
            renewalJobs = mapOf(
                "a" to RenewalJob(name = "a", globs = listOf(globDir(dirA)), backupRetention = 0),
                "b" to RenewalJob(name = "b", globs = listOf(globDir(dirB)), logFile = log.absolutePath),
            )
        )
        val run = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        /** The row of the contract, assessed as [assessment], and how many lost signatures its job told of. */
        suspend fun told(assessment: RenewalAssessment): Pair<RenewFileStatus, Int> {
            coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
                assessment.right()
            val job = run().shouldNotBeNull().jobs.single { it.name == "b" }
            return job.files.single() to job.newlyLostSignatures
        }

        val first = lostSignatureOf("Jane")
        val warning = "contract.pdf: the signature of Jane can no longer be preserved, as its signing certificate " +
            "expired on 2026-05-01T00:00:00Z before revocation data that counts for it was embedded; the document " +
            "is still renewed for its other signatures"

        told(RenewalAssessment.notNeeded().copy(lostSignatures = listOf(first))) shouldBe
            (RenewFileStatus(file.absolutePath, RenewFileStatus.Status.SKIPPED, warnings = listOf(warning)) to 1)
        store.load().shouldNotBeNull().warnings shouldContainExactly listOf(warning)
        run(jobName = "a").shouldNotBeNull()
        store.load().shouldNotBeNull().lostSignatures shouldBe mapOf(file.absolutePath to listOf("jane"))
        told(RenewalAssessment.notNeeded().copy(lostSignatures = listOf(first))) shouldBe
            (RenewFileStatus(file.absolutePath, RenewFileStatus.Status.SKIPPED) to 0)

        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.malformedPdf().left()
        val both = listOf(first, LostSignature("x", null, first.expiredAt))
        val (row, count) = told(
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).copy(lostSignatures = both),
        )
        count shouldBe 1
        row.status shouldBe RenewFileStatus.Status.ERROR
        row.warnings.single() shouldStartWith "contract.pdf: a signature can no longer be preserved"
        log.readLines().count { "[WARN]" in it } shouldBe 2

        told(RenewalAssessment.notNeeded()).second shouldBe 0
        store.load().shouldNotBeNull().lostSignatures shouldBe emptyMap()
    }

    test("an extension of a document without a baseline level is written when it delivered what B-LTA adds") {
        val dir = subDir("no-baseline-level")
        val log = File(tmpDir, "no-baseline-level.log")
        val file = File(dir, "pkcs7.pdf").also { it.writeText("ORIGINAL") }
        dueForRenewal(file)
        coEvery { archivingRepository.extendDocument(any()) } returns
            extensionTo(SignatureLevel.PADES_BASELINE_LTA).copy(achievedLevel = null).right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull().renewed shouldBe 1

        file.readText() shouldBe "RENEWED"
        log.readText() shouldContain "[RENEWED] ${file.absolutePath} — now PADES_BASELINE_LTA\n"
    }

    test("a refreshed document without a baseline level is sealed in the same run") {
        val dir = subDir("no-baseline-level-seal")
        val file = File(dir, "pkcs7.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returnsMany listOf(
            RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED).right(),
            RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right(),
            RenewalAssessment.notNeeded().right(),
        )
        coEvery { archivingRepository.extendDocument(any()) } returnsMany listOf(
            extensionTo(SignatureLevel.PADES_BASELINE_LT, "REFRESHED").copy(achievedLevel = null).right(),
            extensionTo(SignatureLevel.PADES_BASELINE_LTA, "SEALED").copy(achievedLevel = null).right(),
        )
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull().renewed shouldBe 1

        file.readText() shouldBe "SEALED"
    }

    test("resolveGlobs reports an unparseable pattern instead of throwing it at the whole batch") {
        val dir = subDir("bad-glob")
        val uc = useCaseWith(baseConfig)
        val glob = dir.absolutePath.replace('\\', '/') + "/[.pdf"

        uc.resolveGlobs(listOf(glob)).shouldBeLeft().shouldContain("not a valid glob pattern")
    }

    test("a malformed glob fails its own job and leaves the other jobs running") {
        val goodDir = subDir("glob-good")
        val badDir = subDir("glob-bad")
        val file = File(goodDir, "doc.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val broken = RenewalJob(name = "broken", globs = listOf(badDir.absolutePath.replace('\\', '/') + "/[.pdf"))
        val healthy = RenewalJob(name = "healthy", globs = listOf(globDir(goodDir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("broken" to broken, "healthy" to healthy)))

        val result = uc()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        result.renewed shouldBe 1
        val brokenJob = result.jobs.single { it.name == "broken" }
        brokenJob.files.single().status shouldBe RenewFileStatus.Status.CONFIG_ERROR
        result.jobs.single { it.name == "healthy" }.files.single().status shouldBe RenewFileStatus.Status.RENEWED
    }

    test("a job whose folder does not exist fails the run instead of reporting success over documents it never looked at") {
        val missing = File(tmpDir, "offline-share")
        val longAgo = Clock.System.now() - 60.days
        coEvery { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        val saved = slot<RenewalRunRecord>()
        coEvery { runRecordStore.save(capture(saved)) } returns Unit

        val job = RenewalJob(name = "archive", globs = listOf(missing.absolutePath.replace('\\', '/') + "/**/*.pdf"))
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("archive" to job)))().shouldNotBeNull()

        result.errors shouldBe 1
        result.success shouldBe false
        val jobResult = result.jobs.single()
        jobResult.errors shouldBe 1
        val row = jobResult.files.single()
        row.path shouldBe missing.absolutePath
        row.status shouldBe RenewFileStatus.Status.ERROR
        saved.captured.outcome shouldBe RenewalRunOutcome.COMPLETED_WITH_ERRORS
        saved.captured.lastSuccessAt shouldBe longAgo
        saved.captured.failuresSinceSuccess shouldBe 1
        saved.captured.errorDetails.single().path shouldBe missing.absolutePath
        result.stalenessAlert.shouldNotBeNull().daysWithoutSuccess shouldBe 60
    }

    test("a job whose folder does not exist still renews the documents its other globs reach") {
        val present = subDir("present-share")
        val file = File(present, "doc.pdf").also { it.createNewFile() }
        val missing = File(tmpDir, "renamed-share")
        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(missing), globDir(present)), backupRetention = 0)
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        result.renewed shouldBe 1
        result.errors shouldBe 1
        val jobResult = result.jobs.single()
        jobResult.renewed shouldBe 1
        jobResult.errors shouldBe 1
        jobResult.files.map { it.path to it.status } shouldContainExactly listOf(
            missing.absolutePath to RenewFileStatus.Status.ERROR,
            file.absolutePath to RenewFileStatus.Status.RENEWED,
        )
    }

    test("a job whose profile does not exist reports its missing folder too") {
        val present = subDir("profile-and-folder")
        File(present, "doc.pdf").createNewFile()
        val missing = File(tmpDir, "profile-and-folder-gone")

        val job = RenewalJob(name = "j", globs = listOf(globDir(missing), globDir(present)), profile = "qualified")
        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        result.errors shouldBe 2
        val jobResult = result.jobs.single()
        jobResult.errors shouldBe 2
        jobResult.files.map { it.status } shouldContainExactly listOf(
            RenewFileStatus.Status.CONFIG_ERROR,
            RenewFileStatus.Status.ERROR,
        )
        jobResult.files.last().path shouldBe missing.absolutePath
        coVerify(exactly = 0) { archivingRepository.extendDocument(any()) }
    }

    test("a job whose glob is rooted at a drive that is not there fails alone, and the next job still renews").config(
        enabledIf = { freeDrive != null },
    ) {
        val present = subDir("after-unplugged-drive")
        val file = File(present, "doc.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == file.name })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val unplugged = RenewalJob(name = "unplugged", globs = listOf("$freeDrive:/**/*.pdf"), backupRetention = 0)
        val next = RenewalJob(name = "next", globs = listOf(globDir(present)), backupRetention = 0)
        val result = useCaseWith(
            baseConfig.copy(renewalJobs = mapOf("unplugged" to unplugged, "next" to next))
        )().shouldNotBeNull()

        result.renewed shouldBe 1
        result.errors shouldBe 1
        result.jobs.single { it.name == "unplugged" }.files.map { it.path to it.status } shouldContainExactly listOf(
            "$freeDrive:\\" to RenewFileStatus.Status.ERROR,
        )
        result.jobs.single { it.name == "next" }.files.map { it.path to it.status } shouldContainExactly listOf(
            file.absolutePath to RenewFileStatus.Status.RENEWED,
        )
    }

    test("a document that fails with a JVM Error is one error row, not a dead batch") {
        val dir = subDir("error-guard")
        val boom = File(dir, "boom.pdf").also { it.createNewFile() }
        val fine = File(dir, "fine.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(boom.absolutePath, any(), any())
        } throws OutOfMemoryError("simulated heap exhaustion")
        coEvery {
            archivingRepository.needsArchivalRenewal(fine.absolutePath, any(), any())
        } returns RenewalAssessment.notNeeded().right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        result.skipped shouldBe 1
        result.jobs.single().files
            .single { it.path == boom.absolutePath }.status shouldBe RenewFileStatus.Status.ERROR
    }

    test("an unreachable timestamp server is dialled only until the breaker trips") {
        val dir = subDir("tsa-breaker")
        val names = listOf("a", "b", "c", "d", "e")
        names.forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) {
            archivingRepository.extendDocument(any())
        }
        result.errors shouldBe names.size
        result.skipped shouldBe 0
        result.success shouldBe false
        result.jobs.single().files.last().message.shouldNotBeNull() shouldContain "stopped calling it"
    }

    test("documents the breaker skips are errors, never skips, so the run cannot claim success") {
        val dir = subDir("tsa-breaker-status")
        listOf("a", "b", "c", "d").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.jobs.single().files.forEach {
            it.status shouldBe RenewFileStatus.Status.ERROR
            it.reason shouldBe RenewalReason.TIMESTAMP_EXPIRING
        }
    }

    test("a timestamp server that answers again resets the breaker") {
        val dir = subDir("tsa-recovers")
        listOf("a", "b", "c", "d", "e").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery {
            archivingRepository.extendDocument(match { it.inputName != "c.pdf" })
        } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == "c.pdf" })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = "c.pdf",
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = 5) { archivingRepository.extendDocument(any()) }
        result.renewed shouldBe 1
        result.errors shouldBe 4
    }

    /** Have the archive find each of [names], PDFs in [dir], due for the step [reason] calls for. */
    fun dueIn(dir: File, reason: RenewalReason, vararg names: String) = names.forEach { name ->
        val file = File(dir, "$name.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(reason).right()
    }

    /** Have every refresh to B-LT succeed, as one does without calling the timestamp server. */
    fun refreshesSucceed() {
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT })
        } answers {
            ArchivingResult(
                outputBytes = "REFRESHED".toByteArray(),
                outputName = firstArg<ArchivingParameters>().inputName,
                newSignatureLevel = SignatureLevel.PADES_BASELINE_LT.name,
                achievedLevel = SignatureLevel.PADES_BASELINE_LT,
            ).right()
        }
    }

    val unreachable = ArchivingError.TimestampFailed(
        text = LocalizableText.Literal("Timestamp server could not be reached."),
        kind = TimestampFailureKind.UNREACHABLE,
    )

    test("a refresh, which calls no timestamp server, does not reset the breaker") {
        val dir = subDir("tsa-refresh-no-reset")
        dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "a", "b", "d", "e")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "c")
        refreshesSucceed()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns unreachable.left()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        result.renewed shouldBe 1
        val files = result.jobs.single().files.associateBy { File(it.path).name }
        files.getValue("c.pdf").status shouldBe RenewFileStatus.Status.RENEWED
        files.getValue("e.pdf").message.shouldNotBeNull() shouldContain "stopped calling it"
    }

    test("the archive is told what each extension is for, the seal after a refresh included") {
        val dir = subDir("renewal-reasons")
        dueIn(dir, RenewalReason.BELOW_LT, "a")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "b")
        dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "c")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns unreachable.left()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        listOf(
            "a.pdf" to RenewalReason.BELOW_LT,
            "b.pdf" to RenewalReason.LT_REFRESH_NEEDED,
            "b.pdf" to RenewalReason.LT_NOT_SEALED,
            "c.pdf" to RenewalReason.TIMESTAMP_EXPIRING,
        ).forEach { (name, reason) ->
            coVerify(exactly = 1) {
                archivingRepository.extendDocument(match { it.inputName == name && it.renewalReason == reason })
            }
        }
    }

    test("a seal after a refresh that fails against the timestamp server counts towards the breaker") {
        val dir = subDir("tsa-refresh-seal-fails")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "a", "b", "c")
        dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "d")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns unreachable.left()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        result.renewed shouldBe 3
        result.errors shouldBe 1
        val files = result.jobs.single().files.associateBy { File(it.path).name }
        files.getValue("d.pdf").message.shouldNotBeNull() shouldContain "stopped calling it"
        File(dir, "a.pdf").readText() shouldBe "REFRESHED"
    }

    test("a refresh-only job keeps refreshing once its seals have tripped the breaker, and stops sealing") {
        val dir = subDir("tsa-refresh-only-outage")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "a", "b", "c", "d", "e")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns unreachable.left()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = 5) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT })
        }
        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        result.renewed shouldBe 5
        result.errors shouldBe 0
        result.jobs.single().files.forEach {
            it.status shouldBe RenewFileStatus.Status.RENEWED
            it.reason shouldBe RenewalReason.LT_REFRESH_NEEDED
            File(it.path).readText() shouldBe "REFRESHED"
        }
    }

    test("a refresh after the breaker has tripped is still made, while a step that needs the server is not") {
        val dir = subDir("tsa-refresh-after-trip")
        dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "a", "b", "c", "f")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "d", "e")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns unreachable.left()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        result.renewed shouldBe 2
        result.errors shouldBe 4
        val files = result.jobs.single().files.associateBy { File(it.path).name }
        listOf("d.pdf", "e.pdf").forEach { name ->
            files.getValue(name).status shouldBe RenewFileStatus.Status.RENEWED
            files.getValue(name).reason shouldBe RenewalReason.LT_REFRESH_NEEDED
            File(dir, name).readText() shouldBe "REFRESHED"
        }
        files.getValue("f.pdf").message.shouldNotBeNull() shouldContain "stopped calling it"
        File(dir, "f.pdf").readText() shouldBe "ORIGINAL"
    }

    test("a seal after a refresh that obtains a timestamp resets the breaker") {
        val dir = subDir("tsa-refresh-seal-resets")
        dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "a", "b", "d", "e", "f")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "c")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right() andThen
            RenewalAssessment.notNeeded().right()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA && it.inputName != "c.pdf" }
            )
        } returns unreachable.left()
        coEvery {
            archivingRepository.extendDocument(
                match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA && it.inputName == "c.pdf" }
            )
        } returns ArchivingResult(
            outputBytes = "SEALED".toByteArray(),
            outputName = "c.pdf",
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = 6) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        File(dir, "c.pdf").readText() shouldBe "SEALED"
        result.errors shouldBe 5
    }

    listOf<Triple<String, SignatureLevel, OperationResult<RenewalAssessment>>>(
        Triple("reaches only B-LT", SignatureLevel.PADES_BASELINE_LT, RenewalAssessment.notNeeded().right()),
        Triple(
            "cannot be checked",
            SignatureLevel.PADES_BASELINE_LTA,
            ArchivingError.ExtensionFailed(LocalizableText.Literal("unreadable")).left(),
        ),
        Triple(
            "still needs sealing",
            SignatureLevel.PADES_BASELINE_LTA,
            RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right(),
        ),
    ).forEachIndexed { index, (outcome, achieved, sealedVerdict) ->
        test("a seal after a refresh that $outcome still resets the breaker, and the refresh is kept") {
            val dir = subDir("tsa-refresh-seal-unkept-$index")
            dueIn(dir, RenewalReason.TIMESTAMP_EXPIRING, "a", "b", "d", "e", "f")
            dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "c")
            refreshesSucceed()
            coEvery {
                archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right() andThen sealedVerdict
            coEvery {
                archivingRepository.extendDocument(
                    match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA && it.inputName != "c.pdf" }
                )
            } returns unreachable.left()
            coEvery {
                archivingRepository.extendDocument(
                    match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA && it.inputName == "c.pdf" }
                )
            } returns ArchivingResult(
                outputBytes = "SEALED".toByteArray(),
                outputName = "c.pdf",
                newSignatureLevel = achieved.name,
                achievedLevel = achieved,
            ).right()
            val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

            val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

            coVerify(exactly = 6) {
                archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
            }
            File(dir, "c.pdf").readText() shouldBe "REFRESHED"
            result.errors shouldBe 5
        }
    }

    test("a seal after a refresh that leaves the document needing the same seal is dropped for the refresh") {
        val dir = subDir("refresh-seal-falls-short")
        dueIn(dir, RenewalReason.LT_REFRESH_NEEDED, "a")
        refreshesSucceed()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED).right()
        coEvery {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        } returns ArchivingResult(
            outputBytes = "SEALED".toByteArray(),
            outputName = "a.pdf",
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)

        val result = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))().shouldNotBeNull()

        coVerify(exactly = 1) {
            archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LTA })
        }
        File(dir, "a.pdf").readText() shouldBe "REFRESHED"
        result.renewed shouldBe 1
        result.errors shouldBe 0
        val row = result.jobs.single().files.single()
        row.status shouldBe RenewFileStatus.Status.RENEWED
        row.reason shouldBe RenewalReason.LT_REFRESH_NEEDED
        row.warnings.shouldBeEmpty()
    }

    test("a timestamp server answering with something that is not a token also trips the breaker") {
        val dir = subDir("tsa-garbage")
        listOf("a", "b", "c", "d", "e").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server returned a malformed response."),
            kind = TimestampFailureKind.MALFORMED_RESPONSE,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 5
        result.jobs.single().files.last().message.shouldNotBeNull() shouldContain "did not return a valid timestamp"
    }

    test("a timestamp server that is too busy trips the breaker, and the reason says so") {
        val dir = subDir("tsa-busy")
        listOf("a", "b", "c", "d", "e").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY, "https://tsa.example.com"),
            kind = TimestampFailureKind.BUSY,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 5
        val reason = result.jobs.single().files.last().message.shouldNotBeNull()
        reason shouldContain "was too busy to make a timestamp"
        reason shouldContain "the next run will try again"
    }

    test("the breaker's reason distinguishes an unreachable server from a misconfigured one") {
        val dir = subDir("tsa-kind-message")
        listOf("a", "b", "c", "d").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.jobs.single().files.last().message.shouldNotBeNull() shouldContain "could not be reached"
    }

    test("a timestamp server that answers and rejects the request does not trip the breaker") {
        val dir = subDir("tsa-rejects")
        listOf("a", "b", "c", "d", "e").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server rejected the request: badRequest"),
            kind = TimestampFailureKind.REJECTED,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = 5) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 5
    }

    test("a timestamp server that refuses the hash algorithm it is set to trips the breaker, which names the change to make") {
        val dir = subDir("tsa-bad-alg")
        listOf("a", "b", "c", "d", "e").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server rejected the request: badAlg"),
            kind = TimestampFailureKind.UNSUPPORTED_ALGORITHM,
        ).left()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        coVerify(exactly = RenewBatchUseCase.TSA_FAILURE_LIMIT) { archivingRepository.extendDocument(any()) }
        result.errors shouldBe 5
        result.jobs.single().files.last().message shouldBe
            "the timestamp server https://tsa.example.com refused the hash algorithm SHA512 on the last 3 " +
            "attempts, so this run stopped calling it; the original was left unchanged, and the next run " +
            "will be refused the same way until the timestamp server is set to a hash algorithm it accepts"
    }

    test("neither a file's message nor the job's log holds the credentials in the timestamp server's URL") {
        val dir = subDir("tsa-credentials")
        val log = File(dir, "job.log")
        listOf("a", "b", "c", "d").forEach { name ->
            val file = File(dir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()
        val server = TimestampServerConfig(url = "https://user:secret@host/path?key=token#x")
        val config = baseConfig.copy(global = baseGlobal.copy(timestampServer = server))
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), logFile = log.absolutePath)

        val stopped = useCaseWith(config.copy(renewalJobs = mapOf("j" to job)))()
            .shouldNotBeNull().jobs.single().files.last().message.shouldNotBeNull()

        val due = Clock.System.now() + 20.days
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING, due).right()
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "RENEWED".toByteArray(),
            outputName = "a.pdf",
            newSignatureLevel = SignatureLevel.PADES_BASELINE_LTA.name,
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()
        val bornDue = useCaseWith(config.copy(renewalJobs = mapOf("j" to job)))()
            .shouldNotBeNull().jobs.single().files.first().message.shouldNotBeNull()

        stopped shouldContain
            "the timestamp server https://...@host/path?... could not be reached on the last 3 attempts"
        bornDue shouldContain "the timestamp server https://...@host/path?... signs with a certificate that expires"
        val logged = log.readText()
        logged shouldContain "https://...@host/path?... could not be reached"
        logged shouldContain "https://...@host/path?... signs with"
        listOf("secret", "token", "#x").forEach { (stopped + bornDue + logged).contains(it) shouldBe false }
    }

    test("a job that sets another hash algorithm for the same timestamp server is not stopped by the breaker another job tripped") {
        val refusedDir = subDir("tsa-alg-refused")
        val acceptedDir = subDir("tsa-alg-accepted")
        listOf("a", "b", "c", "d").forEach { name ->
            val file = File(refusedDir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        val accepted = File(acceptedDir, "accepted.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(accepted.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName != "accepted.pdf" })
        } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server rejected the request: badAlg"),
            kind = TimestampFailureKind.UNSUPPORTED_ALGORITHM,
        ).left()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == "accepted.pdf" })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = "accepted.pdf",
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val config = baseConfig.copy(
            profiles = mapOf(
                "sha256" to ProfileConfig(
                    name = "sha256",
                    timestampServer = TimestampServerConfig(url = "https://tsa.example.com", hashAlgorithm = HashAlgorithm.SHA256),
                )
            ),
            renewalJobs = mapOf(
                "refused" to RenewalJob(name = "refused", globs = listOf(globDir(refusedDir))),
                "accepted" to RenewalJob(
                    name = "accepted", globs = listOf(globDir(acceptedDir)), profile = "sha256", backupRetention = 0,
                ),
            ),
        )
        val result = useCaseWith(config)()

        result.shouldNotBeNull()
        result.jobs.single { it.name == "refused" }.files.last().message.shouldNotBeNull() shouldContain "stopped calling it"
        result.renewed shouldBe 1
        result.jobs.single { it.name == "accepted" }.files.single().status shouldBe RenewFileStatus.Status.RENEWED
    }

    test("a job pointing at a healthy timestamp server is unaffected by another job's dead one") {
        val deadDir = subDir("tsa-dead")
        val liveDir = subDir("tsa-live")
        listOf("a", "b", "c", "d").forEach { name ->
            val file = File(deadDir, "$name.pdf").also { it.createNewFile() }
            coEvery {
                archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
            } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        }
        val healthy = File(liveDir, "live.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(healthy.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName != "live.pdf" })
        } returns ArchivingError.TimestampFailed(
            text = LocalizableText.Literal("Timestamp server could not be reached."),
            kind = TimestampFailureKind.UNREACHABLE,
        ).left()
        coEvery {
            archivingRepository.extendDocument(match { it.inputName == "live.pdf" })
        } returns ArchivingResult(
            outputBytes = ByteArray(0),
            outputName = "live.pdf",
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val config = baseConfig.copy(
            profiles = mapOf(
                "other" to ProfileConfig(
                    name = "other",
                    timestampServer = TimestampServerConfig(url = "https://other-tsa.example.com"),
                )
            ),
            renewalJobs = mapOf(
                "dead" to RenewalJob(name = "dead", globs = listOf(globDir(deadDir))),
                "live" to RenewalJob(name = "live", globs = listOf(globDir(liveDir)), profile = "other", backupRetention = 0),
            ),
        )
        val uc = useCaseWith(config)
        val result = uc()

        result.shouldNotBeNull()
        result.renewed shouldBe 1
        result.jobs.single { it.name == "live" }.files.single().status shouldBe RenewFileStatus.Status.RENEWED
    }

    test("a JVM Error raised while extending is one error row, not a dead batch") {
        val dir = subDir("error-extend")
        val boom = File(dir, "boom.pdf").also { it.createNewFile() }
        val fine = File(dir, "fine.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(boom.absolutePath, any(), any())
        } returns RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery {
            archivingRepository.needsArchivalRenewal(fine.absolutePath, any(), any())
        } returns RenewalAssessment.notNeeded().right()
        coEvery {
            archivingRepository.extendDocument(any())
        } throws OutOfMemoryError("simulated heap exhaustion")

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        val result = uc()

        result.shouldNotBeNull()
        result.errors shouldBe 1
        result.skipped shouldBe 1
        boom.readBytes().size shouldBe 0
    }

    test("cancelling a run is not turned into a document error") {
        val dir = subDir("cancelled")
        val file = File(dir, "doc.pdf").also { it.createNewFile() }
        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } throws CancellationException("run cancelled")

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))

        shouldThrow<CancellationException> { uc() }
    }

    test("cancelling a run while a renewed document is checked stops the run instead of failing the document") {
        val dir = subDir("cancelled-verify")
        val file = File(dir, "doc.pdf").also { it.writeText("ORIGINAL") }
        val next = File(dir, "next.pdf").also { it.writeText("ORIGINAL") }
        dueForRenewal(file)
        coEvery { archivingRepository.needsArchivalRenewal(next.absolutePath, any(), any()) } returns
            RenewalAssessment.notNeeded().right()
        coEvery {
            archivingRepository.needsArchivalRenewal(match { it.contains(".verify.") }, any(), any())
        } throws CancellationException("run cancelled")
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))

        shouldThrow<CancellationException> { uc() }

        file.readText() shouldBe "ORIGINAL"
        dir.list().orEmpty().sorted() shouldContainExactly listOf("doc.pdf", "next.pdf")
        coVerify(exactly = 0) { archivingRepository.needsArchivalRenewal(next.absolutePath, any(), any()) }
    }

    test("cancelling a run while it reads the staleness settings stops it instead of recording it") {
        val dir = subDir("cancelled-staleness")
        val file = File(dir, "bad.pdf").also { it.writeText("ORIGINAL") }
        coEvery { archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any()) } returns
            RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
        coEvery { archivingRepository.extendDocument(any()) } returns
            ArchivingError.ExtensionFailed(LocalizableText.Literal("tsa down")).left()
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
            failuresSinceSuccess = 30,
            lastSuccessAt = longAgo,
        )
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("j" to job)).right()
        coEvery { configRepository.getCurrentConfig() } throws CancellationException("run cancelled")
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, runRecordStore)

        shouldThrow<CancellationException> { uc() }

        verify(exactly = 0) { runRecordStore.save(match { it.runStartedAt == null }) }
    }

    test("cancelling a run skipped for a held lock while it reads the staleness settings stops it") {
        val longAgo = Instant.fromEpochSeconds(1_000_000)
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = longAgo,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = longAgo,
        )
        coEvery { configRepository.getCurrentConfig() } throws CancellationException("run cancelled")
        val busyLock: RenewalLock = mockk { every { tryAcquire() } returns null }
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, busyLock, runRecordStore)

        shouldThrow<CancellationException> { uc() }

        verify(exactly = 0) { runRecordStore.save(any()) }
    }

    test("a run aborted mid-batch leaves a marker the next run turns into a recorded failure") {
        val dir = subDir("abort-marker")
        val file = File(dir, "doc.pdf").also { it.createNewFile() }
        val store = FileRenewalRunRecordStore(File(tmpDir, "abort-run.json").toPath())
        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)))
        coEvery { configRepository.getCurrentConfig() } returns
            baseConfig.copy(renewalJobs = mapOf("j" to job))
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, store)

        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } throws CancellationException("run cancelled")
        shouldThrow<CancellationException> { uc() }

        store.load().shouldNotBeNull().runStartedAt.shouldNotBeNull()

        coEvery {
            archivingRepository.needsArchivalRenewal(file.absolutePath, any(), any())
        } returns ArchivingError.renewalCheckFailed(details = "still broken").left()
        uc()

        val record = store.load().shouldNotBeNull()
        record.runStartedAt.shouldBeNull()
        record.failuresSinceSuccess shouldBe 2
    }

    test("interrupted runs in a row are counted, and the alert fires once the streak is long enough") {
        val alertSink: RenewalAlertSink = mockk(relaxed = true)
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val died = Clock.System.now() - 1.days
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, runRecordStore, alertSink)
        coEvery { configRepository.getCurrentConfig() } returns baseConfig

        (1..RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD).forEach { streak ->
            every { runRecordStore.load() } returns RenewalRunRecord(
                lastRunAt = died,
                outcome = RenewalRunOutcome.INTERRUPTED,
                lastSuccessAt = died - 10.days,
                runStartedAt = died,
                consecutiveInterruptions = streak - 1,
            )
            saved.clear()
            uc()
            saved.first().consecutiveInterruptions shouldBe streak
        }

        verify(exactly = 1) {
            alertSink.runsKeepBeingInterrupted(RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD)
        }
    }

    test("a run killed before one that cannot take the lock is still recorded as interrupted, and alerts") {
        val alertSink: RenewalAlertSink = mockk(relaxed = true)
        val store = FileRenewalRunRecordStore(File(subDir("killed-then-locked-out"), "run.json").toPath())
        val died = Clock.System.now() - 1.days
        store.save(
            RenewalRunRecord(
                lastRunAt = died - 1.days,
                outcome = RenewalRunOutcome.INTERRUPTED,
                failuresSinceSuccess = RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD - 1,
                runStartedAt = died,
                consecutiveInterruptions = RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD - 1,
            )
        )
        coEvery { configRepository.getCurrentConfig() } returns baseConfig
        val failingLock: RenewalLock = mockk { every { tryAcquire() } throws IOException("disk full") }

        RenewBatchUseCase(checkRenewal, extend, configRepository, failingLock, store, alertSink)()

        verify(exactly = 0) { alertSink.runsKeepBeingInterrupted(any()) }
        val recorded = mutableListOf<RenewalRunRecord>()
        val recordingStore: RenewalRunRecordStore = mockk {
            every { load() } answers { store.load() }
            every { save(capture(recorded)) } answers { store.save(firstArg()) }
        }
        RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, recordingStore, alertSink)()

        val interrupted = recorded.first()
        interrupted.outcome shouldBe RenewalRunOutcome.INTERRUPTED
        interrupted.lastRunAt shouldBe died
        interrupted.consecutiveInterruptions shouldBe RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD
        interrupted.failuresSinceSuccess shouldBe RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD + 1
        interrupted.failureReason.shouldNotBeNull() shouldContain "did not finish"
        verify(exactly = 1) {
            alertSink.runsKeepBeingInterrupted(RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD)
        }
        store.load().shouldNotBeNull().runStartedAt.shouldBeNull()
    }

    test("a single interruption is not announced") {
        val alertSink: RenewalAlertSink = mockk(relaxed = true)
        val died = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = died,
            outcome = RenewalRunOutcome.SUCCESS,
            lastSuccessAt = died,
            runStartedAt = died,
        )
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, runRecordStore, alertSink)
        coEvery { configRepository.getCurrentConfig() } returns baseConfig

        uc()

        verify(exactly = 0) { alertSink.runsKeepBeingInterrupted(any()) }
    }

    test("a run that finishes clears the interruption streak") {
        val died = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = died,
            outcome = RenewalRunOutcome.INTERRUPTED,
            lastSuccessAt = died - 10.days,
            consecutiveInterruptions = 2,
        )
        val saved = mutableListOf<RenewalRunRecord>()
        every { runRecordStore.save(capture(saved)) } returns Unit
        val uc = useCaseWith(baseConfig)

        uc()

        saved.last().consecutiveInterruptions shouldBe 0
    }

    test("the run is not broken by an alert sink that throws") {
        val alertSink: RenewalAlertSink = mockk {
            every { runsKeepBeingInterrupted(any()) } throws IllegalStateException("notifier down")
        }
        val died = Clock.System.now() - 1.days
        every { runRecordStore.load() } returns RenewalRunRecord(
            lastRunAt = died,
            outcome = RenewalRunOutcome.INTERRUPTED,
            lastSuccessAt = died - 10.days,
            runStartedAt = died,
            consecutiveInterruptions = RenewBatchUseCase.INTERRUPTION_ALERT_THRESHOLD - 1,
        )
        val uc = RenewBatchUseCase(checkRenewal, extend, configRepository, grantingLock, runRecordStore, alertSink)
        coEvery { configRepository.getCurrentConfig() } returns baseConfig

        uc().shouldNotBeNull()
    }

    test("the file staged to verify a renewal is invisible to the job's own glob") {
        val dir = subDir("verify-invisible")
        val file = File(dir, "doc.pdf").also { it.writeText("ORIGINAL") }
        val inspected = mutableListOf<String>()
        coEvery { archivingRepository.needsArchivalRenewal(any(), any(), any()) } answers {
            val inspectedPath = firstArg<String>()
            inspected += inspectedPath
            if (inspectedPath == file.absolutePath) {
                RenewalAssessment.needed(RenewalReason.TIMESTAMP_EXPIRING).right()
            } else {
                RenewalAssessment.notNeeded().right()
            }
        }
        coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
            outputBytes = "RENEWED".toByteArray(),
            outputName = file.name,
            newSignatureLevel = "PAdES-BASELINE-LTA",
            achievedLevel = SignatureLevel.PADES_BASELINE_LTA,
        ).right()

        val job = RenewalJob(name = "j", globs = listOf(globDir(dir)), backupRetention = 0)
        val uc = useCaseWith(baseConfig.copy(renewalJobs = mapOf("j" to job)))
        uc()

        val staged = inspected.single { it.contains(".verify.") }
        staged.shouldEndWith(".tmp")
        File(staged).parentFile shouldBe dir.absoluteFile
        uc.resolveGlobs(listOf(globDir(dir))).shouldBeRight().files
            .map { it.absolutePath } shouldNotContain staged
    }
})











