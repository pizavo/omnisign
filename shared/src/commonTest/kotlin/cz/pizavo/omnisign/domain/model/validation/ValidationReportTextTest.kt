package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateField
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.DateFormat
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.time.Instant

/**
 * Verifies that [toPlainText] renders both per-signature and document-level timestamps, each list
 * numbered from one, and that a blank line separates the notice of a document without signatures
 * from the section after it. Only the detailed report names each signature and timestamp by the
 * identifier the raw DSS reports list it under. A
 * line break, a terminal's escape sequence or another control character in any value the report
 * takes from the document, its certificates or the validator shows as a `\u` escape on the value's
 * own line, while a certificate detail that spans lines keeps each line under its field.
 */
class ValidationReportTextTest : FunSpec({

	val cert = CertificateInfo(
		subjectDN = "CN=Signer",
		issuerDN = "CN=CA",
		serialNumber = "1",
		validFrom = Instant.parse("2025-01-01T00:00:00Z"),
		validTo = Instant.parse("2027-01-01T00:00:00Z"),
	)

	fun timestamp(type: String, tsa: String) = TimestampValidationResult(
		timestampId = "ts-$type",
		type = type,
		indication = ValidationIndication.TOTAL_PASSED,
		productionTime = Instant.parse("2026-02-02T12:00:00Z"),
		qualification = "QTSA",
		tsaSubjectDN = tsa,
	)

	val report = ValidationReport(
		documentName = "doc.pdf",
		validationTime = Instant.parse("2026-03-01T00:00:00Z"),
		overallResult = ValidationResult.VALID,
		signatures = listOf(
			SignatureValidationResult(
				signatureId = "sig-1",
				indication = ValidationIndication.TOTAL_PASSED,
				signedBy = "Alice",
				signatureLevel = "PAdES-BASELINE-LTA",
				signatureTime = Instant.parse("2026-02-01T09:00:00Z"),
				certificate = cert,
				timestamps = listOf(timestamp("Signature timestamp", "CN=Sig TSA")),
			),
		),
		timestamps = listOf(timestamp("Archive timestamp", "CN=Archive TSA")),
	)

	test("renders per-signature timestamps inside the signature block") {
		val text = report.toPlainText()
		text shouldContain "Timestamps (1):"
		text shouldContain "1. Signature timestamp"
		text shouldContain "CN=Sig TSA"
	}

	test("renders the document-level timestamps block") {
		val text = report.toPlainText()
		text shouldContain "── Document Timestamps ──"
		text shouldContain "Archive timestamp"
		text shouldContain "CN=Archive TSA"
	}

	test("includes timestamp production time and qualification for each entry") {
		val text = report.toPlainText()
		text shouldContain "Production time:"
		text shouldContain "QTSA"
	}

	test("numbers the timestamps of a signature and those of the document from one") {
		val lines = report.copy(
			signatures = listOf(
				report.signatures.single().copy(
					timestamps = listOf(
						timestamp("Signature timestamp", "CN=Sig TSA"),
						timestamp("Content timestamp", "CN=Content TSA"),
					),
				),
			),
			timestamps = listOf(
				timestamp("Archive timestamp", "CN=Archive TSA"),
				timestamp("Document timestamp", "CN=Document TSA"),
			),
		).toPlainText().lines()
		lines shouldContain "    1. Signature timestamp"
		lines shouldContain "    2. Content timestamp"
		lines shouldContain "  1. Archive timestamp"
		lines shouldContain "  2. Document timestamp"
	}

	test("opens each signature and timestamp with its DSS identifier in the detailed report only") {
		val signature = report.signatures.single()
		val identified = report.copy(
			signatures = listOf(signature, signature.copy(signatureId = "sig-2", timestamps = emptyList())),
		)

		val lines = identified.toPlainText(detailed = true).lines()

		/** The line of the detailed report right after [heading]. */
		fun after(heading: String) = lines[lines.indexOf(heading) + 1]

		assertSoftly {
			after("── Signature 1 of 2 ──") shouldBe "  ID:             sig-1"
			after("    1. Signature timestamp") shouldBe "      ID:              ts-Signature timestamp"
			after("── Signature 2 of 2 ──") shouldBe "  ID:             sig-2"
			after("  1. Archive timestamp") shouldBe "    ID:              ts-Archive timestamp"
			identified.toPlainText().lines().filter { it.trimStart().startsWith("ID:") } shouldBe emptyList()
		}
	}

	test("renders EU LOTL for a LOTL-backed timestamp") {
		val backed = report.copy(
			timestamps = listOf(timestamp("Archive timestamp", "CN=Archive TSA").copy(euLotlBacked = true)),
		)
		backed.toPlainText() shouldContain "EU LOTL:"
	}

	test("renders the revocation conclusion and method-aware fields per token") {
		val withRevocation = report.copy(
			signatures = listOf(
				report.signatures.first().copy(
					revocations = listOf(
						RevocationInfo(
							method = "OCSP",
							status = "GOOD",
							revoked = false,
							embedded = true,
							sealedByTimestamp = true,
							origin = "DSS_DICTIONARY",
							producedAt = Instant.parse("2026-02-01T09:00:00Z"),
						),
					),
				),
			),
		)

		val text = withRevocation.toPlainText()

		text shouldContain "Revocation:"
		text shouldContain "The signing certificate was not revoked as of"
		text shouldContain "Embedded in document, sealed by document timestamp"
		text shouldContain "Response produced:"
	}

	test("writes every date in the date format the caller passes") {
		/** Noon UTC of the ISO [date], which falls on that date from UTC−11 to UTC+11. */
		fun noon(date: String) = Instant.parse("${date}T12:00:00Z")

		/** A timestamp of [type] produced at noon of [date]. */
		fun stamp(type: String, date: String) = timestamp(type, "CN=$type TSA").copy(productionTime = noon(date))

		val dated = ValidationReport(
			documentName = "doc.pdf",
			validationTime = noon("2026-03-14"),
			overallResult = ValidationResult.VALID,
			signatures = listOf(
				report.signatures.single().copy(
					signatureTime = noon("2026-02-10"),
					certificate = cert.copy(validFrom = noon("2025-01-15"), validTo = noon("2027-01-15")),
					timestamps = listOf(stamp("Signature timestamp", "2026-02-11")),
					revocations = listOf(
						RevocationInfo(
							method = "OCSP",
							status = "GOOD",
							revoked = false,
							embedded = true,
							sealedByTimestamp = true,
							origin = "DSS_DICTIONARY",
							producedAt = noon("2026-02-10"),
							thisUpdate = noon("2026-02-09"),
							nextUpdate = noon("2026-02-16"),
						),
					),
				),
			),
			timestamps = listOf(stamp("Document timestamp", "2026-02-12")),
		)

		val lines = dated.toPlainText(dateFormat = DateFormat.ISO_8601).lines()

		/** The lines of the report that start with [prefix]. */
		fun line(prefix: String) = lines.filter { it.startsWith(prefix) }

		assertSoftly {
			line("Validation time: ").single() shouldContain "2026-03-14, "
			line("  Time:           ").single() shouldContain "2026-02-10, "
			line("    Valid from:   ").single() shouldBe "    Valid from:   2025-01-15"
			line("    Valid to:     ").single() shouldBe "    Valid to:     2027-01-15"
			line("    The signing certificate was not revoked as of ").single() shouldContain "2026-02-10, "
			line("    Response produced: ").single() shouldContain "2026-02-10, "
			line("    Status as of:      ").single() shouldContain "2026-02-09, "
			line("    Fresh until:       ").single() shouldContain "2026-02-16, "
			line("      Production time: ").single() shouldContain "2026-02-11, "
			line("    Production time: ").single() shouldContain "2026-02-12, "
			lines.joinToString("\n") shouldNotContain Regex("January|February|March")
		}
	}

	test("writes Unknown for every date the validation could not find") {
		val undated = report.copy(
			signatures = listOf(
				report.signatures.single().copy(
					signatureTime = null,
					certificate = cert.copy(validFrom = null, validTo = null),
					timestamps = listOf(timestamp("Signature timestamp", "CN=Sig TSA").copy(productionTime = null)),
					revocations = listOf(
						RevocationInfo(
							method = "OCSP",
							status = "GOOD",
							revoked = false,
							embedded = true,
							sealedByTimestamp = true,
							origin = "DSS_DICTIONARY",
							producedAt = Instant.parse("2026-02-10T12:00:00Z"),
						),
					),
				),
			),
			timestamps = listOf(timestamp("Archive timestamp", "CN=Archive TSA").copy(productionTime = null)),
		)

		val lines = undated.toPlainText().lines()

		lines.filter { it.endsWith("Unknown") } shouldBe listOf(
			"  Time:           Unknown",
			"    Valid from:   Unknown",
			"    Valid to:     Unknown",
			"      Production time: Unknown",
			"    Production time: Unknown",
		)
		lines shouldContain "    The signing certificate had an undetermined revocation status, " +
			"because the time of the signature is unknown."
	}

	test("a notice about the whole report stands between the header and the first signature") {
		val notice = LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE)
		val text = report.copy(notices = listOf(notice)).toPlainText()

		text shouldContain "Overall result:  VALID\n\n⚠ ${notice.english()}\n\n── Signature 1 of 1 ──"
		report.toPlainText() shouldContain "Overall result:  VALID\n\n── Signature 1 of 1 ──"
	}

	test("keeps a blank line between the notice of no signatures and the section after it") {
		val unsigned = report.copy(overallResult = ValidationResult.NO_SIGNATURES, signatures = emptyList())
		val tlWarningsOnly = unsigned.copy(
			timestamps = emptyList(),
			tlWarnings = listOf(LocalizableText.Literal("Could not refresh 1 trusted list (eidas.gov.ie).")),
		)

		unsigned.toPlainText() shouldContain "No signatures found in the document.\n\n── Document Timestamps ──"
		tlWarningsOnly.toPlainText() shouldContain "No signatures found in the document.\n\n── Trusted List Warnings ──"
	}

	test("renders qualification and informational messages") {
		val withMessages = report.copy(
			signatures = listOf(
				report.signatures.first().copy(
					qualificationErrors = listOf("qual-err"),
					qualificationWarnings = listOf("qual-warn"),
					infos = listOf("an-info"),
					qualificationInfos = listOf("qual-info"),
				),
			),
		)

		val text = withMessages.toPlainText()

		text shouldContain "Qualification Errors:"
		text shouldContain "qual-err"
		text shouldContain "Qualification Warnings:"
		text shouldContain "Information:"
		text shouldContain "an-info"
		text shouldContain "Qualification Information:"
		text shouldContain "qual-info"
	}

	test("renders the certificate chain with roles and trust sources, expanding detail only when detailed") {
		val chained = report.copy(
			signatures = listOf(
				report.signatures.first().copy(
					certificate = cert.copy(
						chain = listOf(
							CertificateChainLink(
								commonName = "Leaf Signer",
								subjectDN = "CN=Leaf Signer",
								selfSigned = false,
								trustedVia = emptyList(),
								details = listOf(
									CertificateDetailSection("Extensions", listOf(CertificateField("Custom Extension", "critical-value"))),
								),
								der = byteArrayOf(1),
							),
							CertificateChainLink(
								commonName = "Trust Root",
								subjectDN = "CN=Trust Root",
								selfSigned = true,
								trustedVia = listOf(CertificateTrustSource.TrustedList("EU LOTL")),
								details = listOf(
									CertificateDetailSection("Subject", listOf(CertificateField("CN", "Trust Root"))),
								),
								der = byteArrayOf(2),
							),
						),
					),
				),
			),
		)

		val summary = chained.toPlainText()
		summary shouldContain "Certificate chain:"
		summary shouldContain "Signing certificate: Leaf Signer"
		summary shouldContain "Root CA: Trust Root [trusted via EU LOTL]"
		summary shouldNotContain "Custom Extension"

		val detailed = chained.toPlainText(detailed = true)
		detailed shouldContain "Custom Extension"
		detailed shouldContain "critical-value"
	}

	test("writes a line break or an escape sequence in a value as an escape, on the value's own line") {
		val forged = report.copy(
			signatures = listOf(
				report.signatures.first().copy(
					signedBy = "Alice\n  Trust tier:     Qualified electronic signature",
					signatureLevel = "PAdES-BASELINE-B\u001B[1A\u001B[2K",
				),
			),
		)

		val text = forged.toPlainText()

		text shouldContain "  Signed by:      Alice\\u000a  Trust tier:     Qualified electronic signature\n"
		text shouldContain "  Level:          PAdES-BASELINE-B\\u001b[1A\\u001b[2K\n"
		text.lines().none { it.trimStart().startsWith("Trust tier:") } shouldBe true
		text shouldNotContain "\u001B"
	}

	test("keeps the lines of a certificate detail under its field, each written with escapes") {
		val link = CertificateChainLink(
			commonName = "Leaf",
			subjectDN = "CN=Leaf",
			selfSigned = false,
			trustedVia = emptyList(),
			details = listOf(
				CertificateDetailSection(
					"Extensions",
					listOf(CertificateField("1.2.3.4", "SEQUENCE\n    UTF8String: a\u001B[2Kb\r")),
				),
			),
			der = byteArrayOf(1),
		)
		val chained = report.copy(
			signatures = listOf(report.signatures.first().copy(certificate = cert.copy(chain = listOf(link)))),
		)

		chained.toPlainText(detailed = true) shouldContain
			"        1.2.3.4: SEQUENCE\n" + " ".repeat(14) + "UTF8String: a\\u001b[2Kb\\u000d\n"
	}

	test("no value the report takes from the document, its certificates or the validator starts a line of its own") {
		val forge = "x\nFORGED"
		val link = CertificateChainLink(
			commonName = forge,
			subjectDN = forge,
			selfSigned = false,
			trustedVia = listOf(CertificateTrustSource.TrustedList(forge)),
			details = listOf(CertificateDetailSection(forge, listOf(CertificateField(forge, "value")))),
			der = byteArrayOf(1),
		)
		val forgedTimestamp = TimestampValidationResult(
			timestampId = forge,
			type = forge,
			indication = ValidationIndication.TOTAL_PASSED,
			subIndication = forge,
			productionTime = Instant.parse("2026-02-02T12:00:00Z"),
			qualification = forge,
			tsaSubjectDN = forge,
			errors = listOf(LocalizableText.Literal(forge)),
			warnings = listOf(LocalizableText.Literal(forge)),
			infos = listOf(forge),
			qualificationErrors = listOf(forge),
			qualificationWarnings = listOf(forge),
			qualificationInfos = listOf(forge),
			chain = listOf(link),
		)
		val forgedSignature = SignatureValidationResult(
			signatureId = forge,
			indication = ValidationIndication.TOTAL_PASSED,
			subIndication = forge,
			errors = listOf(LocalizableText.Literal(forge)),
			warnings = listOf(LocalizableText.Literal(forge)),
			infos = listOf(forge),
			qualificationErrors = listOf(forge),
			qualificationWarnings = listOf(forge),
			qualificationInfos = listOf(forge),
			signedBy = forge,
			signatureLevel = forge,
			signatureTime = Instant.parse("2026-02-01T09:00:00Z"),
			certificate = cert.copy(
				subjectDN = forge,
				issuerDN = forge,
				serialNumber = forge,
				keyUsages = listOf(forge),
				publicKeyAlgorithm = forge,
				sha256Fingerprint = forge,
				chain = listOf(link),
			),
			signatureQualification = forge,
			hashAlgorithm = forge,
			encryptionAlgorithm = forge,
			timestamps = listOf(forgedTimestamp),
			revocations = listOf(
				RevocationInfo(
					method = forge,
					status = forge,
					revoked = false,
					embedded = true,
					sealedByTimestamp = false,
					origin = forge,
					sourceUrl = forge,
					producedAt = Instant.parse("2026-02-01T09:00:00Z"),
					reason = forge,
				),
			),
		)
		val forged = ValidationReport(
			documentName = forge,
			validationTime = Instant.parse("2026-03-01T00:00:00Z"),
			overallResult = ValidationResult.INVALID,
			signatures = listOf(forgedSignature),
			timestamps = listOf(forgedTimestamp),
			tlWarnings = listOf(LocalizableText.Literal(forge)),
			notices = listOf(LocalizableText.Literal(forge)),
		)

		val text = forged.toPlainText(detailed = true)

		text shouldContain "x\\u000aFORGED"
		text.lines().filter { it.trimStart().startsWith("FORGED") } shouldBe emptyList()
	}
})
