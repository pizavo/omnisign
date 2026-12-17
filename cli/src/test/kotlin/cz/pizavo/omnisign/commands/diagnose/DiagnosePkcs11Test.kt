package cz.pizavo.omnisign.commands.diagnose

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsService
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.mockk
import org.koin.dsl.module

/**
 * Behavioral tests for the [DiagnosePkcs11] command, whose report users attach to public bug reports.
 *
 * By default the printed report shows placeholders for what could identify the user or their card and says so under
 * its header; `--unredacted` prints the report as the diagnostics collected it, without that note. The diagnostics
 * service is mocked, so no PKCS#11 library is loaded and nothing on the host is probed.
 */
class DiagnosePkcs11Test : FunSpec({

	val fixture = SensitivePkcs11Report()
	val service: Pkcs11DiagnosticsService = mockk()

	extension(
		KoinExtension(
			module {
				single { service }
				single { Pkcs11ReportRedactor(fixture.home, fixture.userName) { null } }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest { coEvery { service.runDiagnostics(any()) } returns fixture.report }

	test("prints placeholders for what identifies the user or the card, and says so under the header") {
		val result = Omnisign().test(listOf("diagnose", "pkcs11"))

		result.statusCode shouldBe 0
		fixture.hidden.forEach { result.stdout shouldNotContain it }
		result.stdout.substringAfter("PKCS#11 DIAGNOSTIC REPORT", "").substringBefore("Environment") shouldContain
			"shown as placeholders such as [subject 1]"
		result.stdout shouldContain "subject: [subject 1]"
		result.stdout shouldContain "issuer:  ${fixture.issuer}"
		result.stdout shouldContain "java.home:                ~/.jdks/jbr-25.0.1"
		result.stdout shouldContain "probe timeout:            45 s"
	}

	test("prints the values themselves with --unredacted, without the note") {
		val result = Omnisign().test(listOf("diagnose", "pkcs11", "--unredacted"))

		result.statusCode shouldBe 0
		result.stdout shouldContain "subject: ${fixture.subject}"
		result.stdout shouldContain "pkcs11-${fixture.tokenSerial}"
		result.stdout shouldContain "      - ${fixture.tokenLabel} / serial ${fixture.tokenSerial} / slot 1 (0x1)"
		result.stdout shouldContain fixture.library
		result.stdout shouldNotContain "shown as placeholders"
	}

	test("prints native access as enabled from the JVM's own answer, not from its command line") {
		val result = Omnisign().test(listOf("diagnose", "pkcs11"))

		result.stdout shouldContain "  native access:            enabled"
		result.stdout shouldContain "  --enable-native-access:   not on the command line"
		result.stdout shouldContain "  sun.security.smartcardio: open"
	}

	test("prints native access not enabled and the smart-card internals closed as such") {
		val environment = fixture.report.environment.copy(
			nativeAccessEnabled = false,
			nativeAccessFlagPresent = true,
			smartcardioOpened = false,
		)
		coEvery { service.runDiagnostics(any()) } returns fixture.report.copy(environment = environment)

		val result = Omnisign().test(listOf("diagnose", "pkcs11"))

		result.stdout shouldContain "  native access:            NOT enabled"
		result.stdout shouldContain "  --enable-native-access:   on the command line"
		result.stdout shouldContain
			"  sun.security.smartcardio: NOT open — no recovery from a smart-card service restart"
	}

	test("marks a candidate that is no regular file as not a file") {
		val missing = Pkcs11DiagnosticsReport.Candidate(
			name = "Gone",
			path = "/opt/pkcs11/gone-pkcs11.so",
			exists = false,
			sizeBytes = null,
		)
		coEvery { service.runDiagnostics(any()) } returns fixture.report.copy(mergedCandidates = listOf(missing))

		val result = Omnisign().test(listOf("diagnose", "pkcs11", "--unredacted"))

		result.stdout shouldContain "● Gone ⚠️  not a file"
	}

	test("prints why a probe could not start, what came of a certificate probe, and a certificate probe not run") {
		val probe = fixture.report.probes.single().copy(
			outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SPAWN_FAILED,
			pid = null,
			exitCode = null,
			stderrSnippet = null,
			identities = emptyList(),
			failure = "java.io.IOException: CreateProcess error=206",
		)
		val scan = fixture.report.rawNoLoginCertificates.single()
		val crashedScan = scan.copy(
			probe = scan.probe!!.copy(
				outcome = Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.CRASHED,
				exitCode = 139,
				stderrSnippet = "SIGSEGV in C_FindObjects",
			),
			certificates = emptyList(),
		)
		val skippedScan = scan.copy(
			libraryPath = "/opt/pkcs11/other-pkcs11.so",
			probe = null,
			certificates = emptyList(),
		)
		coEvery { service.runDiagnostics(any()) } returns fixture.report.copy(
			probes = listOf(probe),
			rawNoLoginCertificates = listOf(crashedScan, skippedScan),
		)

		val result = Omnisign().test(listOf("diagnose", "pkcs11", "--unredacted"))
		val lines = result.stdout.lines()

		lines shouldContain "  ● ${fixture.libraryName} — ❌ COULD NOT START in 120 ms"
		lines shouldContain "    reason: java.io.IOException: CreateProcess error=206"
		lines.windowed(3) shouldContain listOf(
			"    ⚠️  --certs probe: 💥 CRASHED (exit 139) in 140 ms (pid 4243)",
			"    stderr:",
			"      SIGSEGV in C_FindObjects",
		)
		lines.windowed(2) shouldContain listOf(
			"  ● /opt/pkcs11/other-pkcs11.so",
			"    ⏭️  not probed — this library's probe in the Probes section above did not succeed",
		)
	}
})
