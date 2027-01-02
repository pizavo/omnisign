package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.SavingConfigRepository
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.store
import cz.pizavo.omnisign.ui.model.RenewalJobAssignment
import cz.pizavo.omnisign.ui.model.RenewalOfferError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/**
 * Unit tests for [RenewalJobAssigner].
 */
class RenewalJobAssignerTest : FunSpec({

	val configRepository = savingConfigRepository()

	beforeTest {
		clearMocks(configRepository)
		configRepository.changesBySaving()
	}

	val isWindows = System.getProperty("os.name", "").startsWith("Windows")

	/** A renewal job named `docs-job` that watches [globs]. */
	fun jobWatching(vararg globs: String) = RenewalJob(
		name = "docs-job",
		globs = globs.toList(),
		renewalBufferDays = 30,
		profile = null,
	)

	/** Whether a job watching only [glob] covers the file at [filePath]. */
	fun covers(glob: String, filePath: String): Boolean =
		RenewalJobAssigner.findCoveringJob(filePath, listOf(jobWatching(glob))) != null

	/**
	 * A [ConfigRepository] that starts out holding [initial] and keeps each configuration saved to it, so that
	 * a test reads back what a series of saves left behind. Each read and save suspends first, as the file
	 * the configuration is kept in is read and written off the caller's thread.
	 */
	fun storing(initial: AppConfig): ConfigRepository {
		var stored = initial
		val repository = savingConfigRepository()
		coEvery { repository.getCurrentConfig() } coAnswers {
			yield()
			stored
		}
		coEvery { repository.loadConfig() } coAnswers {
			yield()
			stored.right()
		}
		coEvery { repository.saveConfig(any()) } coAnswers {
			yield()
			stored = firstArg()
			Unit.right()
		}
		return repository
	}

	/**
	 * A [ConfigRepository] whose first [ConfigRepository.loadConfig], which an assignment builds on, answers a
	 * configuration without renewal jobs, whose every later one answers [load], and which accepts every save. Its
	 * [ConfigRepository.getCurrentConfig] answers the defaults, as it does when the file cannot be read.
	 */
	fun loadingAs(load: () -> OperationResult<AppConfig>): SavingConfigRepository {
		val repository = savingConfigRepository()
		var loads = 0
		coEvery { repository.getCurrentConfig() } returns emptyConfig()
		coEvery { repository.loadConfig() } answers { if (++loads == 1) emptyConfig().right() else load() }
		coEvery { repository.saveConfig(any()) } returns Unit.right()
		return repository
	}

	/** A scheduler port that says that the daily renewal job is in [status]. */
	fun schedulerIn(status: SchedulerStatus): SchedulerPort =
		mockk<SchedulerPort>(relaxed = true).also { every { it.status() } returns status }

	test("findCoveringJob covers the file a literal glob names and no other") {
		covers("/tmp/doc.pdf", "/tmp/doc.pdf") shouldBe true
		covers("/tmp/doc.pdf", "/tmp/other.pdf") shouldBe false
	}

	test("findCoveringJob keeps a star within one directory") {
		covers("/tmp/*.pdf", "/tmp/doc.pdf") shouldBe true
		covers("/tmp/*.pdf", "/tmp/sub/doc.pdf") shouldBe false
	}

	test("findCoveringJob covers PDFs directly in the directory of a recursive glob and below it") {
		covers("/tmp/**/*.pdf", "/tmp/doc.pdf") shouldBe true
		covers("/tmp/**/*.pdf", "/tmp/sub/deep/doc.pdf") shouldBe true
	}

	test("findCoveringJob reads backslashes in a glob as separators") {
		covers("\\tmp\\**\\*.pdf", "/tmp/sub/test.pdf") shouldBe true
	}

	test("findCoveringJob reads a question mark as one character") {
		covers("/tmp/doc?.pdf", "/tmp/doc1.pdf") shouldBe true
		covers("/tmp/doc?.pdf", "/tmp/doc12.pdf") shouldBe false
	}

	test("findCoveringJob reads brackets as a character class, as the renewal run does") {
		covers("/tmp/[2024]/doc.pdf", "/tmp/2/doc.pdf") shouldBe true
		covers("/tmp/[2024]/doc.pdf", "/tmp/[2024]/doc.pdf") shouldBe false
	}

	test("findCoveringJob covers only PDFs, as the renewal run renews only PDFs") {
		covers("/tmp/*", "/tmp/SCAN.PDF") shouldBe true
		covers("/tmp/*", "/tmp/notes.txt") shouldBe false
	}

	test("findCoveringJob compares letter case as the platform's file system does") {
		covers("/tmp/Docs/*.pdf", "/tmp/docs/doc.pdf") shouldBe isWindows
		covers("/tmp/Docs/doc.pdf", "/tmp/docs/doc.pdf") shouldBe isWindows
	}

	test("findCoveringJob does not cover a file through a pattern the platform cannot parse") {
		covers("/tmp/[.pdf", "/tmp/[.pdf") shouldBe false
	}

	test("findCoveringJob covers the file a glob written from its path names, whatever brackets the path holds") {
		covers(literalRenewalGlob("/tmp/[2024]/doc {1}.pdf"), "/tmp/[2024]/doc {1}.pdf") shouldBe true
		covers(literalRenewalGlob("/tmp/[2024]/doc {1}.pdf"), "/tmp/2/doc {1}.pdf") shouldBe false
	}

	test("findCoveringJob returns the first job any of whose globs covers the file") {
		val other = jobWatching("/other/**/*.pdf").copy(name = "other-job")
		val second = jobWatching("/elsewhere/*.pdf", "/docs/**/*.pdf").copy(name = "second-job")
		val third = jobWatching("/docs/*.pdf").copy(name = "third-job")

		RenewalJobAssigner.findCoveringJob(
			filePath = "/docs/report.pdf",
			jobs = listOf(other, second, third),
		)?.name shouldBe "second-job"
	}

	test("findCoveringJob finds matching job") {
		val job = RenewalJob(
			name = "docs-job",
			globs = listOf("/docs/**/*.pdf"),
			renewalBufferDays = 30,
			profile = "prod",
		)
		val result = RenewalJobAssigner.findCoveringJob(
			filePath = "/docs/subdir/report.pdf",
			jobs = listOf(job),
		)
		result.shouldNotBeNull()
		result.name shouldBe "docs-job"
	}

	test("findCoveringJob matches regardless of buffer days") {
		val job = RenewalJob(
			name = "docs-job",
			globs = listOf("/docs/**/*.pdf"),
			renewalBufferDays = 60,
			profile = "prod",
		)
		RenewalJobAssigner.findCoveringJob(
			filePath = "/docs/report.pdf",
			jobs = listOf(job),
		).shouldNotBeNull()
	}

	test("findCoveringJob matches regardless of profile") {
		val job = RenewalJob(
			name = "docs-job",
			globs = listOf("/docs/**/*.pdf"),
			renewalBufferDays = 30,
			profile = "dev",
		)
		RenewalJobAssigner.findCoveringJob(
			filePath = "/docs/report.pdf",
			jobs = listOf(job),
		).shouldNotBeNull()
	}

	test("findCoveringJob returns null when no glob matches") {
		val job = RenewalJob(
			name = "docs-job",
			globs = listOf("/other/**/*.pdf"),
			renewalBufferDays = 30,
			profile = null,
		)
		RenewalJobAssigner.findCoveringJob(
			filePath = "/docs/report.pdf",
			jobs = listOf(job),
		).shouldBeNull()
	}

	test("findCoveringJob is case-insensitive for Windows paths").config(enabledIf = { isWindows }) {
		val job = RenewalJob(
			name = "win-job",
			globs = listOf("C:\\Users\\Vojta\\Desktop\\*.pdf"),
		)
		RenewalJobAssigner.findCoveringJob(
			filePath = "c:\\Users\\Vojta\\Desktop\\report.pdf",
			jobs = listOf(job),
		).shouldNotBeNull()
	}

	test("buildOfferState populates existing jobs and detects coverage") {
		runTest {
			val job = RenewalJob(
				name = "archive",
				globs = listOf("/archive/**/*.pdf"),
				profile = "prod",
			)
			val appConfig = AppConfig(
				global = GlobalConfig(),
				profiles = mapOf("prod" to cz.pizavo.omnisign.domain.model.config.ProfileConfig(name = "prod")),
				activeProfile = "prod",
				renewalJobs = mapOf("archive" to job),
			)
			coEvery { configRepository.getCurrentConfig() } returns appConfig

			val assigner = RenewalJobAssigner(configRepository)
			val offer = assigner.buildOfferState("/archive/deep/doc.pdf")

			offer.existingJobs.size shouldBe 1
			offer.availableProfiles shouldBe listOf("prod")
			offer.activeProfile shouldBe "prod"
			offer.coveringJob.shouldNotBeNull().name shouldBe "archive"
		}
	}

	test("buildOfferState returns null coveringJob when no match") {
		runTest {
			val job = RenewalJob(name = "other", globs = listOf("/other/*.pdf"))
			val appConfig = AppConfig(
				global = GlobalConfig(),
				renewalJobs = mapOf("other" to job),
			)
			coEvery { configRepository.getCurrentConfig() } returns appConfig

			val assigner = RenewalJobAssigner(configRepository)
			val offer = assigner.buildOfferState("/docs/report.pdf")

			offer.coveringJob.shouldBeNull()
		}
	}

	test("assignToExistingJob appends glob and saves") {
		runTest {
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			val appConfig = AppConfig(
				global = GlobalConfig(),
				renewalJobs = mapOf("myjob" to job),
			)
			coEvery { configRepository.loadConfig() } returns appConfig.right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

			val assigner = RenewalJobAssigner(configRepository)
			val result = assigner.assignToExistingJob("myjob", "/new/doc.pdf")

			result.shouldBeRight() shouldBe RenewalJobAssignment("myjob")
			saved.captured.renewalJobs["myjob"]!!.globs shouldBe listOf("/old/*.pdf", "/new/doc.pdf")
			coVerify(exactly = 1) { configRepository.saveConfig(any()) }
		}
	}

	test("assignToExistingJob adds a file whose path holds brackets as a glob that names that file alone") {
		runTest {
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			val appConfig = AppConfig(global = GlobalConfig(), renewalJobs = mapOf("myjob" to job))
			coEvery { configRepository.loadConfig() } returns appConfig.right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

			RenewalJobAssigner(configRepository).assignToExistingJob("myjob", "/new/Faktura [2024-01] {x}.pdf")

			saved.captured.renewalJobs.getValue("myjob").globs shouldBe
				listOf("/old/*.pdf", "/new/Faktura [[]2024-01] [{]x}.pdf")
		}
	}

	test("assignToExistingJob refuses a job that does not exist") {
		runTest {
			val appConfig = AppConfig(global = GlobalConfig(), renewalJobs = emptyMap())
			coEvery { configRepository.loadConfig() } returns appConfig.right()

			val assigner = RenewalJobAssigner(configRepository)
			assigner.assignToExistingJob("nonexistent", "/new/doc.pdf").shouldBeLeft() shouldBe
				RenewalOfferError.JobNotFound("nonexistent")
			coVerify(exactly = 0) { configRepository.saveConfig(any()) }
		}
	}

	test("createNewJob saves and returns success") {
		runTest {
			val appConfig = AppConfig(global = GlobalConfig(), renewalJobs = emptyMap())
			coEvery { configRepository.loadConfig() } returns appConfig.right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

			val assigner = RenewalJobAssigner(configRepository)
			val job = RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf"))
			val result = assigner.createNewJob(job)

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			saved.captured.renewalJobs["newjob"]!!.globs shouldBe listOf("/docs/file.pdf")
		}
	}

	test("createNewJob refuses a name a job has already") {
		runTest {
			val existing = RenewalJob(name = "dup", globs = listOf("/x/*.pdf"))
			val appConfig = AppConfig(
				global = GlobalConfig(),
				renewalJobs = mapOf("dup" to existing),
			)
			coEvery { configRepository.loadConfig() } returns appConfig.right()

			val assigner = RenewalJobAssigner(configRepository)
			val result = assigner.createNewJob(RenewalJob(name = "dup", globs = listOf("/y/*.pdf")))

			result.shouldBeLeft() shouldBe RenewalOfferError.JobAlreadyExists("dup")
			coVerify(exactly = 0) { configRepository.saveConfig(any()) }
		}
	}

	test("createNewJob installs the scheduler when none is registered") {
		runTest {
			val appConfig = emptyConfig(SchedulerConfig(runAtHour = 5, runAtMinute = 30, logFilePath = "/var/log/r.log"))
			coEvery { configRepository.loadConfig() } returns appConfig.right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, "/opt/omnisign/bin/OmniSign")
			assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			verify(exactly = 1) {
				scheduler.install("/opt/omnisign/bin/OmniSign", 5, 30, "/var/log/r.log", false)
			}
		}
	}

	test("assignToExistingJob installs the scheduler when none is registered") {
		runTest {
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			coEvery { configRepository.loadConfig() } returns
					emptyConfig().copy(renewalJobs = mapOf("myjob" to job)).right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, "/opt/omnisign/bin/OmniSign")
			assigner.assignToExistingJob("myjob", "/new/doc.pdf")

			verify(exactly = 1) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("an already-registered scheduler is left untouched") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, "/opt/omnisign/bin/OmniSign")
			assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("a scheduler the user switched off stays off, and the assignment says so, whatever program would run") {
		runTest {
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			for (program in listOf("/opt/omnisign/bin/OmniSign", null)) {
				coEvery { configRepository.loadConfig() } returns
						emptyConfig().copy(renewalJobs = mapOf("myjob" to job)).right()
				coEvery { configRepository.saveConfig(any()) } returns Unit.right()
				val scheduler = mockk<SchedulerPort>(relaxed = true)
				every { scheduler.status() } returns SchedulerStatus.SWITCHED_OFF
				val assigner = RenewalJobAssigner(configRepository, scheduler, program)

				assigner.assignToExistingJob("myjob", "/new/doc.pdf").shouldBeRight() shouldBe
					RenewalJobAssignment("myjob", schedulerSwitchedOff = true)
				assigner.createNewJob(RenewalJob("newjob", listOf("/docs/file.pdf"))).shouldBeRight() shouldBe
					RenewalJobAssignment("newjob", schedulerSwitchedOff = true)

				verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
				coVerify(exactly = 2) { configRepository.saveConfig(any()) }
				clearMocks(configRepository)
				configRepository.changesBySaving()
			}
		}
	}

	test("an assignment to a job registers nothing and says nothing where the scheduler cannot be asked") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } throws IllegalStateException("schtasks not found")

			val result = RenewalJobAssigner(configRepository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("the offer for a file a job covers says whether the scheduler is switched off, and asks for no other file") {
		runTest {
			val job = RenewalJob(name = "archive", globs = listOf("/archive/**/*.pdf"))
			coEvery { configRepository.getCurrentConfig() } returns
					emptyConfig().copy(renewalJobs = mapOf("archive" to job))

			for (status in SchedulerStatus.entries) {
				val scheduler = mockk<SchedulerPort>()
				every { scheduler.status() } returns status
				val assigner = RenewalJobAssigner(configRepository, scheduler)

				assigner.buildOfferState("/other/doc.pdf").schedulerSwitchedOff shouldBe false
				verify(exactly = 0) { scheduler.status() }
				assigner.buildOfferState("/archive/deep/doc.pdf").schedulerSwitchedOff shouldBe
					(status == SchedulerStatus.SWITCHED_OFF)
			}
		}
	}

	test("assignment never uninstalls the scheduler") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, null)
			assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			verify(exactly = 0) { scheduler.uninstall() }
		}
	}

	test("the persisted executable path is used when auto-detection is unavailable") {
		runTest {
			coEvery { configRepository.loadConfig() } returns
					emptyConfig(SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign-cli")).right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, autoDetectedExecutablePath = null)
			assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			verify(exactly = 1) { scheduler.install("/usr/bin/omnisign-cli", any(), any(), any(), any()) }
		}
	}

	test("no executable path at all leaves the scheduler alone") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			coEvery { configRepository.saveConfig(any()) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val assigner = RenewalJobAssigner(configRepository, scheduler, autoDetectedExecutablePath = null)
			val result = assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("a scheduler install failure does not fail the assignment") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED
			every { scheduler.install(any(), any(), any(), any(), any()) } throws
				IllegalStateException("schtasks failed")

			val assigner = RenewalJobAssigner(configRepository, scheduler, "/opt/omnisign/bin/OmniSign")
			val result = assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			saved.captured.renewalJobs["newjob"].shouldNotBeNull()
		}
	}

	test("assignment persists the job when no scheduler port is available") {
		runTest {
			coEvery { configRepository.loadConfig() } returns emptyConfig().right()
			val saved = slot<AppConfig>()
			coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

			val assigner = RenewalJobAssigner(configRepository)
			val result = assigner.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			saved.captured.renewalJobs["newjob"].shouldNotBeNull()
		}
	}

	test("assignToExistingJob reports a save that failed and registers no scheduler") {
		runTest {
			val repository = savingConfigRepository()
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			coEvery { repository.loadConfig() } returns emptyConfig().copy(renewalJobs = mapOf("myjob" to job)).right()
			coEvery { repository.saveConfig(any()) } returns ConfigurationError.readOnly("/cfg/config.json").left()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val result = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.assignToExistingJob("myjob", "/new/doc.pdf")

			result.shouldBeLeft() shouldBe
				RenewalOfferError.SaveFailed(LocalizableText.of(MessageKey.CONFIG_READ_ONLY, "/cfg/config.json"))
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("createNewJob reports a save that failed and registers no scheduler") {
		runTest {
			val repository = savingConfigRepository()
			coEvery { repository.loadConfig() } returns emptyConfig().right()
			coEvery { repository.saveConfig(any()) } returns ConfigurationError.saveFailed(details = "disk full").left()
			val scheduler = mockk<SchedulerPort>(relaxed = true)
			every { scheduler.status() } returns SchedulerStatus.NOT_INSTALLED

			val result = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeLeft() shouldBe
				RenewalOfferError.SaveFailed(LocalizableText.of(MessageKey.CONFIG_SAVE_FAILED))
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("createNewJob saves the program it registers the scheduler with beside the new job") {
		runTest {
			val schedulerConfig = SchedulerConfig(runAtHour = 5, runAtMinute = 30, logFilePath = "/var/log/r.log")
			val repository = storing(emptyConfig(schedulerConfig))
			val job = RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf"))

			RenewalJobAssigner(repository, schedulerIn(SchedulerStatus.NOT_INSTALLED), "/opt/omnisign/bin/OmniSign")
				.createNewJob(job)

			repository.getCurrentConfig() shouldBe
				emptyConfig(schedulerConfig.copy(cliExecutablePath = "/opt/omnisign/bin/OmniSign"))
					.copy(renewalJobs = mapOf("newjob" to job))
		}
	}

	test("assignToExistingJob saves the program it registers the scheduler with beside the added file") {
		runTest {
			val job = RenewalJob(name = "myjob", globs = listOf("/old/*.pdf"))
			val repository = storing(emptyConfig().copy(renewalJobs = mapOf("myjob" to job)))

			RenewalJobAssigner(repository, schedulerIn(SchedulerStatus.NOT_INSTALLED), "/opt/omnisign/bin/OmniSign")
				.assignToExistingJob("myjob", "/new/doc.pdf")

			val stored = repository.getCurrentConfig()
			stored.schedulerConfig.cliExecutablePath shouldBe "/opt/omnisign/bin/OmniSign"
			stored.renewalJobs.getValue("myjob").globs shouldBe listOf("/old/*.pdf", "/new/doc.pdf")
		}
	}

	test("the program is saved beside a change saved while the scheduler was being registered") {
		runTest {
			val repository = storing(emptyConfig())
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)
			every { scheduler.install(any(), any(), any(), any(), any()) } answers {
				runBlocking {
					repository.store(repository.getCurrentConfig().copy(activeProfile = "work"))
				}
			}

			RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			val stored = repository.getCurrentConfig()
			stored.activeProfile shouldBe "work"
			stored.renewalJobs.keys shouldBe setOf("newjob")
			stored.schedulerConfig.cliExecutablePath shouldBe "/opt/omnisign/bin/OmniSign"
		}
	}

	test("a program another program saves while the scheduler is being registered stays, and so does its job") {
		runTest {
			val repository = storing(emptyConfig(SchedulerConfig(runAtHour = 5)))
			val byCli = SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign-cli", runAtHour = 3, runAtMinute = 15)
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)
			every { scheduler.install("/opt/omnisign/bin/OmniSign", any(), any(), any(), any()) } answers {
				runBlocking { repository.store(repository.getCurrentConfig().copy(schedulerConfig = byCli)) }
			}

			RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			repository.getCurrentConfig().schedulerConfig shouldBe byCli
			verifyOrder {
				scheduler.install("/opt/omnisign/bin/OmniSign", 5, 0, null, false)
				scheduler.install("/usr/bin/omnisign-cli", 3, 15, null, false)
			}
			verify(exactly = 2) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("an already-registered scheduler keeps the program the configuration names") {
		runTest {
			val repository = storing(emptyConfig(SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign-cli")))

			RenewalJobAssigner(repository, schedulerIn(SchedulerStatus.INSTALLED), "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			repository.getCurrentConfig().schedulerConfig.cliExecutablePath shouldBe "/usr/bin/omnisign-cli"
		}
	}

	test("a scheduler that could not be registered saves no program") {
		runTest {
			val repository = storing(emptyConfig())
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)
			every { scheduler.install(any(), any(), any(), any(), any()) } throws
				IllegalStateException("schtasks failed")

			RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			repository.getCurrentConfig().schedulerConfig.cliExecutablePath.shouldBeNull()
		}
	}

	test("a program that cannot be saved leaves the job assigned and the scheduler registered") {
		runTest {
			val repository = savingConfigRepository()
			coEvery { repository.loadConfig() } returns emptyConfig().right()
			coEvery { repository.saveConfig(any()) } returnsMany listOf(
				Unit.right(),
				ConfigurationError.saveFailed(details = "disk full").left(),
			)
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)

			val result = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			verify(exactly = 1) { scheduler.install("/opt/omnisign/bin/OmniSign", any(), any(), any(), any()) }
			coVerify(exactly = 2) { repository.saveConfig(any()) }
		}
	}

	test("an assignment saves nothing and registers no scheduler when the configuration cannot be read") {
		runTest {
			val repository = savingConfigRepository()
			coEvery { repository.getCurrentConfig() } returns
				emptyConfig().copy(renewalJobs = mapOf("myjob" to RenewalJob("myjob", listOf("/old/*.pdf"))))
			coEvery { repository.loadConfig() } returns ConfigurationError.unreadable("/cfg/config.json").left()
			coEvery { repository.saveConfig(any()) } returns Unit.right()
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)
			val assigner = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
			val unreadable =
				RenewalOfferError.SaveFailed(LocalizableText.of(MessageKey.CONFIG_UNREADABLE, "/cfg/config.json"))

			assigner.assignToExistingJob("myjob", "/new/doc.pdf").shouldBeLeft() shouldBe unreadable
			assigner.createNewJob(RenewalJob("newjob", listOf("/docs/file.pdf"))).shouldBeLeft() shouldBe unreadable

			coVerify(exactly = 0) { repository.saveConfig(any()) }
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }
		}
	}

	test("no job is created while the configuration's folder is away, and once it is back none is lost") {
		runTest {
			val folder = tempdir().toPath().resolve("folder-away")
			folder.writeText("a file where the folder of the configuration should be")
			val configFile = folder.resolve("config.json")
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)
			val assigner = RenewalJobAssigner(FileConfigRepository(configFile), scheduler, "/opt/omnisign/bin/OmniSign")
			val job = RenewalJob("newjob", listOf("/docs/file.pdf"))

			assigner.buildOfferState("/docs/file.pdf").existingJobs shouldBe emptyList()
			assigner.createNewJob(job).shouldBeLeft() shouldBe RenewalOfferError.SaveFailed(
				LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, configFile.toAbsolutePath().toString()),
			)
			verify(exactly = 0) { scheduler.install(any(), any(), any(), any(), any()) }

			folder.deleteExisting()
			val stored = AppConfig(
				global = GlobalConfig(pkcs11ProbeTimeoutSeconds = 77),
				renewalJobs = mapOf("old" to RenewalJob("old", listOf("/old/*.pdf"))),
			)
			FileConfigRepository(configFile).store(stored).shouldBeRight()
			assigner.createNewJob(job).shouldBeRight() shouldBe RenewalJobAssignment("newjob")

			val saved = FileConfigRepository(configFile).loadConfig().shouldBeRight()
			saved.global shouldBe stored.global
			saved.renewalJobs shouldBe stored.renewalJobs + ("newjob" to job)
		}
	}

	test("a configuration that cannot be read again saves no program over the fallback") {
		runTest {
			val repository = loadingAs { ConfigurationError.unreadable("/cfg/config.json").left() }
			val saved = mutableListOf<AppConfig>()
			coEvery { repository.saveConfig(capture(saved)) } returns Unit.right()
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)

			val result = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			verify(exactly = 1) { scheduler.install("/opt/omnisign/bin/OmniSign", any(), any(), any(), any()) }
			saved.single().renewalJobs.keys shouldBe setOf("newjob")
			saved.single().schedulerConfig.cliExecutablePath.shouldBeNull()
		}
	}

	test("a configuration that throws when read again for the program leaves the job assigned and registered") {
		runTest {
			val repository = loadingAs { throw IllegalStateException("the configuration file went away") }
			val scheduler = schedulerIn(SchedulerStatus.NOT_INSTALLED)

			val result = RenewalJobAssigner(repository, scheduler, "/opt/omnisign/bin/OmniSign")
				.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))

			result.shouldBeRight() shouldBe RenewalJobAssignment("newjob")
			verify(exactly = 1) { scheduler.install("/opt/omnisign/bin/OmniSign", any(), any(), any(), any()) }
			coVerify(exactly = 1) { repository.saveConfig(any()) }
		}
	}

	test("a cancellation while the program is saved goes on to the caller") {
		runTest {
			val repository = loadingAs { throw CancellationException("the offer was closed") }

			shouldThrow<CancellationException> {
				RenewalJobAssigner(repository, schedulerIn(SchedulerStatus.NOT_INSTALLED), "/opt/omnisign/bin/OmniSign")
					.createNewJob(RenewalJob(name = "newjob", globs = listOf("/docs/file.pdf")))
			}
		}
	}
})

/**
 * An [AppConfig] with no renewal jobs and the given scheduler settings, for the assignment tests.
 */
private fun emptyConfig(schedulerConfig: SchedulerConfig = SchedulerConfig()): AppConfig =
	AppConfig(global = GlobalConfig(), renewalJobs = emptyMap(), schedulerConfig = schedulerConfig)





