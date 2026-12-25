package cz.pizavo.omnisign.commands.diagnose

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsService
import cz.pizavo.omnisign.domain.model.text.shownInReport
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand that produces a verbose, ground-truth diagnostic report on PKCS#11
 * discovery for the host machine.
 *
 * Output covers the JVM environment, candidate library paths grouped by source layer,
 * out-of-process p11-kit truth (Linux), connected PC/SC readers, and per-candidate
 * subprocess probe outcomes with wall-clock timings.  The report is intentionally
 * verbose: it is meant to be copy-pasted into bug reports or compared across machines.
 *
 * So that it can go into a public bug report, the report shows what could identify the
 * user or their card, such as certificate subjects, serial numbers and labels, token labels
 * and serial numbers, the names the user gave libraries, and the home folder and account name
 * in paths, as placeholders (see [Pkcs11ReportRedactor]); `--unredacted` prints them, for the
 * user's own troubleshooting.
 *
 * The subcommand never modifies any state — it does not trigger application warmup,
 * does not touch the keystore, and does not call `C_Login`.
 */
class DiagnosePkcs11 : CliktCommand(name = "pkcs11"), KoinComponent {
	private val service: Pkcs11DiagnosticsService by inject()
	private val redactor: Pkcs11ReportRedactor by inject()

	private val unredacted by option(
		"--unredacted",
		help = "Also print certificate subjects, serial numbers and labels, token labels and serial numbers, the " +
			"names you gave libraries, and your home folder and account name in paths, shown as placeholders " +
			"otherwise; for your own use, not for a public bug report",
	).flag()

	override fun help(context: Context): String =
		"Print a structured PKCS#11 discovery diagnostic for the current host"

	override fun run(): Unit = runBlocking {
		val report = service.runDiagnostics()
		val printed = if (unredacted) report else redactor.redact(report)
		echo(formatReport(printed, redacted = !unredacted))
	}

	/**
	 * Pretty-print [report] to a single multi-line string suitable for console output; when the report is [redacted],
	 * a note under the header says what its placeholders stand for.
	 */
	private fun formatReport(report: Pkcs11DiagnosticsReport, redacted: Boolean): String = buildString {
		appendHeader()
		if (redacted) appendRedactionNote()
		appendEnvironment(report.environment)
		appendCandidatesByLayer(report.candidatesByLayer)
		appendMergedCandidates(report.mergedCandidates)
		appendP11Kit(report.p11Kit)
		appendPcscReaders(report.pcscReaders)
		appendProbes(report.probes)
		appendTokens(report.tokens)
		appendNoLoginEnumeration(report.noLoginEnumeration)
		appendRawNoLoginEnumeration(report.rawNoLoginCertificates)
		appendFooter(report.totalElapsedMillis)
	}

	/** Append the report's title between two separator lines. */
	private fun StringBuilder.appendHeader() {
		appendLine(SEPARATOR)
		appendLine("  PKCS#11 DIAGNOSTIC REPORT")
		appendLine(SEPARATOR)
	}

	/**
	 * Say that the placeholders in the report, such as `[subject 1]`, stand for values hidden from it, and how to see
	 * them.
	 */
	private fun StringBuilder.appendRedactionNote() {
		appendLine("  What could identify you or your card is shown as placeholders such as [subject 1];")
		appendLine("  equal values share one. --unredacted prints the values; keep that output to yourself.")
	}

	/**
	 * Append the Environment section: the operating system, the JVM's bitness, version and home, the classpath size,
	 * whether native access is enabled and the command line asks for it, whether the JDK's smart-card internals are
	 * open to OmniSign, and how long each library probe may take.
	 */
	private fun StringBuilder.appendEnvironment(env: Pkcs11DiagnosticsReport.Environment) {
		appendLine()
		appendLine("Environment")
		appendLine(SECTION_SEPARATOR)
		appendLine("  OS:                       ${env.osName} ${env.osVersion} (${env.osArch})")
		appendLine("  JVM bitness:              ${if (env.jvmIs64Bit) "64-bit" else "32-bit"}")
		appendLine("  Java version:             ${env.javaVersion}")
		appendLine("  java.home:                ${env.javaHome}")
		appendLine("  classpath length:         ${env.classpathChars} chars")
		val nativeAccess = if (env.nativeAccessEnabled) "enabled" else "NOT enabled"
		appendLine("  native access:            $nativeAccess")
		val nativeAccessFlag = if (env.nativeAccessFlagPresent) "on the command line" else "not on the command line"
		appendLine("  --enable-native-access:   $nativeAccessFlag")
		val smartcardio = if (env.smartcardioOpened) {
			"open"
		} else {
			"NOT open — no recovery from a smart-card service restart"
		}
		appendLine("  sun.security.smartcardio: $smartcardio")
		appendLine("  probe timeout:            ${env.probeTimeoutSeconds} s")
	}

	/** Append the Candidate sources section: the libraries each discovery layer found, layer by layer. */
	private fun StringBuilder.appendCandidatesByLayer(layers: Pkcs11DiagnosticsReport.CandidatesByLayer) {
		appendLine()
		appendLine("Candidate sources")
		appendLine(SECTION_SEPARATOR)
		appendLayer("OS-native discovery", layers.osNative)
		appendLayer("Drop directory", layers.dropDir)
		appendLayer("User-supplied", layers.userSupplied)
	}

	/** Append the candidates one discovery layer, named [label], found, or `(none)`. */
	private fun StringBuilder.appendLayer(label: String, items: List<Pkcs11DiagnosticsReport.Candidate>) {
		appendLine("  $label (${items.size}):")
		if (items.isEmpty()) {
			appendLine("    (none)")
			return
		}
		for (candidate in items) appendCandidate(candidate)
	}

	/** Append the merged candidate list, the libraries discovery probes once duplicates are dropped. */
	private fun StringBuilder.appendMergedCandidates(merged: List<Pkcs11DiagnosticsReport.Candidate>) {
		appendLine()
		appendLine("Merged candidate list (${merged.size} unique after dedup)")
		appendLine(SECTION_SEPARATOR)
		if (merged.isEmpty()) {
			appendLine("  (no candidates)")
			return
		}
		for (candidate in merged) appendCandidate(candidate)
	}

	/** Append one candidate library: its name, whether it is a regular file and how large, and its path. */
	private fun StringBuilder.appendCandidate(candidate: Pkcs11DiagnosticsReport.Candidate) {
		val existsTag = if (candidate.exists) "✅" else "⚠️  not a file"
		val sizeTag = candidate.sizeBytes?.let { " (${formatSize(it)})" } ?: ""
		appendLine("    ● ${candidate.name} $existsTag$sizeTag")
		appendLine("      ${candidate.path}")
	}

	/** Append what the `p11-kit` and `pkg-config` commands printed, when [truth] holds it, as on Linux. */
	private fun StringBuilder.appendP11Kit(truth: Pkcs11DiagnosticsReport.P11KitTruth?) {
		if (truth == null) return
		appendLine()
		appendLine("p11-kit out-of-process truth (Linux)")
		appendLine(SECTION_SEPARATOR)
		appendLine("  p11-kit --version:")
		appendIndentedBlock(truth.version, "    ", emptyMessage = "(unavailable)")
		appendLine("  pkg-config --variable=proxy_module p11-kit-1:")
		appendIndentedBlock(truth.pkgConfigProxyPath, "    ", emptyMessage = "(unavailable)")
		appendLine("  p11-kit list-modules:")
		appendIndentedBlock(truth.listModulesOutput, "    ", emptyMessage = "(unavailable)")
		appendLine("  p11-kit list-tokens:")
		appendIndentedBlock(truth.listTokensOutput, "    ", emptyMessage = "(unavailable)")
	}

	/**
	 * Append each line of [text] after [indent], or [emptyMessage] when [text] is `null` or blank. Another program
	 * wrote it and may repeat the names a token gives, so each line is written with [shownInReport], save its tabs.
	 */
	private fun StringBuilder.appendIndentedBlock(text: String?, indent: String, emptyMessage: String) {
		if (text.isNullOrBlank()) {
			appendLine("$indent$emptyMessage")
			return
		}
		text.lineSequence().forEach { line ->
			appendLine(indent + line.split('\t').joinToString("\t", transform = ::shownInReport))
		}
	}

	/** Append the PC/SC readers section, one line per reader with its card state. */
	private fun StringBuilder.appendPcscReaders(readers: List<String>) {
		appendLine()
		appendLine("PC/SC readers (${readers.size})")
		appendLine(SECTION_SEPARATOR)
		if (readers.isEmpty()) {
			appendLine("  (no readers detected — pcscd/winscard unreachable, or no readers connected)")
			return
		}
		for (name in readers) appendLine("  - ${shownInReport(name)}")
	}

	/** Append the section of the identity probes, one per merged candidate library. */
	private fun StringBuilder.appendProbes(probes: List<Pkcs11DiagnosticsReport.ProbeOutcome>) {
		appendLine()
		appendLine("Per-candidate subprocess probes (${probes.size})")
		appendLine(SECTION_SEPARATOR)
		if (probes.isEmpty()) {
			appendLine("  (no candidates were probed)")
			return
		}
		for (probe in probes) appendProbe(probe)
	}

	/** Append one identity probe: its outcome, its library's path, its output, and the tokens it found. */
	private fun StringBuilder.appendProbe(probe: Pkcs11DiagnosticsReport.ProbeOutcome) {
		appendLine("  ● ${probe.name} — ${outcomeSummary(probe)}")
		appendLine("    ${probe.path}")
		appendProbeOutput(probe)
		if (probe.identities.isEmpty()) return
		appendLine("    identities (${probe.identities.size}):")
		for (identity in probe.identities) {
			val slotHex = "0x%X".format(identity.slotId)
			val label = shownInReport(identity.label.ifBlank { "(blank label)" })
			val serial = shownInReport(identity.serialNumber)
			appendLine("      - $label / serial $serial / slot ${identity.slotId} ($slotHex)")
		}
	}

	/**
	 * Say in a few words what came of [probe], how long it took and the PID of its subprocess, such as
	 * `✅ SUCCESS in 120 ms (pid 4242)`.
	 */
	private fun outcomeSummary(probe: Pkcs11DiagnosticsReport.ProbeOutcome): String {
		val outcomeTag = when (probe.outcome) {
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS -> "✅ SUCCESS"
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.CRASHED -> "💥 CRASHED (exit ${probe.exitCode})"
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.TIMED_OUT -> "⏱️  TIMED OUT"
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.NO_COMMAND -> "❌ NO COMMAND"
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SPAWN_FAILED -> "❌ COULD NOT START"
		}
		val pidTag = probe.pid?.let { " (pid $it)" } ?: ""
		return "$outcomeTag in ${probe.totalMillis} ms$pidTag"
	}

	/**
	 * Append why the subprocess of [probe] could not start and what it wrote to standard error, where it says either.
	 */
	private fun StringBuilder.appendProbeOutput(probe: Pkcs11DiagnosticsReport.ProbeOutcome) {
		probe.failure?.let { appendLine("    reason: $it") }
		probe.stderrSnippet?.let { stderr ->
			appendLine("    stderr:")
			appendIndentedBlock(stderr, "      ", emptyMessage = "")
		}
	}

	/** Append the tokens discovery would list, after it has merged those that share a serial number. */
	private fun StringBuilder.appendTokens(tokens: List<Pkcs11DiagnosticsReport.TokenSummary>) {
		appendLine()
		appendLine("Final tokens as discovery would emit them (${tokens.size})")
		appendLine(SECTION_SEPARATOR)
		if (tokens.isEmpty()) {
			appendLine("  (none)")
			return
		}
		for (token in tokens) {
			val pinTag = if (token.requiresPin) "requires PIN" else "no PIN"
			val name = shownInReport(token.name)
			appendLine("  ● ${shownInReport(token.id)}  \"$name\"  [${token.type}, $pinTag]")
			token.path?.let { appendLine("    Path: $it") }
		}
	}

	/**
	 * Render the "Route A" no-login enumeration section: whether each PKCS#11 token's
	 * certificates are visible through a SunPKCS#11 `KeyStore` opened without a PIN.
	 */
	private fun StringBuilder.appendNoLoginEnumeration(
		results: List<Pkcs11DiagnosticsReport.NoLoginEnumeration>,
	) {
		appendLine()
		appendLine("No-login certificate enumeration (Route A experiment)")
		appendLine(SECTION_SEPARATOR)
		appendLine("  Loads KeyStore(\"PKCS11\") refusing every PIN request — no PIN, no C_Login.")
		appendLine("  A signing certificate appearing here is readable WITHOUT a PIN, so the PIN")
		appendLine("  could be deferred to signing (the Adobe model).  SunPKCS11 lists nothing on")
		appendLine("  a token that requires a login or takes its PIN on a pad; see the raw section.")
		if (results.isEmpty()) {
			appendLine("  (no PKCS#11 tokens discovered — nothing to probe)")
			return
		}
		for (result in results) appendNoLoginResult(result)
	}

	/** Append what the no-login `KeyStore` enumeration of one token listed, or why it could not run. */
	private fun StringBuilder.appendNoLoginResult(result: Pkcs11DiagnosticsReport.NoLoginEnumeration) {
		val slotTag = result.slotId?.let { " slot $it (0x%X)".format(it) } ?: " (default slot)"
		appendLine()
		appendLine("  ● ${shownInReport(result.tokenName)}$slotTag")
		appendLine("    ${result.libraryPath}")
		if (!result.loaded) {
			appendLine("    ⚠️  no-login enumeration NOT viable — ${result.error?.let(::shownInReport)}")
			return
		}
		if (result.entries.isEmpty()) {
			appendLine("    ✅ public session opened without a PIN — but 0 entries visible")
			appendLine("       (certs are private objects on this token, or SunPKCS11 hides certs")
			appendLine("        whose private key is invisible pre-login → Route A not usable here)")
			return
		}
		val plural = if (result.entries.size == 1) "entry" else "entries"
		appendLine("    ✅ public session opened without a PIN — ${result.entries.size} $plural visible:")
		for (entry in result.entries) {
			val kind = when {
				entry.isKeyEntry -> "key+cert"
				entry.isCertificateEntry -> "cert-only"
				else -> "other"
			}
			appendLine("      - ${shownInReport(entry.alias)}  [$kind]")
			entry.subjectDN?.let { appendLine("        subject: ${shownInReport(it)}") }
			entry.issuerDN?.let { appendLine("        issuer:  ${shownInReport(it)}") }
			entry.serialNumber?.let { appendLine("        serial:  $it") }
		}
	}

	/**
	 * Render the raw, out-of-process no-`C_Login` certificate enumeration — the
	 * authoritative Route A/B premise check through OmniSign's own JNA stack.
	 */
	private fun StringBuilder.appendRawNoLoginEnumeration(
		scans: List<Pkcs11DiagnosticsReport.RawNoLoginCertScan>,
	) {
		appendLine()
		appendLine("No-login certificate enumeration — raw PKCS#11 (out-of-process)")
		appendLine(SECTION_SEPARATOR)
		appendLine("  C_FindObjects(CKO_CERTIFICATE) in a read-only session, no C_Login — the")
		appendLine("  same check as 'pkcs11-tool --list-objects --type cert' (no --login), via")
		appendLine("  OmniSign's JNA stack.  A signing cert here is a public object: it could")
		appendLine("  be listed with no PIN, deferring authentication to signing.")
		if (scans.isEmpty()) {
			appendLine("  (no PKCS#11 libraries to probe)")
			return
		}
		for (scan in scans) appendRawNoLoginScan(scan)
	}

	/** Append the certificates one library's `--certs` probe read without a PIN, or what came of that probe. */
	private fun StringBuilder.appendRawNoLoginScan(scan: Pkcs11DiagnosticsReport.RawNoLoginCertScan) {
		appendLine()
		appendLine("  ● ${scan.libraryPath}")
		val probe = scan.probe
		if (probe == null) {
			appendLine("    ⏭️  not probed — this library's probe in the Probes section above did not succeed")
			return
		}
		if (probe.outcome != Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS) {
			appendLine("    ⚠️  --certs probe: ${outcomeSummary(probe)}")
			appendProbeOutput(probe)
			return
		}
		if (scan.certificates.isEmpty()) {
			appendLine("    ✅ session opened without a PIN — 0 public certificate objects")
			appendLine("       (certificates are private on this token → Route A would not help here)")
			return
		}
		val plural = if (scan.certificates.size == 1) "certificate" else "certificates"
		appendLine("    ✅ ${scan.certificates.size} $plural readable WITHOUT a PIN:")
		for (cert in scan.certificates) {
			appendLine("      - subject: ${shownInReport(cert.subjectDN)}")
			appendLine("        issuer:  ${shownInReport(cert.issuerDN)}")
			appendLine("        serial:  ${cert.serialNumber}   slot ${cert.slotId}")
			appendLine("        CKA_ID:  ${cert.ckaId.ifBlank { "(none)" }}")
			appendLine("        label:   ${shownInReport(cert.label.ifBlank { "(none)" })}")
		}
	}

	/** Append how long the whole diagnostic run took, between two separator lines. */
	private fun StringBuilder.appendFooter(totalElapsedMillis: Long) {
		appendLine()
		appendLine(SEPARATOR)
		appendLine("  Total diagnostic time: ${formatDuration(totalElapsedMillis)}")
		appendLine(SEPARATOR)
	}

	/**
	 * Format a byte count into a short human-readable string (e.g. `1.2 MB`).
	 */
	private fun formatSize(bytes: Long): String {
		if (bytes < KIB) return "$bytes B"
		if (bytes < MIB) return "%.1f KB".format(bytes.toDouble() / KIB)
		return "%.1f MB".format(bytes.toDouble() / MIB)
	}

	/**
	 * Format a wall-clock millisecond count into a short human-readable string.
	 */
	private fun formatDuration(millis: Long): String =
		if (millis < SECONDS_THRESHOLD) "$millis ms" else "%.2f s".format(millis.toDouble() / MILLIS_PER_SECOND)

	private companion object {
		const val SEPARATOR = "═════════════════════════════════════════════════════════════════════"
		const val SECTION_SEPARATOR = "─────────────────────────────────────────────────────────────────────"
		const val KIB = 1024L
		const val MIB = 1024L * 1024L
		const val MILLIS_PER_SECOND = 1000.0
		const val SECONDS_THRESHOLD = 1000L
	}
}
