package cz.pizavo.omnisign

import cz.pizavo.omnisign.domain.usecase.MigrateTrustedCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.MigrateTsaCredentialKeysUseCase
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.Koin

/** Logger of the migrations the desktop app runs before it uses the configuration. */
private val logger = KotlinLogging.logger {}

/**
 * Run the migrations the desktop app owes the configuration before it uses it: inline trusted
 * certificates move into the trust store, and timestamp server passwords stored under a username
 * alone move to the key of their server ([MigrateTsaCredentialKeysUseCase]).
 *
 * A [headless] renewal run, which the OS scheduler starts and which no one may be there to unlock a
 * keyring for, moves no password: it only stops configurations on different servers from sharing
 * one ([MigrateTsaCredentialKeysUseCase.unshare]), which needs no credential store, so that the run
 * sends no shared password to a server it may not have been stored for. The others move when the
 * app next starts. A migration that fails is logged, and the app or the run goes on all the same.
 *
 * @param koin The container that holds the migrations.
 * @param headless Whether a headless renewal run, rather than the app's start, is about to use the
 *   configuration.
 */
internal suspend fun migrateConfiguration(koin: Koin, headless: Boolean) {
	koin.get<MigrateTrustedCertificatesUseCase>()().fold(
		ifLeft = { logger.warn { "Trusted-certificate migration failed: ${it.message}" } },
		ifRight = { if (it > 0) logger.info { "Migrated $it inline trusted certificate(s) into the trust store" } },
	)
	if (headless) {
		koin.get<MigrateTsaCredentialKeysUseCase>().unshare().onLeft {
			logger.warn { "Clearing timestamp server passwords shared across servers failed: ${it.message}" }
		}
	} else {
		koin.get<MigrateTsaCredentialKeysUseCase>()().fold(
			ifLeft = { logger.warn { "Moving timestamp server passwords to new keys failed: ${it.message}" } },
			ifRight = { moved ->
				if (moved > 0) logger.info { "Gave $moved timestamp server password(s) a key naming the server" }
			},
		)
	}
}
