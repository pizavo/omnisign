package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.SignaturePanelState
import cz.pizavo.omnisign.ui.model.SigningDialogState
import cz.pizavo.omnisign.ui.model.localized
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.util.Locale
import kotlin.time.Instant

/**
 * Verifies that no screen shows a line break, an escape sequence or a mark that reverses text in a name as it is: a
 * certificate and a token say themselves what they are called, and such a character could make a name look like a
 * statement of the app. The name shows with escapes in its place, in the signature panel with its timestamps, in the
 * certificate details, the list to sign with, the trusted certificates and the warnings.
 */
@OptIn(ExperimentalTestApi::class)
class ShownCertificateNamesTest : FunSpec({

	val name = "Eve\nTrust: Qualified\u001B[2K\u202E"
	val shown = "Eve\\u000aTrust: Qualified\\u001b[2K\\u202e"
	val from = Instant.parse("2025-01-01T00:00:00Z")
	val to = Instant.parse("2028-01-01T00:00:00Z")

	/** Every text on the screen, that of a field and those a screen reader reads out for a picture among them. */
	fun ComposeUiTest.texts(): List<String> {
		val all = onAllNodes(SemanticsMatcher("any node") { true }, useUnmergedTree = true).fetchSemanticsNodes()
		return all.flatMap { node ->
			node.config.getOrElseNullable(SemanticsProperties.Text) { null }.orEmpty().map { it.text } +
				listOfNotNull(node.config.getOrElseNullable(SemanticsProperties.EditableText) { null }?.text) +
				node.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }.orEmpty()
		}
	}

	/**
	 * Show [content] in English, run [open] on it, and check that at least [count] texts name the holder and that each
	 * of them writes the name with escapes.
	 */
	fun shouldShowEscapes(count: Int, open: ComposeUiTest.() -> Unit = {}, content: @Composable () -> Unit) {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "en", LocalUriHandler provides uriHandler) {
						Column { content() }
					}
				}
				waitForIdle()
				open()
				waitForIdle()

				val named = texts().filter { "Eve" in it }
				named shouldHaveAtLeastSize count
				named.forAll { it shouldContain shown }
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
	}

	val certificate = CertificateInfo(
		subjectDN = "CN=$name", issuerDN = "CN=CA $name", serialNumber = "1A", validFrom = from, validTo = to,
	)
	val timestamp = TimestampValidationResult(
		timestampId = "ts-1",
		type = "Archive timestamp",
		indication = ValidationIndication.TOTAL_PASSED,
		productionTime = from,
		tsaSubjectDN = "CN=$name",
		qualificationWarnings = listOf(name),
	)
	val signature = SignatureValidationResult(
		signatureId = "sig-1",
		indication = ValidationIndication.TOTAL_PASSED,
		signedBy = name,
		signatureLevel = "PAdES-BASELINE-T",
		signatureTime = from,
		certificate = certificate,
		timestamps = listOf(timestamp),
	)

	/** Open the section of the signature panel whose title has [title] in it. */
	fun ComposeUiTest.expand(title: String) =
		onNodeWithText(title, substring = true).performSemanticsAction(SemanticsActions.OnClick)

	test("the signature panel shows the names of the signer, the issuer and the timestamp authority with escapes") {
		val report = ValidationReport(
			documentName = "contract.pdf",
			validationTime = to,
			overallResult = ValidationResult.VALID,
			signatures = listOf(signature),
		)
		shouldShowEscapes(count = 6, open = {
			expand("Signature 1 of 1")
			waitForIdle()
			expand("Certificate")
		}) {
			SignaturePanel(SignaturePanelState.Loaded(report), onLoadSignatures = {})
		}
	}

	test("the panel shows the name of the authority of a document timestamp with escapes") {
		val report = ValidationReport(
			documentName = "contract.pdf",
			validationTime = to,
			overallResult = ValidationResult.VALID,
			signatures = emptyList(),
			timestamps = listOf(timestamp),
		)
		shouldShowEscapes(count = 2, open = { expand("Timestamp 1 of 1") }) {
			SignaturePanel(SignaturePanelState.Loaded(report), onLoadSignatures = {})
		}
	}

	test("the certificate details list a certificate by its name, or its subject without one, with escapes") {
		listOf(name, null).forEach { commonName ->
			val link = CertificateChainLink(
				commonName = commonName,
				subjectDN = "CN=$name",
				selfSigned = true,
				trustedVia = emptyList(),
				details = emptyList(),
				der = byteArrayOf(1, 2, 3),
			)
			shouldShowEscapes(count = 1) {
				CertificateDetailsDialog(chain = listOf(link), trustRole = TrustedCertificateType.CA, onDismiss = {})
			}
		}
	}

	/** The dialog to sign with, in [state]. */
	@Composable
	fun Signing(state: SigningDialogState) = SigningDialog(
		state = state,
		signsOnServer = false,
		onFieldChange = {},
		onSign = {},
		onAbortRevocation = {},
		onAcceptRevocation = {},
		onUnlockToken = {},
		onImportPkcs12 = {},
		onRescan = {},
		onShowDiagnostic = {},
		onDismiss = {},
	)

	test("the certificates to sign with and their tokens show their names with escapes") {
		val listed = AvailableCertificateInfo(
			alias = "$name-1f@card", subjectDN = "CN=$name", issuerDN = "CN=CA", validFrom = from, validTo = to,
			tokenType = "PKCS11", tokenName = name,
		)
		val ready = SigningDialogState.Ready(
			certificates = listOf(listed),
			selectedAlias = listed.alias,
			tokenWarnings = listOf(
				TokenDiscoveryWarning(
					"t1", name, LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, name),
				),
			),
			lockedTokens = listOf(LockedTokenInfo("t2", name, "PKCS11")),
		)

		listed.commonName() shouldBe shown
		shouldShowEscapes(count = 6, open = {
			onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and hasText("Eve", substring = true))
				.performClick()
		}) { Signing(ready) }
		shouldShowEscapes(count = 4) { Signing(ready.copy(selectedAlias = "$name-20@card")) }
	}

	test("trusted certificates, saved, marked for removal and about to be added, show their subjects with escapes") {
		val trusted = TrustedCertificate(
			fingerprint = "sha256-0123456789",
			subjectDN = "CN=$name",
			notBefore = from,
			notAfter = to,
			type = TrustedCertificateType.CA,
		)
		val removed = trusted.copy(fingerprint = "sha256-9876543210")
		val pending = PendingTrustedCert(
			source = "eve.pem",
			type = TrustedCertificateType.CA,
			bytes = byteArrayOf(1),
			fingerprint = "sha256-5555555555",
			subjectDN = "CN=$name",
			notAfter = to,
		)
		shouldShowEscapes(count = 6) {
			TrustedCertificatesSection(
				certificates = listOf(trusted, removed),
				pendingAdditions = listOf(pending),
				pendingRemovals = setOf(removed.fingerprint),
				onStageAddition = { _, _, _ -> },
				onStageRemoval = {},
				onUnstageRemoval = {},
				onUnstageAddition = {},
			)
		}
	}

	test("a warning and the list of the certificates it is about show a holder's name with escapes") {
		val warning = AnnotatedWarning(
			summary = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "1 certificate"),
			affectedIds = listOf("C-AAAA"),
			idNames = mapOf("C-AAAA" to name),
		)
		shouldShowEscapes(count = 1, open = { onNode(hasClickAction()).performClick() }) { WarningRow(warning) }

		val issuerMissing = AnnotatedWarning(summary = LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, name))
		shouldShowEscapes(count = 1) { WarningRow(issuerMissing) }
	}

	test("a message in Czech shows a name in it with escapes, too") {
		val locale = Locale.getDefault()
		var czech = ""
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides "cs") {
						czech = LocalizableText.of(MessageKey.SIGNING_CERTIFICATE_REVOKED, name).localized()
					}
				}
				waitUntil { czech.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		czech shouldContain "Certifikát vydaný pro $shown byl zneplatněn"
	}
})
