package cz.pizavo.omnisign.commands.diagnose

import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Candidate
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Identity
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.P11KitTruth
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.ProbeOutcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

/**
 * Behavioral tests for [Pkcs11ReportRedactor], which hides what could identify the user or their card in the report
 * `diagnose pkcs11` prints, so that the report can go into a public bug report.
 *
 * [SensitivePkcs11Report] puts a made-up qualified certificate, a self-signed one and the PIV card that carries them
 * into every section of the report. The values that identify them must be gone from the redacted report, while equal
 * values still share a placeholder, the issuing certificate authority stays readable, and what troubleshooting needs,
 * such as the names of libraries the user did not name, readers, slots and timings, is kept. Folders the environment
 * names outside the home folder are tested with a redactor given them, the others with one given none, so that the
 * folders of the machine that runs the tests change nothing.
 */
class Pkcs11ReportRedactorTest : FunSpec({

	val fixture = SensitivePkcs11Report()
	val redactor = Pkcs11ReportRedactor(fixture.home, emptyMap())
	val redacted = redactor.redact(fixture.report)
	val entry = redacted.noLoginEnumeration.first().entries.single()
	val (signing, selfSigned) = redacted.rawNoLoginCertificates.single().certificates

	test("leaves none of the values that identify the user or the card in the report") {
		val text = redacted.toString()

		fixture.hidden.forEach { text shouldNotContain it }
	}

	test("gives equal values one placeholder and numbers different ones in the order they come") {
		entry.alias shouldBe "[label 1]"
		entry.subjectDN shouldBe "[subject 1]"
		entry.serialNumber shouldBe "[certificate serial 1]"
		signing.label shouldBe "[label 1]"
		signing.subjectDN shouldBe "[subject 1]"
		signing.serialNumber shouldBe "[certificate serial 1]"
		signing.ckaId shouldBe "[CKA_ID 1]"
		selfSigned.subjectDN shouldBe "[subject 2]"
		selfSigned.serialNumber shouldBe "[certificate serial 2]"
		selfSigned.ckaId shouldBe "[CKA_ID 2]"
	}

	test("hides the token's label and serial number, also in the token's id") {
		redacted.probes.single().identities.single() shouldBe Identity("[token 1]", "[token serial 1]", 1)
		redacted.tokens.single().id shouldBe "pkcs11-[token serial 1]"
		redacted.tokens.single().name shouldBe "[token 1]"
		redacted.noLoginEnumeration.map { it.tokenName } shouldBe listOf("[token 1]", "[token 1]")
	}

	test("keeps the issuer, which names the certificate authority, unless the certificate is self-signed") {
		entry.issuerDN shouldBe fixture.issuer
		signing.issuerDN shouldBe fixture.issuer
		selfSigned.issuerDN shouldBe "[subject 2]"
	}

	test("leaves a blank value as it is, since a missing value is worth seeing") {
		val probe = fixture.report.probes.single()
		val report = fixture.report.copy(probes = listOf(probe.copy(identities = listOf(Identity(" ", "", 1)))))

		selfSigned.label shouldBe ""
		redactor.redact(report).probes.single().identities.single() shouldBe Identity(" ", "", 1)
	}

	test("keeps error output as it is when the report holds nothing to hide") {
		val probe = fixture.report.probes.single()
		val report = fixture.report.copy(
			p11Kit = null,
			probes = listOf(probe.copy(identities = emptyList(), stderrSnippet = "C_Initialize failed: 0x00000005")),
			tokens = emptyList(),
			noLoginEnumeration = emptyList(),
			rawNoLoginCertificates = emptyList(),
		)

		redactor.redact(report).probes.single().stderrSnippet shouldBe "C_Initialize failed: 0x00000005"
	}

	test("shows the home folder as ~ in every path and keeps the paths outside it") {
		val library = "~/.local/lib/opensc-pkcs11.so"

		redacted.environment.javaHome shouldBe "~/.jdks/jbr-25.0.1"
		redacted.candidatesByLayer.osNative.single().path shouldBe "/usr/lib/x86_64-linux-gnu/opensc-pkcs11.so"
		redacted.candidatesByLayer.dropDir.single().path shouldBe "~/.local/share/omnisign/pkcs11/vendor-pkcs11.so"
		redacted.candidatesByLayer.userSupplied.single().path shouldBe library
		redacted.mergedCandidates.single().path shouldBe library
		redacted.probes.single().path shouldBe library
		redacted.tokens.single().path shouldBe library
		redacted.noLoginEnumeration.map { it.libraryPath } shouldBe listOf(library, "~/.local/lib/vendor-pkcs11.so")
		redacted.rawNoLoginCertificates.single().libraryPath shouldBe library
	}

	test("replaces the token's label and serial number in the p11-kit listings, in a PKCS#11 URI as well") {
		val p11Kit = redacted.p11Kit.shouldNotBeNull()

		p11Kit.listModulesOutput shouldBe listOf(
			"module: opensc",
			"    path: ~/.local/lib/opensc-pkcs11.so",
			"    token: [token 1]",
			"        uri: pkcs11:model=PKCS%2315%20emulated;manufacturer=piv_II;" +
				"serial=[token serial 1];token=[token 1]",
			"        manufacturer: piv_II",
			"        serial-number: [token serial 1]",
		).joinToString("\n")
		p11Kit.listTokensOutput shouldBe "token: [token 1]\n    serial-number: [token serial 1]"
		p11Kit.version shouldBe "0.25.5"
	}

	test("replaces the hidden values in error output, a longer one before one it starts with, but not short ones") {
		redacted.probes.single().stderrSnippet shouldBe
			"warning: token [token 1], serial [token serial 1], slot 0x01, cached in ~/.cache/opensc"
		redacted.noLoginEnumeration[1].error shouldBe
			"CKR_GENERAL_ERROR reading certificate [certificate serial 2] of token [token serial 1] " +
			"with ~/.local/lib/vendor-pkcs11.so"
	}

	test("still hides a PKCS#11 URI attribute whose percent-encoding is broken") {
		val report = fixture.report.copy(
			p11Kit = P11KitTruth(null, null, null, "uri: pkcs11:token=Jana%E;serial=${fixture.tokenSerial}"),
		)

		redactor.redact(report).p11Kit?.listTokensOutput shouldBe "uri: pkcs11:token=[token 2];serial=[token serial 1]"
	}

	test("numbers each report's placeholders afresh") {
		val scan = fixture.report.rawNoLoginCertificates.single()
		val reordered = fixture.report.copy(
			noLoginEnumeration = emptyList(),
			rawNoLoginCertificates = listOf(scan.copy(certificates = scan.certificates.reversed())),
		)

		redactor.redact(reordered).rawNoLoginCertificates.single().certificates.map { it.subjectDN } shouldBe
			listOf("[subject 1]", "[subject 2]")
	}

	test("shows the names the user gave libraries as placeholders wherever the library appears, but not in free text") {
		val probe = fixture.report.probes.single()
		val layers = fixture.report.candidatesByLayer
		val report = fixture.report.copy(
			candidatesByLayer = layers.copy(userSupplied = listOf(Candidate("Token", fixture.library, true, 1))),
			probes = listOf(probe.copy(stderrSnippet = "Token not present")),
		)

		redacted.candidatesByLayer.userSupplied.single().name shouldBe "[library 1]"
		redacted.mergedCandidates.single().name shouldBe "[library 1]"
		redacted.probes.single().name shouldBe "[library 1]"
		redactor.redact(report).probes.single().stderrSnippet shouldBe "Token not present"
	}

	test("replaces the hidden values in error output whatever their case") {
		val probe = fixture.report.probes.single()
		val report = fixture.report.copy(
			probes = listOf(probe.copy(stderrSnippet = "object A1B2C3D4E5 on JANA NOVÁKOVÁ (PIV)")),
		)

		redactor.redact(report).probes.single().stderrSnippet shouldBe "object [CKA_ID 1] on [token 1]"
	}

	test("replaces a longer value before a shorter one it starts with, whichever the report names first") {
		val probe = fixture.report.probes.single()
		val report = fixture.report.copy(
			probes = listOf(
				probe.copy(
					identities = listOf(Identity("Jana", fixture.tokenSerial, 1)),
					stderrSnippet = "holder Jana Nováková, card Jana",
				),
			),
		)

		redactor.redact(report).probes.single().stderrSnippet shouldBe "holder [label 1], card [token 1]"
	}

	test("shows a folder the environment names outside the home folder by its variable, as on a roaming profile") {
		val windows = Pkcs11ReportRedactor(
			"""C:\Users\jnovak""",
			mapOf(
				"APPDATA" to """\\fileserver\profiles\jnovak\AppData\Roaming""",
				"LOCALAPPDATA" to """C:\Users\jnovak\AppData\Local""",
				"TEMP" to """C:\Users\JANANO~1\AppData\Local\Temp""",
				"TMP" to """C:\""",
			),
		)
		val probe = fixture.report.probes.single()
		val roaming = """\\fileserver\profiles\jnovak\AppData\Roaming\omnisign\vendor.dll"""
		val temp = """C:\Users\JANANO~1\AppData\Local\Temp\p11\x.dll"""
		val report = fixture.report.copy(
			mergedCandidates = listOf(
				Candidate("vendor.dll", roaming, true, 1),
				Candidate("local.dll", """C:\Users\jnovak\AppData\Local\local.dll""", true, 1),
				Candidate("system.dll", """C:\Program Files\system.dll""", true, 1),
			),
			probes = listOf(probe.copy(stderrSnippet = "cannot load $temp")),
		)

		val hidden = windows.redact(report)

		hidden.mergedCandidates.map { it.path } shouldBe listOf(
			"""%APPDATA%\omnisign\vendor.dll""",
			"""~\AppData\Local\local.dll""",
			"""C:\Program Files\system.dll""",
		)
		hidden.probes.single().stderrSnippet shouldBe """cannot load %TEMP%\p11\x.dll"""
	}

	test("hides the home folder first when a folder the environment names holds it, so no part of it is left") {
		val windows = Pkcs11ReportRedactor("""C:\Users\jnovak""", mapOf("TEMP" to """C:\Users"""))
		val report = fixture.report.copy(
			mergedCandidates = listOf(
				Candidate("a.dll", """C:\Users\jnovak\a.dll""", true, 1),
				Candidate("b.dll", """C:\Users\Public\b.dll""", true, 1),
			),
		)

		windows.redact(report).mergedCandidates.map { it.path } shouldBe
			listOf("""~\a.dll""", """%TEMP%\Public\b.dll""")
	}

	test("shows the provider a failed enumeration names by its token's placeholder, not by the label it carries") {
		val result = fixture.report.noLoginEnumeration.first()
		val provider = "SunPKCS11-OmniSignNoLogin-Jana_Nov_kov___PIV_-7f3a2b1c"
		val error = "no such algorithm: PKCS11 for provider $provider"
		val report = fixture.report.copy(
			noLoginEnumeration = listOf(result.copy(loaded = false, entries = emptyList(), error = error)),
		)

		redactor.redact(report).noLoginEnumeration.single().error shouldBe
			"no such algorithm: PKCS11 for provider SunPKCS11-OmniSignNoLogin-[token 1]"
	}

	test("hides a Windows home folder whatever its case and separators, but not a longer name it begins") {
		val windows = Pkcs11ReportRedactor("""C:\Users\JNovak\""", emptyMap())
		val report = fixture.report.copy(
			environment = fixture.report.environment.copy(javaHome = """c:/users/jnovak\.jdks\jbr-25"""),
			mergedCandidates = listOf(
				Candidate("a.dll", """C:\Users\JNovak\AppData\Roaming\omnisign\pkcs11\a.dll""", true, 1),
				Candidate("b.dll", """C:\Users\JNovakova\b.dll""", true, 1),
			),
		)

		val hidden = windows.redact(report)

		hidden.environment.javaHome shouldBe """~\.jdks\jbr-25"""
		hidden.mergedCandidates.map { it.path } shouldBe
			listOf("""~\AppData\Roaming\omnisign\pkcs11\a.dll""", """C:\Users\JNovakova\b.dll""")
	}

	test("hides nothing when the home folder has fewer than two names, such as a drive, the root or /root") {
		val report = fixture.report.copy(
			environment = fixture.report.environment.copy(javaHome = "/root/jdk"),
			mergedCandidates = listOf(Candidate("a.dll", """C:\Program Files\a.dll""", true, 1)),
		)

		Pkcs11ReportRedactor("/", emptyMap()).redact(report).environment.javaHome shouldBe "/root/jdk"
		Pkcs11ReportRedactor("/root", emptyMap()).redact(report).environment.javaHome shouldBe "/root/jdk"
		Pkcs11ReportRedactor("""C:\""", emptyMap()).redact(report).mergedCandidates.single().path shouldBe
			"""C:\Program Files\a.dll"""
	}

	test("by default hides the home folder of whoever runs it") {
		val home = System.getProperty("user.home")
		val report = fixture.report.copy(environment = fixture.report.environment.copy(javaHome = "$home/jdk"))

		Pkcs11ReportRedactor().redact(report).environment.javaHome shouldBe "~/jdk"
	}

	test("keeps the names of libraries the user did not name, readers, slots, outcomes and timings") {
		val probe = redacted.probes.single()

		redacted.candidatesByLayer.osNative.single().name shouldBe "opensc-pkcs11.so"
		redacted.candidatesByLayer.dropDir.single().name shouldBe "vendor-pkcs11.so"
		redacted.pcscReaders shouldBe listOf("Alcor Micro AU9540 00 00")
		probe.outcome shouldBe ProbeOutcome.Outcome.SUCCESS
		probe.totalMillis shouldBe 120L
		probe.pid shouldBe 4242L
		redacted.rawNoLoginCertificates.single().certificates.map { it.slotId } shouldBe listOf(1L, 1L)
		redacted.totalElapsedMillis shouldBe 1500L
	}
})
