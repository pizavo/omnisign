package cz.pizavo.omnisign

import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.MigrateTrustedCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.MigrateTsaCredentialKeysUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.slf4j.LoggerFactory

/**
 * Verifies that [migrateBeforeRun], which `main` calls before every subcommand, moves inline trusted certificates into
 * the trust store before each; timestamp server passwords stored under a username alone to the key of their server
 * before the subcommands [movesTsaPasswordsFirst] accepts; and, before a `config` subcommand, only stops
 * configurations on different servers from sharing a password, which needs no keyring.
 *
 * It also verifies what the migrations log: how much each moved, and each one that fails, after which the next runs
 * all the same. The migrations are mocks, taken from a Koin container of the spec's own, so that nothing touches the
 * real configuration or keyring.
 */
class MigrateBeforeRunTest : FunSpec({

	val trustedCertificates: MigrateTrustedCertificatesUseCase = mockk()
	val tsaPasswords: MigrateTsaCredentialKeysUseCase = mockk()
	val koin = koinApplication {
		modules(
			module {
				single { trustedCertificates }
				single { tsaPasswords }
			},
		)
	}.koin

	/** Run [block] and return the messages the CLI's entry point logged meanwhile, each with its level. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<Pair<Level, String>> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.Cli") as Logger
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

	beforeTest {
		clearMocks(trustedCertificates, tsaPasswords)
		coEvery { trustedCertificates() } returns 0.right()
		coEvery { tsaPasswords() } returns 0.right()
		coEvery { tsaPasswords.unshare() } returns Unit.right()
	}

	test("moves the timestamp server passwords and the trusted certificates before sign") {
		val logged = loggedDuring { migrateBeforeRun(arrayOf("sign", "-f", "in.pdf", "-o", "out.pdf"), koin) }

		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 0) { tsaPasswords.unshare() }
		coVerify(exactly = 1) { trustedCertificates() }
		logged.shouldBeEmpty()
	}

	test("only stops a password being shared across servers before a config subcommand") {
		migrateBeforeRun(arrayOf("config", "profile", "edit", "work", "--timestamp-url", "https://tsa.example"), koin)
		migrateBeforeRun(arrayOf("--log-file", "run.log", "config", "profile", "show", "work"), koin)

		coVerify(exactly = 2) { tsaPasswords.unshare() }
		coVerify(exactly = 0) { tsaPasswords() }
		coVerify(exactly = 2) { trustedCertificates() }
	}

	test("logs how many trusted certificates and timestamp server passwords moved") {
		coEvery { trustedCertificates() } returns 1.right()
		coEvery { tsaPasswords() } returns 1.right()

		val logged = loggedDuring { migrateBeforeRun(arrayOf("timestamp", "-f", "in.pdf", "-o", "out.pdf"), koin) }

		logged shouldContainExactly listOf(
			Level.INFO to "Migrated 1 inline trusted certificate(s) into the trust store",
			Level.INFO to "Gave 1 timestamp server password(s) a key naming the server",
		)
	}

	test("logs each migration that fails, and runs the next all the same") {
		val failure = ConfigurationError.saveFailed(details = "disk full").left()
		coEvery { trustedCertificates() } returns failure
		coEvery { tsaPasswords() } returns failure
		coEvery { tsaPasswords.unshare() } returns failure

		val logged = loggedDuring {
			migrateBeforeRun(arrayOf("renew", "--all"), koin)
			migrateBeforeRun(arrayOf("config", "show"), koin)
		}

		coVerify(exactly = 2) { trustedCertificates() }
		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 1) { tsaPasswords.unshare() }
		logged.map { (level, message) -> level to message.substringBefore(":") } shouldContainExactly listOf(
			Level.WARN to "Trusted-certificate migration failed",
			Level.WARN to "Moving timestamp server passwords to new keys failed",
			Level.WARN to "Trusted-certificate migration failed",
			Level.WARN to "Clearing timestamp server passwords shared across servers failed",
		)
	}

	test("moves only the trusted certificates before validate") {
		migrateBeforeRun(arrayOf("validate", "-f", "in.pdf"), koin)

		coVerify(exactly = 0) { tsaPasswords() }
		coVerify(exactly = 0) { tsaPasswords.unshare() }
		coVerify(exactly = 1) { trustedCertificates() }
	}
})
