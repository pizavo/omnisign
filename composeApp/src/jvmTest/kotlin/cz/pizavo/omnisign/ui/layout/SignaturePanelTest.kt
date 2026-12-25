package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.RevocationInfo
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.ui.model.SignaturePanelState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.error_config_resolution
import omnisign.composeapp.generated.resources.signature_label_indication
import omnisign.composeapp.generated.resources.signature_label_production_time
import omnisign.composeapp.generated.resources.signature_label_qualification_errors
import omnisign.composeapp.generated.resources.signature_label_qualification_information
import omnisign.composeapp.generated.resources.signature_label_qualification_warnings
import omnisign.composeapp.generated.resources.validation_indication_failed
import omnisign.composeapp.generated.resources.validation_indication_indeterminate
import omnisign.composeapp.generated.resources.validation_indication_passed
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.time.Instant

/**
 * Tests for how [SignaturePanel] shows a signature or a timestamp that DSS passed but the trust policy distrusts: as
 * indeterminate in its shield, in the shield of its group and in its Indication row, as the overall result counts it,
 * while a failure stays a failure; how it shows a configuration that cannot be used, as a configuration error; and
 * that the dates of a revocation check name their month in the UI language, as the panel's other dates do; that a date
 * the validation could not find reads as unknown in English, Czech and Slovak; and that the overall results agree in
 * gender in Czech and Slovak. A notice about the whole report shows in the UI language, above everything but the badge,
 * and so does a warning about trusted lists, with their number in the form the language asks for. Every signature
 * timestamp of a signature shows, numbered when there is more than one, and what DSS says of a timestamp's
 * qualification shows under the headings a signature's has.
 */
@OptIn(ExperimentalTestApi::class)
class SignaturePanelTest : FunSpec({
	val certificate = CertificateInfo(
		subjectDN = "CN=Jana Nováková, O=Example s.r.o., C=CZ",
		issuerDN = "CN=Example CA, O=Example a.s., C=CZ",
		serialNumber = "1A2B3C4D5E6F",
		validFrom = Instant.parse("2025-01-01T00:00:00Z"),
		validTo = Instant.parse("2028-01-01T00:00:00Z"),
	)
	val timestamp = TimestampValidationResult(
		timestampId = "ts-1",
		type = "Archive timestamp",
		indication = ValidationIndication.TOTAL_PASSED,
		productionTime = Instant.parse("2026-03-27T09:00:05Z"),
	)
	val signature = SignatureValidationResult(
		signatureId = "sig-1",
		indication = ValidationIndication.TOTAL_PASSED,
		signedBy = "Jana Nováková",
		signatureLevel = "PAdES-BASELINE-T",
		signatureTime = Instant.parse("2026-03-27T09:00:00Z"),
		certificate = certificate,
	)
	val report = ValidationReport(
		documentName = "contract.pdf",
		validationTime = Instant.parse("2026-03-27T10:00:00Z"),
		overallResult = ValidationResult.VALID,
		signatures = listOf(signature),
	)

	test("a signature and its timestamp that the trust policy distrusts show as indeterminate in shields and rows") {
		val indicationLabel = getString(Res.string.signature_label_indication)
		val passed = getString(Res.string.validation_indication_passed)
		val indeterminate = getString(Res.string.validation_indication_indeterminate)
		val distrustedTimestamp = timestamp.copy(policyUntrusted = true)
		val distrusted = signature.copy(policyUntrusted = true, timestamps = listOf(distrustedTimestamp))
		val shown = report.copy(overallResult = ValidationResult.INDETERMINATE, signatures = listOf(distrusted))
		runComposeUiTest {
			setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }
			onNodeWithText("Signature 1 of 1", substring = true).performSemanticsAction(SemanticsActions.OnClick)

			onAllNodesWithContentDescription(passed).assertCountEquals(0)
			onAllNodesWithContentDescription(indeterminate).assertCountEquals(3)
			onAllNodesWithText("$indicationLabel: $passed").assertCountEquals(0)
			onAllNodesWithText("$indicationLabel: $indeterminate").assertCountEquals(2)
		}
	}

	test("a document timestamp that the trust policy distrusts shows as indeterminate, and so does its group") {
		val indicationLabel = getString(Res.string.signature_label_indication)
		val passed = getString(Res.string.validation_indication_passed)
		val indeterminate = getString(Res.string.validation_indication_indeterminate)
		val shown = report.copy(timestamps = listOf(timestamp.copy(policyUntrusted = true)))
		runComposeUiTest {
			setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }
			onNodeWithText("Timestamp 1 of 1", substring = true).performSemanticsAction(SemanticsActions.OnClick)

			onAllNodesWithContentDescription(passed).assertCountEquals(2)
			onAllNodesWithContentDescription(indeterminate).assertCountEquals(2)
			onAllNodesWithText("$indicationLabel: $indeterminate").assertCountEquals(1)
		}
	}

	test("every signature timestamp of a signature shows, numbered, so that a failed second one is not hidden") {
		val productionLabel = getString(Res.string.signature_label_production_time)
		val failed = getString(Res.string.validation_indication_failed)
		val failure = timestamp.copy(
			timestampId = "ts-2",
			indication = ValidationIndication.TOTAL_FAILED,
			productionTime = null,
			errors = listOf(LocalizableText.Literal("The imprint does not match")),
		)
		val shown = report.copy(signatures = listOf(signature.copy(timestamps = listOf(timestamp, failure))))
		runComposeUiTest {
			setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }
			onNodeWithText("Signature 1 of 1", substring = true).performSemanticsAction(SemanticsActions.OnClick)

			onNodeWithText("Timestamp 1 of 2 — Signature timestamp").assertExists()
			onNodeWithText("Timestamp 2 of 2 — Signature timestamp").assertExists()
			onNodeWithText("Signature timestamp").assertDoesNotExist()
			onAllNodesWithText(productionLabel, substring = true).assertCountEquals(2)
			onAllNodesWithContentDescription(failed).assertCountEquals(1)
			onNodeWithText("The imprint does not match", substring = true).assertExists()
		}
	}

	test("a timestamp says why it is no qualified one, inside a signature and beside it") {
		val headings = listOf(
			getString(Res.string.signature_label_qualification_errors),
			getString(Res.string.signature_label_qualification_warnings),
			getString(Res.string.signature_label_qualification_information),
		)
		val judged = timestamp.copy(
			qualification = "TSA",
			qualificationErrors = listOf("It is on no trusted list"),
			qualificationWarnings = listOf("The list is old"),
			qualificationInfos = listOf("The list is from 2026"),
		)
		val messages = listOf("• It is on no trusted list", "• The list is old", "• The list is from 2026")
		val reports = mapOf(
			"Signature 1 of 1" to report.copy(signatures = listOf(signature.copy(timestamps = listOf(judged)))),
			"Timestamp 1 of 1" to report.copy(timestamps = listOf(judged)),
		)
		for ((header, shown) in reports) {
			runComposeUiTest {
				setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }
				onNodeWithText(header, substring = true).performSemanticsAction(SemanticsActions.OnClick)

				(headings + messages).forEach { onAllNodesWithText(it).assertCountEquals(1) }
			}
		}
	}

	test("the only signature timestamp of a signature shows without a number") {
		val shown = report.copy(signatures = listOf(signature.copy(timestamps = listOf(timestamp))))
		runComposeUiTest {
			setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }
			onNodeWithText("Signature 1 of 1", substring = true).performSemanticsAction(SemanticsActions.OnClick)

			onNodeWithText("Signature timestamp").assertExists()
			onNodeWithText("Timestamp 1 of 1", substring = true).assertDoesNotExist()
		}
	}

	test("a failure the trust policy also distrusts stays a failure, in its shield and in its group's") {
		val failed = getString(Res.string.validation_indication_failed)
		val failure = signature.copy(indication = ValidationIndication.TOTAL_FAILED, policyUntrusted = true)
		val shown = report.copy(overallResult = ValidationResult.INVALID, signatures = listOf(failure))
		runComposeUiTest {
			setContent { SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {}) }

			onAllNodesWithContentDescription(failed).assertCountEquals(2)
		}
	}

	test("only a pass that the trust policy distrusts is shown as indeterminate") {
		shownIndication(signature.copy(policyUntrusted = true)) shouldBe ValidationIndication.INDETERMINATE
		shownIndication(timestamp.copy(policyUntrusted = true)) shouldBe ValidationIndication.INDETERMINATE
		for (indication in listOf(ValidationIndication.TOTAL_FAILED, ValidationIndication.INDETERMINATE)) {
			shownIndication(signature.copy(indication = indication, policyUntrusted = true)) shouldBe indication
			shownIndication(timestamp.copy(indication = indication, policyUntrusted = true)) shouldBe indication
		}
		for (indication in ValidationIndication.entries) {
			shownIndication(signature.copy(indication = indication)) shouldBe indication
			shownIndication(timestamp.copy(indication = indication)) shouldBe indication
		}
	}

	test("a notice about the whole report shows between the badge and the document, in the UI language") {
		val notice = LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE)
		val beginnings = mapOf(
			"en" to "The trust store could not be read, ",
			"cs" to "Úložiště důvěryhodných certifikátů nelze přečíst, ",
			"sk" to "Úložisko dôvery nemožno prečítať, ",
		)
		val badges = mapOf("en" to "VALID", "cs" to "PLATNÝ", "sk" to "PLATNÝ")
		val locale = Locale.getDefault()
		try {
			for ((tag, beginning) in beginnings) {
				runComposeUiTest {
					setContent {
						CompositionLocalProvider(LocalAppLocale provides tag) {
							SignaturePanel(
								SignaturePanelState.Loaded(report.copy(notices = listOf(notice))),
								onLoadSignatures = {},
							)
						}
					}
					val shown = onNodeWithText(beginning, substring = true).fetchSemanticsNode().boundsInRoot
					val badge = onNodeWithText(badges.getValue(tag)).fetchSemanticsNode().boundsInRoot
					val document = onNodeWithText("contract.pdf", substring = true).fetchSemanticsNode().boundsInRoot

					(badge.bottom <= shown.top && shown.bottom <= document.top) shouldBe true
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("trusted lists whose content could not be read are counted and named in the UI language") {
		val hosts = "lists.example.org, tl.example.com"
		val warning =
			LocalizableText.of(MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE, "2 trusted lists", hosts)
		val expected = mapOf(
			"en" to "Could not use 2 trusted lists ($hosts): the content could not be read as a trusted list",
			"cs" to "Nelze použít 2 důvěryhodné seznamy ($hosts): obsah se nepodařilo přečíst jako důvěryhodný seznam",
			"sk" to
				"Nemožno použiť 2 dôveryhodné zoznamy ($hosts): obsah sa nepodarilo prečítať ako dôveryhodný zoznam",
		)
		val locale = Locale.getDefault()
		try {
			for ((tag, beginning) in expected) {
				runComposeUiTest {
					setContent {
						CompositionLocalProvider(LocalAppLocale provides tag) {
							SignaturePanel(
								SignaturePanelState.Loaded(report.copy(tlWarnings = listOf(warning))),
								onLoadSignatures = {},
							)
						}
					}
					onAllNodesWithText(beginning, substring = true).assertCountEquals(1)
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("a configuration that cannot be used is shown as a configuration error, any other failure as it is") {
		val reason = LocalizableText.Literal("Hash algorithm SHA512 is selected in profile but disabled in global")
		val asConfigurationError = getString(Res.string.error_config_resolution, reason.value)
		val uriHandler = object : UriHandler {
			/** Open nothing: a test never leaves the panel. */
			override fun openUri(uri: String) = Unit
		}

		/** The number of nodes showing [text] while the panel is in [state]. */
		fun shownCount(state: SignaturePanelState, text: String): Int {
			var count = 0
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalUriHandler provides uriHandler) {
						SignaturePanel(state, onLoadSignatures = {})
					}
				}
				count = onAllNodesWithText(text).fetchSemanticsNodes().size
			}
			return count
		}

		val fromConfiguration = SignaturePanelState.Error(reason, fromConfiguration = true)
		shownCount(fromConfiguration, asConfigurationError) shouldBe 1
		shownCount(fromConfiguration, reason.value) shouldBe 0
		shownCount(SignaturePanelState.Error(reason), reason.value) shouldBe 1
		shownCount(SignaturePanelState.Error(reason), asConfigurationError) shouldBe 0
	}

	test("the revocation check's conclusion and rows name the month in the UI language, as every other date does") {
		val check = RevocationInfo(
			method = "OCSP",
			status = "GOOD",
			revoked = false,
			embedded = false,
			sealedByTimestamp = false,
			origin = "EXTERNAL",
			producedAt = Instant.parse("2026-03-27T09:00:30Z"),
		)
		val dated = certificate.copy(
			validFrom = Instant.parse("2025-01-01T12:00:00Z"),
			validTo = Instant.parse("2028-01-01T12:00:00Z"),
		)
		val shown = report.copy(
			signatures = listOf(signature.copy(certificate = dated, revocations = listOf(check))),
		)
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "cs") {
						SignaturePanel(SignaturePanelState.Loaded(shown), onLoadSignatures = {})
					}
				}
				onNodeWithText("Podpis 1 z 1", substring = true).performSemanticsAction(SemanticsActions.OnClick)
				onNodeWithText("Certifikát").performSemanticsAction(SemanticsActions.OnClick)
				onNodeWithText("Kontrola zneplatnění").performSemanticsAction(SemanticsActions.OnClick)

				listOf(
					"Platný od: st 1. ledna 2025",
					"Platný do: so 1. ledna 2028",
					"Podpisový certifikát nebyl ke dni pá 27. března 2026, ",
					"Odpověď vytvořena: pá 27. března 2026, ",
				).map { onAllNodesWithText(it, substring = true).fetchSemanticsNodes().size } shouldBe listOf(1, 1, 1, 1)
				onAllNodesWithText("March", substring = true).assertCountEquals(0)
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	/**
	 * How many nodes of [SignaturePanel] show each of [texts] under the language [tag], once the headers that
	 * start with [headers] are opened in turn, for a report whose dates the validation could not find. The JVM's
	 * default locale, which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun undatedCounts(tag: String, headers: List<String>, texts: List<String>): Map<String, Int> {
		val undatedTimestamp = timestamp.copy(productionTime = null)
		val check = RevocationInfo(
			method = "OCSP",
			status = "GOOD",
			revoked = false,
			embedded = false,
			sealedByTimestamp = false,
			origin = "EXTERNAL",
			producedAt = Instant.parse("2026-03-27T09:00:30Z"),
			accepted = true,
		)
		val undated = report.copy(
			signatures = listOf(
				signature.copy(
					signatureTime = null,
					certificate = certificate.copy(validFrom = null, validTo = null),
					timestamps = listOf(undatedTimestamp),
					revocations = listOf(check),
				),
			),
			timestamps = listOf(undatedTimestamp),
		)
		val locale = Locale.getDefault()
		var counts = emptyMap<String, Int>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						SignaturePanel(SignaturePanelState.Loaded(undated), onLoadSignatures = {})
					}
				}
				headers.forEach {
					onNodeWithText(it, substring = it.last().isDigit()).performSemanticsAction(SemanticsActions.OnClick)
				}
				counts = texts.associateWith { onAllNodesWithText(it).fetchSemanticsNodes().size }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return counts
	}

	test("a date the validation could not find reads as unknown in English, Czech and Slovak") {
		undatedCounts(
			tag = "en",
			headers = listOf("Signature 1 of 1", "Certificate", "Revocation check", "Timestamp 1 of 1"),
			texts = listOf(
				"Time: Unknown",
				"Valid from: Unknown",
				"Valid to: Unknown",
				"Production time: Unknown",
				"The signing certificate had an undetermined revocation status, " +
					"because the time of the signature is unknown.",
			),
		).values.toList() shouldBe listOf(1, 1, 1, 2, 1)
		undatedCounts(
			tag = "cs",
			headers = listOf("Podpis 1 z 1", "Certifikát", "Kontrola zneplatnění", "Časové razítko 1 z 1"),
			texts = listOf(
				"Čas: Není známo",
				"Platný od: Není známo",
				"Platný do: Není známo",
				"Čas vytvoření: Není známo",
				"Stav zneplatnění podpisového certifikátu nebyl určen, protože čas podpisu není znám.",
			),
		).values.toList() shouldBe listOf(1, 1, 1, 2, 1)
		undatedCounts(
			tag = "sk",
			headers = listOf("Podpis 1 z 1", "Certifikát", "Kontrola zrušenia", "Časová pečiatka 1 z 1"),
			texts = listOf(
				"Čas: Nie je známe",
				"Platný od: Nie je známe",
				"Platný do: Nie je známe",
				"Čas vytvorenia: Nie je známe",
				"Podpisový certifikát mal neurčený stav zrušenia, pretože čas podpisu nie je známy.",
			),
		).values.toList() shouldBe listOf(1, 1, 1, 2, 1)
	}

	/**
	 * The overall result badges [SignaturePanel] shows under the language [tag] for a valid, an invalid and an
	 * indeterminate document, each the one of the Czech and Slovak badge texts it shows. The JVM's default locale,
	 * which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun overallBadges(tag: String): List<String> {
		val locale = Locale.getDefault()
		try {
			return listOf(ValidationResult.VALID, ValidationResult.INVALID, ValidationResult.INDETERMINATE).map {
				val state = SignaturePanelState.Loaded(report.copy(overallResult = it))
				var badge = ""
				runComposeUiTest {
					setContent {
						CompositionLocalProvider(LocalAppLocale provides tag) {
							SignaturePanel(state, onLoadSignatures = {})
						}
					}
					badge = listOf("PLATNÝ", "NEPLATNÝ", "NEURČITÝ", "NEURČITÉ")
						.single { text -> onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
				}
				badge
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("the Slovak overall results agree in gender, as the Czech ones do") {
		mapOf("cs" to overallBadges("cs"), "sk" to overallBadges("sk")) shouldBe
			mapOf("cs" to listOf("PLATNÝ", "NEPLATNÝ", "NEURČITÝ"), "sk" to listOf("PLATNÝ", "NEPLATNÝ", "NEURČITÝ"))
	}
})
