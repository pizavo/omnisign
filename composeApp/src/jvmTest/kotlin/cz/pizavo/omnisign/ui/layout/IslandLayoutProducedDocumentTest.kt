package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.GetDocumentTimestampInfoUseCase
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.LoadFileCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.UnlockTokenUseCase
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.platform.DocumentOpenController
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.LocalDocumentSaver
import cz.pizavo.omnisign.ui.platform.OsDocumentOpenController
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_close
import omnisign.composeapp.generated.resources.action_sign
import omnisign.composeapp.generated.resources.signing_document_signed_successfully
import omnisign.composeapp.generated.resources.signing_select_certificate_placeholder
import omnisign.composeapp.generated.resources.timestamp_extend_button
import omnisign.composeapp.generated.resources.timestamp_success_title
import omnisign.composeapp.generated.resources.toolbar_sign_description
import omnisign.composeapp.generated.resources.toolbar_timestamp_description
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * UI tests for what [IslandLayout] does once the Sign or the Timestamp dialog has saved the document it produced:
 * closing the dialog shows the saved document in the viewer, or the document the dialog holds when the saved file
 * cannot be read back, and a document the operating system asked to open while the dialog was open shows after it,
 * and stays.
 *
 * The dialogs reach their use cases through Koin, over mocked repositories that list one certificate and turn any
 * document into a new one-page PDF, and the shell saves what they produce through a [LocalDocumentSaver] that writes
 * it into a temporary directory under the suggested name, where the desktop app would ask where to save it. Koin holds
 * no definition the other view models need, so nothing reaches a token, a keychain or a server, and the
 * [LocalUriHandler] opens nothing.
 */
@OptIn(ExperimentalTestApi::class)
class IslandLayoutProducedDocumentTest : FunSpec({

	val signerName = "Produced Document Signer"

	/**
	 * Returns a one-page PDF.
	 */
	fun pdfBytes(): ByteArray =
		ByteArrayOutputStream().also { output ->
			PDDocument().use { document ->
				document.addPage(PDPage())
				document.save(output)
			}
		}.toByteArray()

	/**
	 * Writes a one-page PDF to a new temporary file whose name starts with [prefix].
	 */
	fun pdfFile(prefix: String): File =
		File.createTempFile(prefix, ".pdf").apply {
			deleteOnExit()
			writeBytes(pdfBytes())
		}

	/**
	 * Starts Koin with [controller] passing on the operating system's requests to open documents, and with the use
	 * cases of the Sign and the Timestamp dialogs over mocked repositories: the signing repository lists one
	 * certificate, of [signerName], and signs any document into a new one-page PDF, and the archiving repository finds
	 * no timestamp in any document and extends it into a new one-page PDF.
	 */
	fun startShellKoin(controller: DocumentOpenController) {
		val configRepository = mockk<ConfigRepository>()
		coEvery { configRepository.getCurrentConfig() } returns
			AppConfig(global = GlobalConfig(), profiles = emptyMap())
		val now = Clock.System.now()
		val signingRepository = mockk<SigningRepository>()
		coEvery { signingRepository.listAvailableCertificates(any()) } returns CertificateDiscoveryResult(
			certificates = listOf(
				AvailableCertificateInfo(
					alias = "produced-signer",
					subjectDN = "CN=$signerName",
					issuerDN = "CN=Produced Document CA",
					validFrom = now - 1.days,
					validTo = now + 365.days,
					tokenType = "PKCS12",
					keyUsages = listOf("digitalSignature"),
				),
			),
		).right()
		coEvery { signingRepository.signDocument(any()) } returns SigningResult(
			outputBytes = pdfBytes(),
			outputName = "signed.pdf",
			signatureId = "S-PRODUCED",
			signatureLevel = "PADES_BASELINE_B",
		).right()
		val archivingRepository = mockk<ArchivingRepository>()
		coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns
			DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false).right()
		coEvery { archivingRepository.extendDocument(any()) } returns ArchivingResult(
			outputBytes = pdfBytes(),
			outputName = "extended.pdf",
			newSignatureLevel = "PAdES-BASELINE-T",
		).right()
		startKoin {
			modules(
				module {
					single<DocumentOpenController> { controller }
					single<ConfigRepository> { configRepository }
					single { SignDocumentUseCase(signingRepository) }
					single { ListCertificatesUseCase(signingRepository) }
					single { UnlockTokenUseCase(signingRepository) }
					single { LoadFileCertificatesUseCase(signingRepository) }
					single { ExtendDocumentUseCase(archivingRepository) }
					single { GetDocumentTimestampInfoUseCase(archivingRepository) }
				},
			)
		}
	}

	/**
	 * Shows the shell in the app's light theme, with a view model store of its own, saving the documents the dialogs
	 * produce into [savedTo] under the name each suggests, as a user who accepts the save dialog's suggestion would.
	 */
	fun ComposeUiTest.showShell(savedTo: File) {
		val uriHandler = mockk<UriHandler>(relaxed = true)
		val saver: suspend (ByteArray, String, String, String?) -> SaveOutcome = { bytes, suggestedName, extension, _ ->
			val file = savedTo.resolve("$suggestedName.$extension")
			file.writeBytes(bytes)
			SaveOutcome.Saved(file.absolutePath)
		}
		setContent {
			CompositionLocalProvider(
				LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
				LocalUriHandler provides uriHandler,
				LocalAppLocale provides "en",
				LocalAppDateFormat provides DateFormat.SYSTEM,
				LocalDocumentSaver provides saver,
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
	 * Whether a node shows [text].
	 */
	fun ComposeUiTest.shows(text: String): Boolean = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

	/**
	 * Waits until a node shows [text], and clicks the one that does and takes clicks.
	 */
	fun ComposeUiTest.clickWhenShown(text: String) {
		waitUntil(timeoutMillis = 10_000) { shows(text) }
		onNode(hasText(text) and hasClickAction()).performClick()
	}

	/**
	 * Resolves the labels the Timestamp dialog's steps look for, and returns the steps: open the dialog from the
	 * toolbar, extend the document once the dialog offers it, and wait until the dialog reports success.
	 */
	suspend fun timestampSteps(): ComposeUiTest.() -> Unit {
		val button = getString(Res.string.toolbar_timestamp_description)
		val extend = getString(Res.string.timestamp_extend_button)
		val success = getString(Res.string.timestamp_success_title)
		return {
			onNodeWithContentDescription(button).performClick()
			clickWhenShown(extend)
			waitUntil(timeoutMillis = 10_000) { shows(success) }
		}
	}

	/**
	 * Resolves the labels the Sign dialog's steps look for, and returns the steps: open the dialog from the toolbar,
	 * pick the certificate of [signerName] from the certificate selector, sign, and wait until the dialog reports
	 * success.
	 */
	suspend fun signSteps(): ComposeUiTest.() -> Unit {
		val button = getString(Res.string.toolbar_sign_description)
		val placeholder = getString(Res.string.signing_select_certificate_placeholder)
		val sign = getString(Res.string.action_sign)
		val success = getString(Res.string.signing_document_signed_successfully)
		return {
			onNodeWithContentDescription(button).performClick()
			waitUntil(timeoutMillis = 10_000) { shows(placeholder) }
			onNodeWithText(placeholder).performClick()
			waitUntil(timeoutMillis = 10_000) {
				onAllNodesWithText(signerName, substring = true).fetchSemanticsNodes().isNotEmpty()
			}
			onNodeWithText(signerName, substring = true).performClick()
			clickWhenShown(sign)
			waitUntil(timeoutMillis = 10_000) { shows(success) }
		}
	}

	/**
	 * Opens a first document through the operating system's requests, has [produce] make the dialog it opens produce
	 * a document, which the shell saves into a temporary directory, and closes the dialog. Checks that the viewer then
	 * shows the saved document, or, when [requestMeanwhile] is set, that a second document the operating system asked
	 * to open while the dialog was open shows instead once both have loaded, and stays. When [savedUnreadable] is set,
	 * the saved file no longer holds a PDF by the time the dialog closes, as when another program changed it, so the
	 * viewer can show only the document the dialog holds.
	 */
	suspend fun checkProducedDocument(
		requestMeanwhile: Boolean,
		savedUnreadable: Boolean = false,
		produce: ComposeUiTest.() -> Unit,
	) {
		val close = getString(Res.string.action_close)
		val first = pdfFile("first-")
		val second = pdfFile("second-")
		val savedTo = tempdir()
		val controller = OsDocumentOpenController()
		startShellKoin(controller)
		try {
			runComposeUiTest {
				showShell(savedTo)
				controller.offer(PlatformFile(first))
				waitUntil(timeoutMillis = 10_000) { shows(first.name) }

				produce()
				if (requestMeanwhile) controller.offer(PlatformFile(second))
				val produced = savedTo.listFiles().orEmpty().single()
				if (savedUnreadable) produced.writeText("not a PDF")
				onNodeWithContentDescription(close).performClick()

				if (requestMeanwhile) {
					waitUntil(timeoutMillis = 10_000) { shows(second.name) }
					waitForIdle()
					shows(second.name) shouldBe true
					shows(produced.name) shouldBe false
				} else {
					waitUntil(timeoutMillis = 10_000) { shows(produced.name) }
				}
			}
		} finally {
			stopKoin()
		}
	}

	test("closing the Timestamp dialog after it saved its document shows the timestamped document") {
		checkProducedDocument(requestMeanwhile = false, produce = timestampSteps())
	}

	test("closing the Sign dialog after it saved its document shows the signed document") {
		checkProducedDocument(requestMeanwhile = false, produce = signSteps())
	}

	test("closing the Sign dialog shows the signed document it holds when the saved file cannot be read back") {
		checkProducedDocument(requestMeanwhile = false, savedUnreadable = true, produce = signSteps())
	}

	test("a document requested while the Timestamp dialog was open shows after the timestamped one, and stays") {
		checkProducedDocument(requestMeanwhile = true, produce = timestampSteps())
	}

	test("a document requested while the Sign dialog was open shows after the signed one, and stays") {
		checkProducedDocument(requestMeanwhile = true, produce = signSteps())
	}
})
