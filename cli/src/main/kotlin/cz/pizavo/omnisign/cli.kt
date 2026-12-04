package cz.pizavo.omnisign

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.mordant.terminal.Terminal
import cz.pizavo.omnisign.cli.CliPasswordCallback
import cz.pizavo.omnisign.commands.diagnose.Pkcs11ReportRedactor
import cz.pizavo.omnisign.data.service.Pkcs11WarmupService
import cz.pizavo.omnisign.di.appModule
import cz.pizavo.omnisign.di.jvmRepositoryModule
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.MigrateTrustedCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.MigrateTsaCredentialKeysUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.mp.KoinPlatform.getKoin
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Logger of the CLI entry point.
 *
 * Creating it is the process's first use of [KotlinLogging], so the library's
 * "kotlin-logging: initializing..." banner is switched off just before: the banner goes to
 * standard output, where it would precede the output of every command, `--json` included.
 */
private val logger = run {
	KotlinLoggingConfiguration.logStartupMessage = false
	KotlinLogging.logger {}
}

/**
 * Subcommand names whose execution requires PKCS#11 token discovery and therefore
 * benefit from background warmup.
 *
 * Only `sign` (which selects a signing certificate) and `certificates` (which lists
 * available tokens) actually invoke [cz.pizavo.omnisign.data.service.Pkcs11Discoverer];
 * all other subcommands skip warmup so the user is not delayed by the ~30 s probe cycle.
 */
private val WARMUP_SUBCOMMANDS = setOf("sign", "certificates")

/**
 * Subcommand names before which timestamp server passwords stored under a username alone move to
 * the key of their server ([MigrateTsaCredentialKeysUseCase]): `sign`, `timestamp` and `renew`,
 * which send a password, and `config`, whose subcommands change the configurations that name one.
 *
 * No other subcommand moves them, as moving one may wait for the keyring to be unlocked. A `config`
 * subcommand has to: run before the move, it could give one of two configurations on different
 * servers that still share a password a key of its own, and the move would then keep the shared
 * password, which may be the first one's, for the other's server.
 */
private val TSA_PASSWORD_SUBCOMMANDS = setOf("sign", "timestamp", "renew", "config")

/**
 * Whether timestamp server passwords stored under a username alone move to the key of their server
 * before the subcommand [args] invoke ([invokedSubcommand]) runs, as they do before those in
 * [TSA_PASSWORD_SUBCOMMANDS].
 */
internal fun movesTsaPasswordsFirst(args: Array<String>): Boolean =
	invokedSubcommand(args) in TSA_PASSWORD_SUBCOMMANDS

/**
 * The subcommand [args] invoke: the first argument that is neither an option nor the value of the
 * root command's `--log-file`, or `null` when there is none.
 */
internal fun invokedSubcommand(args: Array<String>): String? =
	args.withIndex().firstOrNull { (index, arg) ->
		!arg.startsWith("-") && args.getOrNull(index - 1) != "--log-file"
	}?.value

/**
 * Main entry point for the CLI application.
 *
 * Starts Koin DI, runs the root [Omnisign] command, and converts
 * [ProgramResult] into the corresponding process exit code.
 *
 * The default locale is pinned to [Locale.ENGLISH] up front so the CLI is a stable,
 * locale-independent tool: its own output and any locale-driven text it surfaces (the DSS
 * validation report, renewal notifications) stay English regardless of the host's system locale.
 * The desktop app honors the user's chosen UI language separately.
 *
 * Before the command runs, inline trusted certificates move into the trust store, and for the
 * subcommands that send a timestamp server password or change the configurations that name one
 * ([movesTsaPasswordsFirst]), passwords stored under a username alone move to the key of their server.
 *
 * When the invoked subcommand needs PKCS#11 token discovery (`sign` or `certificates`),
 * a background warmup cycle is launched immediately after Koin starts so that
 * [Pkcs11WarmupService] can probe and pre-initialize middleware libraries while Clikt
 * parses the remaining arguments.
 * [Pkcs11Discoverer.discoverTokens][cz.pizavo.omnisign.data.service.Pkcs11Discoverer.discoverTokens]
 * suspends on the shared warmup-ready flow until warmup completes, ensuring the fast in-process
 * probing path is always available.
 *
 * When invoked with `probe <libraryPath>` (probe a single PKCS#11 library) or
 * `discover-modules` (enumerate the p11-kit-registered modules via libp11-kit), the app acts
 * as a thin wrapper around the corresponding isolated worker
 * ([cz.pizavo.omnisign.data.service.Pkcs11ProbeWorker] /
 * [cz.pizavo.omnisign.data.service.Pkcs11ModuleDiscoveryWorker]).  These modes are used by
 * the PKCS#11 discovery layer in jpackage distributions where the `java` binary is not
 * bundled in the runtime image.  Each exits immediately via [exitProcess] without starting
 * Koin or the Clikt command tree.
 *
 * [exitProcess] is called unconditionally so the JVM terminates immediately
 * even when third-party libraries (e.g., DSS's Apache HttpClient connection
 * pool) leave non-daemon threads alive after the operation completes.
 */
fun main(args: Array<String>) {
	Locale.setDefault(Locale.ENGLISH)
	if (args.size >= 2 && args[0] == "probe") {
		cz.pizavo.omnisign.data.service.Pkcs11ProbeWorker.main(args.drop(1).toTypedArray())
		exitProcess(0)
	}
	if (args.isNotEmpty() && args[0] == "discover-modules") {
		cz.pizavo.omnisign.data.service.Pkcs11ModuleDiscoveryWorker.main(args.drop(1).toTypedArray())
		exitProcess(0)
	}

	cz.pizavo.omnisign.data.repository.DssServiceFactory.enableAiaCaIssuerFetching()
	cz.pizavo.omnisign.data.util.routeJavaUtilLoggingToSlf4j()

	val terminal = Terminal()
	val subcommand = invokedSubcommand(args)
	val needsWarmup = subcommand in WARMUP_SUBCOMMANDS

	startKoin {
		modules(
			appModule,
			jvmRepositoryModule,
			module {
				if (needsWarmup) single { MutableStateFlow(false) }
				single<PasswordCallback> { CliPasswordCallback(terminal) }
				single { Pkcs11ReportRedactor() }
			},
		)
	}

	runBlocking {
		val koin = getKoin()
		koin.get<MigrateTrustedCertificatesUseCase>()().fold(
			ifLeft = { logger.warn { "Trusted-certificate migration failed: ${it.message}" } },
			ifRight = { if (it > 0) logger.info { "Migrated $it inline trusted certificate(s) into the trust store" } },
		)
		if (movesTsaPasswordsFirst(args)) {
			koin.get<MigrateTsaCredentialKeysUseCase>()().fold(
				ifLeft = { logger.warn { "Moving timestamp server passwords to new keys failed: ${it.message}" } },
				ifRight = { moved ->
					if (moved > 0) logger.info { "Gave $moved timestamp server password(s) a key naming the server" }
				},
			)
		}
	}

	if (needsWarmup) {
		val koin = getKoin()
		CoroutineScope(Dispatchers.IO).launch {
			try {
				val warmupService = koin.get<Pkcs11WarmupService>()
				val config = koin.get<ConfigRepository>().getCurrentConfig()
				logger.info { "Launching PKCS#11 background warmup (${config.global.customPkcs11Libraries.size} user lib(s))" }
				warmupService.warmup(config)
			} catch (e: Exception) {
				logger.warn(e) { "PKCS#11 background warmup failed — certificate discovery will use subprocess probing" }
				koin.get<MutableStateFlow<Boolean>>().value = true
			}
		}
	}

	var exitCode = 0
	try {
		Omnisign().main(args)
	} catch (e: ProgramResult) {
		exitCode = e.statusCode
	} finally {
		stopKoin()
	}
	exitProcess(exitCode)
}
