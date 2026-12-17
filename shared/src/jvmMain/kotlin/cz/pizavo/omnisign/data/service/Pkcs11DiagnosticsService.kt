package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.ProbeOutcome
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.jvm.optionals.getOrNull

/**
 * Read-only diagnostic probe over the PKCS#11 discovery layer.
 *
 * Produces a [Pkcs11DiagnosticsReport] describing exactly what discovery sees on the host,
 * with per-candidate subprocess timings and out-of-process p11-kit truth (Linux).  Used by
 * the `omnisign diagnose pkcs11` CLI subcommand to remove guesswork from troubleshooting.
 *
 * The service deliberately does **not** participate in the warmup machinery.  Probes run
 * **sequentially** so each candidate's wall-clock cost is reported in isolation, free of
 * parallel-thrash distortion that the production warmup path produces on weak hardware.
 * The same dedup helper used by discovery, [Pkcs11TokenInfoDeduplicator], is reused
 * to build the final [cz.pizavo.omnisign.domain.service.TokenInfo] list, so the report
 * faithfully reflects what discovery would emit.
 *
 * @property deduplicator Shared serial-dedup helper ([Pkcs11TokenInfoDeduplicator]) — the
 *   same instance discovery uses, so the report's token list matches the dialog's.
 * @property candidateCollector Enumerates the candidate libraries per layer and the merged
 *   set, mirroring exactly what discovery sees ([Pkcs11CandidateCollector]).
 * @property noLoginProbe Probe that attempts an unauthenticated SunPKCS#11 `KeyStore`
 *   enumeration per discovered PKCS#11 token (the "Route A" experiment).
 * @property configRepository Source of the user-supplied PKCS#11 library list.
 * @property prober Process-isolated probe runner used for the per-candidate identity and
 *   no-login certificate probes.
 * @property pcscMonitor PC/SC monitor queried via [PcscMonitorService.currentReaders] to
 *   list the connected readers and their card state in the report.
 * @property probeTimeout The probe timeout the probe-spawning services share.  [runDiagnostics]
 *   sets it from `GlobalConfig.pkcs11ProbeTimeoutSeconds`, as discovery does, and kills each
 *   library probe that takes longer.
 * @property startProcess Starts the process of a `p11-kit` / `pkg-config` helper command:
 *   `ProcessBuilder::start` in the application, a fake in the specs.  It has no default, so that
 *   no spec can start a real command by leaving it out.
 * @property externalCommandTimeoutSeconds Maximum time to wait for `p11-kit` / `pkg-config`
 *   helper commands.  Short by design — diagnostics should not stall on a hung tool.
 * @property osName The operating system's name, as the JVM's `os.name` gives it, which the report
 *   shows and which decides where discovery looks for libraries and whether the `p11-kit` /
 *   `pkg-config` commands run, as they do on Linux only.
 * @property codeModule The module of OmniSign's code, for which the report says whether native access
 *   is enabled and whether the JDK's smart-card internals are open to it: the module of this class,
 *   another in the specs.
 */
class Pkcs11DiagnosticsService(
	private val deduplicator: Pkcs11TokenInfoDeduplicator,
	private val candidateCollector: Pkcs11CandidateCollector,
	private val prober: Pkcs11Prober,
	private val configRepository: ConfigRepository,
	private val pcscMonitor: PcscMonitorService,
	private val startProcess: (ProcessBuilder) -> Process,
	private val noLoginProbe: Pkcs11NoLoginCertProbe = Pkcs11NoLoginCertProbe(),
	private val probeTimeout: Pkcs11ProbeTimeout = Pkcs11ProbeTimeout(),
	private val externalCommandTimeoutSeconds: Long = DEFAULT_EXTERNAL_COMMAND_TIMEOUT_SECONDS,
	private val osName: String = System.getProperty("os.name") ?: "unknown",
	private val codeModule: Module = Pkcs11DiagnosticsService::class.java.module,
) {

	/**
	 * Run the full diagnostic sweep and return a structured report.
	 *
	 * Steps, in order: load the configuration and apply its probe timeout, collect environment,
	 * enumerate candidates per layer, query `pkg-config` / `p11-kit` (Linux), enumerate PC/SC
	 * readers, run a fresh subprocess probe per merged candidate **sequentially**, compute the
	 * deduplicated [cz.pizavo.omnisign.domain.service.TokenInfo] list via
	 * [Pkcs11TokenInfoDeduplicator.buildTokenInfoList], and finally run the no-login certificate
	 * scans: the `--certs` probe of a library runs only when its identity probe succeeded, since
	 * one that crashed, hung or could not start would fail again the same way.
	 *
	 * @param appDataPkcs11Dir Optional drop directory for user-placed PKCS#11 libraries;
	 *   when omitted, the platform-appropriate default under `<appData>/omnisign/pkcs11/`
	 *   is used so the diagnostic run mirrors what the application sees at runtime.
	 * @return The completed report.
	 */
	suspend fun runDiagnostics(
		appDataPkcs11Dir: File? = null,
	): Pkcs11DiagnosticsReport {
		val startNanos = System.nanoTime()

		val config = configRepository.getCurrentConfig()
		probeTimeout.update(config.global.pkcs11ProbeTimeoutSeconds)
		val timeoutSeconds = probeTimeout.seconds

		val environment = collectEnvironment(timeoutSeconds)
		val effectiveDropDir = appDataPkcs11Dir ?: pkcs11DropDir()

		val userLibraries = config.global.customPkcs11Libraries.map { it.name to it.path }

		val osLower = osName.lowercase()
		val candidatesByLayer = collectLayerBreakdown(osLower, environment.jvmIs64Bit, effectiveDropDir, userLibraries)

		val mergedCandidates = candidateCollector
			.collectCandidates(effectiveDropDir, userLibraries)
			.map { (name, path) -> toCandidate(name, path) }

		val p11Kit = if (isLinux(osLower)) collectP11KitTruth() else null
		val pcscReaders = pcscMonitor.currentReaders().map { reader ->
			val cardTag = if (reader.cardPresent) {
				reader.atrHex?.let { " — card present (ATR $it)" } ?: " — card present"
			} else " — empty"
			"${reader.name}$cardTag"
		}

		val identityProbes = mergedCandidates.map { candidate ->
			val (outcome, stdout) = timedProbe(candidate.name, candidate.path) {
				prober.runProbe(candidate.path, timeoutSeconds)
			}
			val identities = stdout?.let { prober.parseIdentities(it, candidate.path) }.orEmpty()
			val reportIdentities = identities.map {
				Pkcs11DiagnosticsReport.Identity(it.label, it.serialNumber, it.slotId)
			}
			outcome.copy(identities = reportIdentities) to identities
		}
		val probedTriples = mergedCandidates.zip(identityProbes) { candidate, (_, identities) ->
			Triple(candidate.name, candidate.path, identities)
		}

		val tokenInfos = deduplicator.buildTokenInfoList(probedTriples)
		val tokens = tokenInfos.map { token ->
			Pkcs11DiagnosticsReport.TokenSummary(
				id = token.id,
				name = token.name,
				type = token.type.name,
				path = token.path,
				requiresPin = token.requiresPin,
			)
		}
		val noLoginEnumeration = tokenInfos
			.filter { it.type == TokenType.PKCS11 && it.path != null }
			.map { token -> noLoginProbe.enumerate(token.name, token.path!!, token.pkcs11SlotId) }

		val rawNoLoginCertificates = mergedCandidates.zip(identityProbes) { candidate, (identityProbe, _) ->
			val certProbe = if (identityProbe.outcome == ProbeOutcome.Outcome.SUCCESS) {
				timedProbe(candidate.name, candidate.path) { prober.runCertProbe(candidate.path, timeoutSeconds) }
			} else {
				null
			}
			Pkcs11DiagnosticsReport.RawNoLoginCertScan(
				libraryPath = candidate.path,
				probe = certProbe?.first,
				certificates = certProbe?.second?.let { parseProbeCertificates(it) }.orEmpty(),
			)
		}

		val totalElapsed = (System.nanoTime() - startNanos) / NANOS_PER_MILLI

		return Pkcs11DiagnosticsReport(
			environment = environment,
			candidatesByLayer = candidatesByLayer,
			mergedCandidates = mergedCandidates,
			p11Kit = p11Kit,
			pcscReaders = pcscReaders,
			probes = identityProbes.map { it.first }.sortedBy { it.path },
			tokens = tokens,
			noLoginEnumeration = noLoginEnumeration,
			rawNoLoginCertificates = rawNoLoginCertificates,
			totalElapsedMillis = totalElapsed,
		)
	}

	/**
	 * Build the [Pkcs11DiagnosticsReport.Environment] block from JVM system properties, the
	 * [java.lang.management.RuntimeMXBean] argument list, and what [codeModule] may access.
	 *
	 * @param probeTimeoutSeconds The probe timeout the report's probes run with.
	 */
	private fun collectEnvironment(probeTimeoutSeconds: Long): Pkcs11DiagnosticsReport.Environment {
		val classpath = System.getProperty("java.class.path") ?: ""
		val jvmArgs = runCatching { ManagementFactory.getRuntimeMXBean().inputArguments }.getOrDefault(emptyList())
		val nativeAccessFlag = jvmArgs.any { arg -> arg.startsWith("--enable-native-access") }
		val smartcardioOpened = ModuleLayer.boot().findModule(SMARTCARDIO_MODULE).getOrNull()
			?.isOpen(SMARTCARDIO_INTERNAL_PACKAGE, codeModule) == true
		return Pkcs11DiagnosticsReport.Environment(
			osName = osName,
			osArch = System.getProperty("os.arch") ?: "unknown",
			osVersion = System.getProperty("os.version") ?: "unknown",
			jvmIs64Bit = System.getProperty("sun.arch.data.model") == "64",
			javaVersion = System.getProperty("java.version") ?: "unknown",
			javaHome = System.getProperty("java.home") ?: "unknown",
			classpathChars = classpath.length,
			nativeAccessEnabled = codeModule.isNativeAccessEnabled,
			nativeAccessFlagPresent = nativeAccessFlag,
			smartcardioOpened = smartcardioOpened,
			probeTimeoutSeconds = probeTimeoutSeconds,
		)
	}

	/**
	 * Compute the per-layer candidate breakdown, mirroring
	 * [Pkcs11CandidateCollector.collectCandidates] but preserving each layer's contribution
	 * separately.
	 */
	private fun collectLayerBreakdown(
		osLower: String,
		jvmIs64Bit: Boolean,
		dropDir: File?,
		userLibraries: List<Pair<String, String>>,
	): Pkcs11DiagnosticsReport.CandidatesByLayer {
		val osNative = candidateCollector.discoverViaOs(osLower, jvmIs64Bit)
			.map { (name, path) -> toCandidate(name, path) }

		val drop = dropDir
			?.takeIf { it.isDirectory }
			?.listFiles { f -> f.isFile && candidateCollector.isPkcs11FileName(f.name) }
			?.map { f -> toCandidate(candidateCollector.deriveMiddlewareName(f.absolutePath), f.absolutePath) }
			.orEmpty()

		val user = userLibraries
			.filter { (_, path) -> File(path).exists() }
			.map { (name, path) -> toCandidate(name, path) }

		return Pkcs11DiagnosticsReport.CandidatesByLayer(
			osNative = osNative,
			dropDir = drop,
			userSupplied = user,
		)
	}

	/**
	 * Convert a `(name, path)` pair into a [Pkcs11DiagnosticsReport.Candidate], reading whether the
	 * path names a regular file, which a directory is not, and its size as a snapshot.
	 */
	private fun toCandidate(name: String, path: String): Pkcs11DiagnosticsReport.Candidate {
		val file = File(path)
		val exists = file.isFile
		val size = if (exists) file.length() else null
		return Pkcs11DiagnosticsReport.Candidate(name, path, exists, size)
	}

	/**
	 * Run one probe subprocess through [run], timing it, and classify what came of it.
	 *
	 * A [run] that throws, as starting a process does when the system refuses it, gives
	 * [ProbeOutcome.Outcome.SPAWN_FAILED] with the exception; one that returns `null`, having
	 * resolved no probe command, gives [ProbeOutcome.Outcome.NO_COMMAND].
	 *
	 * @param name The library's display name.
	 * @param libraryPath The library the probe loads.
	 * @param run Starts the probe subprocess and waits for it, killed after the probe timeout.
	 * @return the outcome, without identities, and the subprocess's standard output when it
	 *   succeeded, `null` otherwise.
	 */
	private fun timedProbe(
		name: String,
		libraryPath: String,
		run: () -> Pkcs11SubprocessResult?,
	): Pair<ProbeOutcome, String?> {
		val startNanos = System.nanoTime()
		val result = runCatching(run)
		val totalMillis = (System.nanoTime() - startNanos) / NANOS_PER_MILLI
		val unstarted = ProbeOutcome(
			name = name,
			path = libraryPath,
			outcome = ProbeOutcome.Outcome.NO_COMMAND,
			totalMillis = totalMillis,
			pid = null,
			exitCode = null,
			stderrSnippet = null,
			identities = emptyList(),
		)
		val failure = result.exceptionOrNull()
		if (failure != null) {
			return unstarted.copy(outcome = ProbeOutcome.Outcome.SPAWN_FAILED, failure = failure.toString()) to null
		}
		return when (val spawned = result.getOrNull()) {
			null -> unstarted to null
			is Pkcs11SubprocessResult.TimedOut ->
				unstarted.copy(outcome = ProbeOutcome.Outcome.TIMED_OUT, pid = spawned.pid) to null

			is Pkcs11SubprocessResult.Crashed -> unstarted.copy(
				outcome = ProbeOutcome.Outcome.CRASHED,
				pid = spawned.pid,
				exitCode = spawned.exitCode,
				stderrSnippet = spawned.stderr.takeIf { it.isNotBlank() },
			) to null

			is Pkcs11SubprocessResult.Success ->
				unstarted.copy(outcome = ProbeOutcome.Outcome.SUCCESS, pid = spawned.pid, exitCode = 0) to spawned.stdout
		}
	}

	/**
	 * Probe the system `pkg-config` and `p11-kit` toolchain for authoritative answers about
	 * registered PKCS#11 modules and observable tokens.  Each invocation is bounded by
	 * [externalCommandTimeoutSeconds] so a hung tool cannot stall the diagnostic run.
	 */
	private fun collectP11KitTruth(): Pkcs11DiagnosticsReport.P11KitTruth {
		return Pkcs11DiagnosticsReport.P11KitTruth(
			version = runExternalCommand("p11-kit", "--version"),
			pkgConfigProxyPath = runExternalCommand("pkg-config", "--variable=proxy_module", "p11-kit-1"),
			listModulesOutput = runExternalCommand("p11-kit", "list-modules"),
			listTokensOutput = runExternalCommand("p11-kit", "list-tokens"),
		)
	}

	/**
	 * Run an external command, capture its stdout, and return it trimmed.
	 *
	 * The command's stderr is discarded, and its stdout is read on a thread of its own while
	 * this one waits for the command to finish.  A pipe holds only so much (64 KiB on Linux),
	 * so a command whose output outgrew it would otherwise block, unread, until it was killed
	 * at the timeout — as `p11-kit list-modules` does on a host with many modules, or with a
	 * stream of warnings on stderr.
	 *
	 * Returns `null` if the binary is not on `PATH`, the command exits non-zero, or it
	 * does not finish within [externalCommandTimeoutSeconds].  Visible for testing, since
	 * [runDiagnostics] runs these commands on Linux only.
	 */
	internal fun runExternalCommand(vararg command: String): String? {
		val process = runCatching { startProcess(ProcessBuilder(*command).redirectError(Redirect.DISCARD)) }
			.getOrElse { return null }
		return try {
			val stdout = CompletableFuture.supplyAsync(
				{ process.inputStream.bufferedReader().use { it.readText() } },
				{ task -> thread(isDaemon = true, name = "pkcs11-diagnostics-${command.first()}") { task.run() } },
			)
			val finished = process.waitFor(externalCommandTimeoutSeconds, TimeUnit.SECONDS)
			if (!finished) {
				process.destroyForcibly()
				return null
			}
			if (process.exitValue() != 0) return null
			stdout.get(externalCommandTimeoutSeconds, TimeUnit.SECONDS).trim().ifBlank { null }
		} catch (_: Exception) {
			if (process.isAlive) process.destroyForcibly()
			null
		}
	}

	/** Whether [osLower], a lower-cased `os.name`, names neither Windows nor macOS, as Linux does. */
	private fun isLinux(osLower: String): Boolean =
		!osLower.contains("win") && !osLower.contains("mac")

	private companion object {
		/**
		 * Default ceiling for `p11-kit` / `pkg-config` invocations.  Keeps the diagnostic
		 * run bounded even when a tool hangs.
		 */
		const val DEFAULT_EXTERNAL_COMMAND_TIMEOUT_SECONDS = 10L

		/**
		 * Conversion factor used to express nanosecond differences in milliseconds.
		 */
		const val NANOS_PER_MILLI = 1_000_000L

		/**
		 * The JDK module that holds `javax.smartcardio`.
		 */
		const val SMARTCARDIO_MODULE = "java.smartcardio"

		/**
		 * The internal package of [SMARTCARDIO_MODULE] that PC/SC recovery reaches into by reflection.
		 */
		const val SMARTCARDIO_INTERNAL_PACKAGE = "sun.security.smartcardio"
	}
}
