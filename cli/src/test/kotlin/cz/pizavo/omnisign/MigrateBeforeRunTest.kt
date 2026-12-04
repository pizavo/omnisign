package cz.pizavo.omnisign

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.MigrateTrustedCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.MigrateTsaCredentialKeysUseCase
import io.kotest.core.spec.style.FunSpec
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * Verifies that [migrateBeforeRun], which `main` calls before every subcommand, moves inline trusted certificates into
 * the trust store before each; timestamp server passwords stored under a username alone to the key of their server
 * before the subcommands [movesTsaPasswordsFirst] accepts; and, before a `config` subcommand, only stops
 * configurations on different servers from sharing a password, which needs no keyring.
 *
 * A migration that fails is only logged. The migrations are mocks, taken from a Koin container of the spec's own, so
 * that nothing touches the real configuration or keyring.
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

	beforeTest {
		clearMocks(trustedCertificates, tsaPasswords)
		coEvery { trustedCertificates() } returns 0.right()
		coEvery { tsaPasswords() } returns 0.right()
		coEvery { tsaPasswords.unshare() } returns Unit.right()
	}

	test("moves the timestamp server passwords and the trusted certificates before sign") {
		migrateBeforeRun(arrayOf("sign", "-f", "in.pdf", "-o", "out.pdf"), koin)

		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 0) { tsaPasswords.unshare() }
		coVerify(exactly = 1) { trustedCertificates() }
	}

	test("only stops a password being shared across servers before a config subcommand") {
		migrateBeforeRun(arrayOf("config", "profile", "edit", "work", "--timestamp-url", "https://tsa.example"), koin)
		migrateBeforeRun(arrayOf("--log-file", "run.log", "config", "profile", "show", "work"), koin)

		coVerify(exactly = 2) { tsaPasswords.unshare() }
		coVerify(exactly = 0) { tsaPasswords() }
		coVerify(exactly = 2) { trustedCertificates() }
	}

	test("runs every migration due, and returns, when each of them fails") {
		coEvery { trustedCertificates() } returns ConfigurationError.saveFailed(details = "disk full").left()
		coEvery { tsaPasswords() } returns ConfigurationError.saveFailed(details = "disk full").left()
		coEvery { tsaPasswords.unshare() } returns ConfigurationError.saveFailed(details = "disk full").left()

		migrateBeforeRun(arrayOf("renew", "--all"), koin)
		migrateBeforeRun(arrayOf("config", "show"), koin)

		coVerify(exactly = 2) { trustedCertificates() }
		coVerify(exactly = 1) { tsaPasswords() }
		coVerify(exactly = 1) { tsaPasswords.unshare() }
	}

	test("moves only the trusted certificates before validate") {
		migrateBeforeRun(arrayOf("validate", "-f", "in.pdf"), koin)

		coVerify(exactly = 0) { tsaPasswords() }
		coVerify(exactly = 0) { tsaPasswords.unshare() }
		coVerify(exactly = 1) { trustedCertificates() }
	}
})
