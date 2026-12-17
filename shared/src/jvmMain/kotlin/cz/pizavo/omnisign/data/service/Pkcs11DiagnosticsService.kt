package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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
) {

	/**
	 * Run the full diagnostic sweep and return a structured report.
	 *
	 * Steps, in order: load the configuration and apply its probe timeout, collect environment,
	 * enumerate candidates per layer, query `pkg-config` / `p11-kit` (Linux), enumerate PC/SC
	 * readers, run a fresh subprocess probe per merged candidate **sequentially**, and finally
	 * compute the deduplicated [cz.pizavo.omnisign.domain.service.TokenInfo] list via
	 * [Pkcs11TokenInfoDeduplicator.buildTokenInfoList].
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

		val probeOutcomes = mutableListOf<Pkcs11DiagnosticsReport.ProbeOutcome>()
		val probedTriples = mergedCandidates.map { candidate ->
			val identities = runTimedProbe(candidate.name, candidate.path, timeoutSeconds, probeOutcomes)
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

		val rawNoLoginCertificates = mergedCandidates.map { candidate ->
			val result = runCatching { prober.runCertProbe(candidate.path, timeoutSeconds) }.getOrNull()
			Pkcs11DiagnosticsReport.RawNoLoginCertScan(
				libraryPath = candidate.path,
				subprocessSucceeded = result is Pkcs11SubprocessResult.Success,
				certificates = (result as? Pkcs11SubprocessResult.Success)
					?.let { parseProbeCertificates(it.stdout) }
					?: emptyList(),
			)
		}

		val totalElapsed = (System.nanoTime() - startNanos) / NANOS_PER_MILLI

		return Pkcs11DiagnosticsReport(
			environment = environment,
			candidatesByLayer = candidatesByLayer,
			mergedCandidates = mergedCandidates,
			p11Kit = p11Kit,
			pcscReaders = pcscReaders,
			probes = probeOutcomes.toList().sortedBy { it.path },
			tokens = tokens,
			noLoginEnumeration = noLoginEnumeration,
			rawNoLoginCertificates = rawNoLoginCertificates,
			totalElapsedMillis = totalElapsed,
		)
	}

	/**
	 * Build the [Pkcs11DiagnosticsReport.Environment] block from JVM system properties and
	 * the [java.lang.management.RuntimeMXBean] argument list.
	 *
	 * @param probeTimeoutSeconds The probe timeout the report's probes run with.
	 */
	private fun collectEnvironment(probeTimeoutSeconds: Long): Pkcs11DiagnosticsReport.Environment {
		val classpath = System.getProperty("java.class.path") ?: ""
		val jvmArgs = runCatching { ManagementFactory.getRuntimeMXBean().inputArguments }.getOrDefault(emptyList())
		val nativeAccessFlag = jvmArgs.any { arg -> arg.startsWith("--enable-native-access") }
		return Pkcs11DiagnosticsReport.Environment(
			osName = osName,
			osArch = System.getProperty("os.arch") ?: "unknown",
			osVersion = System.getProperty("os.version") ?: "unknown",
			jvmIs64Bit = System.getProperty("sun.arch.data.model") == "64",
			javaVersion = System.getProperty("java.version") ?: "unknown",
			javaHome = System.getProperty("java.home") ?: "unknown",
			classpathChars = classpath.length,
			nativeAccessFlagPresent = nativeAccessFlag,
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
	 * Run a single timed subprocess probe for [libraryPath], killed after [timeoutSeconds],
	 * record the outcome in [outcomes], and return the parsed token identities so the dedup
	 * helper can apply its rules to them.
	 */
	private fun runTimedProbe(
		name: String,
		libraryPath: String,
		timeoutSeconds: Long,
		outcomes: MutableList<Pkcs11DiagnosticsReport.ProbeOutcome>,
	): List<Pkcs11TokenIdentity> {
		val startNanos = System.nanoTime()
		val result = runCatching { prober.runProbe(libraryPath, timeoutSeconds) }.getOrNull()
		val totalMillis = (System.nanoTime() - startNanos) / NANOS_PER_MILLI

		val (outcome, identities) = when (result) {
			null -> Pkcs11DiagnosticsReport.ProbeOutcome(
				name = name,
				path = libraryPath,
				outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.NO_COMMAND,
				totalMillis = totalMillis,
				pid = null,
				exitCode = null,
				stderrSnippet = null,
				identities = emptyList(),
			) to emptyList()

			is Pkcs11SubprocessResult.TimedOut -> Pkcs11DiagnosticsReport.ProbeOutcome(
				name = name,
				path = libraryPath,
				outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.TIMED_OUT,
				totalMillis = totalMillis,
				pid = result.pid,
				exitCode = null,
				stderrSnippet = null,
				identities = emptyList(),
			) to emptyList()

			is Pkcs11SubprocessResult.Crashed -> Pkcs11DiagnosticsReport.ProbeOutcome(
				name = name,
				path = libraryPath,
				outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.CRASHED,
				totalMillis = totalMillis,
				pid = result.pid,
				exitCode = result.exitCode,
				stderrSnippet = result.stderr.takeIf { it.isNotBlank() },
				identities = emptyList(),
			) to emptyList()

			is Pkcs11SubprocessResult.Success -> {
				val parsed = prober.parseIdentities(result.stdout, libraryPath)
				val reportIdentities = parsed.map {
					Pkcs11DiagnosticsReport.Identity(it.label, it.serialNumber, it.slotId)
				}
				Pkcs11DiagnosticsReport.ProbeOutcome(
					name = name,
					path = libraryPath,
					outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS,
					totalMillis = totalMillis,
					pid = result.pid,
					exitCode = 0,
					stderrSnippet = null,
					identities = reportIdentities,
				) to parsed
			}
		}

		outcomes.add(outcome)
		return identities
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
	}
}
