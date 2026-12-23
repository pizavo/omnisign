package cz.pizavo.omnisign.commands.schedule.job

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.ManageRenewalJobsUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import org.koin.dsl.module

/**
 * Behavioral tests for what `schedule job list` prints, and for how it and `schedule job remove` report a failure.
 *
 * The list shows every setting of a job, so that one that keeps no backups or does not promote documents below
 * B-LT can be told from the others. A command that fails says why on stderr and exits with status 1, so a script
 * that sets up renewal never takes a job it failed to remove for one that is gone.
 */
class ScheduleJobTest : FunSpec({

	val manageJobs: ManageRenewalJobsUseCase = mockk()

	extension(
		KoinExtension(
			module { single { manageJobs } },
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { clearMocks(manageJobs) }

	test("list prints every setting of each job, the backups it keeps and what it does below B-LT among them") {
		coEvery { manageJobs.list() } returns mapOf(
			"nightly" to RenewalJob(name = "nightly", globs = listOf("/archive/*.pdf", "/contracts/**/*.pdf")),
			"upkeep" to RenewalJob(
				name = "upkeep",
				globs = listOf("/old/*.pdf"),
				renewalBufferDays = 30,
				profile = "archive",
				logFile = "/var/log/upkeep.log",
				notify = false,
				backupRetention = 0,
				promoteBelowLt = false,
			),
		).right()

		val result = Omnisign().test(listOf("schedule", "job", "list"))

		result.statusCode shouldBe 0
		result.stdout.lines() shouldContainInOrder listOf(
			"  nightly",
			"    glob        : /archive/*.pdf",
			"    glob        : /contracts/**/*.pdf",
			"    buffer days : 90",
			"    backups     : 3",
			"    below B-LT  : promoted to B-LTA",
			"    notify      : true",
			"  upkeep",
			"    glob        : /old/*.pdf",
			"    buffer days : 30",
			"    backups     : 0",
			"    below B-LT  : skipped (--no-promote)",
			"    notify      : false",
			"    profile     : archive",
			"    log file    : /var/log/upkeep.log",
		)
	}

	test("list reports a failure and exits non-zero") {
		coEvery { manageJobs.list() } returns
			ConfigurationError.loadFailed(details = "config file is not valid JSON").left()

		val result = Omnisign().test(listOf("schedule", "job", "list"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to load jobs: Failed to load configuration"
		result.stderr shouldContain "Details: config file is not valid JSON"
	}

	test("remove names a job that does not exist and exits non-zero") {
		coEvery { manageJobs.remove("nightly") } returns ConfigurationError.renewalJobNotFound("nightly").left()

		val result = Omnisign().test(listOf("schedule", "job", "remove", "nightly"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "Renewal job 'nightly' does not exist"
	}
})
