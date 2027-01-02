package cz.pizavo.omnisign.ui.viewmodel

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.*
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.LoadFileCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.UnlockTokenUseCase
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.RenewalOfferError
import cz.pizavo.omnisign.ui.model.SigningDialogState
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlin.time.Instant
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.signing_rescan_detected
import omnisign.composeapp.generated.resources.signing_rescan_none
import omnisign.composeapp.generated.resources.signing_show_diagnostic_info

/**
 * Unit tests for [SigningViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SigningViewModelTest : FunSpec({

	val signingRepository = mockk<SigningRepository>()
	val configRepository = savingConfigRepository()
	val idleDiscoveryFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
	val tokenService = mockk<TokenService>().also {
		every { it.discoveryRunning } returns idleDiscoveryFlow
	}
	val signUseCase = SignDocumentUseCase(signingRepository)
	val listCertsUseCase = ListCertificatesUseCase(signingRepository)
	val unlockTokenUseCase = UnlockTokenUseCase(signingRepository)
	val loadFileCertsUseCase = LoadFileCertificatesUseCase(signingRepository)
	val testDispatcher = StandardTestDispatcher()

	/** An opened document of one page, without content, read from [filePath], or from no file when it is `null`. */
	fun sampleDoc(filePath: String? = "/tmp/test.pdf", name: String = "test.pdf"): PdfDocumentInfo =
		PdfDocumentInfo(name = name, data = ByteArray(0), pageCount = 1, filePath = filePath)

	/** The destination the save dialog would return, where signing writes the bytes it produced. */
	val signedPath = "/tmp/test-signed.pdf"

	val sampleCert = AvailableCertificateInfo(
		alias = "test-cert",
		subjectDN = "CN=Test",
		issuerDN = "CN=Issuer",
		validFrom = Instant.parse("2025-01-01T00:00:00Z"),
		validTo = Instant.parse("2027-01-01T00:00:00Z"),
		tokenType = "PKCS12",
		keyUsages = listOf("digitalSignature"),
	)

	val appConfig = AppConfig(
		global = GlobalConfig(),
		profiles = emptyMap(),
	)

	/** A ViewModel over the spec's mocks, running its background work on [testDispatcher]. */
	fun newViewModel(): SigningViewModel = SigningViewModel(
		signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService,
		ioDispatcher = testDispatcher,
	)

	beforeEach {
		coEvery { configRepository.getCurrentConfig() } returns appConfig
		Dispatchers.setMain(testDispatcher)
	}

	afterEach {
		Dispatchers.resetMain()
	}

	test("initial state is Idle") {
		val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
		vm.state.value.shouldBeInstanceOf<SigningDialogState.Idle>()
	}

	test("open with allowTimestamping=false blocks when the config level requires a timestamp") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
				profiles = emptyMap(),
			)

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc(), allowTimestamping = false)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.TimestampingUnavailable>()
			state.requiredLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
			state.profileName.shouldBeNull()
		}
	}

	test("open with allowTimestamping=false names the active profile that mandates a timestamp") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(),
				profiles = mapOf(
					"archival" to ProfileConfig(name = "archival", signatureLevel = SignatureLevel.PADES_BASELINE_LTA),
				),
				activeProfile = "archival",
			)

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc(), allowTimestamping = false)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.TimestampingUnavailable>()
			state.requiredLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
			state.profileName shouldBe "archival"
		}
	}

	test("open with allowTimestamping=false still opens the form for a B-B config") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B),
				profiles = emptyMap(),
			)

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc(), allowTimestamping = false)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.addSignatureTimestamp shouldBe false
			state.addArchivalTimestamp shouldBe false
			state.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_B
		}
	}

	test("open with allowTimestamping=true keeps the config-derived B-LTA timestamps") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
				profiles = emptyMap(),
			)

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc(), allowTimestamping = true)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.addSignatureTimestamp shouldBe true
			state.addArchivalTimestamp shouldBe true
			state.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
		}
	}

	test("open transitions to Ready with discovered certificates") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates shouldHaveSize 1
			state.certificates.first().alias shouldBe "test-cert"
			state.selectedAlias.shouldBeNull()
			state.suggestedName shouldContain "-signed"
			state.configHashAlgorithm shouldBe HashAlgorithm.SHA256
		}
	}

	test("open transitions to Ready with token warnings") {
		runTest(testDispatcher) {
			val warning = TokenDiscoveryWarning(
				tokenId = "t1", tokenName = "Broken", message = LocalizableText.Literal("Access denied"),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						tokenWarnings = listOf(warning),
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.tokenWarnings shouldHaveSize 1
		}
	}

	test("open transitions to Error when certificate listing fails") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					SigningError.TokenAccessError(text = LocalizableText.Literal("Failed")).left()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(LocalizableText.Literal("Failed"), null)
		}
	}

	test("updateState modifies Ready state") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(reason = "Test reason") }

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.reason shouldBe "Test reason"
		}
	}

	test("sign transitions to Success on successful signing") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			state.outputFile shouldBe "/tmp/test-signed.pdf"
			state.signatureId shouldBe "sig-1"
		}
	}

	test("sign transitions to Error on signing failure") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningError.SigningFailed(text = LocalizableText.Literal("Signing error"), details = "bad key").left()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(LocalizableText.Literal("Signing error"), "bad key")
		}
	}

	test("an unreadable trust store ends signing with an error that names its file and what to do") {
		runTest(testDispatcher) {
			val unreadable = TrustStoreError.indexUnreadable("/config/trusted-certs/contents.cbor")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns unreadable.left()

			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService,
				ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Error>()
			state.content shouldBe ErrorMessage.Domain(unreadable.text, unreadable.details)
		}
	}

	test("dismiss resets state to Idle") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.dismiss()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Idle>()
		}
	}

	test("a session closed or replaced while it reads cannot change the one that follows") {
		runTest(testDispatcher) {
			for (closedFirst in listOf(true, false)) {
				val gate = CompletableDeferred<Unit>()
				var configReads = 0
				coEvery { configRepository.getCurrentConfig() } coAnswers {
					if (configReads++ == 0) {
						withContext(NonCancellable) { gate.await() }
						AppConfig(
							global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512),
							profiles = mapOf("a" to ProfileConfig(name = "a")),
							activeProfile = "a",
						)
					} else {
						AppConfig(profiles = mapOf("b" to ProfileConfig(name = "b")), activeProfile = "b")
					}
				}
				var discoveries = 0
				coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
					if (discoveries++ == 0) {
						withContext(NonCancellable) { gate.await() }
						CertificateDiscoveryResult(certificates = listOf(sampleCert.copy(alias = "a-cert"))).right()
					} else {
						CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
					}
				}
				val signed = slot<SigningParameters>()
				coEvery { signingRepository.signDocument(capture(signed)) } returns SigningResult(
					outputBytes = ByteArray(0),
					outputName = "B-signed.pdf",
					signatureId = "sig-1",
					signatureLevel = "PADES_BASELINE_B",
				).right()

				val vm = newViewModel()
				vm.open(sampleDoc(filePath = "/docs/a/A.pdf", name = "A.pdf"))
				advanceUntilIdle()
				if (closedFirst) vm.dismiss()
				vm.open(sampleDoc(filePath = "/docs/b/B.pdf", name = "B.pdf"))
				advanceUntilIdle()
				gate.complete(Unit)
				advanceUntilIdle()

				val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
				state.suggestedName shouldBe "B-signed"
				state.inputDirectory shouldBe "/docs/b"
				state.certificates.map { it.alias } shouldBe listOf("test-cert")
				state.configHashAlgorithm shouldBe HashAlgorithm.SHA256

				vm.updateState { it.copy(selectedAlias = "test-cert") }
				vm.sign()
				advanceUntilIdle()

				signed.captured.inputName shouldBe "B.pdf"
				signed.captured.profileName shouldBe "b"
				signed.captured.hashAlgorithm shouldBe HashAlgorithm.SHA256
			}
		}
	}

	test("a dialog closed while it reads stays closed when the reading ends") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				withContext(NonCancellable) { gate.await() }
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			}

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.dismiss()
			gate.complete(Unit)
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Idle>()
		}
	}

	test("a second unlock of a token still being unlocked is ignored, and one after it ends goes ahead") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			var unlocks = 0
			val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			coEvery { signingRepository.unlockToken("pkcs11-1") } coAnswers {
				unlocks++
				gate.await()
				SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong PIN")).left()
			}

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()
			unlocks shouldBe 1

			gate.complete(Unit)
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			unlocks shouldBe 2
		}
	}

	test("an unlock of another token goes ahead while one is still in flight") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			val unlocked = mutableListOf<String>()
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(
							LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11"),
							LockedTokenInfo(tokenId = "pkcs11-2", tokenName = "USB Token", tokenTypeName = "PKCS11"),
						),
					).right()
			coEvery { signingRepository.unlockToken(any()) } coAnswers {
				unlocked += firstArg<String>()
				gate.await()
				SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong PIN")).left()
			}

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			vm.unlockToken("pkcs11-2")
			advanceUntilIdle()

			unlocked shouldBe listOf("pkcs11-1", "pkcs11-2")
			gate.complete(Unit)
			advanceUntilIdle()
		}
	}

	test("an unlock or import a closed session asked for cannot change the one that follows") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			coEvery { signingRepository.unlockToken("pkcs11-1") } coAnswers {
				withContext(NonCancellable) { gate.await() }
				listOf(sampleCert.copy(alias = "smartcard-cert", tokenType = "PKCS11")).right()
			}
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/bad.p12") } coAnswers {
				withContext(NonCancellable) { gate.await() }
				SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong password")).left()
			}

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			vm.loadPkcs12File("/tmp/bad.p12")
			advanceUntilIdle()
			vm.dismiss()
			vm.open(sampleDoc())
			advanceUntilIdle()
			gate.complete(Unit)
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates.map { it.alias } shouldBe listOf("test-cert")
			state.lockedTokens shouldBe listOf(lockedToken)
			state.tokenWarnings shouldHaveSize 0
			state.selectedAlias.shouldBeNull()
		}
	}

	test("a configuration that cannot be used is reported without waiting for the certificates") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(
					defaultHashAlgorithm = HashAlgorithm.SHA512,
					disabledHashAlgorithms = setOf(HashAlgorithm.SHA512),
				),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				withContext(NonCancellable) { gate.await() }
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			}

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Error>()
				.content.shouldBeInstanceOf<ErrorMessage.ConfigResolution>()
			gate.complete(Unit)
			advanceUntilIdle()
		}
	}

	test("a level the server cannot timestamp is reported without waiting for the certificates") {
		runTest(testDispatcher) {
			val gate = CompletableDeferred<Unit>()
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				withContext(NonCancellable) { gate.await() }
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			}

			val vm = newViewModel()
			vm.open(sampleDoc(), allowTimestamping = false)
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.TimestampingUnavailable>()
			gate.complete(Unit)
			advanceUntilIdle()
		}
	}

	test("clearing the ViewModel cancels what its dialog session is still doing") {
		runTest(testDispatcher) {
			val unlockCancelled = CompletableDeferred<Unit>()
			val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11")
			val listing = CertificateDiscoveryResult(
				certificates = listOf(sampleCert),
				lockedTokens = listOf(lockedToken),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns listing.right()
			coEvery { signingRepository.unlockToken("pkcs11-1") } coAnswers {
				try {
					awaitCancellation()
				} finally {
					unlockCancelled.complete(Unit)
				}
			}
			val owner = object : ViewModelStoreOwner {
				override val viewModelStore = ViewModelStore()
			}
			val vm = ViewModelProvider.create(owner, viewModelFactory { initializer { newViewModel() } })
				.get(SigningViewModel::class)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			owner.viewModelStore.clear()
			advanceUntilIdle()

			unlockCancelled.isCompleted shouldBe true
		}
	}

	test("suggestedSaveName strips directory and extension and appends the suffix") {
		SigningViewModel.suggestedSaveName("/tmp/doc.pdf", "-signed") shouldBe "doc-signed"
	}

	test("suggestedSaveName handles a bare name without extension") {
		SigningViewModel.suggestedSaveName("doc", "-signed") shouldBe "doc-signed"
	}

	test("parentDirectory returns the directory or null for a bare name") {
		SigningViewModel.parentDirectory("/tmp/doc.pdf") shouldBe "/tmp"
		SigningViewModel.parentDirectory("doc.pdf").shouldBeNull()
	}

	test("open derives addSignatureTimestamp from config level B-LT") {
		runTest(testDispatcher) {
			val ltConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT,
				),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.addSignatureTimestamp shouldBe true
			state.addArchivalTimestamp shouldBe false
		}
	}

	test("sign transitions to RevocationWarning when revocation warnings present at B-LT") {
		runTest(testDispatcher) {
			val ltConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT,
				),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LT",
						annotatedWarnings = listOf(AnnotatedWarning(LocalizableText.Literal("Revocation data missing"))),
						hasRevocationWarnings = true,
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.RevocationWarning>()
			state.warnings shouldHaveSize 1
			state.missedLevel.shouldBeNull()
		}
	}

	test("sign asks before saving a signature below the level asked for, or of an unknown one, at every level") {
		val shortfalls = listOf(
			SignatureLevel.PADES_BASELINE_B to SigningResult.UNKNOWN_LEVEL,
			SignatureLevel.PADES_BASELINE_T to SignatureLevel.PADES_BASELINE_B.name,
			SignatureLevel.PADES_BASELINE_LT to SignatureLevel.PADES_BASELINE_T.name,
			SignatureLevel.PADES_BASELINE_LTA to SignatureLevel.PADES_BASELINE_LT.name,
		)
		val warnings = listOf(AnnotatedWarning(LocalizableText.Literal("Not the level asked for")))
		for ((requested, reached) in shortfalls) for (flagged in listOf(true, false)) runTest(testDispatcher) {
			coEvery { configRepository.getCurrentConfig() } returns
				AppConfig(global = GlobalConfig(defaultSignatureLevel = requested))
			coEvery { signingRepository.listAvailableCertificates(false) } returns
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val signed = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(signed)) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = reached,
				annotatedWarnings = warnings,
				hasRevocationWarnings = flagged,
			).right()

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			signed.captured.signatureLevel shouldBe requested
			vm.state.value shouldBe SigningDialogState.RevocationWarning(
				warnings = warnings, signatureId = "sig-1", signatureLevel = reached, missedLevel = requested,
			)

			vm.acceptRevocationWarning()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>().signatureLevel shouldBe reached
		}
	}

	test("a signature with the level the profile asks for, or above it, is saved without a question") {
		for (reached in listOf(SignatureLevel.PADES_BASELINE_T, SignatureLevel.PADES_BASELINE_LT)) {
			runTest(testDispatcher) {
				coEvery { configRepository.getCurrentConfig() } returns AppConfig(
					global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
					profiles = mapOf("p" to ProfileConfig(name = "p", signatureLevel = SignatureLevel.PADES_BASELINE_T)),
					activeProfile = "p",
				)
				coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
				coEvery { signingRepository.signDocument(any()) } returns SigningResult(
					outputBytes = ByteArray(0),
					outputName = "test-signed.pdf",
					signatureId = "sig-1",
					signatureLevel = reached.name,
				).right()

				val vm = newViewModel()
				vm.open(sampleDoc())
				advanceUntilIdle()
				vm.updateState { it.copy(selectedAlias = "test-cert") }
				vm.sign()
				advanceUntilIdle()

				vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()
			}
		}
	}

	test("sign transitions to Success when revocation warnings present at B-B") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
						annotatedWarnings = listOf(AnnotatedWarning(LocalizableText.Literal("Revocation data missing"))),
						hasRevocationWarnings = true,
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert", addSignatureTimestamp = false, addArchivalTimestamp = false) }
			vm.sign()
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
		}
	}

	test("acceptRevocationWarning advances to AwaitingSave, then save yields Success") {
		runTest(testDispatcher) {
			val ltConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT,
				),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LT",
						annotatedWarnings = listOf(AnnotatedWarning(LocalizableText.Literal("Revocation data missing"))),
						hasRevocationWarnings = true,
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.RevocationWarning>()
			vm.acceptRevocationWarning()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()

			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			state.outputFile shouldBe "/tmp/test-signed.pdf"
		}
	}

	test("completeSave(Cancelled) discards the signed bytes and restores Ready") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()
			vm.completeSave(SaveOutcome.Cancelled)

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
		}
	}

	test("completeSave(SavedNameUnknown) succeeds but leaves nothing to reopen") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()
			vm.completeSave(SaveOutcome.SavedNameUnknown("test-signed.pdf"))
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			state.outputFile shouldBe "test-signed.pdf"
			vm.signedDocument.shouldBeNull()
		}
	}

	test("abortAfterRevocationWarning restores Ready state") {
		runTest(testDispatcher) {
			val ltConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT,
				),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LT",
						annotatedWarnings = listOf(AnnotatedWarning(LocalizableText.Literal("Revocation data missing"))),
						hasRevocationWarnings = true,
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.RevocationWarning>()
			vm.abortAfterRevocationWarning()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
		}
	}

	test("returning from the save or a revocation warning lists the certificates a discovery found meanwhile") {
		for (abort in listOf(false, true)) runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val cardCert = sampleCert.copy(alias = "card-cert")
			val level = if (abort) SignatureLevel.PADES_BASELINE_LT else SignatureLevel.PADES_BASELINE_B
			coEvery { configRepository.getCurrentConfig() } returns
				AppConfig(global = GlobalConfig(defaultSignatureLevel = level))
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany listOf(
				CertificateDiscoveryResult(certificates = listOf(cardCert, sampleCert)).right(),
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right(),
			)
			coEvery { signingRepository.signDocument(any()) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = "PADES_BASELINE_LT",
				hasRevocationWarnings = abort,
			).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "card-cert") }
			vm.sign()
			advanceUntilIdle()
			val aside = vm.state.value
			if (abort) aside.shouldBeInstanceOf<SigningDialogState.RevocationWarning>()
			else aside.shouldBeInstanceOf<SigningDialogState.AwaitingSave>()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			if (abort) vm.abortAfterRevocationWarning() else vm.completeSave(SaveOutcome.Cancelled)
			advanceUntilIdle()

			val form = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			form.certificates shouldBe listOf(sampleCert)
			form.selectedAlias.shouldBeNull()
			form.refreshing shouldBe false
		}
	}

	test("the form returned to shows the refresh indicator until its list is refreshed and while a discovery runs") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			var listings = 0
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				listings++
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			}
			coEvery { signingRepository.signDocument(any()) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = "PADES_BASELINE_B",
			).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			flow.value = true
			advanceUntilIdle()
			vm.sign()
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Cancelled)
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe true
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe false
			listings shouldBe 2

			vm.sign()
			advanceUntilIdle()
			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			flow.value = true
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Cancelled)
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe true
			listings shouldBe 2

			flow.value = false
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe false
			listings shouldBe 3
		}
	}

	test("the form returned to is not listed again when no discovery ended after Sign was clicked") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			var listings = 0
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				listings++
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			}
			coEvery { signingRepository.signDocument(any()) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = "PADES_BASELINE_B",
			).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			advanceUntilIdle()
			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Cancelled)
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe false
			listings shouldBe 1
		}
	}

	test("a listing that arrives after Sign was clicked is caught up on when the form returns") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val cardCert = sampleCert.copy(alias = "card-cert")
			val gate = CompletableDeferred<Unit>()
			var listings = 0
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				val call = ++listings
				if (call == 2) gate.await()
				val certificates = if (call == 1) listOf(cardCert, sampleCert) else listOf(sampleCert)
				CertificateDiscoveryResult(certificates = certificates).right()
			}
			coEvery { signingRepository.signDocument(any()) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = "PADES_BASELINE_B",
			).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "card-cert") }

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			vm.sign()
			advanceUntilIdle()
			gate.complete(Unit)
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Cancelled)
			advanceUntilIdle()

			val form = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			form.certificates shouldBe listOf(sampleCert)
			form.selectedAlias.shouldBeNull()
			form.refreshing shouldBe false
		}
	}

	test("the refresh of a form returned to is dropped when the dialog is closed and opened again") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val cardCert = sampleCert.copy(alias = "card-cert")
			val gate = CompletableDeferred<Unit>()
			var returned = false
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				if (returned) {
					withContext(NonCancellable) { gate.await() }
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
				} else CertificateDiscoveryResult(certificates = listOf(cardCert, sampleCert)).right()
			}
			coEvery { signingRepository.signDocument(any()) } returns SigningResult(
				outputBytes = ByteArray(0),
				outputName = "test-signed.pdf",
				signatureId = "sig-1",
				signatureLevel = "PADES_BASELINE_B",
			).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "card-cert") }
			vm.sign()
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			returned = true
			vm.completeSave(SaveOutcome.Cancelled)
			advanceUntilIdle()
			returned = false
			vm.dismiss()
			vm.open(sampleDoc())
			advanceUntilIdle()
			gate.complete(Unit)
			advanceUntilIdle()

			val form = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			form.certificates.map { it.alias } shouldContain "card-cert"
			form.refreshing shouldBe false
		}
	}

	test("pendingRenewalOffer is populated after LTA signing with addToRenewalJob checked") {
		runTest(testDispatcher) {
			val ltaConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA,
				),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, assigner, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert", addToRenewalJob = true) }
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			val offer = vm.pendingRenewalOffer.value
			offer.shouldNotBeNull()
			offer.outputFile shouldBe "/tmp/test-signed.pdf"
			offer.availableProfiles shouldBe listOf("prod")
		}
	}

	test("a signature that stops short of B-LTA is offered a renewal job as well") {
		runTest(testDispatcher) {
			val btConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T,
				),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
			)
			coEvery { configRepository.getCurrentConfig() } returns btConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_T",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, assigner, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState {
				it.copy(selectedAlias = "test-cert", addArchivalTimestamp = false, addToRenewalJob = true)
			}
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.pendingRenewalOffer.value.shouldNotBeNull()
		}
	}

	test("a profile at B-T opens with the signature timestamp ticked and signs at B-T") {
		runTest(testDispatcher) {
			coEvery { configRepository.getCurrentConfig() } returns AppConfig(
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B),
				profiles = mapOf(
					"work" to ProfileConfig(name = "work", signatureLevel = SignatureLevel.PADES_BASELINE_T),
				),
				activeProfile = "work",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val parameters = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(parameters)) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_T",
					).right()

			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase,
				configRepository, tokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val ready = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			ready.addSignatureTimestamp shouldBe true
			ready.addArchivalTimestamp shouldBe false
			ready.effectiveSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_T

			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			parameters.captured.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_T
			parameters.captured.addTimestamp shouldBe true
		}
	}

	/**
	 * Sign a document at B-LTA with Add to renewal job ticked, with the renewal job `nightly` configured and
	 * every save of the configuration answered by [saved], and return the ViewModel with its renewal offer
	 * pending. The renewal jobs are run by [scheduler], when there is one.
	 */
	suspend fun TestScope.signWithRenewalOffer(
		saved: OperationResult<Unit>,
		scheduler: SchedulerPort? = null,
	): SigningViewModel {
		val config = AppConfig(
			global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
			renewalJobs = mapOf("nightly" to RenewalJob(name = "nightly", globs = listOf("/archive/*.pdf"))),
		)
		coEvery { configRepository.getCurrentConfig() } returns config
		coEvery { configRepository.loadConfig() } returns config.right()
		coEvery { configRepository.saveConfig(any()) } returns saved
		coEvery { signingRepository.listAvailableCertificates(false) } returns
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
		coEvery { signingRepository.signDocument(any()) } returns
				SigningResult(
					outputBytes = ByteArray(0),
					outputName = "test-signed.pdf",
					signatureId = "sig-1",
					signatureLevel = "PADES_BASELINE_LTA",
				).right()
		val vm = SigningViewModel(
			signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService,
			RenewalJobAssigner(configRepository, scheduler), ioDispatcher = testDispatcher,
		)
		vm.open(sampleDoc())
		advanceUntilIdle()
		vm.updateState { it.copy(selectedAlias = "test-cert", addToRenewalJob = true) }
		vm.sign()
		advanceUntilIdle()
		vm.completeSave(SaveOutcome.Saved(signedPath))
		advanceUntilIdle()
		vm.pendingRenewalOffer.value.shouldNotBeNull()
		return vm
	}

	test("the renewal offer shows a job as assigned once the configuration is saved") {
		runTest(testDispatcher) {
			val assigning = signWithRenewalOffer(saved = Unit.right())
			assigning.createAndAssignJob(RenewalJob(name = "nightly", globs = listOf(signedPath)))
			advanceUntilIdle()
			assigning.pendingRenewalOffer.value.shouldNotBeNull().error shouldBe
				RenewalOfferError.JobAlreadyExists("nightly")
			assigning.assignToExistingJob("nightly")
			val creating = signWithRenewalOffer(saved = Unit.right())
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(signedPath)))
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
			val assigning = signWithRenewalOffer(saved = Unit.right(), scheduler)
			assigning.pendingRenewalOffer.value.shouldNotBeNull().schedulerSwitchedOff shouldBe false
			assigning.assignToExistingJob("nightly")
			val creating = signWithRenewalOffer(saved = Unit.right(), scheduler)
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(signedPath)))
			advanceUntilIdle()

			for ((vm, jobName) in listOf(assigning to "nightly", creating to "weekly")) {
				val offer = vm.pendingRenewalOffer.value.shouldNotBeNull()
				offer.assignedJobName shouldBe jobName
				offer.schedulerSwitchedOff shouldBe true
			}

			every { scheduler.status() } returns SchedulerStatus.INSTALLED
			val running = signWithRenewalOffer(saved = Unit.right(), scheduler)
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
			val assigning = signWithRenewalOffer(saved = ConfigurationError.readOnly("/cfg/config.json").left())
			assigning.assignToExistingJob("nightly")
			val creating = signWithRenewalOffer(saved = ConfigurationError.readOnly("/cfg/config.json").left())
			creating.createAndAssignJob(RenewalJob(name = "weekly", globs = listOf(signedPath)))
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
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, assigner, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}

	test("signing to a covered output path skips the renewal offer") {
		runTest(testDispatcher) {
			val existingJob = RenewalJob(
				name = "archive",
				globs = listOf("/tmp/**/*.pdf"),
				profile = "prod",
			)
			val ltaConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA,
				),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
				renewalJobs = mapOf("archive" to existingJob),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, assigner, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()

			vm.updateState { it.copy(selectedAlias = "test-cert", addToRenewalJob = true) }
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Success>()
			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}

	test("whether a job covers the signed file is checked on the I/O dispatcher, never on the main one") {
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
				global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
				profiles = mapOf("prod" to ProfileConfig(name = "prod")),
				activeProfile = "prod",
				renewalJobs = mapOf("elsewhere" to RenewalJob(name = "elsewhere", globs = globs, profile = "prod")),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LTA",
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
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService,
				assigner, ioDispatcher = StandardTestDispatcher(ioScheduler),
			)
			vm.open(sampleDoc())
			settle()
			vm.updateState { it.copy(selectedAlias = "test-cert", addToRenewalJob = true) }
			vm.sign()
			settle()
			watching = true
			vm.completeSave(SaveOutcome.Saved(signedPath))
			settle()

			vm.pendingRenewalOffer.value.shouldNotBeNull()
			readOnIoDispatcher.shouldNotBeEmpty()
			readOnIoDispatcher shouldNotContain false
		}
	}

	test("dismissRenewalOffer clears pending offer") {
		runTest(testDispatcher) {
			val ltaConfig = AppConfig(
				global = GlobalConfig(
					defaultSignatureLevel = cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA,
				),
			)
			coEvery { configRepository.getCurrentConfig() } returns ltaConfig
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.signDocument(any()) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_LTA",
					).right()

			val assigner = RenewalJobAssigner(configRepository)
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, assigner, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert", addToRenewalJob = true) }
			vm.sign()
			advanceUntilIdle()
			vm.completeSave(SaveOutcome.Saved(signedPath))
			advanceUntilIdle()

			vm.pendingRenewalOffer.value.shouldNotBeNull()
			vm.dismissRenewalOffer()
			vm.pendingRenewalOffer.value.shouldBeNull()
		}
	}

	test("open transitions to Ready with lockedTokens from discovery") {
		runTest(testDispatcher) {
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.lockedTokens shouldHaveSize 1
			state.lockedTokens.first().tokenId shouldBe "pkcs11-1"
			state.certificates shouldHaveSize 1
		}
	}

	test("unlockToken merges certificates and removes locked entry") {
		runTest(testDispatcher) {
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			val unlockedCert = AvailableCertificateInfo(
				alias = "smartcard-cert",
				subjectDN = "CN=SC",
				issuerDN = "CN=SC-CA",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2027-01-01T00:00:00Z"),
				tokenType = "PKCS11",
				keyUsages = listOf("digitalSignature"),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(unlockedCert).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.lockedTokens shouldHaveSize 0
			state.certificates shouldHaveSize 2
			state.certificates.any { it.alias == "smartcard-cert" } shouldBe true
		}
	}

	test("unlockToken failure adds warning and keeps locked entry for retry") {
		runTest(testDispatcher) {
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns
					SigningError.TokenAccessError(text = LocalizableText.Literal("PIN cancelled")).left()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.lockedTokens shouldHaveSize 1
			state.lockedTokens.first().tokenId shouldBe "pkcs11-1"
			state.tokenWarnings shouldHaveSize 1
			state.tokenWarnings.first().message.english() shouldBe "PIN cancelled"
			state.tokenWarnings.first().tokenName shouldBe "Smart Card"
		}
	}

	test("unlockToken retry after failure replaces warning and succeeds") {
		runTest(testDispatcher) {
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns
					SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong PIN")).left()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			var state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.lockedTokens shouldHaveSize 1
			state.tokenWarnings shouldHaveSize 1
			state.tokenWarnings.first().message.english() shouldBe "Wrong PIN"

			val unlockedCert = AvailableCertificateInfo(
				alias = "smartcard-cert",
				subjectDN = "CN=SC",
				issuerDN = "CN=SC-CA",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2027-01-01T00:00:00Z"),
				tokenType = "PKCS11",
				keyUsages = listOf("digitalSignature"),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(unlockedCert).right()

			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.lockedTokens shouldHaveSize 0
			state.tokenWarnings shouldHaveSize 0
			state.certificates shouldHaveSize 2
			state.certificates.any { it.alias == "smartcard-cert" } shouldBe true
		}
	}

	test("loadPkcs12File merges certificates into Ready state") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val fileCert = AvailableCertificateInfo(
				alias = "file-cert",
				subjectDN = "CN=File",
				issuerDN = "CN=File-CA",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2027-01-01T00:00:00Z"),
				tokenType = "FILE",
				keyUsages = listOf("digitalSignature"),
			)
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/cert.p12") } returns
					listOf(fileCert).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates shouldHaveSize 2
			state.certificates.any { it.alias == "file-cert" } shouldBe true
		}
	}

	test("an unlocked token's certificate that can only encrypt is neither offered nor selected") {
		runTest(testDispatcher) {
			val lockedToken = LockedTokenInfo(
				tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11",
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(
						certificates = listOf(sampleCert),
						lockedTokens = listOf(lockedToken),
					).right()
			val signingCert = sampleCert.copy(alias = "card-signing", subjectDN = "CN=Card", tokenType = "PKCS11")
			val encryptionCert = signingCert.copy(
				alias = "card-encryption",
				validTo = Instant.parse("2035-01-01T00:00:00Z"),
				keyUsages = listOf("keyEncipherment"),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(encryptionCert, signingCert).right()

			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase,
				configRepository, tokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates.map { it.alias } shouldBe listOf("card-signing", "test-cert")
			state.selectedAlias shouldBe "card-signing"
			state.unlockedTokens.keys shouldBe setOf("card-signing")
		}
	}

	test("an imported file's certificate that can only encrypt is neither offered nor selected") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val signingCert = sampleCert.copy(alias = "file-signing", subjectDN = "CN=File", tokenType = "FILE")
			val encryptionCert = signingCert.copy(
				alias = "file-encryption",
				validTo = Instant.parse("2035-01-01T00:00:00Z"),
				keyUsages = listOf("keyEncipherment"),
			)
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/mixed.p12") } returns
					listOf(encryptionCert, signingCert).right()

			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase,
				configRepository, tokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.loadPkcs12File("/tmp/mixed.p12")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates.map { it.alias } shouldBe listOf("file-signing", "test-cert")
			state.selectedAlias shouldBe "file-signing"
			state.importedKeystores.keys shouldBe setOf("file-signing")
		}
	}

	test("loadPkcs12File failure adds warning") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/bad.p12") } returns
					SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong password")).left()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.loadPkcs12File("/tmp/bad.p12")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.tokenWarnings shouldHaveSize 1
			state.tokenWarnings.first().message.english() shouldBe "Wrong password"
			state.certificates shouldHaveSize 1
		}
	}

	test("the best certificate of an imported file is selected, not the one heading the list") {
		runTest(testDispatcher) {
			val cardCert = sampleCert.copy(alias = "card-cert", tokenType = "PKCS11", isQualified = true, isQscd = true)
			val olderFileCert = sampleCert.copy(alias = "older-file-cert", subjectDN = "CN=Older", tokenType = "FILE")
			val newerFileCert = olderFileCert.copy(
				alias = "newer-file-cert",
				subjectDN = "CN=Newer",
				validTo = Instant.parse("2029-01-01T00:00:00Z"),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(cardCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/cert.p12") } returns
					listOf(olderFileCert, newerFileCert).right()
			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().selectedAlias.shouldBeNull()

			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates.map { it.alias } shouldBe listOf("card-cert", "newer-file-cert", "older-file-cert")
			state.selectedAlias shouldBe "newer-file-cert"
		}
	}

	test("an imported file's certificate is selected in place of the one selected before") {
		runTest(testDispatcher) {
			val fileCert = sampleCert.copy(alias = "file-cert", subjectDN = "CN=File", tokenType = "FILE")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/cert.p12") } returns listOf(fileCert).right()
			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().selectedAlias shouldBe "file-cert"
		}
	}

	test("a failed import's warning gives way to the next import of the same file, and stays for another file") {
		runTest(testDispatcher) {
			val wrongPassword: OperationResult<List<AvailableCertificateInfo>> =
				SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong password")).left()
			val cancelled: OperationResult<List<AvailableCertificateInfo>> =
				SigningError.TokenAccessError(text = LocalizableText.Literal("Password cancelled")).left()
			val fileCert = sampleCert.copy(alias = "file-cert", subjectDN = "CN=File", tokenType = "FILE")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/other.p12") } returns
					SigningError.TokenAccessError(text = LocalizableText.Literal("Not a keystore")).left()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/cert.p12") } returnsMany
					listOf(wrongPassword, cancelled, listOf(fileCert).right())
			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.loadPkcs12File("/tmp/other.p12")
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().tokenWarnings
				.map { it.tokenName to it.message.english() } shouldBe
				listOf("other.p12" to "Not a keystore", "cert.p12" to "Password cancelled")

			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.tokenWarnings.map { it.message.english() } shouldBe listOf("Not a keystore")
			state.selectedAlias shouldBe "file-cert"
		}
	}

	test("sign signs a certificate imported from a file from that file, though another file was imported after it") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/first.p12") } returns
					listOf(sampleCert.copy(alias = "first-cert", tokenType = "FILE")).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/second.p12") } returns
					listOf(sampleCert.copy(alias = "second-cert", tokenType = "FILE")).right()
			val parameters = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(parameters)) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/first.p12")
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/second.p12")
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "first-cert") }
			vm.sign()
			advanceUntilIdle()

			parameters.captured.certificateAlias shouldBe "first-cert"
			parameters.captured.keystoreFile shouldBe "/tmp/first.p12"
		}
	}

	test("signing names the selected certificate by its fingerprint and slot, so that no other one can sign") {
		runTest(testDispatcher) {
			val first = sampleCert.copy(alias = "first", tokenType = "PKCS11", pkcs11SlotId = 1L, fingerprint = "aa")
			val second = first.copy(alias = "second", pkcs11SlotId = 2L, fingerprint = "bb")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(first, second)).right()
			val parameters = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(parameters)) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "second") }
			vm.sign()
			advanceUntilIdle()

			parameters.captured.certificateAlias shouldBe "second"
			parameters.captured.certificateFingerprint shouldBe "bb"
			parameters.captured.certificateSlotId shouldBe 2L
		}
	}

	test("a certificate imported under an alias already listed replaces the listed one, and signs from its own file") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val fromFirstFolder = sampleCert.copy(alias = "Test-1@keystore-id.p12", tokenType = "FILE", issuerDN = "CN=First CA")
			val fromSecondFolder = fromFirstFolder.copy(issuerDN = "CN=Second CA")
			coEvery { signingRepository.loadCertificatesFromFile("/work/a/id.p12") } returns listOf(fromFirstFolder).right()
			coEvery { signingRepository.loadCertificatesFromFile("/work/b/id.p12") } returns listOf(fromSecondFolder).right()
			val parameters = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(parameters)) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.loadPkcs12File("/work/a/id.p12")
			advanceUntilIdle()
			vm.loadPkcs12File("/work/b/id.p12")
			advanceUntilIdle()

			val ready = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			ready.certificates.filter { it.alias == "Test-1@keystore-id.p12" } shouldBe listOf(fromSecondFolder)
			ready.certificates.map { it.alias } shouldContain "test-cert"

			vm.updateState { it.copy(selectedAlias = "Test-1@keystore-id.p12") }
			vm.sign()
			advanceUntilIdle()

			parameters.captured.keystoreFile shouldBe "/work/b/id.p12"
		}
	}

	test("a file holding two certificates under one alias lists only the first of them") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			val first = sampleCert.copy(alias = "Twin-1@keystore-twins.p12", tokenType = "FILE", issuerDN = "CN=First CA")
			val second = first.copy(issuerDN = "CN=Second CA")
			coEvery { signingRepository.loadCertificatesFromFile("/work/twins.p12") } returns listOf(first, second).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.loadPkcs12File("/work/twins.p12")
			advanceUntilIdle()

			val ready = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			ready.certificates.filter { it.alias == "Twin-1@keystore-twins.p12" } shouldBe listOf(first)
			ready.certificates.map { it.alias } shouldContain "test-cert"
			ready.importedKeystores shouldBe mapOf("Twin-1@keystore-twins.p12" to "/work/twins.p12")
		}
	}

	test("sign looks a discovered certificate up among the tokens, with no file, after a file was imported") {
		runTest(testDispatcher) {
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/first.p12") } returns
					listOf(sampleCert.copy(alias = "first-cert", tokenType = "FILE")).right()
			val parameters = slot<SigningParameters>()
			coEvery { signingRepository.signDocument(capture(parameters)) } returns
					SigningResult(
						outputBytes = ByteArray(0),
						outputName = "test-signed.pdf",
						signatureId = "sig-1",
						signatureLevel = "PADES_BASELINE_B",
					).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, tokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/first.p12")
			advanceUntilIdle()

			vm.updateState { it.copy(selectedAlias = "test-cert") }
			vm.sign()
			advanceUntilIdle()

			parameters.captured.certificateAlias shouldBe "test-cert"
			parameters.captured.keystoreFile.shouldBeNull()
		}
	}

	test("discoveryRunning transitions toggle refreshing on Ready state") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe true

			flow.value = false
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe false
		}
	}

	test("rediscovery keeps refreshing true until the cert list is refreshed (no empty-state flash)") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val refreshGate = CompletableDeferred<Unit>()
			var calls = 0
			coEvery { signingRepository.listAvailableCertificates(false) } coAnswers {
				calls++
				if (calls == 1) {
					CertificateDiscoveryResult(certificates = emptyList()).right()
				} else {
					refreshGate.await()
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()
				}
			}

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe false

			flow.value = true
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().refreshing shouldBe true

			flow.value = false
			advanceUntilIdle()
			val midState = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			midState.refreshing shouldBe true
			midState.certificates shouldHaveSize 0

			refreshGate.complete(Unit)
			advanceUntilIdle()
			val finalState = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			finalState.refreshing shouldBe false
			finalState.certificates shouldHaveSize 1
		}
	}

	test("auto-refresh preserves selectedAlias when the same alias is still present") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val refreshedCert = sampleCert.copy(subjectDN = "CN=Test (refreshed)")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right() andThen
					CertificateDiscoveryResult(certificates = listOf(refreshedCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.selectedAlias shouldBe "test-cert"
			state.certificates.first().subjectDN shouldBe "CN=Test (refreshed)"
		}
	}

	test("auto-refresh clears the selection when another certificate is listed under its alias") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val chosen = sampleCert.copy(fingerprint = "aa")
			val other = sampleCert.copy(fingerprint = "bb")
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(chosen)).right() andThen
					CertificateDiscoveryResult(certificates = listOf(chosen)).right() andThen
					CertificateDiscoveryResult(certificates = listOf(other)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			for (expected in listOf("test-cert", null)) {
				flow.value = true
				advanceUntilIdle()
				flow.value = false
				advanceUntilIdle()
				vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().selectedAlias shouldBe expected
			}
		}
	}

	test("a dialog opened again selects the certificate used last, but no other one listed under its alias") {
		runTest(testDispatcher) {
			val chosen = sampleCert.copy(fingerprint = "aa")
			val other = sampleCert.copy(fingerprint = "bb")
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany
					listOf(chosen, chosen, other).map { CertificateDiscoveryResult(certificates = listOf(it)).right() }

			val vm = newViewModel()
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			for (expected in listOf("test-cert", null)) {
				vm.dismiss()
				vm.open(sampleDoc())
				advanceUntilIdle()
				vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>().selectedAlias shouldBe expected
			}
		}
	}

	test("auto-refresh clears selectedAlias when the alias vanishes from the refreshed list") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right() andThen
					CertificateDiscoveryResult(certificates = emptyList()).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.updateState { it.copy(selectedAlias = "test-cert") }

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.selectedAlias.shouldBeNull()
			state.certificates shouldHaveSize 0
		}
	}

	test("a refresh keeps an unlocked token's certificates and their selection while it lists the token as locked") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11")
			val unlockedCert = sampleCert.copy(alias = "smartcard-cert", subjectDN = "CN=Card", isQualified = true)
			val atOpen = CertificateDiscoveryResult(
				certificates = listOf(sampleCert),
				lockedTokens = listOf(lockedToken),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(unlockedCert).right()
			val insertedCert = sampleCert.copy(alias = "inserted-cert", subjectDN = "CN=Inserted")
			val afterInsert = atOpen.copy(certificates = listOf(sampleCert, insertedCert))
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany
				listOf(atOpen.right(), afterInsert.right())
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates.map { it.alias } shouldBe listOf("smartcard-cert", "inserted-cert", "test-cert")
			state.lockedTokens shouldHaveSize 0
			state.selectedAlias shouldBe "smartcard-cert"
		}
	}

	test("an unlocked token's certificates go with its card, and the token is locked again once it is back") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11")
			val unlockedCert = sampleCert.copy(alias = "smartcard-cert", subjectDN = "CN=Card", isQualified = true)
			val atOpen = CertificateDiscoveryResult(
				certificates = listOf(sampleCert),
				lockedTokens = listOf(lockedToken),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(unlockedCert).right()
			val afterRemoval = CertificateDiscoveryResult(certificates = listOf(sampleCert))
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany
				listOf(atOpen.right(), afterRemoval.right(), atOpen.right())
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val removed = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			removed.certificates.map { it.alias } shouldBe listOf("test-cert")
			removed.lockedTokens shouldHaveSize 0
			removed.selectedAlias.shouldBeNull()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val reinserted = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			reinserted.certificates.map { it.alias } shouldBe listOf("test-cert")
			reinserted.lockedTokens shouldBe listOf(lockedToken)
		}
	}

	test("a refresh that lists an unlocked token's certificates itself shows them as it lists them") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Smart Card", tokenTypeName = "PKCS11")
			val unlockedCert = sampleCert.copy(alias = "smartcard-cert", subjectDN = "CN=Card", isQualified = true)
			val atOpen = CertificateDiscoveryResult(
				certificates = listOf(sampleCert),
				lockedTokens = listOf(lockedToken),
			)
			coEvery { signingRepository.unlockToken("pkcs11-1") } returns listOf(unlockedCert).right()
			val listedCert = unlockedCert.copy(subjectDN = "CN=Card (listed)")
			val listed = CertificateDiscoveryResult(certificates = listOf(sampleCert, listedCert))
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany
				listOf(atOpen.right(), listed.right(), atOpen.right())
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.unlockToken("pkcs11-1")
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates shouldBe listOf(listedCert, sampleCert)
			state.lockedTokens shouldHaveSize 0
			state.selectedAlias shouldBe "smartcard-cert"

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val relocked = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			relocked.certificates shouldBe listOf(sampleCert)
			relocked.lockedTokens shouldBe listOf(lockedToken)
		}
	}

	test("a refresh keeps the certificates imported from a file, in place of any it lists under their alias") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			val fileCert = sampleCert.copy(alias = "file-cert", subjectDN = "CN=File", isQualified = true)
			val clashing = CertificateDiscoveryResult(
				certificates = listOf(sampleCert, fileCert.copy(subjectDN = "CN=Listed", isQualified = null)),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returnsMany listOf(
				CertificateDiscoveryResult(certificates = listOf(sampleCert)).right(),
				clashing.right(),
			)
			coEvery { signingRepository.loadCertificatesFromFile("/tmp/cert.p12") } returns listOf(fileCert).right()
			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			vm.open(sampleDoc())
			advanceUntilIdle()
			vm.loadPkcs12File("/tmp/cert.p12")
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			val state = vm.state.value.shouldBeInstanceOf<SigningDialogState.Ready>()
			state.certificates shouldBe listOf(fileCert, sampleCert)
			state.importedKeystores shouldBe mapOf("file-cert" to "/tmp/cert.p12")
			state.selectedAlias shouldBe "file-cert"
		}
	}

	test("auto-refresh uses promptForLocked=false so background events do not trigger a PIN dialog") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()
			clearMocks(signingRepository, answers = false)

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			io.mockk.coVerify(exactly = 1) { signingRepository.listAvailableCertificates(false) }
			io.mockk.coVerify(exactly = 0) { signingRepository.listAvailableCertificates(true) }
		}
	}

	test("auto-refresh is skipped when the dialog is not in Ready state") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			clearMocks(signingRepository, answers = false)

			val vm = SigningViewModel(
				signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository,
				localTokenService, ioDispatcher = testDispatcher,
			)
			advanceUntilIdle()
			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<SigningDialogState.Idle>()
			io.mockk.coVerify(exactly = 0) { signingRepository.listAvailableCertificates(any()) }
		}
	}

	test("manual rescan publishes a toast carrying the PKCS#11 entry count") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also {
				every { it.discoveryRunning } returns flow
				justRun { it.rescanTokens() }
			}
			val pkcs11Cert = AvailableCertificateInfo(
				alias = "smartcard-cert",
				subjectDN = "CN=Smart Card",
				issuerDN = "CN=PKI",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2027-01-01T00:00:00Z"),
				tokenType = "PKCS11",
				keyUsages = listOf("digitalSignature"),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(pkcs11Cert)).right()

			val toastService = ToastService()
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, toastService = toastService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.rescan()
			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			runCurrent()

			io.mockk.coVerify(atLeast = 1) { signingRepository.listAvailableCertificates(false) }
			io.mockk.coVerify(exactly = 0) { signingRepository.listAvailableCertificates(true) }

			val toast = toastService.active.value
			toast.shouldNotBeNull()
			toast.message.text shouldBe ToastText.Plural(Res.plurals.signing_rescan_detected, 1, listOf(1))
		}
	}

	test("manual rescan with no PKCS#11 entries publishes a zero-count toast with diagnostic action") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also {
				every { it.discoveryRunning } returns flow
				justRun { it.rescanTokens() }
			}
			val windowsCert = AvailableCertificateInfo(
				alias = "windows-my-cert",
				subjectDN = "CN=Windows MY",
				issuerDN = "CN=Windows CA",
				validFrom = Instant.parse("2025-01-01T00:00:00Z"),
				validTo = Instant.parse("2027-01-01T00:00:00Z"),
				tokenType = "WINDOWS_MY",
				keyUsages = listOf("digitalSignature"),
			)
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(windowsCert)).right()

			val toastService = ToastService()
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, toastService = toastService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			vm.rescan()
			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			runCurrent()

			val toast = toastService.active.value
			toast.shouldNotBeNull()
			toast.message.text shouldBe ToastText.Resource(Res.string.signing_rescan_none)
			toast.message.actionLabel shouldBe ToastText.Resource(Res.string.signing_show_diagnostic_info)
		}
	}

	test("background discovery cycle without prior rescan() does not publish a toast") {
		runTest(testDispatcher) {
			val flow = MutableStateFlow(false)
			val localTokenService = mockk<TokenService>().also { every { it.discoveryRunning } returns flow }
			coEvery { signingRepository.listAvailableCertificates(false) } returns
					CertificateDiscoveryResult(certificates = listOf(sampleCert)).right()

			val toastService = ToastService()
			val vm = SigningViewModel(signUseCase, listCertsUseCase, unlockTokenUseCase, loadFileCertsUseCase, configRepository, localTokenService, toastService = toastService, ioDispatcher = testDispatcher)
			vm.open(sampleDoc())
			advanceUntilIdle()

			flow.value = true
			advanceUntilIdle()
			flow.value = false
			advanceUntilIdle()
			runCurrent()

			toastService.active.value.shouldBeNull()
		}
	}
})







