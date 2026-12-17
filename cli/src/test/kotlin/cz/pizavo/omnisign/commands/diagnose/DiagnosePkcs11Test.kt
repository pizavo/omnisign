package cz.pizavo.omnisign.commands.diagnose

import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsService
import io.kotest.core.spec.style.FunSpec
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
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
		result.stdout shouldContain fixture.library
		result.stdout shouldNotContain "shown as placeholders"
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
})
