package cz.pizavo.omnisign.commands.diagnose

import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Candidate
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.CandidatesByLayer
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Environment
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.Identity
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.NoLoginEntry
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.NoLoginEnumeration
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.P11KitTruth
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.ProbeOutcome
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.RawNoLoginCert
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.RawNoLoginCertScan
import cz.pizavo.omnisign.data.service.Pkcs11DiagnosticsReport.TokenSummary

/**
 * The PKCS#11 diagnostic report of a made-up user whose home folder is [home] and whose PIV card holds a qualified
 * signing certificate and a self-signed one, with every kind of value [Pkcs11ReportRedactor] has to hide, in every
 * place it occurs.
 *
 * The certificate's label is the start of the token's label, so that the token's label, printed in a probe's error
 * output, shows whether the longer value is replaced first. The self-signed certificate's serial number has four
 * characters, the fewest a value replaced in error output may have, and its `CKA_ID` two, which error output keeps.
 * The library the user added with `config pkcs11 add` carries the name they gave it, [libraryName], into the merged
 * candidates and its probe, as the diagnostics service passes it on, and lies on a removable medium, which Linux
 * mounts in a folder named after the account, [userName], outside the home folder. The JVM runs as `java -jar` runs
 * the published JAR, whose manifest enables native access with no `--enable-native-access` on the command line.
 *
 * @param home The home folder most of the report's paths start with.
 */
class SensitivePkcs11Report(val home: String = "/home/jnovak") {
	val subject = "CN=Jana Nováková, SERIALNUMBER=PNOCZ-8001011234, O=Example s.r.o., C=CZ"
	val issuer = "CN=PostSignum Qualified CA 4, O=Česká pošta, s.p., C=CZ"
	val selfSignedSubject = "CN=Jana Test Root, C=CZ"
	val tokenLabel = "Jana Nováková (PIV)"
	val tokenSerial = "00A1B2C3D4E5"
	val certificateSerial = "4f2a9c11"
	val selfSignedSerial = "0a1f"
	val ckaId = "a1b2c3d4e5"
	val certificateLabel = "Jana Nováková"
	val userName = "jnovak"
	val libraryName = "Card of J. Novak"
	val library = "/media/$userName/TOKENS/opensc-pkcs11.so"
	val vendorLibrary = "$home/.local/lib/vendor-pkcs11.so"

	val hidden = listOf(
		"jnovak", "Jana", "Nováková", "Nov%C3%A1kov%C3%A1", "PNOCZ-8001011234", "Test Root",
		tokenSerial, certificateSerial, selfSignedSerial, ckaId, libraryName,
	)

	val report = Pkcs11DiagnosticsReport(
		environment = Environment(
			osName = "Linux",
			osArch = "amd64",
			osVersion = "6.8.0",
			jvmIs64Bit = true,
			javaVersion = "25.0.1",
			javaHome = "$home/.jdks/jbr-25.0.1",
			classpathChars = 4096,
			nativeAccessEnabled = true,
			nativeAccessFlagPresent = false,
			smartcardioOpened = true,
			probeTimeoutSeconds = 45,
		),
		candidatesByLayer = CandidatesByLayer(
			osNative = listOf(Candidate("opensc-pkcs11.so", "/usr/lib/x86_64-linux-gnu/opensc-pkcs11.so", true, 1024)),
			dropDir = listOf(
				Candidate("vendor-pkcs11.so", "$home/.local/share/omnisign/pkcs11/vendor-pkcs11.so", true, 2048),
			),
			userSupplied = listOf(Candidate(libraryName, library, true, 1024)),
		),
		mergedCandidates = listOf(Candidate(libraryName, library, true, 1024)),
		p11Kit = P11KitTruth(
			version = "0.25.5",
			pkgConfigProxyPath = "/usr/lib/x86_64-linux-gnu/p11-kit-proxy.so",
			listModulesOutput = listOf(
				"module: opensc",
				"    path: $library",
				"    token: $tokenLabel",
				"        uri: pkcs11:model=PKCS%2315%20emulated;manufacturer=piv_II;serial=$tokenSerial;" +
					"token=Jana%20Nov%C3%A1kov%C3%A1%20(PIV)",
				"        manufacturer: piv_II",
				"        serial-number: $tokenSerial",
			).joinToString("\n"),
			listTokensOutput = "token: $tokenLabel\n    serial-number: $tokenSerial",
		),
		pcscReaders = listOf("Alcor Micro AU9540 00 00"),
		probes = listOf(
			ProbeOutcome(
				name = libraryName,
				path = library,
				outcome = ProbeOutcome.Outcome.SUCCESS,
				totalMillis = 120,
				pid = 4242,
				exitCode = 0,
				stderrSnippet = "warning: token $tokenLabel, serial $tokenSerial, slot 0x01, " +
					"cached in $home/.cache/opensc",
				identities = listOf(Identity(label = tokenLabel, serialNumber = tokenSerial, slotId = 1)),
			),
		),
		tokens = listOf(
			TokenSummary(
				id = "pkcs11-$tokenSerial",
				name = tokenLabel,
				type = "PKCS11",
				path = library,
				requiresPin = true,
			),
		),
		noLoginEnumeration = listOf(
			NoLoginEnumeration(
				tokenName = tokenLabel,
				libraryPath = library,
				slotId = 1,
				loaded = true,
				error = null,
				entries = listOf(
					NoLoginEntry(
						alias = certificateLabel,
						isKeyEntry = true,
						isCertificateEntry = false,
						subjectDN = subject,
						issuerDN = issuer,
						serialNumber = certificateSerial,
					),
				),
			),
			NoLoginEnumeration(
				tokenName = tokenLabel,
				libraryPath = vendorLibrary,
				slotId = null,
				loaded = false,
				error = "CKR_GENERAL_ERROR reading certificate $selfSignedSerial of token $tokenSerial " +
					"with $vendorLibrary",
				entries = emptyList(),
			),
		),
		rawNoLoginCertificates = listOf(
			RawNoLoginCertScan(
				libraryPath = library,
				probe = ProbeOutcome(
					name = libraryName,
					path = library,
					outcome = ProbeOutcome.Outcome.SUCCESS,
					totalMillis = 140,
					pid = 4243,
					exitCode = 0,
					stderrSnippet = "warning: reading certificates of token $tokenLabel, serial $tokenSerial, " +
						"cached in $home/.cache/opensc",
					identities = emptyList(),
				),
				certificates = listOf(
					RawNoLoginCert(
						subjectDN = subject,
						issuerDN = issuer,
						serialNumber = certificateSerial,
						ckaId = ckaId,
						label = certificateLabel,
						slotId = 1,
					),
					RawNoLoginCert(
						subjectDN = selfSignedSubject,
						issuerDN = selfSignedSubject,
						serialNumber = selfSignedSerial,
						ckaId = "01",
						label = "",
						slotId = 1,
					),
				),
			),
		),
		totalElapsedMillis = 1500,
	)
}
