package cz.pizavo.omnisign

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.mordant.terminal.Terminal
import cz.pizavo.omnisign.cli.CliPasswordCallback
import cz.pizavo.omnisign.cli.ProxyFallback
import cz.pizavo.omnisign.cli.followProxyEnvironment
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.useUtf8OutsideConsoles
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.core.Koin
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
 * which send a password. No other subcommand moves them, as moving one may wait for the keyring to
 * be unlocked.
 */
private val TSA_PASSWORD_SUBCOMMANDS = setOf("sign", "timestamp", "renew")

/**
 * Whether timestamp server passwords stored under a username alone move to the key of their server
 * before the subcommand [args] invoke ([invokedSubcommand]) runs, as they do before those in
 * [TSA_PASSWORD_SUBCOMMANDS].
 */
internal fun movesTsaPasswordsFirst(args: Array<String>): Boolean =
	invokedSubcommand(args) in TSA_PASSWORD_SUBCOMMANDS

/**
 * Run the migrations due before the subcommand [args] invoke: inline trusted certificates move
 * into the trust store before every one, and timestamp server passwords stored under a username
 * alone move to the key of their server before those [movesTsaPasswordsFirst] accepts.
 *
 * Before a `config` subcommand, a password that configurations on different servers share is named
 * only by those on the server its key names, and by none when it names none
 * ([MigrateTsaCredentialKeysUseCase.unshare]), which needs no credential store. Run first, the
 * subcommand could leave only one of them naming a password stored for a username alone, and a later
 * move would then keep that password, which may be another's, for that one's server.
 *
 * A migration that fails is logged, and the subcommand runs all the same.
 *
 * @param args The command-line arguments.
 * @param koin The container that holds the migrations.
 */
internal suspend fun migrateBeforeRun(args: Array<String>, koin: Koin) {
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
	} else if (invokedSubcommand(args) == "config") {
		koin.get<MigrateTsaCredentialKeysUseCase>().unshare().onLeft {
			logger.warn { "Clearing timestamp server passwords shared across servers failed: ${it.message}" }
		}
	}
}

/**
 * The subcommand [args] invoke: the first argument that is neither an option nor the value of the
 * root command's `--log-file`, or `null` when there is none.
 */
internal fun invokedSubcommand(args: Array<String>): String? = subcommandIndex(args)?.let { args[it] }

/**
 * Whether [args] ask for JSON output: whether `--json`, an option of the root command, comes before the
 * subcommand they invoke ([invokedSubcommand]), or is among them when they invoke none.
 */
internal fun requestsJson(args: Array<String>): Boolean = "--json" in args.take(subcommandIndex(args) ?: args.size)

/** The position in [args] of the subcommand they invoke ([invokedSubcommand]), or `null` when they invoke none. */
private fun subcommandIndex(args: Array<String>): Int? =
	args.indices.firstOrNull { index -> !args[index].startsWith("-") && args.getOrNull(index - 1) != "--log-file" }

/**
 * Run [command] on [args] as Clikt's `main` does, printing the help, the version or the error that a [CliktError]
 * carries, but hand the error's status on as a [ProgramResult] instead of ending the process.
 *
 * Clikt's `main` ends the process at once, for a command that fails as for a mistyped option, so [main] would not
 * stop Koin, which logs out the PKCS#11 tokens the command unlocked, before the process ends.
 *
 * @param command The root command.
 * @param args The command-line arguments.
 * @throws ProgramResult with the status of the [CliktError] the command ended with.
 */
internal fun runWithoutExit(command: CliktCommand, args: Array<String>) {
	try {
		command.parse(args)
	} catch (e: CliktError) {
		command.echoFormattedHelp(e)
		throw ProgramResult(e.statusCode)
	}
}

/**
 * Run [command], which runs the root command on [args], and return the status the process exits with: 0 when it
 * returns, the status of a [ProgramResult] it throws, and 1 when it throws anything else.
 *
 * Clikt reports its own errors and the commands report the failures they expect, both then ending with a
 * [ProgramResult] ([runWithoutExit]), so what else reaches here is a failure nothing reported. Its stack trace is
 * logged at debug level, which `--debug` prints, and it is reported in one line: through [out] as a JSON failure,
 * as every `--json` result reports one, when [args] ask for JSON ([requestsJson]), and through [err] otherwise,
 * with a second line on how to see more.
 * It catches every [Throwable], an [Error] too, so that the [exitProcess] after it is never skipped.
 *
 * @param args The command-line arguments.
 * @param out Prints a line on standard output.
 * @param err Prints a line on standard error.
 * @param command Runs the root command.
 * @return The status the process exits with.
 */
internal fun exitStatusOf(
	args: Array<String>,
	out: (String) -> Unit,
	err: (String) -> Unit,
	command: () -> Unit,
): Int = try {
	command()
	0
} catch (e: ProgramResult) {
	e.statusCode
} catch (e: Throwable) {
	logger.debug(e) { "The command failed, and nothing reported the failure" }
	val message = "Unexpected error: ${e.message ?: e::class.java.name}"
	if (requestsJson(args)) {
		val failure = buildJsonObject {
			put("success", false)
			put("error", cliJson.encodeToJsonElement(JsonError.serializer(), JsonError(message = message)))
		}
		out(cliJson.encodeToString(failure))
	} else {
		err("❌ $message")
		err("Run the command again with --debug to see where it failed.")
	}
	1
}

/**
 * Main entry point for the CLI application.
 *
 * Starts Koin DI, runs the root [Omnisign] command ([runWithoutExit]), and ends the process with
 * the status [exitStatusOf] gives its outcome, which reports in one line a failure no command
 * reported. Koin is stopped first, whatever the outcome, which logs out the PKCS#11 tokens the
 * command unlocked, as [jvmRepositoryModule] closes their session cache when Koin stops.
 *
 * The default locale is pinned to [Locale.ENGLISH] up front so the CLI is a stable,
 * locale-independent tool: its own output and any locale-driven text it surfaces (the DSS
 * validation report, renewal notifications) stay English regardless of the host's system locale.
 * The desktop app honors the user's chosen UI language separately.
 *
 * Before anything is printed, [useUtf8OutsideConsoles] makes the standard streams write UTF-8
 * everywhere except to a Windows console, so that the JSON `--json` prints reaches a file or another
 * program as UTF-8 on every system.
 *
 * Where the JVM is given no proxy of its own, [followProxyEnvironment] has the online requests that
 * the configuration names no proxy for follow the `https_proxy`, `http_proxy` and `no_proxy`
 * environment variables, and Koin holds where they find their proxy ([ProxyFallback]) for
 * `config show`.
 *
 * Before the command runs, [migrateBeforeRun] moves inline trusted certificates into the trust
 * store and, before the subcommands that send a timestamp server password
 * ([movesTsaPasswordsFirst]), passwords stored under a username alone to the key of their server;
 * before a `config` subcommand, it only stops configurations on different servers from sharing one.
 *
 * When the invoked subcommand reads the PKCS#11 tokens (`sign` or `certificates`), a background
 * warmup is launched once the migrations have run, and runs alongside the command:
 * [Pkcs11WarmupService] probes each candidate library in a subprocess, as all PKCS#11 probing is
 * done, probes once more the libraries whose probe timed out, fills the shared probe cache with
 * the tokens it finds, and records the libraries that crash. The `MutableStateFlow<Boolean>`
 * registered for it only marks the warmup done, so that a second call returns at once; nothing
 * waits on it. Instead, the warmup brackets its pass with
 * [Pkcs11DiscoverySignal.beginDiscovery][cz.pizavo.omnisign.data.service.Pkcs11DiscoverySignal.beginDiscovery]
 * and [endDiscovery][cz.pizavo.omnisign.data.service.Pkcs11DiscoverySignal.endDiscovery], opened
 * by [Pkcs11WarmupService.launchIn] before the command runs, and
 * [DssTokenService.discoverTokens][cz.pizavo.omnisign.data.service.DssTokenService.discoverTokens],
 * through which the command reads the tokens, waits while that signal reports a pass running,
 * then reads the probe cache without starting a discovery of its own.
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
 * pool) leave non-daemon threads alive after the operation completes, or after
 * it failed.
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

	useUtf8OutsideConsoles()
	cz.pizavo.omnisign.data.repository.DssServiceFactory.enableAiaCaIssuerFetching()
	cz.pizavo.omnisign.data.repository.LimitedKeyConverter.limitModulusSizes()
	cz.pizavo.omnisign.data.util.routeJavaUtilLoggingToSlf4j()
	cz.pizavo.omnisign.data.util.allowSystemKerberosLogin()
	val proxyFallback = followProxyEnvironment()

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
				single<ProxyFallback> { proxyFallback }
			},
		)
	}

	runBlocking { migrateBeforeRun(args, getKoin()) }

	if (needsWarmup) {
		val koin = getKoin()
		val configRepository = koin.get<ConfigRepository>()
		koin.get<Pkcs11WarmupService>().launchIn(CoroutineScope(Dispatchers.IO)) { configRepository.getCurrentConfig() }
	}

	val exitCode = try {
		exitStatusOf(args, out = { terminal.println(it) }, err = { terminal.println(it, stderr = true) }) {
			runWithoutExit(Omnisign(), args)
		}
	} finally {
		stopKoin()
	}
	exitProcess(exitCode)
}
