package cz.pizavo.omnisign

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.createParentDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies that [RenewalSchedulerRepair] registers the daily renewal job again for the program the app runs from,
 * with the run time and log file the configuration saved, and saves that program, when the program the
 * configuration saved for the job no longer exists; that it keeps what was saved to the configuration meanwhile;
 * that it leaves the job and the configuration alone while the saved program exists, when no program is saved,
 * when there are no renewal jobs, when the job is not registered, when the program the app runs from is not known
 * and when the configuration cannot be read; that it saves nothing when the configuration cannot be read again
 * once the job is registered; and that it logs what it did and what failed.
 *
 * The configuration is a file in a temporary folder, the programs are temporary files, and the OS scheduler is a
 * mock, so that no real job is registered.
 */
class RenewalSchedulerRepairTest : FunSpec({

	val root = tempdir().toPath()
	val schedulerPort: SchedulerPort = mockk()
	lateinit var folder: Path
	lateinit var configFile: Path
	lateinit var configRepository: FileConfigRepository
	lateinit var runningProgram: String
	lateinit var goneProgram: String
	lateinit var logFile: String

	/** Create an empty file at [relative] in this test's folder, with its folders, and return its path. */
	fun programAt(relative: String): String =
		folder.resolve(relative).createParentDirectories().createFile().toString()

	/**
	 * A configuration with one renewal job, or none when [withJob] is `false`, whose daily job starts [program] at
	 * 05:30 and appends to [log].
	 */
	fun configNaming(program: String?, log: String? = logFile, withJob: Boolean = true): AppConfig = AppConfig(
		renewalJobs = if (withJob) {
			mapOf("contracts" to RenewalJob(name = "contracts", globs = listOf("C:/Contracts/**/*.pdf")))
		} else {
			emptyMap()
		},
		schedulerConfig = SchedulerConfig(
			cliExecutablePath = program,
			runAtHour = 5,
			runAtMinute = 30,
			logFilePath = log,
		),
	)

	/** Run [RenewalSchedulerRepair.repair] over [repository] for [program]. */
	suspend fun repair(program: String? = runningProgram, repository: ConfigRepository = configRepository) {
		RenewalSchedulerRepair(repository, schedulerPort, program).repair()
	}

	/** Run [block] and return the messages [RenewalSchedulerRepair] logged meanwhile, each with its level. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<Pair<Level, String>> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.RenewalSchedulerRepair") as Logger
		val previousLevel = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.DEBUG
		try {
			block()
		} finally {
			logger.level = previousLevel
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.map { it.level to it.formattedMessage }
	}

	/** The message logged when the job was registered again for [runningProgram] in place of [goneProgram]. */
	fun registeredAgain(): String =
		"Set the daily renewal job up again for $runningProgram, as $goneProgram, the program it started, is gone"

	/** The message logged when the job could not be registered again for [runningProgram]. */
	fun notRegisteredAgain(): String =
		"Could not set the daily renewal job up again for $runningProgram, though $goneProgram is gone"

	beforeTest {
		folder = createTempDirectory(root, "repair")
		configFile = folder.resolve("config.json")
		configRepository = FileConfigRepository(configFile)
		runningProgram = programAt("Programs/OmniSign/OmniSign.exe")
		goneProgram = folder.resolve("OmniSign/OmniSign.exe").toString()
		logFile = folder.resolve("renewal.log").toString()
		clearMocks(schedulerPort)
		every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
		justRun { schedulerPort.install(any(), any(), any(), any(), any()) }
	}

	test("registers the job again for the running program with the saved run time and log file, and saves it") {
		val saved = configNaming(goneProgram)
		configRepository.store(saved).shouldBeRight()

		val logged = loggedDuring { repair() }

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, logFile, false) }
		configRepository.loadConfig().shouldBeRight() shouldBe
			saved.copy(schedulerConfig = saved.schedulerConfig.copy(cliExecutablePath = runningProgram))
		logged shouldContainExactly listOf(Level.INFO to registeredAgain())
	}

	test("registers the job again without a log file when the saved one is blank") {
		configRepository.store(configNaming(goneProgram, log = "  ")).shouldBeRight()

		repair()

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, null, false) }
	}

	test("registers a job the user switched off for the running program too, and does not switch it on") {
		val saved = configNaming(goneProgram)
		configRepository.store(saved).shouldBeRight()
		every { schedulerPort.status() } returns SchedulerStatus.SWITCHED_OFF

		repair()

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, logFile, false) }
		configRepository.loadConfig().shouldBeRight() shouldBe
			saved.copy(schedulerConfig = saved.schedulerConfig.copy(cliExecutablePath = runningProgram))
	}

	test("takes a saved program that is no path the file system can take for one that is gone") {
		configRepository.store(configNaming("C:/Omni${Char(0)}Sign/OmniSign.exe")).shouldBeRight()

		repair()

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, logFile, false) }
		configRepository.loadConfig().shouldBeRight().schedulerConfig.cliExecutablePath shouldBe runningProgram
	}

	test("keeps what was saved to the configuration while the job was registered again") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
			runBlocking {
				val settings = FileConfigRepository(configFile)
				val current = settings.loadConfig().shouldBeRight()
				val work = ProfileConfig(name = "work")
				settings.store(current.copy(profiles = mapOf("work" to work))).shouldBeRight()
			}
		}

		repair()

		val onDisk = configRepository.loadConfig().shouldBeRight()
		onDisk.profiles.keys shouldBe setOf("work")
		onDisk.schedulerConfig.cliExecutablePath shouldBe runningProgram
	}

	test("keeps the program the CLI registers the job for meanwhile, and registers it as the CLI saved it") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		val cli = programAt("cli/omnisign.exe")
		val byCli = configNaming(cli, log = null).let {
			it.copy(schedulerConfig = it.schedulerConfig.copy(runAtHour = 3, stalenessThresholdDays = 7))
		}
		every { schedulerPort.install(runningProgram, any(), any(), any(), any()) } answers {
			runBlocking { FileConfigRepository(configFile).store(byCli).shouldBeRight() }
		}

		repair()

		configRepository.loadConfig().shouldBeRight() shouldBe byCli
		verifyOrder {
			schedulerPort.install(runningProgram, 5, 30, logFile, false)
			schedulerPort.install(cli, 3, 30, null, false)
		}
		verify(exactly = 2) { schedulerPort.install(any(), any(), any(), any(), any()) }
	}

	test("leaves the job and the configuration alone while the saved program exists") {
		configRepository.store(configNaming(programAt("omnisign-cli/omnisign.exe"))).shouldBeRight()
		val before = configFile.readText()

		repair()

		verify(exactly = 0) { schedulerPort.status() }
		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe before
	}

	test("leaves the job and the configuration alone when the configuration names no program") {
		for (program in listOf(null, "", "  ")) {
			configRepository.store(configNaming(program)).shouldBeRight()
			val before = configFile.readText()

			repair()

			configFile.readText() shouldBe before
		}
		verify(exactly = 0) { schedulerPort.status() }
		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
	}

	test("leaves the job and the configuration alone when there are no renewal jobs") {
		configRepository.store(configNaming(goneProgram, withJob = false)).shouldBeRight()
		val before = configFile.readText()

		repair()

		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe before
	}

	test("leaves the configuration alone and registers nothing when the job is not registered") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		val before = configFile.readText()
		every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

		val logged = loggedDuring { repair() }

		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe before
		logged.shouldBeEmpty()
	}

	test("leaves the job and the configuration alone when the program the app runs from is not known") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		val before = configFile.readText()

		repair(program = null)
		repair(program = "  ")

		verify(exactly = 0) { schedulerPort.status() }
		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe before
	}

	test("leaves the job and the configuration alone when the configuration cannot be read") {
		configFile.writeText("{ \"schedulerConfig\": ")

		repair()

		verify(exactly = 0) { schedulerPort.status() }
		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe "{ \"schedulerConfig\": "
	}

	test("logs a job it could not register again, and leaves the configuration as it was") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		val before = configFile.readText()
		every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
			IllegalStateException("schtasks refused")

		val logged = loggedDuring { repair() }

		configFile.readText() shouldBe before
		logged shouldContainExactly listOf(Level.WARN to notRegisteredAgain())
	}

	test("logs a failure to ask whether the job is registered, and registers nothing") {
		configRepository.store(configNaming(goneProgram)).shouldBeRight()
		val before = configFile.readText()
		every { schedulerPort.status() } throws IllegalStateException("no systemd user instance")

		val logged = loggedDuring { repair() }

		verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
		configFile.readText() shouldBe before
		logged shouldContainExactly listOf(Level.WARN to notRegisteredAgain())
	}

	test("logs a configuration it could not save once the job is registered again") {
		val failure = ConfigurationError.saveFailed(details = "disk full")
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returns configNaming(goneProgram).right()
		coEvery { repository.saveConfig(any()) } returns failure.left()

		val logged = loggedDuring { repair(repository = repository) }

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, logFile, false) }
		logged shouldContainExactly listOf(
			Level.INFO to registeredAgain(),
			Level.WARN to "Could not save $runningProgram as the program of the daily renewal job: ${failure.message}",
		)
	}

	test("saves nothing, and logs it, when the configuration cannot be read again once the job is registered") {
		val failure = ConfigurationError.unreadable(configFile.toString())
		val repository = savingConfigRepository()
		coEvery { repository.loadConfig() } returnsMany listOf(configNaming(goneProgram).right(), failure.left())
		coEvery { repository.getCurrentConfig() } returns AppConfig()
		coEvery { repository.saveConfig(any()) } returns Unit.right()

		val logged = loggedDuring { repair(repository = repository) }

		verify(exactly = 1) { schedulerPort.install(runningProgram, 5, 30, logFile, false) }
		coVerify(exactly = 0) { repository.saveConfig(any()) }
		logged shouldContainExactly listOf(
			Level.INFO to registeredAgain(),
			Level.WARN to "Could not save $runningProgram as the program of the daily renewal job: ${failure.message}",
		)
	}
})
