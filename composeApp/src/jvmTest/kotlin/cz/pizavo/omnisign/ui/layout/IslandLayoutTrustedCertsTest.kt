package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.DocumentOpenController
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.OsDocumentOpenController
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.certdetails_trust_add_tooltip
import omnisign.composeapp.generated.resources.islandlayout_refresh_signatures
import omnisign.composeapp.generated.resources.sidepanel_signature_cd
import omnisign.composeapp.generated.resources.sidepanel_trustedcerts_cd
import omnisign.composeapp.generated.resources.signature_accordion_title
import omnisign.composeapp.generated.resources.signature_section_certificate
import omnisign.composeapp.generated.resources.signature_view_full_certificate
import omnisign.composeapp.generated.resources.trustedcerts_empty
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant

/**
 * UI test for a certificate trusted from a validation report while the Trusted Certificates panel is open, as
 * [IslandLayout] wires the two: the panel lists the certificate as soon as it has been added.
 *
 * The shell runs over a mocked validation repository, whose report holds one signature, and a mocked trust store that
 * keeps its certificates in memory. Koin holds no definition the other view models need, so nothing reaches a token, a
 * keychain or a server, and the [LocalUriHandler] opens nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutTrustedCertsTest : FunSpec({

	val from = Instant.parse("2024-01-01T00:00:00Z")
	val until = Instant.parse("2034-01-01T00:00:00Z")

	/**
	 * Writes a one-page PDF to a new temporary file.
	 */
	fun pdfFile(): File =
		File.createTempFile("trusted-", ".pdf").apply {
			deleteOnExit()
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(this)
			}
		}

	/**
	 * A validation repository that reports one signature, whose chain is one self-signed certificate, for any document.
	 */
	fun validationRepository(): ValidationRepository {
		val root = CertificateChainLink(
			commonName = "Report Root",
			subjectDN = "CN=Report Root",
			selfSigned = true,
			trustedVia = emptyList(),
			details = emptyList(),
			der = byteArrayOf(1, 2, 3),
		)
		val signature = SignatureValidationResult(
			signatureId = "sig-1",
			indication = ValidationIndication.INDETERMINATE,
			signedBy = "Report Signer",
			signatureLevel = "PADES_BASELINE_B",
			signatureTime = from,
			certificate = CertificateInfo(
				subjectDN = "CN=Report Signer",
				issuerDN = "CN=Report Root",
				serialNumber = "01",
				validFrom = from,
				validTo = until,
				chain = listOf(root),
			),
		)
		return mockk {
			coEvery { validateDocument(any()) } returns ValidationReport(
				documentName = "document.pdf",
				validationTime = from,
				overallResult = ValidationResult.INDETERMINATE,
				signatures = listOf(signature),
			).right()
		}
	}

	/**
	 * A trust store that trusts nothing at first, reads any bytes as the certificate [subjectDN] names, and lists it in
	 * the global scope once it has been added there.
	 */
	fun trustStoreFor(subjectDN: String): TrustStore {
		val trusted = CopyOnWriteArrayList<TrustedCertificate>()
		val certificate = TrustedCertificate("sha256-0123", subjectDN, from, until, TrustedCertificateType.CA)
		return mockk {
			every { readOnly } returns false
			coEvery { inspect(any()) } returns certificate.right()
			coEvery { list(TrustScope.Global) } answers { trusted.toList().right() }
			coEvery { add(TrustScope.Global, any(), any(), any()) } answers {
				trusted += certificate
				certificate.right()
			}
		}
	}

	/**
	 * Shows the shell in the app's light theme, with a view model store of its own.
	 */
	fun ComposeUiTest.showShell() {
		val uriHandler = mockk<UriHandler>(relaxed = true)
		setContent {
			CompositionLocalProvider(
				LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
				LocalUriHandler provides uriHandler,
				LocalAppLocale provides "en",
				LocalAppDateFormat provides DateFormat.SYSTEM,
			) {
				LumoTheme(isDarkTheme = false) {
					IslandLayout(
						isDarkTheme = false,
						onToggleTheme = { true },
						languageTag = null,
						dateFormat = DateFormat.SYSTEM,
						onLanguageChange = {},
						onFormatChange = {},
						onPersistLocale = { _, _ -> true },
					)
				}
			}
		}
	}

	/**
	 * Waits until a node matches [matcher].
	 */
	fun ComposeUiTest.waitFor(matcher: SemanticsMatcher) =
		waitUntil(timeoutMillis = 10_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

	/**
	 * Waits until a node matches [matcher], and clicks it.
	 */
	fun ComposeUiTest.click(matcher: SemanticsMatcher) {
		waitFor(matcher)
		onNode(matcher).performSemanticsAction(SemanticsActions.OnClick)
	}

	test("a certificate trusted from the report shows in the Trusted Certificates panel that is open beside it") {
		val signaturePanel = getString(Res.string.sidepanel_signature_cd)
		val trustedCertsPanel = getString(Res.string.sidepanel_trustedcerts_cd)
		val noneTrusted = getString(Res.string.trustedcerts_empty)
		val validate = getString(Res.string.islandlayout_refresh_signatures)
		val signature = getString(Res.string.signature_accordion_title, 1, 1, "Report Signer")
		val certificate = getString(Res.string.signature_section_certificate)
		val fullCertificate = getString(Res.string.signature_view_full_certificate)
		val trust = getString(Res.string.certdetails_trust_add_tooltip)
		val subjectDN = "CN=Trusted From The Report"
		val configRepository = mockk<ConfigRepository> {
			coEvery { getCurrentConfig() } returns AppConfig()
			coEvery { loadConfig() } returns AppConfig().right()
		}
		val controller = OsDocumentOpenController()
		val document = pdfFile()
		startKoin {
			modules(
				module {
					single<DocumentOpenController> { controller }
					single<ConfigRepository> { configRepository }
					single<TrustStore> { trustStoreFor(subjectDN) }
					single { GetConfigUseCase(configRepository) }
					single { ValidateDocumentUseCase(validationRepository()) }
				},
			)
		}
		try {
			runComposeUiTest {
				showShell()
				controller.offer(PlatformFile(document))
				waitFor(hasText(document.name))
				click(hasContentDescription(trustedCertsPanel))
				waitFor(hasText(noneTrusted))

				click(hasContentDescription(signaturePanel))
				click(hasContentDescription(validate))
				click(hasText(signature))
				click(hasText(certificate))
				click(hasContentDescription(fullCertificate))
				click(hasContentDescription(trust))

				waitFor(hasText(subjectDN))
			}
		} finally {
			stopKoin()
		}
	}
})
