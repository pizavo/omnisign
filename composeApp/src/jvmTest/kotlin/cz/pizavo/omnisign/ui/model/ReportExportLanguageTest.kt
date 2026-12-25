package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.RevocationInfo
import cz.pizavo.omnisign.domain.model.validation.SignatureTrustTier
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.validation.json.toJsonReport
import cz.pizavo.omnisign.domain.model.validation.toPlainText
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.report_indication_total_failed
import omnisign.composeapp.generated.resources.report_indication_total_passed
import omnisign.composeapp.generated.resources.report_key_usage_crl_sign
import omnisign.composeapp.generated.resources.report_key_usage_data_encipherment
import omnisign.composeapp.generated.resources.report_key_usage_decipher_only
import omnisign.composeapp.generated.resources.report_key_usage_digital_signature
import omnisign.composeapp.generated.resources.report_key_usage_encipher_only
import omnisign.composeapp.generated.resources.report_key_usage_key_agreement
import omnisign.composeapp.generated.resources.report_key_usage_key_cert_sign
import omnisign.composeapp.generated.resources.report_key_usage_key_encipherment
import omnisign.composeapp.generated.resources.report_key_usage_non_repudiation
import omnisign.composeapp.generated.resources.report_label_trust_tier
import omnisign.composeapp.generated.resources.report_result_no_signatures
import omnisign.composeapp.generated.resources.signature_badge_no_signatures
import omnisign.composeapp.generated.resources.signature_label_trust
import omnisign.composeapp.generated.resources.validation_indication_failed
import omnisign.composeapp.generated.resources.validation_indication_passed
import omnisign.composeapp.generated.resources.validation_keyusage_crl_sign
import omnisign.composeapp.generated.resources.validation_keyusage_data_encipherment
import omnisign.composeapp.generated.resources.validation_keyusage_decipher_only
import omnisign.composeapp.generated.resources.validation_keyusage_digital_signature
import omnisign.composeapp.generated.resources.validation_keyusage_encipher_only
import omnisign.composeapp.generated.resources.validation_keyusage_key_agreement
import omnisign.composeapp.generated.resources.validation_keyusage_key_cert_sign
import omnisign.composeapp.generated.resources.validation_keyusage_key_encipherment
import omnisign.composeapp.generated.resources.validation_keyusage_non_repudiation
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.time.Instant

/**
 * Verifies the language of a report exported from the desktop or web app: in Czech and Slovak every heading, label,
 * date and message of OmniSign's own is in that language, in the words the signature panel shows, the values stand
 * in a column whatever the length of the labels, and DSS's codes stay as they are; in English the text is the one
 * the CLI prints. The JSON report has its messages in the language too, and its keys and codes unchanged.
 */
class ReportExportLanguageTest : FunSpec({

	val signedAt = Instant.parse("2026-02-01T09:00:00Z")
	val validatedAt = Instant.parse("2026-03-01T00:00:00Z")
	val validFrom = Instant.parse("2025-01-01T12:00:00Z")
	val validTo = Instant.parse("2027-01-01T12:00:00Z")

	val czechNotRefreshed = "Nepodařilo se obnovit 2 důvěryhodné seznamy (a.eu, b.eu). " +
		"Posouzení kvalifikace certifikátů z těchto zdrojů může být neúplné."
	val czechPoeMissing = "Data o zneplatnění potřebná pro důkaz existence (POE) chybí pro 1 certifikát."
	val slovakNotRefreshed = "Nepodarilo sa obnoviť 2 dôveryhodné zoznamy (a.eu, b.eu). " +
		"Posúdenie kvalifikácie certifikátov z týchto zdrojov môže byť neúplné."

	/** A link of a chain, without a detail dump. */
	fun link(commonName: String, vararg trustedVia: CertificateTrustSource) = CertificateChainLink(
		commonName, "CN=$commonName", selfSigned = true, trustedVia.toList(), details = emptyList(), der = ByteArray(0),
	)

	val report = ValidationReport(
		documentName = "smlouva.pdf",
		validationTime = validatedAt,
		overallResult = ValidationResult.VALID,
		signatures = listOf(
			SignatureValidationResult(
				signatureId = "S-1",
				indication = ValidationIndication.TOTAL_PASSED,
				errors = listOf(LocalizableText.Literal("E1")),
				warnings = listOf(LocalizableText.of(MessageKey.VALIDATION_HASH_DISABLED, "SHA1")),
				infos = listOf("I1"),
				qualificationErrors = listOf("QE1"),
				qualificationWarnings = listOf("QW1"),
				qualificationInfos = listOf("QI1"),
				signedBy = "Alice",
				signatureLevel = "PAdES-BASELINE-LTA",
				signatureTime = signedAt,
				certificate = CertificateInfo(
					subjectDN = "CN=Alice",
					issuerDN = "CN=CA",
					serialNumber = "42",
					validFrom = validFrom,
					validTo = validTo,
					keyUsages = listOf("DIGITAL_SIGNATURE", "NON_REPUDIATION"),
					publicKeyAlgorithm = "RSA",
					sha256Fingerprint = "7D:1E",
					chain = listOf(link("Alice"), link("CA", CertificateTrustSource.GlobalStore)),
				),
				signatureQualification = "QESig",
				trustTier = SignatureTrustTier.QUALIFIED,
				euLotlBacked = true,
				hashAlgorithm = "SHA256",
				encryptionAlgorithm = "RSA",
				timestamps = listOf(
					TimestampValidationResult(
						timestampId = "T-1",
						type = "Signature timestamp",
						indication = ValidationIndication.INDETERMINATE,
						subIndication = "NO_CERTIFICATE_CHAIN_FOUND",
						qualification = "TSA",
						tsaSubjectDN = "CN=TSA",
						qualificationErrors = listOf("QE2"),
					),
				),
				revocations = listOf(
					RevocationInfo(
						method = "CRL", status = "GOOD", revoked = false, embedded = true, sealedByTimestamp = true,
						origin = "DSS_DICTIONARY", thisUpdate = signedAt, nextUpdate = validatedAt, accepted = true,
					),
				),
			),
		),
		timestamps = listOf(
			TimestampValidationResult(
				timestampId = "T-2",
				type = "Document timestamp",
				indication = ValidationIndication.TOTAL_FAILED,
				productionTime = validatedAt,
			),
		),
		tlWarnings = listOf(
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE, "2 trusted lists", "a.eu, b.eu"),
		),
		notices = listOf(LocalizableText.of(MessageKey.WARNING_REVOCATION_POE_MISSING, "1 certificate")),
	)

	/** Run [action] while the app shows the language [tag], and restore the JVM's default locale afterwards. */
	suspend fun <T> inLanguage(tag: String, action: suspend () -> T): T {
		val locale = Locale.getDefault()
		Locale.setDefault(Locale.forLanguageTag(tag))
		try {
			return action()
		} finally {
			Locale.setDefault(locale)
		}
	}

	/** The text report as the app exports it while it shows the language [tag]. */
	suspend fun textIn(tag: String): String = inLanguage(tag) {
		renderInAppLanguage { render -> report.toPlainText(language = tag, render = render) }
	}

	test("the Czech text report is Czech throughout, in the panel's words") {
		textIn("cs") shouldBe """
			OmniSign – Protokol o ověření platnosti
			════════════════════════════════════════
			Dokument:              smlouva.pdf
			Čas ověření platnosti: ${validatedAt.formatDateTime(language = "cs")}
			Celkový výsledek:      PLATNÝ
			Důvěra:                Uznávaný

			⚠ $czechPoeMissing

			── Podpis 1 z 1 ──
			  Indikace:            PROŠLO
			  Podepsal:            Alice
			  Úroveň:              PAdES-BASELINE-LTA
			  Čas:                 ${signedAt.formatDateTime(language = "cs")}
			  Kvalifikace:         QESig
			  Důvěra:              Uznávaný
			  EU LOTL:             Ano
			  Hašovací algoritmus: SHA256
			  Šifrování:           RSA
			  Chyby:
			    • E1
			  Varování:
			    • Hašovací algoritmus SHA1 je ve vaší konfiguraci zakázán
			  Chyby kvalifikace:
			    • QE1
			  Varování kvalifikace:
			    • QW1
			  Informace:
			    • I1
			  Informace o kvalifikaci:
			    • QI1

			  Certifikát:
			    Subjekt:       CN=Alice
			    Vydavatel:     CN=CA
			    Sériové číslo: 42
			    Platný od:     ${validFrom.formatDate(language = "cs")}
			    Platný do:     ${validTo.formatDate(language = "cs")}
			    Použití klíče: Digitální podpis, Nepopiratelnost
			    Veřejný klíč:  RSA
			    SHA-256:       7D:1E
			  Certifikační řetězec:
			    Kořenová CA: CA [důvěryhodný prostřednictvím: Globální úložiště důvěry]
			    Podpisový certifikát: Alice

			  Kontrola zneplatnění:
			    Podpisový certifikát nebyl ke dni ${signedAt.formatDateTime(language = "cs")} zneplatněn.

			    Stav:         V pořádku
			    Metoda:       CRL
			    Zdroj:        Vloženo v dokumentu, zapečetěno časovým razítkem dokumentu
			    CRL vydán:    ${signedAt.formatDateTime(language = "cs")}
			    Další CRL do: ${validatedAt.formatDateTime(language = "cs")}

			  Časová razítka (1):
			    1. Časové razítko podpisu
			      Indikace:       NEURČITÉ
			      Dílčí indikace: NO_CERTIFICATE_CHAIN_FOUND
			      Čas vytvoření:  Není známo
			      Kvalifikace:    TSA
			      TSA:            CN=TSA
			      Chyby kvalifikace:
			        • QE2

			── Časová razítka dokumentu ──
			  1. Časové razítko dokumentu
			    Indikace:       SELHALO
			    Čas vytvoření:  ${validatedAt.formatDateTime(language = "cs")}

			── Varování důvěryhodného seznamu ──
			  ⚠ $czechNotRefreshed
		""".trimIndent() + "\n"
	}

	test("the Slovak text report is Slovak throughout, in the panel's words") {
		textIn("sk") shouldBe """
			OmniSign – Validačná správa
			════════════════════════════════════════
			Dokument:         smlouva.pdf
			Čas validácie:    ${validatedAt.formatDateTime(language = "sk")}
			Celkový výsledok: PLATNÝ
			Dôvera:           Uznaný

			⚠ Údaje o zrušení potrebné pre dôkaz existencie (POE) chýbajú pre 1 certifikát.

			── Podpis 1 z 1 ──
			  Indikácia:           PREŠLO
			  Podpísal:            Alice
			  Úroveň:              PAdES-BASELINE-LTA
			  Čas:                 ${signedAt.formatDateTime(language = "sk")}
			  Kvalifikácia:        QESig
			  Dôvera:              Uznaný
			  EU LOTL:             Áno
			  Hašovací algoritmus: SHA256
			  Šifrovanie:          RSA
			  Chyby:
			    • E1
			  Upozornenia:
			    • Hašovací algoritmus SHA1 je vo vašej konfigurácii zakázaný
			  Chyby kvalifikácie:
			    • QE1
			  Upozornenia kvalifikácie:
			    • QW1
			  Informácie:
			    • I1
			  Informácie o kvalifikácii:
			    • QI1

			  Certifikát:
			    Predmet:        CN=Alice
			    Vydavateľ:      CN=CA
			    Sériové číslo:  42
			    Platný od:      ${validFrom.formatDate(language = "sk")}
			    Platný do:      ${validTo.formatDate(language = "sk")}
			    Použitia kľúča: Digitálny podpis, Nepopierateľnosť
			    Verejný kľúč:   RSA
			    SHA-256:        7D:1E
			  Certifikačný reťazec:
			    Koreňová CA: CA [dôveryhodný cez Globálne úložisko dôvery]
			    Podpisový certifikát: Alice

			  Kontrola zrušenia:
			    Podpisový certifikát nebol zrušený k ${signedAt.formatDateTime(language = "sk")}.

			    Stav:         V PORIADKU
			    Metóda:       CRL
			    Zdroj:        Vložené v dokumente, zapečatené časovou pečiatkou dokumentu
			    CRL vydaný:   ${signedAt.formatDateTime(language = "sk")}
			    Ďalší CRL do: ${validatedAt.formatDateTime(language = "sk")}

			  Časové pečiatky (1):
			    1. Časová pečiatka podpisu
			      Indikácia:      NEURČITÉ
			      Podindikácia:   NO_CERTIFICATE_CHAIN_FOUND
			      Čas vytvorenia: Nie je známe
			      Kvalifikácia:   TSA
			      TSA:            CN=TSA
			      Chyby kvalifikácie:
			        • QE2

			── Časové pečiatky dokumentu ──
			  1. Časová pečiatka dokumentu
			    Indikácia:      ZLYHALO
			    Čas vytvorenia: ${validatedAt.formatDateTime(language = "sk")}

			── Upozornenia dôveryhodných zoznamov ──
			  ⚠ $slovakNotRefreshed
		""".trimIndent() + "\n"
	}

	test("the English text report is the one the CLI prints") {
		textIn("en") shouldBe report.toPlainText()
	}

	test("the JSON report has its messages in the app's language, and every key and code as in English") {
		val json = inLanguage("cs") { renderInAppLanguage { render -> report.toJsonReport(render) } }
		val warning = "Hašovací algoritmus SHA1 je ve vaší konfiguraci zakázán"

		val english = report.toJsonReport()
		json shouldBe english.copy(
			signatures = listOf(english.signatures.single().copy(warnings = listOf(warning))),
			tlWarnings = listOf(czechNotRefreshed),
			notices = listOf(czechPoeMissing),
		)
	}

	test("a value the report names apart from the panel in English has the panel's word in Czech and Slovak") {
		val pairs = listOf(
			Res.string.report_label_trust_tier to Res.string.signature_label_trust,
			Res.string.report_result_no_signatures to Res.string.signature_badge_no_signatures,
			Res.string.report_indication_total_passed to Res.string.validation_indication_passed,
			Res.string.report_indication_total_failed to Res.string.validation_indication_failed,
			Res.string.report_key_usage_digital_signature to Res.string.validation_keyusage_digital_signature,
			Res.string.report_key_usage_non_repudiation to Res.string.validation_keyusage_non_repudiation,
			Res.string.report_key_usage_key_encipherment to Res.string.validation_keyusage_key_encipherment,
			Res.string.report_key_usage_data_encipherment to Res.string.validation_keyusage_data_encipherment,
			Res.string.report_key_usage_key_agreement to Res.string.validation_keyusage_key_agreement,
			Res.string.report_key_usage_key_cert_sign to Res.string.validation_keyusage_key_cert_sign,
			Res.string.report_key_usage_crl_sign to Res.string.validation_keyusage_crl_sign,
			Res.string.report_key_usage_encipher_only to Res.string.validation_keyusage_encipher_only,
			Res.string.report_key_usage_decipher_only to Res.string.validation_keyusage_decipher_only,
		)
		listOf("cs", "sk").forEach { tag ->
			inLanguage(tag) {
				pairs.map { (ofReport, _) -> getString(ofReport) } shouldBe
					pairs.map { (_, ofPanel) -> getString(ofPanel) }
			}
		}
	}
})
