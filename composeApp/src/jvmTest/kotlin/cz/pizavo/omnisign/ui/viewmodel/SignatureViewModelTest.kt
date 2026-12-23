package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.validation.ReportExportFormat
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.config.TrustedSourceId
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.SignaturePanelState
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlin.time.Instant

/**
 * Unit tests for [SignatureViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SignatureViewModelTest : FunSpec({

    val validationRepository = mockk<ValidationRepository>()
    val configRepository = mockk<ConfigRepository>()
    val useCase = ValidateDocumentUseCase(validationRepository)
    val testDispatcher = StandardTestDispatcher()

    /** An opened document of one page, without content, read from [filePath]. */
    fun samplePdfDoc(filePath: String, name: String = "doc.pdf"): PdfDocumentInfo =
        PdfDocumentInfo(name = name, data = ByteArray(0), pageCount = 1, filePath = filePath)

    /** A report on the document named [documentName], with no signatures. */
    fun reportFor(documentName: String): ValidationReport = ValidationReport(
        documentName = documentName,
        validationTime = Instant.parse("2026-03-27T10:00:00Z"),
        overallResult = ValidationResult.VALID,
        signatures = emptyList(),
    )

    /**
     * Make the validation of the document named [name] wait for [gate] and then return [report].
     * Once started it runs to the end even when its coroutine is cancelled, as a DSS validation
     * does, so only a result dropped on return keeps it off the panel.
     */
    fun validationOf(name: String, gate: CompletableDeferred<Unit>, report: ValidationReport) {
        coEvery { validationRepository.validateDocument(match { it.inputName == name }) } coAnswers {
            withContext(NonCancellable) { gate.await() }
            report.right()
        }
    }

    val sampleReport = ValidationReport(
        documentName = "test.pdf",
        validationTime = Instant.parse("2026-03-27T10:00:00Z"),
        overallResult = ValidationResult.VALID,
        signatures = listOf(
            SignatureValidationResult(
                signatureId = "sig-1",
                indication = ValidationIndication.TOTAL_PASSED,
                signedBy = "Test Signer",
                signatureLevel = "PAdES-BASELINE-T",
                signatureTime = Instant.parse("2026-03-27T09:00:00Z"),
                certificate = CertificateInfo(
                    subjectDN = "CN=Test",
                    issuerDN = "CN=CA",
                    serialNumber = "ABCD",
                    validFrom = Instant.parse("2025-01-01T00:00:00Z"),
                    validTo = Instant.parse("2027-01-01T00:00:00Z"),
                ),
            )
        ),
    )

    beforeTest {
        clearMocks(validationRepository, configRepository)
        coEvery { configRepository.getCurrentConfig() } returns AppConfig()
        Dispatchers.setMain(testDispatcher)
    }

    afterTest {
        Dispatchers.resetMain()
    }

    test("initial state is Idle with no document") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)

        vm.state.value.shouldBeInstanceOf<SignaturePanelState.Idle>()
        (vm.state.value as SignaturePanelState.Idle).hasDocument shouldBe false
    }

    test("onDocumentChanged sets Idle with hasDocument true") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
        vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))

        val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Idle>()
        state.hasDocument shouldBe true
    }

    test("onDocumentChanged with null resets to Idle without document") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
        vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
        vm.onDocumentChanged(null)

        val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Idle>()
        state.hasDocument shouldBe false
    }

    test("loadSignatures is no-op when no document is loaded") {
        runTest(testDispatcher) {
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.loadSignatures()
            advanceUntilIdle()

            vm.state.value.shouldBeInstanceOf<SignaturePanelState.Idle>()
        }
    }

    test("loadSignatures transitions to Loaded on success") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>()
            state.report.documentName shouldBe "test.pdf"
            state.report.signatures.size shouldBe 1
        }
    }

    test("loadSignatures sets alertIfNotEuLotl when EU LOTL usage and the alert are both on") {
        runTest(testDispatcher) {
            val base = AppConfig()
            coEvery { configRepository.getCurrentConfig() } returns base.copy(
                global = base.global.copy(
                    validation = base.global.validation.copy(useEuLotl = true, alertIfNotEuLotl = true),
                ),
            )
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>()
            state.alertIfNotEuLotl shouldBe true
        }
    }

    test("loadSignatures gates alertIfNotEuLotl to false when EU LOTL usage is off") {
        runTest(testDispatcher) {
            val base = AppConfig()
            coEvery { configRepository.getCurrentConfig() } returns base.copy(
                global = base.global.copy(
                    validation = base.global.validation.copy(useEuLotl = false, alertIfNotEuLotl = true),
                ),
            )
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>()
            state.alertIfNotEuLotl shouldBe false
        }
    }

    test("loadSignatures leaves alertIfNotEuLotl false when the alert setting is off") {
        runTest(testDispatcher) {
            val base = AppConfig()
            coEvery { configRepository.getCurrentConfig() } returns base.copy(
                global = base.global.copy(
                    validation = base.global.validation.copy(useEuLotl = true, alertIfNotEuLotl = false),
                ),
            )
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>()
            state.alertIfNotEuLotl shouldBe false
        }
    }

    test("loadSignatures transitions to Error on failure") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns
                    ValidationError.ValidationFailed(text = LocalizableText.Literal("Corrupted PDF")).left()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/bad.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Error>()
            state.text shouldBe LocalizableText.Literal("Corrupted PDF")
            state.fromConfiguration shouldBe false
        }
    }

    test("a configuration that cannot be resolved is shown as a configuration error and nothing is validated") {
        runTest(testDispatcher) {
            val global = GlobalConfig(disabledHashAlgorithms = setOf(HashAlgorithm.SHA512))
            val configs = listOf(
                AppConfig(global = global.copy(defaultHashAlgorithm = HashAlgorithm.SHA512)),
                AppConfig(
                    global = global,
                    profiles = mapOf("strict" to ProfileConfig(name = "strict", hashAlgorithm = HashAlgorithm.SHA512)),
                    activeProfile = "strict",
                ),
            )
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            for (config in configs) {
                coEvery { configRepository.getCurrentConfig() } returns config
                val refusal = ResolvedConfig.resolve(
                    global = config.global,
                    profile = config.activeProfile?.let { config.profiles[it] },
                    operationOverrides = null,
                ).shouldBeLeft()
                val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
                vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
                vm.loadSignatures()
                advanceUntilIdle()

                vm.state.value shouldBe SignaturePanelState.Error(refusal.localizableText(), fromConfiguration = true)
            }
            coVerify(exactly = 0) { validationRepository.validateDocument(any()) }
        }
    }

    test("once the configuration cannot be resolved, validation waits for none of the trusted lists it named") {
        runTest(testDispatcher) {
            val running = MutableStateFlow<Set<TrustedSourceId>>(emptySet())
            val port = mockk<TrustedListRefreshPort>()
            every { port.running } returns running
            every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher, port)
            advanceUntilIdle()
            coEvery { configRepository.getCurrentConfig() } returns AppConfig(
                global = GlobalConfig(
                    defaultHashAlgorithm = HashAlgorithm.SHA512,
                    disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
                ),
            )
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            running.value = setOf(TrustedSourceId.EuLotl)
            advanceUntilIdle()

            vm.validationBlocked.value shouldBe false
        }
    }

    test("a validation waits for the trusted lists of the configuration it reads") {
        runTest(testDispatcher) {
            val running = MutableStateFlow<Set<TrustedSourceId>>(setOf(TrustedSourceId.EuLotl))
            val port = mockk<TrustedListRefreshPort>()
            every { port.running } returns running
            every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
            coEvery { configRepository.getCurrentConfig() } returns AppConfig(
                global = GlobalConfig(validation = ValidationConfig(useEuLotl = false)),
            )
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher, port)
            advanceUntilIdle()
            vm.validationBlocked.value shouldBe false

            coEvery { configRepository.getCurrentConfig() } returns AppConfig()
            vm.onDocumentChanged(samplePdfDoc("/path/to/signed.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            vm.validationBlocked.value shouldBe true
        }
    }

    test("onDocumentChanged resets Loaded state back to Idle") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/first.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()
            vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>()

            vm.onDocumentChanged(samplePdfDoc("/second.pdf"))
            val state = vm.state.value.shouldBeInstanceOf<SignaturePanelState.Idle>()
            state.hasDocument shouldBe true
        }
    }

    test("a validation still running when another document opens never shows its result for that document") {
        runTest(testDispatcher) {
            val gate = CompletableDeferred<Unit>()
            validationOf("a.pdf", gate, reportFor("a.pdf"))

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/docs/a.pdf", name = "a.pdf"))
            vm.loadSignatures()
            runCurrent()
            vm.state.value shouldBe SignaturePanelState.Loading

            vm.onDocumentChanged(samplePdfDoc("/docs/b.pdf", name = "b.pdf"))
            gate.complete(Unit)
            advanceUntilIdle()

            vm.state.value shouldBe SignaturePanelState.Idle(hasDocument = true)
            vm.exportReport(ReportExportFormat.TXT).shouldBeNull()
            vm.suggestedReportFileName(ReportExportFormat.TXT).shouldBeNull()
        }
    }

    test("a validation failure for a document closed meanwhile is not shown") {
        runTest(testDispatcher) {
            val gate = CompletableDeferred<Unit>()
            coEvery { validationRepository.validateDocument(any()) } coAnswers {
                withContext(NonCancellable) { gate.await() }
                ValidationError.ValidationFailed(text = LocalizableText.Literal("Corrupted PDF")).left()
            }

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/docs/a.pdf", name = "a.pdf"))
            vm.loadSignatures()
            runCurrent()

            vm.onDocumentChanged(null)
            gate.complete(Unit)
            advanceUntilIdle()

            vm.state.value shouldBe SignaturePanelState.Idle(hasDocument = false)
        }
    }

    test("the new document's result stays when the previous document's validation finishes after it") {
        runTest(testDispatcher) {
            val gateA = CompletableDeferred<Unit>()
            val gateB = CompletableDeferred<Unit>()
            validationOf("a.pdf", gateA, reportFor("a.pdf"))
            validationOf("b.pdf", gateB, reportFor("b.pdf"))

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/docs/a.pdf", name = "a.pdf"))
            vm.loadSignatures()
            runCurrent()
            vm.onDocumentChanged(samplePdfDoc("/docs/b.pdf", name = "b.pdf"))
            vm.loadSignatures()
            runCurrent()

            gateB.complete(Unit)
            advanceUntilIdle()
            vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>().report.documentName shouldBe "b.pdf"

            gateA.complete(Unit)
            advanceUntilIdle()
            vm.state.value.shouldBeInstanceOf<SignaturePanelState.Loaded>().report.documentName shouldBe "b.pdf"
            vm.suggestedReportFileName(ReportExportFormat.TXT) shouldBe "b.report"
        }
    }

    test("exportReport(TXT) returns formatted text when Loaded") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val text = vm.exportReport(ReportExportFormat.TXT).shouldNotBeNull()
            text shouldContain "test.pdf"
            text shouldContain "VALID"
            text shouldContain "Test Signer"
            text shouldContain "PAdES-BASELINE-T"
            text shouldContain "CN=Test"
        }
    }

    test("exportReport returns null for all formats when not Loaded") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)

        ReportExportFormat.entries.forEach { format ->
            vm.exportReport(format).shouldBeNull()
        }
    }

    test("exportReport(JSON) returns valid JSON when Loaded") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val json = vm.exportReport(ReportExportFormat.JSON).shouldNotBeNull()
            json shouldContain "\"documentName\""
            json shouldContain "test.pdf"
            json shouldContain "\"overallResult\""
            json shouldContain "VALID"
            json shouldContain "\"signatures\""
            json shouldContain "Test Signer"
        }
    }

    test("exportReport(TXT) writes its dates in the date format the user chose") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val text = vm.exportReport(ReportExportFormat.TXT, DateFormat.ISO_8601).shouldNotBeNull()
            text shouldContain "Validation time: 2026-03-27, "
            text shouldNotContain "March"
            vm.exportReport(ReportExportFormat.TXT).shouldNotBeNull() shouldContain "27 March 2026"
        }
    }

    test("exportReport writes OmniSign's texts as the caller renders them, and dates in the caller's language") {
        runTest(testDispatcher) {
            val report = sampleReport.copy(notices = listOf(LocalizableText.Literal("A notice.")))
            val render: (LocalizableText) -> String = { "<${it.english()}>" }
            coEvery { validationRepository.validateDocument(any()) } returns report.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val text = vm.exportReport(ReportExportFormat.TXT, language = "cs", render = render).shouldNotBeNull()
            text shouldContain "<Document>: "
            text shouldContain "<A notice.>"
            text shouldContain "27. března 2026"
            val json = vm.exportReport(ReportExportFormat.JSON, language = "cs", render = render).shouldNotBeNull()
            json shouldContain "\"<A notice.>\""
            json shouldContain "\"overallResult\": \"VALID\""
            json shouldContain "\"validationTime\": \"2026-03-27T10:00:00Z\""
        }
    }

    test("exportReport returns raw XML when raw reports are present") {
        runTest(testDispatcher) {
            val reportWithRaw = sampleReport.copy(
                rawReports = mapOf(
                    RawReportFormat.XML_SIMPLE to "<SimpleReport>ok</SimpleReport>",
                    RawReportFormat.XML_DETAILED to "<DetailedReport>full</DetailedReport>",
                )
            )
            coEvery { validationRepository.validateDocument(any()) } returns reportWithRaw.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            vm.exportReport(ReportExportFormat.XML_SIMPLE) shouldBe "<SimpleReport>ok</SimpleReport>"
            vm.exportReport(ReportExportFormat.XML_DETAILED) shouldBe "<DetailedReport>full</DetailedReport>"
            vm.exportReport(ReportExportFormat.XML_DIAGNOSTIC).shouldBeNull()
            vm.exportReport(ReportExportFormat.XML_ETSI).shouldBeNull()
        }
    }

    test("availableExportFormats returns empty when not Loaded") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
        vm.availableExportFormats() shouldBe emptyList()
    }

    test("availableExportFormats always includes TXT and JSON") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val formats = vm.availableExportFormats()
            formats shouldContain ReportExportFormat.TXT
            formats shouldContain ReportExportFormat.JSON
        }
    }

    test("availableExportFormats includes XML formats only when raw reports are present") {
        runTest(testDispatcher) {
            val reportWithRaw = sampleReport.copy(
                rawReports = mapOf(RawReportFormat.XML_SIMPLE to "<SimpleReport/>")
            )
            coEvery { validationRepository.validateDocument(any()) } returns reportWithRaw.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/file.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            val formats = vm.availableExportFormats()
            formats shouldContain ReportExportFormat.XML_SIMPLE
            formats shouldNotContain ReportExportFormat.XML_DETAILED
            formats shouldNotContain ReportExportFormat.XML_DIAGNOSTIC
            formats shouldNotContain ReportExportFormat.XML_ETSI
        }
    }

    test("validation is blocked while a required trusted source is refreshing") {
        runTest(testDispatcher) {
            val running = MutableStateFlow<Set<TrustedSourceId>>(emptySet())
            val port = mockk<TrustedListRefreshPort>()
            every { port.running } returns running
            every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher, port)
            advanceUntilIdle()
            vm.validationBlocked.value shouldBe false

            running.value = setOf(TrustedSourceId.EuLotl)
            advanceUntilIdle()
            vm.validationBlocked.value shouldBe true

            running.value = emptySet()
            advanceUntilIdle()
            vm.validationBlocked.value shouldBe false
        }
    }

    test("refreshRequiredSources waits for the trusted lists of the configuration as it is now") {
        runTest(testDispatcher) {
            val port = mockk<TrustedListRefreshPort>()
            every { port.running } returns MutableStateFlow(setOf(TrustedSourceId.EuLotl))
            every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
            val withoutLotl = AppConfig(global = GlobalConfig(validation = ValidationConfig(useEuLotl = false)))
            coEvery { configRepository.getCurrentConfig() } returns withoutLotl
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher, port)
            advanceUntilIdle()
            vm.validationBlocked.value shouldBe false

            for ((config, blocked) in listOf(AppConfig() to true, withoutLotl to false)) {
                coEvery { configRepository.getCurrentConfig() } returns config
                vm.refreshRequiredSources()
                advanceUntilIdle()

                vm.validationBlocked.value shouldBe blocked
            }
        }
    }

    test("a slower read of the earlier configuration does not undo refreshRequiredSources") {
        runTest(testDispatcher) {
            val port = mockk<TrustedListRefreshPort>()
            every { port.running } returns MutableStateFlow(setOf(TrustedSourceId.EuLotl))
            every { port.trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
            val gate = CompletableDeferred<Unit>()
            coEvery { configRepository.getCurrentConfig() } coAnswers {
                gate.await()
                AppConfig()
            }
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher, port)
            runCurrent()
            coEvery { configRepository.getCurrentConfig() } returns
                AppConfig(global = GlobalConfig(validation = ValidationConfig(useEuLotl = false)))

            vm.refreshRequiredSources()
            runCurrent()
            gate.complete(Unit)
            advanceUntilIdle()

            vm.validationBlocked.value shouldBe false
        }
    }

    test("without a refresh port the configuration is not read before a validation asks for it") {
        runTest(testDispatcher) {
            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.refreshRequiredSources()
            advanceUntilIdle()

            coVerify(exactly = 0) { configRepository.getCurrentConfig() }
        }
    }

    test("suggestedReportFileName derives the name from the loaded document") {
        runTest(testDispatcher) {
            coEvery { validationRepository.validateDocument(any()) } returns sampleReport.right()

            val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
            vm.onDocumentChanged(samplePdfDoc("/path/to/test.pdf"))
            vm.loadSignatures()
            advanceUntilIdle()

            vm.suggestedReportFileName(ReportExportFormat.TXT) shouldBe "test.report"
            vm.suggestedReportFileName(ReportExportFormat.XML_SIMPLE) shouldBe "test.simple"
        }
    }

    test("suggestedReportFileName is null when no report is loaded") {
        val vm = SignatureViewModel(useCase, configRepository, testDispatcher)
        vm.suggestedReportFileName(ReportExportFormat.TXT).shouldBeNull()
    }
})
