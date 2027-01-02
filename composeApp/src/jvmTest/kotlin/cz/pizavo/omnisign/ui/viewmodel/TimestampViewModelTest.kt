package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotBeIn
import io.kotest.matchers.collections.shouldNotContain
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.GetDocumentTimestampInfoUseCase
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.RenewalOfferError
import cz.pizavo.omnisign.ui.model.TimestampDialogState
import cz.pizavo.omnisign.ui.model.TimestampType
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext

/**
 * Unit tests for [TimestampViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TimestampViewModelTest : FunSpec({

	val archivingRepository = mockk<ArchivingRepository>()
	val configRepository = savingConfigRepository()
	val extendUseCase = ExtendDocumentUseCase(archivingRepository)
	val getTimestampInfoUseCase = GetDocumentTimestampInfoUseCase(archivingRepository)
	val testDispatcher = StandardTestDispatcher()

	val noTimestamps = DocumentTimestampInfo(hasDocumentTimestamp = false, containsLtData = false)
	val hasDocTs = DocumentTimestampInfo(hasDocumentTimestamp = true, containsLtData = true)
	val hasLtOnly = DocumentTimestampInfo(
		hasDocumentTimestamp = false,
		containsLtData = true,
		hasSignatureTimestamp = true,
		level = SignatureLevel.PADES_BASELINE_LT,
	)
	val hasSigTsOnly = DocumentTimestampInfo(
		hasDocumentTimestamp = false,
		containsLtData = false,
		hasSignatureTimestamp = true,
	)

	val appConfig = AppConfig(
		global = GlobalConfig(),
		profiles = emptyMap(),
	)

	beforeEach {
		io.mockk.clearMocks(archivingRepository, configRepository)
		configRepository.changesBySaving()
		coEvery { configRepository.getCurrentConfig() } returns appConfig
		coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns noTimestamps.right()
		Dispatchers.setMain(testDispatcher)
	}

	afterEach {
		Dispatchers.resetMain()
	}

	/** An opened document of one page, without content, read from [filePath], or from no file when it is `null`. */
	fun sampleDoc(filePath: String? = "/tmp/signed.pdf", name: String = "signed.pdf"): PdfDocumentInfo =
		PdfDocumentInfo(name = name, data = ByteArray(0), pageCount = 1, filePath = filePath)

	/** The destination the save dialog would return, where the extension writes the bytes it produced. */
	val extendedPath = "/tmp/signed-extended.pdf"

	/** A ViewModel on the mocked repositories, which with [prefetchInspection] inspects a document once opened. */
	fun buildVm(prefetchInspection: Boolean = true) = TimestampViewModel(
		extendUseCase,
		getTimestampInfoUseCase,
		configRepository,
		ioDispatcher = testDispatcher,
		prefetchInspection = prefetchInspection,
	)

	test("initial state is Idle") {
		buildVm().state.value.shouldBeInstanceOf<TimestampDialogState.Idle>()
	}

	test("open transitions to Ready with Archival Timestamp as default") {
		runTest(testDispatcher) {
			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_B
			state.unavailableTypes shouldBe emptySet()
			state.suggestedName shouldContain "-extended"
		}
	}

	test("open marks Signature Timestamp unavailable when document has a document timestamp") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasDocTs.right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.unavailableTypes shouldBe setOf(TimestampType.SIGNATURE_TIMESTAMP)
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		}
	}

	test("open defaults to the revocation option at B-T level for a timestamped document") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasSigTsOnly.right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_T
			state.timestampType shouldBe TimestampType.SIGNATURE_TIMESTAMP
			state.unavailableTypes shouldBe emptySet()
		}
	}

	test("onDocumentChanged pre-fetches timestamp info for the given file") {
		runTest(testDispatcher) {
			val doc = sampleDoc(filePath = "/tmp/test-doc.pdf", name = "test-doc.pdf")
			val vm = buildVm()
			vm.onDocumentChanged(doc)
			advanceUntilIdle()

			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(doc.data, any()) }
		}
	}

	test("open falls back to fresh fetch when no prior onDocumentChanged was called") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasDocTs.right()

			val vm = buildVm()
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.unavailableTypes shouldBe setOf(TimestampType.SIGNATURE_TIMESTAMP)
			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
		}
	}

	test("a failed inspection is reported rather than read as a document with no timestamps") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns
					ArchivingError.ExtensionFailed(text = LocalizableText.Literal("corrupt file")).left()

			val vm = buildVm()
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(LocalizableText.Literal("corrupt file"), null)
		}
	}

	test("an unreadable trust store is shown instead of the options for a document whose level it hides") {
		runTest(testDispatcher) {
			val unreadable = TrustStoreError.indexUnreadable("/config/trusted-certs/contents.cbor")
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns unreadable.left()

			val vm = buildVm()
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(unreadable.text, unreadable.details)
		}
	}

	test("a failed pre-fetch is not kept, so opening the dialog inspects the document again") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returnsMany listOf(
				ArchivingError.ExtensionFailed(text = LocalizableText.Literal("busy")).left(),
				hasDocTs.right(),
			)

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
			coVerify(exactly = 2) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
		}
	}

	test("with the pre-fetch off, loading a document does not inspect it") {
		runTest(testDispatcher) {
			val vm = buildVm(prefetchInspection = false)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			coVerify(exactly = 0) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
		}
	}

	test("with the pre-fetch off, the dialog inspects the document when it opens") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasDocTs.right()

			val vm = buildVm(prefetchInspection = false)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
		}
	}

	test("the dialog shows that it is inspecting the document until the options are known") {
		runTest(testDispatcher) {
			val vm = buildVm(prefetchInspection = false)

			vm.open(sampleDoc())

			vm.state.value shouldBe TimestampDialogState.Inspecting
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
		}
	}

	test("closing the dialog while it inspects keeps the late result from bringing the form back") {
		runTest(testDispatcher) {
			val inspecting = CompletableDeferred<Unit>()
			val finish = CompletableDeferred<Unit>()
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } coAnswers {
				withContext(NonCancellable) {
					inspecting.complete(Unit)
					finish.await()
				}
				hasDocTs.right()
			}

			val vm = buildVm(prefetchInspection = false)
			vm.open(sampleDoc())
			advanceUntilIdle()
			inspecting.isCompleted shouldBe true

			vm.dismiss()
			finish.complete(Unit)
			advanceUntilIdle()

			vm.state.value shouldBe TimestampDialogState.Idle
		}
	}

	test("opening the dialog again drops an earlier open that is still inspecting") {
		runTest(testDispatcher) {
			val finishFirst = CompletableDeferred<Unit>()
			var inspections = 0
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } coAnswers {
				inspections++
				if (inspections == 1) {
					withContext(NonCancellable) { finishFirst.await() }
					hasDocTs.right()
				} else {
					noTimestamps.right()
				}
			}

			val vm = buildVm(prefetchInspection = false)
			vm.open(sampleDoc(filePath = "/tmp/first.pdf", name = "first.pdf"))
			advanceUntilIdle()
			vm.open(sampleDoc(filePath = "/tmp/second.pdf", name = "second.pdf"))
			advanceUntilIdle()
			finishFirst.complete(Unit)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.suggestedName shouldContain "second"
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_B
		}
	}

	val corpActive = AppConfig(
		global = GlobalConfig(),
		profiles = mapOf("corp" to ProfileConfig(name = "corp")),
		activeProfile = "corp",
	)

	test("the pre-fetch inspects the document under the active profile's configuration") {
		runTest(testDispatcher) {
			coEvery { configRepository.getCurrentConfig() } returns corpActive
			val doc = sampleDoc()

			val vm = buildVm()
			vm.onDocumentChanged(doc)
			advanceUntilIdle()

			coVerify(exactly = 1) {
				archivingRepository.getDocumentTimestampInfo(doc.data, match { it.profileName == "corp" })
			}
		}
	}

	test("open reuses the pre-fetched inspection while the configuration is unchanged") {
		runTest(testDispatcher) {
			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(any(), any()) }
		}
	}

	test("open inspects the document again when the profile changed since the pre-fetch") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), matchNullable { it?.profileName == null }) } returns
					hasSigTsOnly.right()
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), match { it.profileName == "corp" }) } returns
					hasLtOnly.right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			coEvery { configRepository.getCurrentConfig() } returns corpActive
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LT
			coVerify(exactly = 1) {
				archivingRepository.getDocumentTimestampInfo(any(), match { it.profileName == "corp" })
			}
		}
	}

	test("updateState modifies Ready state") {
		runTest(testDispatcher) {
			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.timestampType shouldBe TimestampType.SIGNATURE_TIMESTAMP
		}
	}

	test("open reports the level DSS determined, not the one the structure suggests") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns DocumentTimestampInfo(
				hasDocumentTimestamp = true,
				containsLtData = false,
				hasSignatureTimestamp = true,
				level = SignatureLevel.PADES_BASELINE_T,
			).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_T
			state.unavailableTypes shouldBe setOf(TimestampType.SIGNATURE_TIMESTAMP)
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
		}
	}

	test("a B-T document stamped by a document timestamp opens on the archival option and extends to B-LTA") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns DocumentTimestampInfo(
				hasDocumentTimestamp = true,
				containsLtData = false,
				level = SignatureLevel.PADES_BASELINE_T,
			).right()
			val parameters = slot<ArchivingParameters>()
			coEvery { archivingRepository.extendDocument(capture(parameters)) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val vm = buildVm()
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.unavailableTypes shouldBe setOf(TimestampType.SIGNATURE_TIMESTAMP)
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
			vm.extend()
			advanceUntilIdle()
			parameters.captured.targetLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		}
	}

	test("a document signed again after it was archived opens at B-B on the archival option and extends to B-LTA") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns DocumentTimestampInfo(
				hasDocumentTimestamp = true,
				containsLtData = false,
				hasSignatureTimestamp = true,
				level = SignatureLevel.PADES_BASELINE_B,
			).right()
			val parameters = slot<ArchivingParameters>()
			coEvery { archivingRepository.extendDocument(capture(parameters)) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PADES_BASELINE_LTA",
					).right()

			val vm = buildVm()
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_B
			state.unavailableTypes shouldBe setOf(TimestampType.SIGNATURE_TIMESTAMP)
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
			vm.extend()
			advanceUntilIdle()
			parameters.captured.targetLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		}
	}

	test("open reports unusable validation data without proposing a replacement that cannot exist") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns DocumentTimestampInfo(
				hasDocumentTimestamp = false,
				containsLtData = true,
				hasSignatureTimestamp = true,
				level = SignatureLevel.PADES_BASELINE_LT,
				ltMaterialUsable = false,
			).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LT
			state.ltMaterialUsable shouldBe false
			state.timestampType shouldBe TimestampType.ARCHIVAL_TIMESTAMP
			state.timestampType shouldNotBeIn state.unavailableTypes
		}
	}

	test("open falls back to the structural guess when no level could be established") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasSigTsOnly.right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
				.currentLevel shouldBe SignatureLevel.PADES_BASELINE_T
		}
	}

	test("the structural fallback agrees with the options the dialog offers") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns DocumentTimestampInfo(
				hasDocumentTimestamp = true,
				containsLtData = false,
				hasSignatureTimestamp = false,
				level = null,
			).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
			state.timestampType shouldNotBeIn state.unavailableTypes
		}
	}

	test("extend transitions to Success on successful extension") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>()
			state.outputFile shouldBe "/tmp/signed-extended.pdf"
			state.newLevel shouldBe "PAdES-BASELINE-LTA"
		}
	}

	test("extend that embedded no revocation data asks before saving, holding the bytes, with the warnings whole") {
		val missing = AnnotatedWarning(
			summary = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "2 certificates"),
			affectedIds = listOf("C-AAAA", "C-BBBB"),
			idNames = mapOf("C-AAAA" to "Alice"),
		)
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						annotatedWarnings = listOf(missing),
						revocationDataMissing = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()
			state.outputHeld shouldBe true
			state.missedLevel shouldBe null
			state.warnings shouldBe listOf(missing)
		}
	}

	test("an extension below its level asks before saving, and names the level reached here and once saved") {
		val shortfall = AnnotatedWarning(
			LocalizableText.of(
				MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED, "1 certificate", "PADES_BASELINE_T", "PADES_BASELINE_LTA",
			),
		)
		val unconfirmed = AnnotatedWarning(
			LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, "PADES_BASELINE_LTA"),
		)
		val results = listOf(
			Triple(SignatureLevel.PADES_BASELINE_T, shortfall, "PADES_BASELINE_T"),
			Triple(null, unconfirmed, "UNKNOWN"),
		)
		runTest(testDispatcher) {
			for ((achieved, warning, shown) in results) {
				coEvery { archivingRepository.extendDocument(any()) } returns
						ArchivingResult(
							outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
							newSignatureLevel = (achieved ?: SignatureLevel.PADES_BASELINE_LTA).name,
							annotatedWarnings = listOf(warning),
							achievedLevel = achieved,
						).right()

				val vm = buildVm()
				vm.onDocumentChanged(sampleDoc())
				advanceUntilIdle()
				vm.open(sampleDoc())
				advanceUntilIdle()
				vm.updateState { it.copy(timestampType = TimestampType.ARCHIVAL_TIMESTAMP) }
				vm.extend()
				advanceUntilIdle()

				vm.state.value shouldBe TimestampDialogState.RevocationWarning(
					warnings = listOf(warning),
					outputHeld = true,
					missedLevel = SignatureLevel.PADES_BASELINE_LTA,
					reachedLevel = shown,
				)

				vm.acceptRevocationWarning()
				advanceUntilIdle()
				vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()
				vm.completeSave(SaveOutcome.Saved(extendedPath))
				advanceUntilIdle()

				vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>().newLevel shouldBe shown
			}
		}
	}

	test("the B-T extension made in place of a failed B-LT one asks as well when it falls short") {
		val shortfall = AnnotatedWarning(
			LocalizableText.of(MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING, "PADES_BASELINE_B", "PADES_BASELINE_T"),
		)
		runTest(testDispatcher) {
			coEvery {
				archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_LT })
			} returns ArchivingError.revocationInfoFailed().left()
			coEvery {
				archivingRepository.extendDocument(match { it.targetLevel == SignatureLevel.PADES_BASELINE_T })
			} returns ArchivingResult(
				outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
				newSignatureLevel = "PADES_BASELINE_B",
				annotatedWarnings = listOf(shortfall),
				achievedLevel = SignatureLevel.PADES_BASELINE_B,
			).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>().outputHeld shouldBe false

			vm.acceptRevocationWarning()
			advanceUntilIdle()

			vm.state.value shouldBe TimestampDialogState.RevocationWarning(
				warnings = listOf(shortfall),
				outputHeld = true,
				missedLevel = SignatureLevel.PADES_BASELINE_T,
				reachedLevel = "PADES_BASELINE_B",
			)
		}
	}

	test("a revocation refresh that obtained nothing newer says so before the save prompt, naming the certificates") {
		val stale = AnnotatedWarning(
			summary = LocalizableText.of(
				MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME,
				"1 certificate",
				"2026-09-01 10:00 UTC",
			),
			affectedIds = listOf("C-AAAA"),
			idNames = mapOf("C-AAAA" to "Alice"),
		)
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						annotatedWarnings = listOf(stale),
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationNotRefreshed>()
			state.warnings shouldBe listOf(stale)
		}
	}

	test("continuing past a not-refreshed notice saves the held bytes without re-extending") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationNotRefreshed>()

			vm.acceptRevocationWarning()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>().newLevel shouldBe "PAdES-BASELINE-LT"
			coVerify(exactly = 1) { archivingRepository.extendDocument(any()) }
		}
	}

	test("aborting a not-refreshed notice returns to the form and writes nothing") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationNotRefreshed>()

			vm.abortAfterRevocationWarning()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			vm.pendingOutputBytes shouldBe null
		}
	}

	test("adding a document's first revocation data goes to the save prompt, though the data predates the signature") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasSigTsOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						annotatedWarnings = listOf(
							AnnotatedWarning(
								summary = LocalizableText.Literal("Newer revocation data is due by 2026-09-01"),
							),
						),
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>().timestampType shouldBe
					TimestampType.SIGNATURE_TIMESTAMP
			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>().warnings.map { it.summary } shouldBe
					listOf(LocalizableText.Literal("Newer revocation data is due by 2026-09-01"))
		}
	}

	test("an archival extension goes to the save prompt, though its revocation data predates the signature") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>().timestampType shouldBe
					TimestampType.ARCHIVAL_TIMESTAMP
			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()
		}
	}

	test("a deficient extension outranks a not-refreshed one when both are reported") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-T",
						revocationDataMissing = true,
						revocationNotRefreshed = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>().outputHeld shouldBe true
		}
	}

	test("continuing past a held-output revocation warning saves those bytes without re-extending") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
						revocationDataMissing = true,
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()

			vm.acceptRevocationWarning()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>().newLevel shouldBe "PAdES-BASELINE-LT"
			coVerify(exactly = 1) { archivingRepository.extendDocument(any()) }
		}
	}

	test("extend transitions to Error on generic failure") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.ExtensionFailed(
						text = LocalizableText.Literal("Extension failed"),
						details = "TSA unavailable",
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(LocalizableText.Literal("Extension failed"), "TSA unavailable")
		}
	}

	test("extend to LT with revocation error shows RevocationWarning, keeping DSS's details apart, without LT data") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
						details = "OCSP responder unreachable",
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()
			state.warnings shouldBe listOf(
				AnnotatedWarning(summary = LocalizableText.Literal("Failed to obtain revocation information")),
			)
			state.details shouldBe "OCSP responder unreachable"
			state.outputHeld shouldBe false
		}
	}

	test("extend to LT with revocation error shows Error when document already contains LT data") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasLtOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
						details = "OCSP responder unreachable",
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
			state.content.shouldBeInstanceOf<ErrorMessage.RevocationRefreshFailed>()
		}
	}

	test("extend to LT with revocation error leaves a B-T document unchanged, offering no B-T fallback") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.getDocumentTimestampInfo(any(), any()) } returns hasSigTsOnly.right()
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
						details = "OCSP responder unreachable",
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>().timestampType shouldBe
					TimestampType.SIGNATURE_TIMESTAMP
			vm.extend()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
			state.content shouldBe ErrorMessage.RevocationNotObtained("OCSP responder unreachable")
			coVerify(exactly = 1) { archivingRepository.extendDocument(any()) }
		}
	}

	test("extend to LTA with revocation error shows Error not RevocationWarning") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
						details = "OCSP unreachable",
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Error>()
		}
	}

	test("acceptRevocationWarning retries extend at B-T level") {
		runTest(testDispatcher) {
			var callCount = 0
			coEvery { archivingRepository.extendDocument(any()) } answers {
				callCount++
				if (callCount == 1) {
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
					).left()
				} else {
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PADES_BASELINE_T",
					).right()
				}
			}

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()

			vm.acceptRevocationWarning()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>()
			state.newLevel shouldBe "PADES_BASELINE_T"
			callCount shouldBe 2

			coVerify(exactly = 2) { archivingRepository.extendDocument(any()) }
		}
	}

	test("completeSave(Cancelled) discards the extended bytes and restores Ready") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.AwaitingSave>()
			vm.completeSave(SaveOutcome.Cancelled)

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
		}
	}

	test("abortAfterRevocationWarning returns to Ready state") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
					).left()

			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()

			vm.abortAfterRevocationWarning()

			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.timestampType shouldBe TimestampType.SIGNATURE_TIMESTAMP
		}
	}

	test("dismiss resets state to Idle") {
		runTest(testDispatcher) {
			val vm = buildVm()
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.dismiss()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Idle>()
		}
	}

	test("pendingRenewalOffer is populated after LTA extension with addToRenewalJob checked") {
		runTest(testDispatcher) {
			val ltaConfig = AppConfig(
				global = GlobalConfig(),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(addToRenewalJob = true) }
			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>()
			val offer = vm.pendingRenewalOffer.value
			offer.shouldNotBeNull()
			offer.outputFile shouldBe "/tmp/signed-extended.pdf"
			offer.availableProfiles shouldBe listOf("prod")
		}
	}

	/**
	 * Extend a document to B-LTA with Add to renewal job ticked, with the renewal job `nightly` configured and
	 * every save of the configuration answered by [saved], and return the ViewModel with its renewal offer
	 * pending. The renewal jobs are run by [scheduler], when there is one.
	 */
	suspend fun TestScope.extendWithRenewalOffer(
		saved: OperationResult<Unit>,
		scheduler: SchedulerPort? = null,
	): TimestampViewModel {
		val config = AppConfig(
			global = GlobalConfig(),
			renewalJobs = mapOf("nightly" to RenewalJob(name = "nightly", globs = listOf("/archive/*.pdf"))),
		)
		coEvery { configRepository.getCurrentConfig() } returns config
		coEvery { configRepository.loadConfig() } returns config.right()
		coEvery { configRepository.saveConfig(any()) } returns saved
		coEvery { archivingRepository.extendDocument(any()) } returns
				ArchivingResult(
					outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
					newSignatureLevel = "PAdES-BASELINE-LTA",
				).right()
		val vm = TimestampViewModel(
			extendUseCase, getTimestampInfoUseCase, configRepository, RenewalJobAssigner(configRepository, scheduler),
			testDispatcher,
		)
		vm.onDocumentChanged(sampleDoc())
		advanceUntilIdle()
		vm.open(sampleDoc())
		advanceUntilIdle()
		vm.updateState { it.copy(addToRenewalJob = true) }
		vm.extend()
		advanceUntilIdle()
		vm.completeSave(SaveOutcome.Saved(extendedPath))
		advanceUntilIdle()
		vm.pendingRenewalOffer.value.shouldNotBeNull()
		return vm
	}

	test("the renewal offer shows a job as assigned once the configuration is saved") {
		runTest(testDispatcher) {
			val assigning = extendWithRenewalOffer(saved = Unit.right())
			assigning.createAndAssignJob(RenewalJob(name = "nightly", globs = listOf(extendedPath)))
			advanceUntilIdle()
			assigning.pendingRenewalOffer.value.shouldNotBeNull().error shouldBe
				RenewalOfferError.JobAlreadyExists("nightly")
			assigning.assignToExistingJob("nightly")
			val creating = extendWithRenewalOffer(saved = Unit.right())
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(extendedPath)))
			advanceUntilIdle()

			for ((vm, jobName) in listOf(assigning to "nightly", creating to "weekly")) {
				val offer = vm.pendingRenewalOffer.value.shouldNotBeNull()
				offer.assignedJobName shouldBe jobName
				offer.error.shouldBeNull()
			}
		}
	}

	test("the renewal offer says whether the scheduler is switched off once a job is assigned") {
		runTest(testDispatcher) {
			val scheduler = mockk<SchedulerPort>()
			every { scheduler.status() } returns SchedulerStatus.SWITCHED_OFF
			val assigning = extendWithRenewalOffer(saved = Unit.right(), scheduler)
			assigning.pendingRenewalOffer.value.shouldNotBeNull().schedulerSwitchedOff shouldBe false
			assigning.assignToExistingJob("nightly")
			val creating = extendWithRenewalOffer(saved = Unit.right(), scheduler)
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(extendedPath)))
			advanceUntilIdle()

			for ((vm, jobName) in listOf(assigning to "nightly", creating to "weekly")) {
				val offer = vm.pendingRenewalOffer.value.shouldNotBeNull()
				offer.assignedJobName shouldBe jobName
				offer.schedulerSwitchedOff shouldBe true
			}

			every { scheduler.status() } returns SchedulerStatus.INSTALLED
			val running = extendWithRenewalOffer(saved = Unit.right(), scheduler)
			running.assignToExistingJob("nightly")
			advanceUntilIdle()

			val offer = running.pendingRenewalOffer.value.shouldNotBeNull()
			offer.assignedJobName shouldBe "nightly"
			offer.schedulerSwitchedOff shouldBe false
		}
	}

	test("the renewal offer says why the configuration was not saved and shows no job as assigned") {
		runTest(testDispatcher) {
			val readOnly =
				RenewalOfferError.SaveFailed(LocalizableText.of(MessageKey.CONFIG_READ_ONLY, "/cfg/config.json"))
			val assigning = extendWithRenewalOffer(saved = ConfigurationError.readOnly("/cfg/config.json").left())
			assigning.assignToExistingJob("nightly")
			val creating = extendWithRenewalOffer(saved = ConfigurationError.readOnly("/cfg/config.json").left())
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(extendedPath)))
			advanceUntilIdle()

			for (vm in listOf(assigning, creating)) {
				val offer = vm.pendingRenewalOffer.value.shouldNotBeNull()
				offer.error shouldBe readOnly
				offer.assignedJobName.shouldBeNull()
			}
		}
	}

	test("pendingRenewalOffer is null when addToRenewalJob is not checked") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>()
			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}

	test("a B-LT output is offered a renewal job too — it still owes a step, on a deadline that cannot be recovered") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP, addToRenewalJob = true) }
			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>()
			vm.pendingRenewalOffer.value.shouldNotBeNull()
		}
	}

	test("no renewal job is offered when the user did not ask for one") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LT",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP, addToRenewalJob = false) }
			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}

	test("the B-T fallback keeps the renewal-job choice, as a B-T output still owes its B-LT step") {
		runTest(testDispatcher) {
			coEvery { archivingRepository.extendDocument(any()) } answers {
				if (firstArg<ArchivingParameters>().targetLevel == SignatureLevel.PADES_BASELINE_T) {
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-T",
					).right()
				} else {
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
					).left()
				}
			}

			for (addToRenewalJob in listOf(true, false)) {
				val assigner = RenewalJobAssigner(configRepository)
				val vm = TimestampViewModel(
					extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher,
				)
				vm.onDocumentChanged(sampleDoc())
				advanceUntilIdle()

				vm.open(sampleDoc())
				advanceUntilIdle()

				vm.updateState {
					it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP, addToRenewalJob = addToRenewalJob)
				}
				vm.extend()
				advanceUntilIdle()
				vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()

				vm.acceptRevocationWarning()
				advanceUntilIdle()
				vm.completeSave(SaveOutcome.Saved(extendedPath))
				advanceUntilIdle()

				vm.state.value.shouldBeInstanceOf<TimestampDialogState.Success>().newLevel shouldBe "PAdES-BASELINE-T"
				(vm.pendingRenewalOffer.value != null) shouldBe addToRenewalJob
			}
		}
	}

	test("whether a job covers the extended file is checked on the I/O dispatcher, never on the main one") {
		runTest(testDispatcher) {
			val ioScheduler = TestCoroutineScheduler()
			var watching = false
			var onIoDispatcher = false
			val readOnIoDispatcher = mutableListOf<Boolean>()
			val globs = object : AbstractList<String>() {
				override val size: Int get() = 1
				override fun get(index: Int): String =
					"/elsewhere/**/*.pdf".also { if (watching) readOnIoDispatcher.add(onIoDispatcher) }
			}
			val ltaConfig = AppConfig(
				global = GlobalConfig(),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
				renewalJobs = mapOf("elsewhere" to RenewalJob(name = "elsewhere", globs = globs, profile = "prod")),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			/**
			 * Run the work queued on the main and the I/O dispatcher, in turns, until neither has any left.
			 */
			fun settle() = repeat(5) {
				advanceUntilIdle()
				onIoDispatcher = true
				ioScheduler.advanceUntilIdle()
				onIoDispatcher = false
			}

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(
				extendUseCase, getTimestampInfoUseCase, configRepository, assigner, StandardTestDispatcher(ioScheduler),
			)
			vm.onDocumentChanged(sampleDoc())
			settle()
			vm.open(sampleDoc())
			settle()
			vm.updateState { it.copy(addToRenewalJob = true) }
			vm.extend()
			settle()
			watching = true
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			settle()

			vm.pendingRenewalOffer.value.shouldNotBeNull()
			readOnIoDispatcher.shouldNotBeEmpty()
			readOnIoDispatcher shouldNotContain false
		}
	}

	test("dismissRenewalOffer clears pending offer") {
		runTest(testDispatcher) {
			val ltaConfig = AppConfig(global = GlobalConfig())
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { archivingRepository.extendDocument(any()) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "signed-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = TimestampViewModel(extendUseCase, getTimestampInfoUseCase, configRepository, assigner, testDispatcher)
			vm.onDocumentChanged(sampleDoc())
			advanceUntilIdle()

			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(addToRenewalJob = true) }
			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(extendedPath))
			advanceUntilIdle()

			vm.pendingRenewalOffer.value.shouldNotBeNull()
			vm.dismissRenewalOffer()
			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}
	test("a document loaded while the dialog is open does not change the document it extends") {
		runTest(testDispatcher) {
			val contract = sampleDoc("/tmp/contract.pdf", "contract.pdf").copy(data = byteArrayOf(1), pageCount = 3)
			val invoice = sampleDoc("/tmp/invoice.pdf", "invoice.pdf").copy(data = byteArrayOf(2), pageCount = 7)
			val parameters = slot<ArchivingParameters>()
			coEvery { archivingRepository.extendDocument(capture(parameters)) } returns
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "contract-extended.pdf",
						newSignatureLevel = "PAdES-BASELINE-LTA",
					).right()

			val vm = buildVm()
			vm.onDocumentChanged(contract)
			advanceUntilIdle()
			vm.open(contract)
			advanceUntilIdle()

			vm.onDocumentChanged(invoice)
			advanceUntilIdle()
			vm.extend()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved("/tmp/contract-extended.pdf"))
			advanceUntilIdle()

			parameters.captured.inputBytes shouldBeSameInstanceAs contract.data
			parameters.captured.inputName shouldBe "contract.pdf"
			vm.extendedDocument.shouldNotBeNull().pageCount shouldBe 3
		}
	}

	test("a document loaded while the revocation warning shows does not change the document retried") {
		runTest(testDispatcher) {
			val contract = sampleDoc("/tmp/contract.pdf", "contract.pdf").copy(data = byteArrayOf(1), pageCount = 3)
			val invoice = sampleDoc("/tmp/invoice.pdf", "invoice.pdf").copy(data = byteArrayOf(2), pageCount = 7)
			val inputs = mutableListOf<ByteArray>()
			coEvery { archivingRepository.extendDocument(any()) } answers {
				inputs += firstArg<ArchivingParameters>().inputBytes
				if (inputs.size == 1) {
					ArchivingError.RevocationInfoError(
						text = LocalizableText.Literal("Failed to obtain revocation information"),
					).left()
				} else {
					ArchivingResult(
						outputBytes = ByteArray(0), outputName = "contract-extended.pdf",
						newSignatureLevel = "PADES_BASELINE_T",
					).right()
				}
			}

			val vm = buildVm()
			vm.onDocumentChanged(contract)
			advanceUntilIdle()
			vm.open(contract)
			advanceUntilIdle()
			vm.updateState { it.copy(timestampType = TimestampType.SIGNATURE_TIMESTAMP) }
			vm.extend()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TimestampDialogState.RevocationWarning>()

			vm.onDocumentChanged(invoice)
			advanceUntilIdle()
			vm.acceptRevocationWarning()
			advanceUntilIdle()

			inputs.size shouldBe 2
			inputs.last() shouldBeSameInstanceAs contract.data
		}
	}

	test("a pre-fetch that the next document replaced cannot take the place of that document's") {
		runTest(testDispatcher) {
			val contract = sampleDoc("/tmp/contract.pdf", "contract.pdf").copy(data = byteArrayOf(1))
			val invoice = sampleDoc("/tmp/invoice.pdf", "invoice.pdf").copy(data = byteArrayOf(2))
			val contractRead = CompletableDeferred<Unit>()
			coEvery { archivingRepository.getDocumentTimestampInfo(contract.data, any()) } coAnswers {
				withContext(NonCancellable) { contractRead.await() }
				hasDocTs.right()
			}
			coEvery { archivingRepository.getDocumentTimestampInfo(invoice.data, any()) } returns hasLtOnly.right()

			val vm = buildVm()
			vm.onDocumentChanged(contract)
			runCurrent()
			vm.onDocumentChanged(invoice)
			advanceUntilIdle()
			contractRead.complete(Unit)
			advanceUntilIdle()
			vm.open(invoice)
			advanceUntilIdle()

			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(invoice.data, any()) }
			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_LT
		}
	}

	test("open inspects its document afresh when the pre-fetch was of another document") {
		runTest(testDispatcher) {
			val contract = sampleDoc("/tmp/contract.pdf", "contract.pdf").copy(data = byteArrayOf(1), pageCount = 3)
			val invoice = sampleDoc("/tmp/invoice.pdf", "invoice.pdf").copy(data = byteArrayOf(2), pageCount = 7)
			coEvery { archivingRepository.getDocumentTimestampInfo(invoice.data, any()) } returns hasDocTs.right()

			val vm = buildVm()
			vm.onDocumentChanged(invoice)
			advanceUntilIdle()
			vm.open(contract)
			advanceUntilIdle()

			coVerify(exactly = 1) { archivingRepository.getDocumentTimestampInfo(contract.data, any()) }
			val state = vm.state.value.shouldBeInstanceOf<TimestampDialogState.Ready>()
			state.currentLevel shouldBe SignatureLevel.PADES_BASELINE_B
		}
	}
})
