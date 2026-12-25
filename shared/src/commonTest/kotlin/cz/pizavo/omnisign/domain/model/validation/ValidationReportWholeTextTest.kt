package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateField
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.time.Instant

/** The nine key usages of X.509 under the names DSS gives them, and one it does not have. */
private val KEY_USAGES = listOf(
	"DIGITAL_SIGNATURE", "NON_REPUDIATION", "KEY_ENCIPHERMENT", "DATA_ENCIPHERMENT", "KEY_AGREEMENT", "KEY_CERT_SIGN",
	"CRL_SIGN", "ENCIPHER_ONLY", "DECIPHER_ONLY", "OTHER_USAGE",
)

/**
 * Verifies that [toPlainText] writes the text report of the CLI to the letter: every heading, label, column, blank
 * line and message of a report that has everything a report can have, in the plain and in the detailed form, and of
 * a report on a document without signatures. Scripts read this text, so a change to it has to be meant. The dates
 * are those the formatter gives, as they depend on the time zone of the machine.
 *
 * For a report in another language, every heading, label and message of the same report comes from the function the
 * caller passes, the values stay in a column, and every date is in the caller's language.
 */
class ValidationReportWholeTextTest : FunSpec({

	val bestTime = Instant.parse("2026-02-01T09:00:00Z")
	val earlier = Instant.parse("2026-01-31T09:00:00Z")
	val later = Instant.parse("2026-03-01T00:00:00Z")
	val validFrom = Instant.parse("2025-01-01T12:00:00Z")
	val validTo = Instant.parse("2027-01-01T12:00:00Z")

	val storeUnreadable = "The trust store could not be read, so this report was made without the trusted " +
		"certificates it holds. A signature or timestamp that relies on one of them counts as not trusted here."
	val timestampDistrusted = "Timestamp distrusted by policy: its trust anchor is trusted as a certificate " +
		"authority only, not for timestamping"
	val notRefreshed = "Could not refresh 1 trusted list (eidas.gov.ie). Qualification assessment for " +
		"certificates from these sources may be incomplete."
	val lotlUnavailable = "The EU list of trusted lists (LOTL) could not be downloaded, so a signature or " +
		"timestamp could not be checked against EU trust. Reconnect and refresh the trusted lists, then re-validate."

	/** A link of a chain, whose detail dump has one value of a line and one of two. */
	fun link(commonName: String, vararg trustedVia: CertificateTrustSource) = CertificateChainLink(
		commonName = commonName,
		subjectDN = "CN=$commonName",
		selfSigned = commonName == "Root",
		trustedVia = trustedVia.toList(),
		details = listOf(
			CertificateDetailSection(
				"General",
				listOf(CertificateField("Version", "3"), CertificateField("Extension", "SEQUENCE\n  INTEGER 1")),
			),
		),
		der = ByteArray(0),
	)

	val signatureTimestamp = TimestampValidationResult(
		timestampId = "T-1",
		type = "Signature timestamp",
		indication = ValidationIndication.TOTAL_PASSED,
		productionTime = bestTime,
		qualification = "QTSA",
		tsaSubjectDN = "CN=TSA",
		euLotlBacked = true,
		errors = listOf(LocalizableText.Literal("A timestamp error of DSS.")),
		warnings = listOf(
			LocalizableText.Literal("A timestamp warning of DSS."),
			LocalizableText.of(MessageKey.VALIDATION_TIMESTAMP_POLICY_UNTRUSTED),
		),
		infos = listOf("A timestamp note of DSS."),
		qualificationErrors = listOf("A timestamp qualification error of DSS."),
		qualificationWarnings = listOf("A timestamp qualification warning of DSS."),
		qualificationInfos = listOf("A timestamp qualification note of DSS."),
		chain = listOf(link("TSA"), link("TSA CA", CertificateTrustSource.TrustedList("EU LOTL"))),
	)

	val rich = ValidationReport(
		documentName = "contract.pdf",
		validationTime = later,
		overallResult = ValidationResult.VALID,
		signatures = listOf(
			SignatureValidationResult(
				signatureId = "S-1",
				indication = ValidationIndication.TOTAL_PASSED,
				errors = listOf(LocalizableText.Literal("An error of DSS.")),
				warnings = listOf(
					LocalizableText.Literal("A warning of DSS."),
					LocalizableText.of(MessageKey.VALIDATION_HASH_DISABLED, "SHA1"),
				),
				infos = listOf("A note of DSS."),
				qualificationErrors = listOf("A qualification error of DSS."),
				qualificationWarnings = listOf("A qualification warning of DSS."),
				qualificationInfos = listOf("A qualification note of DSS."),
				signedBy = "Alice",
				signatureLevel = "PAdES-BASELINE-LTA",
				signatureTime = bestTime,
				certificate = CertificateInfo(
					subjectDN = "CN=Alice",
					issuerDN = "CN=Sub CA",
					serialNumber = "42",
					validFrom = validFrom,
					validTo = validTo,
					keyUsages = KEY_USAGES,
					publicKeyAlgorithm = "RSA",
					sha256Fingerprint = "7D:1E",
					chain = listOf(
						link("Alice"),
						link("Sub CA", CertificateTrustSource.TrustedList(null)),
						link("Root", CertificateTrustSource.GlobalStore, CertificateTrustSource.ProfileStore("work")),
					),
				),
				signatureQualification = "QESig",
				trustTier = SignatureTrustTier.QUALIFIED_QSCD,
				euLotlBacked = true,
				hashAlgorithm = "SHA256",
				encryptionAlgorithm = "RSA",
				timestamps = listOf(
					signatureTimestamp,
					TimestampValidationResult(
						timestampId = "T-2",
						type = "Content timestamp",
						indication = ValidationIndication.INDETERMINATE,
						subIndication = "NO_CERTIFICATE_CHAIN_FOUND",
					),
				),
				revocations = listOf(
					RevocationInfo(
						method = "OCSP", status = "GOOD", revoked = false, embedded = false, sealedByTimestamp = false,
						origin = "EXTERNAL", sourceUrl = "http://ocsp.example.com", producedAt = later,
						thisUpdate = bestTime, nextUpdate = validTo, accepted = false,
					),
					RevocationInfo(
						method = "CRL", status = "GOOD", revoked = false, embedded = true, sealedByTimestamp = true,
						origin = "DSS_DICTIONARY", thisUpdate = bestTime, nextUpdate = later, accepted = true,
					),
				),
			),
			SignatureValidationResult(
				signatureId = "S-2",
				indication = ValidationIndication.TOTAL_FAILED,
				subIndication = "REVOKED",
				signedBy = "Bob",
				signatureLevel = "PAdES-BASELINE-B",
				certificate = CertificateInfo(subjectDN = "CN=Bob", issuerDN = "CN=CA", serialNumber = "43"),
				trustTier = SignatureTrustTier.QUALIFIED,
				revocations = listOf(
					RevocationInfo(
						method = "CRL", status = "REVOKED", revoked = true, embedded = true, sealedByTimestamp = false,
						origin = "DSS_DICTIONARY", revocationDate = earlier, reason = "KEY_COMPROMISE", accepted = true,
					),
				),
			),
		),
		timestamps = listOf(
			TimestampValidationResult(
				timestampId = "T-3",
				type = "Archive timestamp",
				indication = ValidationIndication.TOTAL_FAILED,
				productionTime = later,
			),
			TimestampValidationResult(
				timestampId = "T-4",
				type = "Document timestamp",
				indication = ValidationIndication.TOTAL_PASSED,
				productionTime = later,
				tsaSubjectDN = "CN=TSA",
			),
		),
		tlWarnings = listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "1 trusted list", "eidas.gov.ie"),
			LocalizableText.of(MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE),
		),
		notices = listOf(
			LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE),
			LocalizableText.Literal("Something DSS says of the document as a whole."),
		),
	)

	test("the plain report of a document that has everything reads the same to the letter") {
		rich.toPlainText() shouldBe """
			OmniSign — Validation Report
			════════════════════════════════════════
			Document:        contract.pdf
			Validation time: ${later.formatDateTime()}
			Overall result:  VALID
			Trust tier:      Qualified

			⚠ $storeUnreadable
			⚠ Something DSS says of the document as a whole.

			── Signature 1 of 2 ──
			  Indication:     TOTAL_PASSED
			  Signed by:      Alice
			  Level:          PAdES-BASELINE-LTA
			  Time:           ${bestTime.formatDateTime()}
			  Qualification:  QESig
			  Trust tier:     Qualified
			  EU LOTL:        Yes
			  Hash algorithm: SHA256
			  Encryption:     RSA
			  Errors:
			    • An error of DSS.
			  Warnings:
			    • A warning of DSS.
			    • Hash algorithm SHA1 is disabled in your configuration
			  Qualification Errors:
			    • A qualification error of DSS.
			  Qualification Warnings:
			    • A qualification warning of DSS.
			  Information:
			    • A note of DSS.
			  Qualification Information:
			    • A qualification note of DSS.
			    • The private key resides in a QSCD at (best) signing time.

			  Certificate:
			    Subject:      CN=Alice
			    Issuer:       CN=Sub CA
			    Serial:       42
			    Valid from:   ${validFrom.formatDate()}
			    Valid to:     ${validTo.formatDate()}
			    Key usages:   ${KEY_USAGES.joinToString(", ")}
			    Public key:   RSA
			    SHA-256:      7D:1E
			  Certificate chain:
			    Root CA: Root [trusted via Global trust store, Profile: work]
			    Intermediate CA: Sub CA [trusted via Trusted list]
			    Signing certificate: Alice

			  Revocation:
			    The signing certificate was not revoked as of ${bestTime.formatDateTime()}.

			    Status:                 GOOD
			    Accepted by validation: No
			    Method:                 OCSP
			    Source:                 Retrieved online during validation
			    Responder:              http://ocsp.example.com
			    Response produced:      ${later.formatDateTime()}
			    Status as of:           ${bestTime.formatDateTime()}
			    Fresh until:            ${validTo.formatDateTime()}

			    Status:                 GOOD
			    Method:                 CRL
			    Source:                 Embedded in document, sealed by document timestamp
			    CRL issued:             ${bestTime.formatDateTime()}
			    Next CRL by:            ${later.formatDateTime()}

			  Timestamps (2):
			    1. Signature timestamp
			      Indication:      TOTAL_PASSED
			      Production time: ${bestTime.formatDateTime()}
			      Qualification:   QTSA
			      TSA:             CN=TSA
			      EU LOTL:         Yes
			      Certificate chain:
			        Certificate Authority: TSA CA [trusted via EU LOTL]
			        Timestamp certificate: TSA
			      Errors:
			        • A timestamp error of DSS.
			      Warnings:
			        • A timestamp warning of DSS.
			        • $timestampDistrusted
			      Qualification Errors:
			        • A timestamp qualification error of DSS.
			      Qualification Warnings:
			        • A timestamp qualification warning of DSS.
			      Information:
			        • A timestamp note of DSS.
			      Qualification Information:
			        • A timestamp qualification note of DSS.
			    2. Content timestamp
			      Indication:      INDETERMINATE
			      Sub-indication:  NO_CERTIFICATE_CHAIN_FOUND
			      Production time: Unknown

			── Signature 2 of 2 ──
			  Indication:     TOTAL_FAILED
			  Sub-indication: REVOKED
			  Signed by:      Bob
			  Level:          PAdES-BASELINE-B
			  Time:           Unknown
			  Trust tier:     Recognized

			  Certificate:
			    Subject:      CN=Bob
			    Issuer:       CN=CA
			    Serial:       43
			    Valid from:   Unknown
			    Valid to:     Unknown

			  Revocation:
			    The signing certificate was revoked, and the time of the signature is unknown.

			    Status:     REVOKED
			    Method:     CRL
			    Source:     Embedded in document (not timestamp-protected)
			    Revoked on: ${earlier.formatDateTime()}
			    Reason:     KEY_COMPROMISE

			── Document Timestamps ──
			  1. Archive timestamp
			    Indication:      TOTAL_FAILED
			    Production time: ${later.formatDateTime()}

			  2. Document timestamp
			    Indication:      TOTAL_PASSED
			    Production time: ${later.formatDateTime()}
			    TSA:             CN=TSA

			── Trusted List Warnings ──
			  ⚠ $notRefreshed
			  ⚠ $lotlUnavailable
		""".trimIndent() + "\n"
	}

	test("the detailed report adds each identifier and each certificate's dump, and nothing else") {
		rich.copy(
			signatures = listOf(
				SignatureValidationResult(
					signatureId = "S-1",
					indication = ValidationIndication.INDETERMINATE,
					signedBy = "Alice",
					signatureLevel = "PAdES-BASELINE-T",
					signatureTime = bestTime,
					certificate = CertificateInfo(
						subjectDN = "CN=Alice",
						issuerDN = "CN=Root",
						serialNumber = "42",
						validFrom = validFrom,
						validTo = validTo,
						chain = listOf(link("Alice"), link("Root", CertificateTrustSource.GlobalStore)),
					),
					timestamps = listOf(signatureTimestamp),
				),
			),
			overallResult = ValidationResult.INDETERMINATE,
			tlWarnings = emptyList(),
			notices = emptyList(),
		).toPlainText(detailed = true) shouldBe """
			OmniSign — Validation Report
			════════════════════════════════════════
			Document:        contract.pdf
			Validation time: ${later.formatDateTime()}
			Overall result:  INDETERMINATE

			── Signature 1 of 1 ──
			  ID:             S-1
			  Indication:     INDETERMINATE
			  Signed by:      Alice
			  Level:          PAdES-BASELINE-T
			  Time:           ${bestTime.formatDateTime()}

			  Certificate:
			    Subject:      CN=Alice
			    Issuer:       CN=Root
			    Serial:       42
			    Valid from:   ${validFrom.formatDate()}
			    Valid to:     ${validTo.formatDate()}
			  Certificate chain:
			    Root CA: Root [trusted via Global trust store]
			      General:
			        Version: 3
			        Extension: SEQUENCE
			            INTEGER 1
			    Signing certificate: Alice
			      General:
			        Version: 3
			        Extension: SEQUENCE
			            INTEGER 1

			  Timestamps (1):
			    1. Signature timestamp
			      ID:              T-1
			      Indication:      TOTAL_PASSED
			      Production time: ${bestTime.formatDateTime()}
			      Qualification:   QTSA
			      TSA:             CN=TSA
			      EU LOTL:         Yes
			      Certificate chain:
			        Certificate Authority: TSA CA [trusted via EU LOTL]
			          General:
			            Version: 3
			            Extension: SEQUENCE
			                INTEGER 1
			        Timestamp certificate: TSA
			          General:
			            Version: 3
			            Extension: SEQUENCE
			                INTEGER 1
			      Errors:
			        • A timestamp error of DSS.
			      Warnings:
			        • A timestamp warning of DSS.
			        • $timestampDistrusted
			      Qualification Errors:
			        • A timestamp qualification error of DSS.
			      Qualification Warnings:
			        • A timestamp qualification warning of DSS.
			      Information:
			        • A timestamp note of DSS.
			      Qualification Information:
			        • A timestamp qualification note of DSS.

			── Document Timestamps ──
			  1. Archive timestamp
			    ID:              T-3
			    Indication:      TOTAL_FAILED
			    Production time: ${later.formatDateTime()}

			  2. Document timestamp
			    ID:              T-4
			    Indication:      TOTAL_PASSED
			    Production time: ${later.formatDateTime()}
			    TSA:             CN=TSA

		""".trimIndent() + "\n"
	}

	test("every heading, label and message comes from the caller's function, and only DSS's words do not") {
		val text = rich.copy(signatures = rich.signatures.map { it.copy(signedBy = "Eve") })
			.toPlainText(dateFormat = DateFormat.ISO_8601) { "<${it.english()}>" }

		val rest = text.replace(Regex("<[^>]*>"), "")
		Regex("""\p{L}{3,}""").findAll(rest).map { it.value }.toSet() shouldBe setOf(
			"contract", "pdf", "Eve", "PAdES", "BASELINE", "LTA", "QESig", "LOTL", "SHA", "RSA", "DSS", "qualification",
			"error", "warning", "note", "Alice", "Sub", "Root", "QTSA", "TSA", "timestamp", "CERTIFICATE", "CHAIN",
			"FOUND", "REVOKED", "Bob",
		)
	}

	test("each timestamp type and key usage OmniSign knows is a message a language can word, and only another is not") {
		val asked = mutableSetOf<LocalizableText>()
		rich.toPlainText { text -> text.english().also { asked += text } }
		val messages = asked.filterIsInstance<LocalizableText.Keyed>().filter { it.args.isEmpty() }.map { it.english() }
		val names = listOf("Signature timestamp", "Archive timestamp", "Document timestamp", "Content timestamp") +
			KEY_USAGES

		names.filterNot { it in messages } shouldBe listOf("OTHER_USAGE")
		(LocalizableText.Literal("OTHER_USAGE") in asked) shouldBe true
	}

	test("the values of a block stand in one column, however long the labels are") {
		val lines =
			rich.toPlainText(detailed = true, dateFormat = DateFormat.ISO_8601) { "<<<${it.english()}>>>" }.lines()

		lines shouldContainAll listOf(
			"<<<Document>>>:        contract.pdf",
			"<<<Overall result>>>:  <<<VALID>>>",
			"  ID:                   S-1",
			"  <<<Indication>>>:     <<<TOTAL_PASSED>>>",
			"  <<<Hash algorithm>>>: SHA256",
			"    <<<Subject>>>:    CN=Alice",
			"    <<<Key usages>>>: ${KEY_USAGES.joinToString { "<<<$it>>>" }}",
			"    SHA-256:          7D:1E",
			"    <<<Method>>>:                 <<<OCSP>>>",
			"    <<<Accepted by validation>>>: <<<No>>>",
			"      <<<Qualification>>>:   QTSA",
			"      TSA:                   CN=TSA",
		)
	}

	test("every date is in the caller's language") {
		val text = rich.toPlainText(language = "cs")

		text shouldContain "ne 1. března 2026"
		text shouldContain "2025"
		Regex("January|February|March|Sun|Sat").findAll(text).toList().shouldBeEmpty()
	}

	test("the report of a document without signatures says so, and names the result as the JSON report does") {
		/** The text of a report on a document without signatures whose result is [result]. */
		fun unsigned(result: ValidationResult): String =
			ValidationReport("plain.pdf", later, result, signatures = emptyList()).toPlainText()

		unsigned(ValidationResult.NO_SIGNATURES) shouldBe """
			OmniSign — Validation Report
			════════════════════════════════════════
			Document:        plain.pdf
			Validation time: ${later.formatDateTime()}
			Overall result:  NO_SIGNATURES

			No signatures found in the document.

		""".trimIndent() + "\n"
		ValidationResult.entries.forEach { result ->
			unsigned(result).lines()[4] shouldBe "Overall result:  ${result.name}"
		}
	}
})
