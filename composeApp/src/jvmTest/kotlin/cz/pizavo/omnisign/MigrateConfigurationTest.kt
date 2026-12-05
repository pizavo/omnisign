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
 * Verifies that [migrateConfiguration] moves inline trusted certificates into the trust store and timestamp server
 * passwords stored under a username alone to the key of their server as the desktop app starts; that before a
 * headless renewal run it only stops configurations on different servers from sharing a password, which needs no
 * keyring; and that it logs how much each migration moved and each one that fails, running the next all the same.
 *
 * The migrations are mocks, taken from a Koin container of the spec's own, so that nothing touches the real
 * configuration or keyring.
 */
class MigrateConfigurationTest : FunSpec({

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

	/** Run [block] and return the messages [migrateConfiguration] logged meanwhile, each with its level. */
	suspend fun loggedDuring(block: suspend () -> Unit): List<Pair<Level, String>> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.MigrateConfiguration") as Logger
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

	test("moves the timestamp server passwords and the trusted certificates as the app starts") {
		val logged = loggedDuring { migrateConfiguration(koin, headless = false) }

		coVerify(exactly = 1) { trustedCertificates() }
		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 0) { tsaPasswords.unshare() }
		logged.shouldBeEmpty()
	}

	test("only stops a password being shared across servers before a headless renewal run") {
		migrateConfiguration(koin, headless = true)

		coVerify(exactly = 1) { trustedCertificates() }
		coVerify(exactly = 1) { tsaPasswords.unshare() }
		coVerify(exactly = 0) { tsaPasswords() }
	}

	test("logs how many trusted certificates and timestamp server passwords moved") {
		coEvery { trustedCertificates() } returns 1.right()
		coEvery { tsaPasswords() } returns 1.right()

		val logged = loggedDuring { migrateConfiguration(koin, headless = false) }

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
			migrateConfiguration(koin, headless = false)
			migrateConfiguration(koin, headless = true)
		}

		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 1) { tsaPasswords.unshare() }
		logged.map { (level, message) -> level to message.substringBefore(":") } shouldContainExactly listOf(
			Level.WARN to "Trusted-certificate migration failed",
			Level.WARN to "Moving timestamp server passwords to new keys failed",
			Level.WARN to "Trusted-certificate migration failed",
			Level.WARN to "Clearing timestamp server passwords shared across servers failed",
		)
	}
})
