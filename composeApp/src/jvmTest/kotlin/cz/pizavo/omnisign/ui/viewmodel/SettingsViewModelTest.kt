package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.*
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.trust.TrustedListLoadProgress
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.port.ConfigArchivePort
import cz.pizavo.omnisign.domain.port.PolicyAlgorithmDatesPort
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.store
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.SettingsError
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import kotlin.time.Instant
import cz.pizavo.omnisign.ui.platform.ReadOutcome
import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.platform.loadUseNativeTitleBar
import cz.pizavo.omnisign.ui.platform.saveUseNativeTitleBar
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/**
 * Unit tests for [SettingsViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest : FunSpec({

    val configRepository = savingConfigRepository()
    val credentialStore: CredentialStore = mockk(relaxed = true)
    val schedulerPort: SchedulerPort = mockk(relaxed = true)
    val getConfig = GetConfigUseCase(configRepository)
    val setGlobalConfig = SetGlobalConfigUseCase(configRepository)
    val testDispatcher = StandardTestDispatcher()

    val baseGlobal = GlobalConfig(
        defaultHashAlgorithm = HashAlgorithm.SHA256,
        defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
    )
    val baseConfig = AppConfig(global = baseGlobal)
    val user1Key = "user1@https://tsa.example.com"

    val configDir = tempdir()

    /**
     * A dispatcher that runs every block at once on the calling thread and sets [running] while it
     * does, so a stub can tell whether it was called on this dispatcher or on the main one.
     */
    class InPlaceDispatcher : CoroutineDispatcher() {
        /** Whether this dispatcher is running a block right now. */
        var running = false

        /** Run [block] at once, with [running] set while it does. */
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val outer = running
            running = true
            try {
                block.run()
            } finally {
                running = outer
            }
        }
    }

    beforeTest {
        clearMocks(configRepository, credentialStore, schedulerPort)
        configRepository.changesBySaving()
        every { credentialStore.isPersistent } returns true
        every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
        every { schedulerPort.isAvailable() } returns true
        Dispatchers.setMain(testDispatcher)
    }

    afterTest {
        Dispatchers.resetMain()
    }

    test("load populates the most recent renewal run record") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            val recordStore: RenewalRunRecordStore = mockk()
            val record = RenewalRunRecord(
                lastRunAt = Instant.fromEpochSeconds(1_700_000_000),
                outcome = RenewalRunOutcome.SUCCESS,
                lastSuccessAt = Instant.fromEpochSeconds(1_700_000_000),
            )
            every { recordStore.load() } returns record

            val vm = SettingsViewModel(
                getConfig,
                setGlobalConfig,
                credentialStore = credentialStore,
                renewalRunRecordStore = recordStore,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.renewalRunRecord shouldBe record
        }
    }

    test("load populates state from current global config") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val state = vm.state.value
            state.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
            state.addSignatureTimestamp shouldBe false
            state.addArchivalTimestamp shouldBe false
            state.defaultEncryptionAlgorithm shouldBe null
            state.error.shouldBeNull()
        }
    }

    test("load surfaces error when config loading fails") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns ConfigurationError.InvalidConfiguration(
                LocalizableText.Literal("corrupt file")
            ).left()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("load drops the edits of a dialog closed unsaved and offers nothing to save until it has read") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true

            val read = CompletableDeferred<OperationResult<AppConfig>>()
            coEvery { configRepository.loadConfig() } coAnswers { read.await() }
            vm.load()
            advanceUntilIdle()

            vm.state.value shouldBe GlobalConfigEditState(trustedCertsAvailable = false)
            vm.hasChanges.value shouldBe false
            vm.loaded.value shouldBe false

            read.complete(baseConfig.right())
            advanceUntilIdle()

            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
            vm.hasChanges.value shouldBe false
            vm.loaded.value shouldBe true
        }
    }

    test("a load that fails keeps nothing of a dialog closed unsaved and offers nothing to save") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            coEvery { configRepository.loadConfig() } returns
                ConfigurationError.InvalidConfiguration(LocalizableText.Literal("corrupt file")).left()

            vm.load()
            advanceUntilIdle()

            vm.state.value.error.shouldNotBeNull()
            vm.state.value.copy(error = null) shouldBe GlobalConfigEditState(trustedCertsAvailable = false)
            vm.hasChanges.value shouldBe false
            vm.loaded.value shouldBe false
        }
    }

    test("a load still reading cannot replace what a later load read") {
        runTest(testDispatcher) {
            val older = CompletableDeferred<OperationResult<AppConfig>>()
            coEvery { configRepository.loadConfig() } coAnswers { older.await() }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            val newer = baseConfig.copy(global = baseGlobal.copy(defaultHashAlgorithm = HashAlgorithm.SHA384))
            coEvery { configRepository.loadConfig() } returns newer.right()
            vm.load()
            advanceUntilIdle()

            older.complete(baseConfig.right())
            advanceUntilIdle()

            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            vm.loaded.value shouldBe true
        }
    }

    test("until the configuration is read, the form keeps the sections the platform offers") {
        runTest(testDispatcher) {
            val read = CompletableDeferred<OperationResult<AppConfig>>()
            coEvery { configRepository.loadConfig() } coAnswers { read.await() }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, trustStore = mockk(relaxed = true),
                isLinuxDesktop = true, ioDispatcher = testDispatcher,
            )
            val blank = GlobalConfigEditState(trustedCertsAvailable = true, showNativeTitleBarOption = true)
            vm.state.value shouldBe blank

            vm.load()
            advanceUntilIdle()

            vm.state.value shouldBe blank
            read.cancel()
        }
    }

    test("a save still running as the dialog opens again leaves its form alone, which then shows what it wrote") {
        runTest(testDispatcher) {
            var stored = baseConfig
            var reads = 0
            val saveRead = CompletableDeferred<Unit>()
            val reopenRead = CompletableDeferred<Unit>()
            coEvery { configRepository.loadConfig() } coAnswers {
                val read = stored
                when (++reads) {
                    2 -> withContext(NonCancellable) { saveRead.await() }
                    4 -> reopenRead.await()
                }
                read.right()
            }
            coEvery { configRepository.getCurrentConfig() } coAnswers { stored }
            coEvery { configRepository.saveConfig(any()) } coAnswers {
                stored = firstArg()
                Unit.right()
            }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            var successes = 0
            vm.save(onSuccess = { successes++ })
            advanceUntilIdle()

            vm.load()
            advanceUntilIdle()
            saveRead.complete(Unit)
            advanceUntilIdle()

            stored.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
            vm.state.value shouldBe GlobalConfigEditState(trustedCertsAvailable = false)
            vm.loaded.value shouldBe false
            vm.hasChanges.value shouldBe false
            vm.save()
            advanceUntilIdle()
            stored.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512

            reopenRead.complete(Unit)
            advanceUntilIdle()

            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
            vm.loaded.value shouldBe true
            vm.hasChanges.value shouldBe false
            successes shouldBe 0
        }
    }

    test("a certificate still being read as the dialog opens again is not staged in its form") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val inspected = CompletableDeferred<Unit>()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.inspect(any()) } coAnswers {
                withContext(NonCancellable) { inspected.await() }
                TrustedCertificate(
                    fingerprint = "sha256-new",
                    subjectDN = "CN=new",
                    notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                    notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                    type = TrustedCertificateType.CA,
                ).right()
            }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()
            vm.stageGlobalTrustedCert(byteArrayOf(1, 2, 3), TrustedCertificateType.CA, "ca.pem")
            advanceUntilIdle()

            vm.load()
            advanceUntilIdle()
            inspected.complete(Unit)
            advanceUntilIdle()

            vm.state.value.pendingTrustedCertAdds.shouldBeEmpty()
            vm.hasChanges.value shouldBe false
        }
    }

    test("a certificate found unreadable once the dialog is opened again shows no error in it") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val inspected = CompletableDeferred<Unit>()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.inspect(any()) } coAnswers {
                withContext(NonCancellable) { inspected.await() }
                TrustStoreError.parseFailed("Not a certificate").left()
            }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()
            vm.stageGlobalTrustedCert(byteArrayOf(1, 2, 3), TrustedCertificateType.CA, "ca.pem")
            advanceUntilIdle()

            vm.load()
            advanceUntilIdle()
            inspected.complete(Unit)
            advanceUntilIdle()

            vm.state.value.trustedCertAddError.shouldBeNull()
            vm.hasChanges.value shouldBe false
        }
    }

    test("a save that fails once the dialog is opened again leaves the reopened form alone") {
        for (certificatesFail in listOf(false, true)) {
            runTest(testDispatcher) {
                val trustStore: TrustStore = mockk()
                val writeFailure = ConfigurationError.saveFailed("The disk is full")
                val storeFailure = TrustStoreError.storageFailed("Access is denied")
                var reads = 0
                val saveRead = CompletableDeferred<Unit>()
                val reopenRead = CompletableDeferred<Unit>()
                coEvery { configRepository.loadConfig() } coAnswers {
                    when (++reads) {
                        2 -> withContext(NonCancellable) { saveRead.await() }
                        if (certificatesFail) 5 else 4 -> reopenRead.await()
                    }
                    baseConfig.right()
                }
                coEvery { configRepository.getCurrentConfig() } returns baseConfig
                coEvery { configRepository.saveConfig(any()) } returns
                    if (certificatesFail) Unit.right() else writeFailure.left()
                coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
                coEvery { trustStore.add(TrustScope.Global, any(), any(), any()) } returns storeFailure.left()
                val staged = PendingTrustedCert(
                    source = "ca.pem",
                    type = TrustedCertificateType.CA,
                    bytes = byteArrayOf(1, 2, 3),
                    fingerprint = "sha256-new",
                    subjectDN = "CN=new",
                    notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                )
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore,
                    ioDispatcher = testDispatcher, trustStore = trustStore,
                )
                vm.load()
                advanceUntilIdle()
                vm.updateState {
                    it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512, pendingTrustedCertAdds = listOf(staged))
                }
                vm.save()
                advanceUntilIdle()

                vm.load()
                advanceUntilIdle()
                saveRead.complete(Unit)
                advanceUntilIdle()

                coVerify(exactly = if (certificatesFail) 1 else 0) {
                    trustStore.add(TrustScope.Global, any(), any(), any())
                }
                vm.state.value shouldBe GlobalConfigEditState(trustedCertsAvailable = true)

                reopenRead.complete(Unit)
                advanceUntilIdle()

                vm.state.value.error.shouldBeNull()
                vm.loaded.value shouldBe true
                vm.hasChanges.value shouldBe false
            }
        }
    }

    test("a certificate that cannot be read is not staged, and the form says why") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val failure = TrustStoreError.parseFailed("Not a certificate")
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.inspect(any()) } returns failure.left()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.stageGlobalTrustedCert(byteArrayOf(1, 2, 3), TrustedCertificateType.CA, "ca.pem")
            advanceUntilIdle()

            vm.state.value.pendingTrustedCertAdds.shouldBeEmpty()
            vm.state.value.trustedCertAddError shouldBe TrustedCertAddError.Domain(failure.text)
        }
    }

    test("updateState applies transformation to current state") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }

            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
        }
    }

    test("save persists updated global config and invokes onSuccess") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            saved.captured.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            vm.state.value.saving shouldBe false
            vm.state.value.error.shouldBeNull()
        }
    }

    test("save applies the dialog to the configuration as it is saved, keeping the algorithm settings the CLI set") {
        runTest(testDispatcher) {
            val setMeanwhile = AlgorithmConstraintsConfig(
                expirationLevel = AlgorithmConstraintLevel.WARN,
                expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
            )
            val editedMeanwhile = baseConfig.copy(
                global = baseGlobal.copy(validation = ValidationConfig(algorithmConstraints = setMeanwhile)),
            )
            coEvery { configRepository.loadConfig() } returnsMany listOf(baseConfig.right(), editedMeanwhile.right())
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(
                getConfig,
                setGlobalConfig,
                credentialStore = credentialStore,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(checkRevocation = false) }
            vm.save()
            advanceUntilIdle()

            saved.captured.global.validation.checkRevocation shouldBe false
            saved.captured.global.validation.algorithmConstraints shouldBe setMeanwhile
        }
    }

    test("a save that follows the validation policy removes the algorithm settings and is done with the request") {
        runTest(testDispatcher) {
            val constraints = AlgorithmConstraintsConfig(
                expirationLevel = AlgorithmConstraintLevel.WARN,
                expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
                expirationDateOverrides = mapOf("RSA:1900" to "2030-12-31"),
            )
            val stored = baseConfig.copy(
                global = baseGlobal.copy(validation = ValidationConfig(algorithmConstraints = constraints)),
            )
            coEvery { configRepository.loadConfig() } returns stored.right()
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.state.value.algorithmConstraints shouldBe constraints
            vm.hasChanges.value shouldBe false

            vm.updateState { it.copy(followValidationPolicy = true) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true
            vm.save()
            advanceUntilIdle()

            saved.captured.global.validation.algorithmConstraints shouldBe AlgorithmConstraintsConfig()
            vm.state.value.algorithmConstraints shouldBe AlgorithmConstraintsConfig()
            vm.state.value.followValidationPolicy shouldBe false
            vm.hasChanges.value shouldBe false
        }
    }

    test("a request to follow the validation policy made while a save runs stays in the form, unsaved") {
        runTest(testDispatcher) {
            val constraints = AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.WARN)
            val stored = baseConfig.copy(
                global = baseGlobal.copy(validation = ValidationConfig(algorithmConstraints = constraints)),
            )
            coEvery { configRepository.loadConfig() } returns stored.right()
            val saved = slot<AppConfig>()
            val written = CompletableDeferred<OperationResult<Unit>>()
            coEvery { configRepository.saveConfig(capture(saved)) } coAnswers { written.await() }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(checkRevocation = false) }
            vm.save()
            advanceUntilIdle()
            vm.updateState { it.copy(followValidationPolicy = true) }
            written.complete(Unit.right())
            advanceUntilIdle()

            saved.captured.global.validation.algorithmConstraints shouldBe constraints
            vm.state.value.algorithmConstraints shouldBe constraints
            vm.state.value.followValidationPolicy shouldBe true
            vm.hasChanges.value shouldBe true
        }
    }

    test("a save writes a date chosen for an algorithm beside the other settings, and one chosen meanwhile stays") {
        runTest(testDispatcher) {
            val constraints = AlgorithmConstraintsConfig(
                expirationLevel = AlgorithmConstraintLevel.WARN,
                expirationDateOverrides = mapOf("MD5" to "2030-12-31"),
            )
            val stored = baseConfig.copy(
                global = baseGlobal.copy(validation = ValidationConfig(algorithmConstraints = constraints)),
            )
            coEvery { configRepository.loadConfig() } returns stored.right()
            val saved = slot<AppConfig>()
            val written = CompletableDeferred<OperationResult<Unit>>()
            coEvery { configRepository.saveConfig(capture(saved)) } coAnswers { written.await() }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            val rsa = ExpiringAlgorithm("RSA", 1900, LocalDate(2027, 1, 1))
            val sha = ExpiringAlgorithm("SHA224", null, LocalDate(2027, 1, 1))

            vm.updateState { it.withAlgorithmDate(rsa, LocalDate(2030, 1, 1)) }
            vm.save()
            advanceUntilIdle()
            vm.updateState { it.withAlgorithmDate(sha, LocalDate(2031, 1, 1)) }
            written.complete(Unit.right())
            advanceUntilIdle()

            val wanted = constraints.copy(
                expirationDateOverrides = mapOf("MD5" to "2030-12-31", "RSA:1900" to "2030-01-01"),
            )
            saved.captured.global.validation.algorithmConstraints shouldBe wanted
            vm.state.value.algorithmConstraints shouldBe wanted
            vm.state.value.chosenAlgorithmDates shouldBe mapOf(sha.key to LocalDate(2031, 1, 1))
            vm.hasChanges.value shouldBe true

            vm.updateState { it.withAlgorithmDate(sha, sha.date) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe false
        }
    }

    test("the algorithms a policy lets expire are read through the port, and not at all without one") {
        runTest(testDispatcher) {
            val algorithms = listOf(ExpiringAlgorithm("RSA", 1900, LocalDate(2027, 1, 1)))
            val port = mockk<PolicyAlgorithmDatesPort>()
            every { port.expiringAlgorithms(ValidationPolicyType.CUSTOM_FILE, "/etc/policy.xml") } returns
                algorithms.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, ioDispatcher = testDispatcher, policyAlgorithmDates = port,
            )

            vm.readExpiringAlgorithms.shouldNotBeNull()(ValidationPolicyType.CUSTOM_FILE, "/etc/policy.xml") shouldBe
                algorithms.right()
            SettingsViewModel(getConfig, setGlobalConfig, ioDispatcher = testDispatcher).readExpiringAlgorithms
                .shouldBeNull()
        }
    }

    test("save writes nothing more once a read fails, shows why, and leaves the scheduler alone") {
        val unreadable = ConfigurationError.unreadable("/cfg/config.json")
        for ((readsThatWork, writes) in listOf(1 to 0, 2 to 0, 3 to 1)) {
            withClue("the read after $readsThatWork that work fails") {
                runTest(testDispatcher) {
                    clearMocks(configRepository, schedulerPort)
                    configRepository.changesBySaving()
                    coEvery { configRepository.loadConfig() } returnsMany
                        List(readsThatWork) { baseConfig.right() } + listOf(unreadable.left())
                    coEvery { configRepository.getCurrentConfig() } returns AppConfig()
                    coEvery { configRepository.saveConfig(any()) } returns Unit.right()
                    val vm = SettingsViewModel(
                        getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                        ioDispatcher = testDispatcher,
                    )
                    vm.load()
                    advanceUntilIdle()

                    vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }
                    vm.save()
                    advanceUntilIdle()

                    coVerify(exactly = writes) { configRepository.saveConfig(any()) }
                    vm.state.value.saving shouldBe false
                    vm.state.value.error shouldBe SettingsError.Domain(unreadable.text)
                    verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
                    verify(exactly = 0) { schedulerPort.uninstall() }
                }
            }
        }
    }

    test("save surfaces error when disabling the default hash algorithm") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA256))
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.saving shouldBe false
            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("save stores TSA password in credential store when provided") {
        runTest(testDispatcher) {
            val globalWithTsa = baseGlobal.copy(
                timestampServer = TimestampServerConfig(url = "https://tsa.example.com"),
            )
            val configWithTsa = AppConfig(global = globalWithTsa)

            coEvery { configRepository.loadConfig() } returns configWithTsa.right()
            coEvery { configRepository.getCurrentConfig() } returns configWithTsa
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            vm.save()
            advanceUntilIdle()

            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
        }
    }

    test("save shows the error and saves nothing when the credential store does not keep the TSA password") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            val failure = ConfigurationError.passwordStoreFailed("The keyring is locked")
            every { credentialStore.setPassword(any(), any(), any()) } returns failure.left()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                    defaultHashAlgorithm = HashAlgorithm.SHA384,
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
            vm.state.value.saving shouldBe false
            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
        }
    }

    test("save clears the TSA password from the form once the credential store keeps it") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            vm.state.value.timestampPassword shouldBe Sensitive("")
            vm.state.value.hasStoredPassword shouldBe true
            vm.hasChanges.value shouldBe false
        }
    }

    test("an edit made while the save runs stays in the form, unsaved, and keeps the dialog open") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = mutableListOf<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()
            val savedOcspTimeout = vm.state.value.ocspTimeout

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            vm.updateState { it.copy(ocspTimeout = "9000") }
            advanceUntilIdle()

            successCalled shouldBe false
            saved.first().global.ocsp.timeout.toString() shouldBe savedOcspTimeout
            vm.state.value.ocspTimeout shouldBe "9000"
            vm.state.value.timestampPassword shouldBe Sensitive("")
            vm.state.value.saving shouldBe false
            vm.hasChanges.value shouldBe true
        }
    }

    test("save keeps the TSA password in the form when the username is changed while the save runs") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            vm.updateState { it.copy(timestampUsername = "user2") }
            advanceUntilIdle()

            successCalled shouldBe false
            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
            vm.state.value.timestampUsername shouldBe "user2"
            vm.state.value.timestampPassword shouldBe Sensitive("secret123")
            vm.hasChanges.value shouldBe true
        }
    }

    test("certificate changes staged while the save runs stay pending, unsaved") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.remove(TrustScope.Global, "sha256-old") } returns Unit.right()
            coEvery {
                trustStore.add(TrustScope.Global, any(), TrustedCertificateType.CA, "ca.pem")
            } returns TrustedCertificate(
                fingerprint = "sha256-new",
                subjectDN = "CN=new",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            ).right()
            val savedAdd = PendingTrustedCert(
                source = "ca.pem",
                type = TrustedCertificateType.CA,
                bytes = byteArrayOf(1, 2, 3),
                fingerprint = "sha256-new",
                subjectDN = "CN=new",
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
            )
            val laterAdd = PendingTrustedCert(
                source = "other.pem",
                type = TrustedCertificateType.CA,
                bytes = byteArrayOf(4, 5, 6),
                fingerprint = "sha256-other",
                subjectDN = "CN=other",
                notAfter = Instant.parse("2031-01-01T00:00:00Z"),
            )

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState {
                it.copy(pendingTrustedCertRemovals = setOf("sha256-old"), pendingTrustedCertAdds = listOf(savedAdd))
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            vm.updateState {
                it.copy(
                    pendingTrustedCertRemovals = it.pendingTrustedCertRemovals + "sha256-older",
                    pendingTrustedCertAdds = it.pendingTrustedCertAdds + laterAdd,
                )
            }
            advanceUntilIdle()

            successCalled shouldBe false
            coVerify(exactly = 0) { trustStore.remove(TrustScope.Global, "sha256-older") }
            coVerify(exactly = 0) { trustStore.add(TrustScope.Global, any(), any(), "other.pem") }
            vm.state.value.pendingTrustedCertAdds shouldBe listOf(laterAdd)
            vm.state.value.pendingTrustedCertRemovals shouldBe setOf("sha256-older")
            vm.hasChanges.value shouldBe true
        }
    }

    test("save writes a staleness threshold below 1 day as 1 while its warning is off") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = mutableListOf<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(stalenessNotificationEnabled = false, stalenessThresholdDays = "0") }
            vm.save()
            advanceUntilIdle()

            vm.state.value.error.shouldBeNull()
            saved.last().schedulerConfig.stalenessThresholdDays shouldBe 1
        }
    }

    test("save keeps a TSA password changed while the save runs, as an unsaved change") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            vm.updateState { it.copy(timestampPassword = Sensitive("secret456")) }
            advanceUntilIdle()

            successCalled shouldBe false
            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
            vm.state.value.timestampPassword shouldBe Sensitive("secret456")
            vm.state.value.hasStoredPassword shouldBe true
            vm.hasChanges.value shouldBe true
        }
    }

    test("save shows the error, leaves the scheduler alone and keeps the dialog open when the renewal jobs cannot be written") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val failure = ConfigurationError.saveFailed("The disk is full")
            coEvery { configRepository.saveConfig(any()) } returnsMany listOf(Unit.right(), failure.left())

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            coVerify(exactly = 2) { configRepository.saveConfig(any()) }
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { schedulerPort.uninstall() }
            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            vm.state.value.saving shouldBe false
            vm.hasChanges.value shouldBe true
        }
    }

    test("save refuses a field out of its range, showing its error and saving nothing") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()
            val loaded = vm.state.value

            listOf<Pair<(GlobalConfigEditState) -> GlobalConfigEditState, SettingsError>>(
                { s: GlobalConfigEditState -> s.copy(pkcs11ProbeTimeout = "500") } to SettingsError.Pkcs11ProbeTimeoutInvalid,
                { s: GlobalConfigEditState -> s.copy(trustedListRefreshInterval = "0") } to
                        SettingsError.TrustedListRefreshIntervalInvalid,
                { s: GlobalConfigEditState -> s.copy(stalenessNotificationEnabled = true, stalenessThresholdDays = "0") } to
                        SettingsError.StalenessThresholdInvalid,
            ).forEach { (edit, expected) ->
                vm.updateState { edit(loaded) }

                var successCalled = false
                vm.save(onSuccess = { successCalled = true })
                advanceUntilIdle()

                successCalled shouldBe false
                vm.state.value.error shouldBe expected
                vm.state.value.saving shouldBe false
            }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
        }
    }

    test("save stores the TSA password on the IO dispatcher, and saves only after it") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            val keyringDispatcher = StandardTestDispatcher(TestCoroutineScheduler())

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = keyringDispatcher)
            vm.load()
            repeat(10) {
                advanceUntilIdle()
                keyringDispatcher.scheduler.advanceUntilIdle()
            }
            advanceUntilIdle()
            vm.loaded.value shouldBe true
            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            vm.save()
            advanceUntilIdle()

            verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }

            keyringDispatcher.scheduler.advanceUntilIdle()
            advanceUntilIdle()

            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
            coVerify { configRepository.saveConfig(any()) }
        }
    }

    test("load reads the stored TSA password on the IO dispatcher") {
        runTest(testDispatcher) {
            val globalWithCreds = baseGlobal.copy(
                timestampServer = TimestampServerConfig(
                    url = "https://tsa.example.com",
                    username = "admin",
                    credentialKey = "admin",
                ),
            )
            coEvery { configRepository.loadConfig() } returns AppConfig(global = globalWithCreds).right()
            every { credentialStore.getPassword("omnisign-tsa", "admin") } returns Sensitive("stored-secret")
            val keyringDispatcher = StandardTestDispatcher(TestCoroutineScheduler())

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = keyringDispatcher)
            vm.load()
            advanceUntilIdle()

            verify(exactly = 0) { credentialStore.getPassword(any(), any()) }

            keyringDispatcher.scheduler.advanceUntilIdle()

            verify { credentialStore.getPassword("omnisign-tsa", "admin") }
        }
    }

    test("a load says no TSA password is stored for a server that names another's, and a save drops its key") {
        runTest(testDispatcher) {
            val tsa = TimestampServerConfig(
                url = "https://tsa.example.com",
                username = "admin",
                credentialKey = "admin@https://other.example.com",
            )
            val config = AppConfig(global = baseGlobal.copy(timestampServer = tsa))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
            every { credentialStore.getPassword(any(), any()) } returns Sensitive("stored-secret")

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.hasStoredPassword shouldBe false
            vm.state.value.keepsStoredPassword shouldBe false
            verify(exactly = 0) { credentialStore.getPassword(any(), any()) }

            vm.updateState { it.copy(timestampTimeout = "9000") }
            vm.save()
            advanceUntilIdle()

            saved.captured.global.timestampServer shouldBe tsa.copy(credentialKey = null, timeout = 9000)
        }
    }

    test("save refuses a TSA password entered without a username, storing and saving nothing") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampPassword = Sensitive("secret"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error shouldBe SettingsError.TsaPasswordNeedsUsername
            vm.state.value.timestampPassword shouldBe Sensitive("secret")
            verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
        }
    }

    test("save refuses a TSA password the credential store would keep in memory only, and saves once it is cleared") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
            every { credentialStore.isPersistent } returns false

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error shouldBe SettingsError.TsaPasswordNotKept
            vm.state.value.timestampPassword shouldBe Sensitive("secret123")
            verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }

            vm.updateState { it.copy(timestampPassword = Sensitive("")) }
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            saved.captured.global.timestampServer?.username shouldBe "user1"
            saved.captured.global.timestampServer?.credentialKey.shouldBeNull()
        }
    }

    test("save drops a TSA password entered for a timestamp server the save leaves out, storing nothing") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = false,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            saved.captured.global.timestampServer.shouldBeNull()
            verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
            vm.state.value.hasStoredPassword shouldBe false
        }
    }

    test("renaming the TSA user after a save that stored the password keeps the key the password is stored under") {
        runTest(testDispatcher) {
            var stored = baseConfig
            coEvery { configRepository.loadConfig() } answers { stored.right() }
            coEvery { configRepository.getCurrentConfig() } answers { stored }
            coEvery { configRepository.saveConfig(any()) } answers {
                stored = firstArg()
                Unit.right()
            }

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }
            vm.save()
            advanceUntilIdle()
            vm.updateState { it.copy(timestampUsername = "user2") }
            vm.save()
            advanceUntilIdle()

            verify(exactly = 1) { credentialStore.setPassword(any(), any(), any()) }
            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
            stored.global.timestampServer?.username shouldBe "user2"
            stored.global.timestampServer?.credentialKey shouldBe user1Key
        }
    }

    test("a save that moves the timestamp server to another server stops naming the first one's password") {
        runTest(testDispatcher) {
            var stored = baseConfig.copy(
                global = baseGlobal.copy(
                    timestampServer = TimestampServerConfig(
                        url = "https://tsa.example.com",
                        username = "user1",
                        credentialKey = user1Key,
                    ),
                ),
            )
            coEvery { configRepository.loadConfig() } answers { stored.right() }
            coEvery { configRepository.getCurrentConfig() } answers { stored }
            coEvery { configRepository.saveConfig(any()) } answers {
                stored = firstArg()
                Unit.right()
            }
            every { credentialStore.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, any()) } returns
                Sensitive("secret123")

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.state.value.keepsStoredPassword shouldBe true

            vm.updateState { it.copy(timestampUrl = "https://other.example.com") }
            vm.state.value.leavesStoredPasswordBehind shouldBe true
            vm.save()
            advanceUntilIdle()

            verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
            stored.global.timestampServer?.url shouldBe "https://other.example.com"
            stored.global.timestampServer?.credentialKey.shouldBeNull()
            vm.state.value.hasStoredPassword shouldBe false
            vm.state.value.leavesStoredPasswordBehind shouldBe false
        }
    }

    test("save keeps the TSA password's key when the credential store could not be read as the settings opened") {
        runTest(testDispatcher) {
            var stored = baseConfig.copy(
                global = baseGlobal.copy(
                    timestampServer = TimestampServerConfig(
                        url = "https://tsa.example.com",
                        username = "user1",
                        credentialKey = user1Key,
                    ),
                ),
            )
            coEvery { configRepository.loadConfig() } answers { stored.right() }
            coEvery { configRepository.getCurrentConfig() } answers { stored }
            coEvery { configRepository.saveConfig(any()) } answers {
                stored = firstArg()
                Unit.right()
            }
            every { credentialStore.getPassword(any(), any()) } returns null

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.state.value.hasStoredPassword shouldBe false

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }
            vm.save()
            advanceUntilIdle()

            stored.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            stored.global.timestampServer?.credentialKey shouldBe user1Key
        }
    }

    test("a save started while another runs does nothing") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }

            var successCount = 0
            vm.save(onSuccess = { successCount++ })
            vm.save(onSuccess = { successCount++ })
            advanceUntilIdle()

            successCount shouldBe 1
            coVerify(exactly = 1) { configRepository.saveConfig(any()) }
        }
    }

    test("a dialog opened while the configuration's folder is away says so and saves nothing, also once it is back") {
        runTest(testDispatcher) {
            val folder = configDir.toPath().resolve("folder-away")
            folder.writeText("a file where the folder of the configuration should be")
            val configFile = folder.resolve("config.json")
            val repository = FileConfigRepository(configFile, testDispatcher)
            val vm = SettingsViewModel(
                GetConfigUseCase(repository),
                SetGlobalConfigUseCase(repository),
                repository,
                credentialStore,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.Domain(
                LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, configFile.toAbsolutePath().toString()),
            )
            vm.loaded.value shouldBe false

            folder.deleteExisting()
            val stored = AppConfig(
                global = baseGlobal.copy(timestampServer = TimestampServerConfig(url = "https://tsa.example.com")),
                profiles = mapOf("work" to ProfileConfig(name = "work")),
                renewalJobs = mapOf("job" to RenewalJob(name = "job", globs = listOf("/docs/*.pdf"))),
            )
            FileConfigRepository(configFile, testDispatcher).store(stored).shouldBeRight()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }
            vm.save()
            advanceUntilIdle()

            val onDisk = FileConfigRepository(configFile, testDispatcher)
            onDisk.loadConfig().shouldBeRight() shouldBe stored

            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }
            vm.save()
            advanceUntilIdle()

            val saved = onDisk.loadConfig().shouldBeRight()
            saved.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            saved.global.timestampServer shouldBe stored.global.timestampServer
            saved.profiles shouldBe stored.profiles
            saved.renewalJobs shouldBe stored.renewalJobs
        }
    }

    test("save keeps what the CLI saved to the configuration file while the dialog was open") {
        runTest(testDispatcher) {
            val configFile = configDir.toPath().resolve("config.json")
            val dialogRepository = FileConfigRepository(configFile, testDispatcher)
            dialogRepository.store(baseConfig).shouldBeRight()
            val vm = SettingsViewModel(
                GetConfigUseCase(dialogRepository),
                SetGlobalConfigUseCase(dialogRepository),
                dialogRepository,
                credentialStore,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val cliRepository = FileConfigRepository(configFile, testDispatcher)
            val cliConfig = cliRepository.loadConfig().shouldBeRight()
            cliRepository.store(
                cliConfig.copy(
                    global = cliConfig.global.copy(
                        validation = cliConfig.global.validation.copy(
                            algorithmConstraints = AlgorithmConstraintsConfig(
                                expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
                            ),
                        ),
                    ),
                    profiles = mapOf("work" to ProfileConfig(name = "work")),
                ),
            ).shouldBeRight()

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }
            vm.save()
            advanceUntilIdle()

            vm.state.value.error.shouldBeNull()
            val onDisk = FileConfigRepository(configFile, testDispatcher).loadConfig().shouldBeRight()
            onDisk.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            onDisk.global.validation.algorithmConstraints.expirationDateOverrides shouldBe
                    mapOf("RIPEMD160" to "2030-01-01")
            onDisk.profiles.keys shouldBe setOf("work")
        }
    }

    test("save keeps what the CLI saved while the credential store was storing the TSA password") {
        runTest(testDispatcher) {
            val configFile = configDir.toPath().resolve("config-keyring-wait.json")
            val dialogRepository = FileConfigRepository(configFile, testDispatcher)
            dialogRepository.store(baseConfig).shouldBeRight()
            val cliRepository = FileConfigRepository(configFile, Dispatchers.Unconfined)
            every { credentialStore.setPassword(any(), any(), any()) } answers {
                runBlocking {
                    val cliConfig = cliRepository.loadConfig().shouldBeRight()
                    cliRepository.store(
                        cliConfig.copy(profiles = mapOf("work" to ProfileConfig(name = "work"))),
                    ).shouldBeRight()
                }
                Unit.right()
            }
            val vm = SettingsViewModel(
                GetConfigUseCase(dialogRepository),
                SetGlobalConfigUseCase(dialogRepository),
                dialogRepository,
                credentialStore,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    defaultHashAlgorithm = HashAlgorithm.SHA384,
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }
            vm.save()
            advanceUntilIdle()

            vm.state.value.error.shouldBeNull()
            verify {
                credentialStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, user1Key, Sensitive("secret123"))
            }
            val onDisk = FileConfigRepository(configFile, testDispatcher).loadConfig().shouldBeRight()
            onDisk.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
            onDisk.global.timestampServer?.credentialKey shouldBe user1Key
            onDisk.profiles.keys shouldBe setOf("work")
        }
    }

    test("save shows the error and writes nothing when the configuration cannot be read again") {
        runTest(testDispatcher) {
            val readFailure = ConfigurationError.InvalidConfiguration(LocalizableText.Literal("corrupt file"))
            coEvery { configRepository.loadConfig() } returnsMany listOf(baseConfig.right(), readFailure.left())
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA384) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error shouldBe SettingsError.Domain(readFailure.text)
            vm.state.value.saving shouldBe false
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
            verify(exactly = 0) { schedulerPort.uninstall() }
        }
    }

    test("save does not refuse a TSA password where no credential store is bound, as on the web") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()
            vm.updateState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "user1",
                    timestampPassword = Sensitive("secret123"),
                )
            }

            vm.save()
            advanceUntilIdle()

            vm.state.value.error.shouldBeNull()
            coVerify { configRepository.saveConfig(any()) }
        }
    }

    test("load detects stored TSA password via credential store") {
        runTest(testDispatcher) {
            val globalWithCreds = baseGlobal.copy(
                timestampServer = TimestampServerConfig(
                    url = "https://tsa.example.com",
                    username = "admin",
                    credentialKey = "admin",
                ),
            )
            coEvery { configRepository.loadConfig() } returns AppConfig(global = globalWithCreds).right()
            every { credentialStore.getPassword("omnisign-tsa", "admin") } returns Sensitive("stored-pw")

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.hasStoredPassword shouldBe true
        }
    }

    test("hasChanges is false right after load") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.hasChanges.value shouldBe false
        }
    }

    test("hasChanges becomes true when a field is modified") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            advanceUntilIdle()

            vm.hasChanges.value shouldBe true
        }
    }

    test("hasChanges reverts to false when field is restored to original value") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true

            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA256) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe false
        }
    }

    test("save persists custom trusted lists in global validation config") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val tl = CustomTrustedListConfig(
                name = "my-tl",
                source = "https://example.com/tl.xml",
                signingCertPath = "/path/to/cert.pem",
            )

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(customTrustedLists = listOf(tl)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            saved.captured.global.validation.customTrustedLists shouldHaveSize 1
            saved.captured.global.validation.customTrustedLists.first().name shouldBe "my-tl"
            saved.captured.global.validation.customTrustedLists.first().signingCertPath shouldBe "/path/to/cert.pem"
        }
    }

    test("load populates custom trusted lists from existing global config") {
        runTest(testDispatcher) {
            val tl = CustomTrustedListConfig(
                name = "existing-tl",
                source = "https://example.com/existing.xml",
            )
            val globalWithTls = baseGlobal.copy(
                validation = ValidationConfig(customTrustedLists = listOf(tl)),
            )
            coEvery { configRepository.loadConfig() } returns AppConfig(global = globalWithTls).right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.customTrustedLists shouldHaveSize 1
            vm.state.value.customTrustedLists.first().name shouldBe "existing-tl"
        }
    }

    test("load populates renewal jobs from AppConfig") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val configWithJobs = baseConfig.copy(renewalJobs = mapOf("nightly" to job))
            coEvery { configRepository.loadConfig() } returns configWithJobs.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.renewalJobs shouldHaveSize 1
            vm.state.value.renewalJobs.first().name shouldBe "nightly"
            vm.state.value.renewalJobs.first().globs shouldBe listOf("/docs/**/*.pdf")
        }
    }

    test("load populates available profiles from AppConfig") {
        runTest(testDispatcher) {
            val configWithProfiles = baseConfig.copy(
                profiles = mapOf(
                    "work" to ProfileConfig(name = "work"),
                    "personal" to ProfileConfig(name = "personal"),
                ),
            )
            coEvery { configRepository.loadConfig() } returns configWithProfiles.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.availableProfiles shouldBe listOf("personal", "work")
        }
    }

    test("save persists renewal jobs via ConfigRepository") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = mutableListOf<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "archive", globs = listOf("/archive/**/*.pdf"), renewalBufferDays = 60)
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            val lastSave = saved.last()
            lastSave.renewalJobs.size shouldBe 1
            lastSave.renewalJobs["archive"]?.renewalBufferDays shouldBe 60
        }
    }

    test("save removes renewal jobs that were deleted in the edit state") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "old-job", globs = listOf("/old/**"))
            val configWithJob = baseConfig.copy(renewalJobs = mapOf("old-job" to job))
            coEvery { configRepository.loadConfig() } returns configWithJob.right()
            coEvery { configRepository.getCurrentConfig() } returns configWithJob
            val saved = mutableListOf<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.renewalJobs shouldHaveSize 1
            vm.updateState { it.copy(renewalJobs = emptyList()) }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            val lastSave = saved.last()
            lastSave.renewalJobs.size shouldBe 0
        }
    }

    test("hasChanges detects renewal job additions") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.hasChanges.value shouldBe false

            val job = RenewalJob(name = "new-job", globs = listOf("/new/**"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }
            advanceUntilIdle()

            vm.hasChanges.value shouldBe true
        }
    }

    test("hasChanges reverts to false when renewal jobs are restored") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "tmp", globs = listOf("/tmp/**"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true

            vm.updateState { it.copy(renewalJobs = emptyList()) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe false
        }
    }

    test("load populates scheduler fields from AppConfig") {
        runTest(testDispatcher) {
            val config = baseConfig.copy(
                schedulerConfig = SchedulerConfig(
                    cliExecutablePath = "/usr/bin/omnisign",
                    runAtHour = 3,
                    runAtMinute = 30,
                    logFilePath = "/var/log/omnisign.log",
                    stalenessNotificationEnabled = false,
                    stalenessThresholdDays = 21,
                ),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerCliPath shouldBe "/usr/bin/omnisign"
            vm.state.value.schedulerHour shouldBe "3"
            vm.state.value.schedulerMinute shouldBe "30"
            vm.state.value.schedulerLogFile shouldBe "/var/log/omnisign.log"
            vm.state.value.stalenessNotificationEnabled shouldBe false
            vm.state.value.stalenessThresholdDays shouldBe "21"
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
        }
    }

    test("save installs scheduler using auto-detected path when renewal jobs exist") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED andThen SchedulerStatus.INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState {
                it.copy(
                    renewalJobs = listOf(job),
                    schedulerHour = "4",
                    schedulerMinute = "15",
                )
            }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            verify { schedulerPort.install("/opt/omnisign/bin/OmniSign", 4, 15, null, false) }
            verify(exactly = 0) { schedulerPort.isAvailable() }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
        }
    }

    test("save installs scheduler using manual path when auto-detection is unavailable") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED andThen SchedulerStatus.INSTALLED

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState {
                it.copy(
                    renewalJobs = listOf(job),
                    schedulerCliPath = "/usr/bin/omnisign",
                    schedulerHour = "4",
                    schedulerMinute = "15",
                )
            }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            verify { schedulerPort.install("/usr/bin/omnisign", 4, 15, null, false) }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
        }
    }

    test("save uninstalls scheduler when renewal jobs are empty") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "old", globs = listOf("/old/**"))
            val config = baseConfig.copy(
                renewalJobs = mapOf("old" to job),
                schedulerConfig = SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign"),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED andThen SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED

            vm.updateState { it.copy(renewalJobs = emptyList()) }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            verify { schedulerPort.uninstall() }
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED
        }
    }

    test("a scheduler job a save cannot remove is shown, and saving again removes it and closes the dialog") {
        val config = baseConfig.copy(renewalJobs = mapOf("old" to RenewalJob(name = "old", globs = listOf("/old/**"))))
        for (failure in listOf(IllegalStateException("systemd still runs it"), null)) {
            runTest(testDispatcher) {
                var stored = config
                coEvery { configRepository.loadConfig() } answers { stored.right() }
                coEvery { configRepository.saveConfig(any()) } answers {
                    stored = firstArg()
                    Unit.right()
                }
                var status = SchedulerStatus.INSTALLED
                var refuses = true
                every { schedulerPort.status() } answers { status }
                every { schedulerPort.uninstall() } answers {
                    if (!refuses) status = SchedulerStatus.NOT_INSTALLED else failure?.let { throw it }
                }
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                    autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                    ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()
                var closed = false

                vm.updateState { it.copy(renewalJobs = emptyList()) }
                vm.save(onSuccess = { closed = true })
                advanceUntilIdle()

                closed shouldBe false
                stored.renewalJobs shouldBe emptyMap()
                vm.state.value.error shouldBe SettingsError.SchedulerRemovalFailed(failure?.message)
                vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
                vm.hasChanges.value shouldBe true

                refuses = false
                vm.save(onSuccess = { closed = true })
                advanceUntilIdle()

                closed shouldBe true
                vm.state.value.error.shouldBeNull()
                vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED
                vm.hasChanges.value shouldBe false
            }
        }
    }

    test("a save says nothing of a failed removal when no scheduler job was registered, or when that cannot be told") {
        for (cannotTell in listOf(false, true)) {
            runTest(testDispatcher) {
                coEvery { configRepository.loadConfig() } returns baseConfig.right()
                coEvery { configRepository.saveConfig(any()) } returns Unit.right()
                every { schedulerPort.status() } answers {
                    if (cannotTell) throw IllegalStateException("schtasks not found")
                    SchedulerStatus.NOT_INSTALLED
                }
                every { schedulerPort.uninstall() } throws IllegalStateException("The service manager cannot be asked")
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                    ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()
                var closed = false

                vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
                vm.save(onSuccess = { closed = true })
                advanceUntilIdle()

                closed shouldBe true
                vm.state.value.error.shouldBeNull()
            }
        }
    }

    test("save does not call scheduler when schedulerPort is null") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, null, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState {
                it.copy(
                    renewalJobs = listOf(job),
                    schedulerCliPath = "/usr/bin/omnisign",
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
        }
    }

    test("save persists scheduler config via ConfigRepository") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            val saved = mutableListOf<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
            val logFile = Path("renewal.log").absolutePathString()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    schedulerHour = "5",
                    schedulerMinute = "45",
                    schedulerLogFile = logFile,
                    stalenessNotificationEnabled = false,
                    stalenessThresholdDays = "21",
                )
            }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            val lastSave = saved.last()
            lastSave.schedulerConfig.cliExecutablePath shouldBe "/opt/omnisign/bin/OmniSign"
            lastSave.schedulerConfig.runAtHour shouldBe 5
            lastSave.schedulerConfig.runAtMinute shouldBe 45
            lastSave.schedulerConfig.logFilePath shouldBe logFile
            lastSave.schedulerConfig.stalenessNotificationEnabled shouldBe false
            lastSave.schedulerConfig.stalenessThresholdDays shouldBe 21
        }
    }

    test("save uninstalls scheduler when no executable path is available even with renewal jobs") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState {
                it.copy(
                    renewalJobs = listOf(job),
                    schedulerCliPath = "",
                )
            }

            vm.save(onSuccess = {})
            advanceUntilIdle()

            verify { schedulerPort.uninstall() }
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
        }
    }

    test("load sets schedulerAutoDetectedPath when autoDetectedExecutablePath is available") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerAutoDetectedPath shouldBe "/opt/omnisign/bin/OmniSign"
            vm.state.value.effectiveSchedulerExecutablePath shouldBe "/opt/omnisign/bin/OmniSign"
        }
    }

    test("load leaves schedulerAutoDetectedPath null when autoDetectedExecutablePath is unavailable") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerAutoDetectedPath.shouldBeNull()
        }
    }

    test("effectiveSchedulerExecutablePath prefers auto-detected over persisted manual path") {
        runTest(testDispatcher) {
            val config = baseConfig.copy(
                schedulerConfig = SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign"),
            )
            coEvery { configRepository.loadConfig() } returns config.right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerAutoDetectedPath shouldBe "/opt/omnisign/bin/OmniSign"
            vm.state.value.schedulerCliPath shouldBe "/usr/bin/omnisign"
            vm.state.value.effectiveSchedulerExecutablePath shouldBe "/opt/omnisign/bin/OmniSign"
        }
    }

    test("isSchedulerHourValid rejects values outside 0-23") {
        val state = GlobalConfigEditState(schedulerHour = "24")
        state.isSchedulerHourValid shouldBe false

        GlobalConfigEditState(schedulerHour = "25").isSchedulerHourValid shouldBe false
        GlobalConfigEditState(schedulerHour = "99").isSchedulerHourValid shouldBe false
        GlobalConfigEditState(schedulerHour = "0").isSchedulerHourValid shouldBe true
        GlobalConfigEditState(schedulerHour = "23").isSchedulerHourValid shouldBe true
        GlobalConfigEditState(schedulerHour = "12").isSchedulerHourValid shouldBe true
        GlobalConfigEditState(schedulerHour = "").isSchedulerHourValid shouldBe true
    }

    test("isSchedulerMinuteValid rejects values outside 0-59") {
        GlobalConfigEditState(schedulerMinute = "60").isSchedulerMinuteValid shouldBe false
        GlobalConfigEditState(schedulerMinute = "99").isSchedulerMinuteValid shouldBe false
        GlobalConfigEditState(schedulerMinute = "0").isSchedulerMinuteValid shouldBe true
        GlobalConfigEditState(schedulerMinute = "59").isSchedulerMinuteValid shouldBe true
        GlobalConfigEditState(schedulerMinute = "30").isSchedulerMinuteValid shouldBe true
        GlobalConfigEditState(schedulerMinute = "").isSchedulerMinuteValid shouldBe true
    }

    test("save blocks with error when scheduler hour is out of range") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(schedulerHour = "25") }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error.shouldNotBeNull()
            vm.state.value.saving shouldBe false
        }
    }

    test("save blocks with error when scheduler minute is out of range") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(schedulerMinute = "60") }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error.shouldNotBeNull()
            vm.state.value.saving shouldBe false
        }
    }

    test("save surfaces scheduler install error and does not dismiss dialog") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
                    IllegalStateException("schtasks failed (exit 1): Access is denied.")
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error.shouldNotBeNull()
            vm.state.value.error shouldBe SettingsError.SchedulerInstallFailed("schtasks failed (exit 1): Access is denied.")
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED
            vm.state.value.saving shouldBe false
        }
    }

    test("a scheduler install failure keeps Save enabled, and saving again installs it and closes the dialog") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            var installAttempts = 0
            every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
                installAttempts++
                if (installAttempts == 1) throw IllegalStateException("schtasks failed (exit 1): Access is denied.")
            }
            every { schedulerPort.status() } answers {
                if (installAttempts > 1) SchedulerStatus.INSTALLED else SchedulerStatus.NOT_INSTALLED
            }

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.schedulerInstallPending shouldBe true
            vm.hasChanges.value shouldBe true

            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            installAttempts shouldBe 2
            vm.state.value.error.shouldBeNull()
            vm.state.value.schedulerInstallPending shouldBe false
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.hasChanges.value shouldBe false
        }
    }

    test("a scheduler install failure stays marked when the staged certificate changes fail too") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            val failure = TrustStoreError.storageFailed("Access is denied")
            coEvery { trustStore.add(TrustScope.Global, any(), any(), any()) } returns failure.left()
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
                IllegalStateException("schtasks failed")
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val staged = PendingTrustedCert(
                source = "ca.pem",
                type = TrustedCertificateType.CA,
                bytes = byteArrayOf(1, 2, 3),
                fingerprint = "sha256-new",
                subjectDN = "CN=new",
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
            )
            vm.updateState { it.copy(renewalJobs = listOf(job), pendingTrustedCertAdds = listOf(staged)) }
            vm.save()
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            vm.state.value.schedulerInstallPending shouldBe true
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED
        }
    }

    test("a scheduler install failure that gives no message carries no reason, for the dialog to name in its language") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws IllegalStateException()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            vm.save()
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.SchedulerInstallFailed(null)
        }
    }

    test("load enables Save for a scheduler job missing while renewal jobs and an executable path exist, and saving registers it") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val configWithJobs = baseConfig.copy(renewalJobs = mapOf("nightly" to job))
            coEvery { configRepository.loadConfig() } returns configWithJobs.right()
            coEvery { configRepository.getCurrentConfig() } returns configWithJobs
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            var status = SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.status() } answers { status }
            every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
                status = SchedulerStatus.INSTALLED
            }

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe true
            vm.hasChanges.value shouldBe true

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            verify(exactly = 1) { schedulerPort.install("/opt/omnisign/bin/OmniSign", any(), any(), any(), any()) }
            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
        }
    }

    test("load leaves Save disabled when the scheduler job is already registered") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
            verify(exactly = 0) { schedulerPort.isAvailable() }
        }
    }

    test("load leaves Save disabled when there is no renewal job to schedule") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
            verify(exactly = 0) { schedulerPort.isAvailable() }
        }
    }

    test("load leaves Save disabled when no executable path is known for the scheduler") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
            verify(exactly = 0) { schedulerPort.isAvailable() }
        }
    }

    test("load leaves Save disabled where no OS scheduler is available, as on the web") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(
                renewalJobs = mapOf("nightly" to job),
                schedulerConfig = SchedulerConfig(cliExecutablePath = "/opt/omnisign/bin/OmniSign"),
            ).right()

            val vm = SettingsViewModel(getConfig, setGlobalConfig, configRepository, credentialStore, ioDispatcher = testDispatcher)
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
        }
    }

    test("load leaves Save disabled for a missing scheduler job where the OS scheduler cannot register it, as without a systemd user instance") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.isAvailable() } returns false

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.hasChanges.value shouldBe false
            verify(exactly = 1) { schedulerPort.isAvailable() }
        }
    }

    test("load leaves Save disabled for a missing scheduler job when asking whether the OS scheduler can register it fails") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.isAvailable() } throws IllegalStateException("probe interrupted")

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerInstallPending shouldBe false
            vm.state.value.renewalJobs shouldBe listOf(job)
            vm.state.value.error.shouldBeNull()
            vm.hasChanges.value shouldBe false
        }
    }

    test("a scheduler install failure leaves Save disabled where the OS scheduler cannot register the job, and keeps the error shown") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            val noSystemd = "OmniSign's automatic scheduler requires systemd, but no usable user instance was found."
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws IllegalStateException(noSystemd)
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.isAvailable() } returns false

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error shouldBe SettingsError.SchedulerInstallFailed(noSystemd)
            vm.state.value.schedulerInstallPending shouldBe false
            vm.state.value.renewalJobs shouldBe listOf(job)
            vm.hasChanges.value shouldBe false
            verify(exactly = 1) { schedulerPort.isAvailable() }
        }
    }

    test("load asks whether the OS scheduler can register a missing job on the IO dispatcher, as it may start a process") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { configRepository.loadConfig() } returns baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            val io = InPlaceDispatcher()
            var askedOnIo: Boolean? = null
            every { schedulerPort.isAvailable() } answers { askedOnIo = io.running; true }

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = io,
            )
            vm.load()
            advanceUntilIdle()

            askedOnIo shouldBe true
            vm.state.value.schedulerInstallPending shouldBe true
        }
    }

    test("a scheduler install failure asks whether the OS scheduler can register the job on the IO dispatcher, as it may start a process") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
                IllegalStateException("Access is denied")
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            val io = InPlaceDispatcher()
            var askedOnIo: Boolean? = null
            every { schedulerPort.isAvailable() } answers { askedOnIo = io.running; true }

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = io,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState { it.copy(renewalJobs = listOf(RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf")))) }
            vm.save()
            advanceUntilIdle()

            askedOnIo shouldBe true
            vm.state.value.schedulerInstallPending shouldBe true
        }
    }

    test("load tells whether the registered job stops while the user is logged out, asking on the IO dispatcher") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
            val io = InPlaceDispatcher()
            var askedOnIo: Boolean? = null
            every { schedulerPort.needsLingering() } answers { askedOnIo = io.running; true }

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort, ioDispatcher = io,
            )
            vm.load()
            advanceUntilIdle()

            askedOnIo shouldBe true
            vm.state.value.schedulerNeedsLingering shouldBe true
            vm.hasChanges.value shouldBe false
        }
    }

    test("load asks nothing about lingering while the job is not registered") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.needsLingering() } returns true

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerNeedsLingering shouldBe false
            verify(exactly = 0) { schedulerPort.needsLingering() }
        }
    }

    test("load shows no lingering warning, nor an error, when it cannot find out") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
            every { schedulerPort.needsLingering() } throws IllegalStateException("loginctl hung up")

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.schedulerNeedsLingering shouldBe false
            vm.state.value.error shouldBe null
        }
    }

    test("save tells whether the job it registered stops while the user is logged out") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED andThen SchedulerStatus.INSTALLED
            every { schedulerPort.needsLingering() } returns true

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.state.value.schedulerNeedsLingering shouldBe false

            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            vm.updateState { it.copy(renewalJobs = listOf(job)) }
            vm.save()
            advanceUntilIdle()

            vm.state.value.schedulerNeedsLingering shouldBe true
        }
    }

    test("save drops the lingering warning once it removed the job") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "old", globs = listOf("/old/**"))
            val config = baseConfig.copy(
                renewalJobs = mapOf("old" to job),
                schedulerConfig = SchedulerConfig(cliExecutablePath = "/usr/bin/omnisign"),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED andThen SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.needsLingering() } returns true

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()
            vm.state.value.schedulerNeedsLingering shouldBe true

            vm.updateState { it.copy(renewalJobs = emptyList()) }
            vm.save()
            advanceUntilIdle()

            verify { schedulerPort.uninstall() }
            vm.state.value.schedulerNeedsLingering shouldBe false
        }
    }

    /**
     * The form of a configuration that [storesCertificates], with one renewal job, whose scheduler job the user
     * switched off. An install that asks for the job to be on switches it on, unless [installs] throws, and one that
     * does not leaves it off.
     */
    suspend fun TestScope.loadWithSwitchedOffScheduler(
        storesCertificates: TrustStore? = null,
        installs: () -> Unit = {},
    ): SettingsViewModel {
        val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
        var stored = baseConfig.copy(renewalJobs = mapOf("nightly" to job))
        coEvery { configRepository.loadConfig() } answers { stored.right() }
        coEvery { configRepository.saveConfig(any()) } answers {
            stored = firstArg()
            Unit.right()
        }
        var status = SchedulerStatus.SWITCHED_OFF
        every { schedulerPort.status() } answers { status }
        every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
            installs()
            if (arg(4)) status = SchedulerStatus.INSTALLED
        }
        every { schedulerPort.uninstall() } answers { status = SchedulerStatus.NOT_INSTALLED }
        every { schedulerPort.needsLingering() } returns true
        val vm = SettingsViewModel(
            getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
            autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
            ioDispatcher = testDispatcher, trustStore = storesCertificates,
        )
        vm.load()
        advanceUntilIdle()
        return vm
    }

    test("a scheduler job the user switched off is shown so on load, which leaves nothing to save") {
        runTest(testDispatcher) {
            val vm = loadWithSwitchedOffScheduler()

            vm.state.value.schedulerStatus shouldBe SchedulerStatus.SWITCHED_OFF
            vm.state.value.schedulerSwitchOn shouldBe false
            vm.state.value.schedulerInstallPending shouldBe false
            vm.state.value.schedulerNeedsLingering shouldBe false
            vm.hasChanges.value shouldBe false
        }
    }

    test("a save updates a scheduler job the user switched off and leaves it off") {
        runTest(testDispatcher) {
            val vm = loadWithSwitchedOffScheduler()
            var closed = false

            vm.updateState { it.copy(schedulerHour = "4") }
            vm.save(onSuccess = { closed = true })
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.install("/opt/omnisign/bin/OmniSign", 4, 0, null, false) }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.SWITCHED_OFF
            vm.state.value.error.shouldBeNull()
            vm.hasChanges.value shouldBe false
            closed shouldBe true
        }
    }

    test("a save switches the scheduler job on when the user asks for it, though they change nothing else") {
        runTest(testDispatcher) {
            val vm = loadWithSwitchedOffScheduler()
            var closed = false

            vm.updateState { it.copy(schedulerSwitchOn = true) }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true
            vm.save(onSuccess = { closed = true })
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.install("/opt/omnisign/bin/OmniSign", 2, 0, null, true) }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.state.value.schedulerSwitchOn shouldBe false
            vm.state.value.schedulerNeedsLingering shouldBe true
            vm.hasChanges.value shouldBe false
            closed shouldBe true
        }
    }

    test("a request to switch the scheduler job on stays in the form until a save gets it switched on") {
        runTest(testDispatcher) {
            var refuses = true
            val vm = loadWithSwitchedOffScheduler { check(!refuses) { "Access is denied." } }
            var closed = false

            vm.updateState { it.copy(schedulerSwitchOn = true) }
            vm.save(onSuccess = { closed = true })
            advanceUntilIdle()

            closed shouldBe false
            vm.state.value.error shouldBe SettingsError.SchedulerInstallFailed("Access is denied.")
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.SWITCHED_OFF
            vm.state.value.schedulerSwitchOn shouldBe true
            vm.hasChanges.value shouldBe true

            refuses = false
            vm.save(onSuccess = { closed = true })
            advanceUntilIdle()

            closed shouldBe true
            verify(exactly = 2) { schedulerPort.install(any(), any(), any(), any(), true) }
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.state.value.schedulerSwitchOn shouldBe false
        }
    }

    test("a scheduler job stays switched on when only the staged certificate changes of the save fail") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            val failure = TrustStoreError.storageFailed("Access is denied")
            coEvery { trustStore.remove(TrustScope.Global, any()) } returns failure.left()
            val vm = loadWithSwitchedOffScheduler(storesCertificates = trustStore)

            vm.updateState { it.copy(schedulerSwitchOn = true, pendingTrustedCertRemovals = setOf("sha256-old")) }
            vm.save()
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.state.value.schedulerSwitchOn shouldBe false
        }
    }

    test("a save without renewal jobs removes a scheduler job the user switched off like any other") {
        runTest(testDispatcher) {
            val vm = loadWithSwitchedOffScheduler()
            var closed = false
            every { schedulerPort.uninstall() } throws IllegalStateException("The task cannot be deleted")

            vm.updateState { it.copy(renewalJobs = emptyList()) }
            vm.save(onSuccess = { closed = true })
            advanceUntilIdle()

            closed shouldBe false
            vm.state.value.error shouldBe SettingsError.SchedulerRemovalFailed("The task cannot be deleted")
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
        }
    }

    test("load populates useNativeTitleBar and showNativeTitleBarOption when isLinuxDesktop is true") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            mockkStatic(::loadUseNativeTitleBar)
            every { loadUseNativeTitleBar() } returns true

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, credentialStore = credentialStore,
                    isLinuxDesktop = true, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()

                vm.state.value.useNativeTitleBar shouldBe true
                vm.state.value.showNativeTitleBarOption shouldBe true
            } finally {
                unmockkStatic(::loadUseNativeTitleBar)
            }
        }
    }

    test("load defaults useNativeTitleBar to false when preference returns null on Linux") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            mockkStatic(::loadUseNativeTitleBar)
            every { loadUseNativeTitleBar() } returns null

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, credentialStore = credentialStore,
                    isLinuxDesktop = true, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()

                vm.state.value.useNativeTitleBar shouldBe false
                vm.state.value.showNativeTitleBarOption shouldBe true
            } finally {
                unmockkStatic(::loadUseNativeTitleBar)
            }
        }
    }

    test("load does not set showNativeTitleBarOption when isLinuxDesktop is false") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore,
                isLinuxDesktop = false, ioDispatcher = testDispatcher,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.useNativeTitleBar shouldBe false
            vm.state.value.showNativeTitleBarOption shouldBe false
        }
    }

    test("save persists native title bar preference when isLinuxDesktop is true") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            mockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
            every { loadUseNativeTitleBar() } returns false
            every { saveUseNativeTitleBar(any()) } returns true

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore,
                    isLinuxDesktop = true, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()

                vm.updateState { it.copy(useNativeTitleBar = true) }

                vm.save(onSuccess = {})
                advanceUntilIdle()

                verify { saveUseNativeTitleBar(true) }
            } finally {
                unmockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
            }
        }
    }

    test("a changed title bar choice that cannot be saved becomes the error and keeps the dialog open") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            mockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
            every { loadUseNativeTitleBar() } returns false
            every { saveUseNativeTitleBar(any()) } returns false

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore,
                    isLinuxDesktop = true, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()
                var closed = 0

                vm.updateState { it.copy(useNativeTitleBar = true) }
                vm.save(onSuccess = { closed++ })
                advanceUntilIdle()

                vm.state.value.error shouldBe SettingsError.TitleBarNotSaved
                vm.state.value.useNativeTitleBar shouldBe true
                vm.state.value.saving shouldBe false
                closed shouldBe 0

                vm.save(onSuccess = { closed++ })
                advanceUntilIdle()
                vm.state.value.error shouldBe SettingsError.TitleBarNotSaved

                vm.updateState { it.copy(useNativeTitleBar = false) }
                vm.save(onSuccess = { closed++ })
                advanceUntilIdle()

                vm.state.value.error shouldBe null
                closed shouldBe 1
            } finally {
                unmockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
            }
        }
    }

    test("save does not persist native title bar preference when isLinuxDesktop is false") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            mockkStatic(::saveUseNativeTitleBar)
            every { saveUseNativeTitleBar(any()) } returns true

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore,
                    isLinuxDesktop = false, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()

                vm.updateState { it.copy(useNativeTitleBar = true) }

                vm.save(onSuccess = {})
                advanceUntilIdle()

                verify(exactly = 0) { saveUseNativeTitleBar(any()) }
            } finally {
                unmockkStatic(::saveUseNativeTitleBar)
            }
        }
    }

    test("hasChanges detects useNativeTitleBar modification on Linux") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            mockkStatic(::loadUseNativeTitleBar)
            every { loadUseNativeTitleBar() } returns false

            try {
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, credentialStore = credentialStore,
                    isLinuxDesktop = true, ioDispatcher = testDispatcher,
                )
                vm.load()
                advanceUntilIdle()

                vm.hasChanges.value shouldBe false

                vm.updateState { it.copy(useNativeTitleBar = true) }
                advanceUntilIdle()

                vm.hasChanges.value shouldBe true
            } finally {
                unmockkStatic(::loadUseNativeTitleBar)
            }
        }
    }

    test("canBackup is false when no archive backend is wired") {
        runTest(testDispatcher) {
            val vm = SettingsViewModel(getConfig, setGlobalConfig, ioDispatcher = testDispatcher)
            vm.canBackup shouldBe false
        }
    }

    test("buildConfigArchive returns the archive bytes from the use case") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.exportFullConfig() } returns byteArrayOf(1, 2, 3).right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.canBackup shouldBe true
            vm.buildConfigArchive() shouldBe byteArrayOf(1, 2, 3)
        }
    }

    test("buildConfigArchive surfaces an export error and returns null") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.exportFullConfig() } returns
                ConfigurationError.InvalidConfiguration(LocalizableText.Literal("export failed")).left()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.buildConfigArchive().shouldBeNull()
            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("importConfiguration imports the archive and reloads the state") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            coVerify { archive.importFullConfig(byteArrayOf(9)) }
            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
            vm.state.value.error.shouldBeNull()
        }
    }

    test("importConfiguration surfaces an import error") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.importFullConfig(any()) } returns
                ConfigurationError.InvalidConfiguration(LocalizableText.Literal("bad archive")).left()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive, schedulerPort = schedulerPort,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.importConfiguration(byteArrayOf(0))
            advanceUntilIdle()

            vm.state.value.error.shouldNotBeNull()
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { schedulerPort.uninstall() }
        }
    }

    test("an import registers the OS scheduler job for the renewal jobs it brings, before the form is read") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val logFile = Path("renewal.log").absolutePathString()
            val imported = baseConfig.copy(
                renewalJobs = mapOf("nightly" to job),
                schedulerConfig = SchedulerConfig(runAtHour = 4, runAtMinute = 15, logFilePath = logFile),
            )
            var status = SchedulerStatus.NOT_INSTALLED
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns imported.right()
            every { schedulerPort.status() } answers { status }
            every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
                status = SchedulerStatus.INSTALLED
            }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.install("/opt/omnisign/bin/OmniSign", 4, 15, logFile, false) }
            verify(exactly = 0) { schedulerPort.uninstall() }
            vm.state.value.renewalJobs shouldBe listOf(job)
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.state.value.error.shouldBeNull()
            vm.hasChanges.value shouldBe false
        }
    }

    test("an import without renewal jobs removes the OS scheduler job, on the IO dispatcher") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val io = InPlaceDispatcher()
            var status = SchedulerStatus.INSTALLED
            var removedOnIo: Boolean? = null
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } answers { status }
            every { schedulerPort.uninstall() } answers {
                removedOnIo = io.running
                status = SchedulerStatus.NOT_INSTALLED
            }
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = io, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.uninstall() }
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            removedOnIo shouldBe true
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.NOT_INSTALLED
            vm.hasChanges.value shouldBe false
        }
    }

    test("a scheduler job an import cannot register is shown in the form it reads, with Save enabled to try again") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val imported = baseConfig.copy(renewalJobs = mapOf("nightly" to job))
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns imported.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
                IllegalStateException("schtasks failed")
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            vm.state.value.renewalJobs shouldBe listOf(job)
            vm.state.value.error shouldBe SettingsError.SchedulerInstallFailed("schtasks failed")
            vm.state.value.schedulerInstallPending shouldBe true
            vm.hasChanges.value shouldBe true
        }
    }

    test("a scheduler job an import cannot remove is shown in the form it reads, with Save enabled to try again") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.SchedulerRemovalFailed(null)
            vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            vm.hasChanges.value shouldBe true
        }
    }

    test("an import whose configuration cannot be read leaves the OS scheduler job alone and says why") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val failure = ConfigurationError.InvalidConfiguration(LocalizableText.Literal("unreadable"))
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns failure.left()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { schedulerPort.uninstall() }
            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            vm.loaded.value shouldBe false
        }
    }

    test("a scheduler job an import cannot register leaves a configuration that cannot be read showing why") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val failure = ConfigurationError.InvalidConfiguration(LocalizableText.Literal("unreadable"))
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns
                baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right() andThen failure.left()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            every { schedulerPort.install(any(), any(), any(), any(), any()) } throws
                IllegalStateException("schtasks failed")
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.install(any(), any(), any(), any(), any()) }
            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            vm.loaded.value shouldBe false
        }
    }

    test("a Save clicked while an import syncs the OS scheduler job writes nothing, the form being view-only") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns
                baseConfig.right() andThen baseConfig.copy(renewalJobs = mapOf("nightly" to job)).right()
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            lateinit var vm: SettingsViewModel
            var loadedWhileSyncing: Boolean? = null
            every { schedulerPort.install(any(), any(), any(), any(), any()) } answers {
                loadedWhileSyncing = vm.loaded.value
                vm.save()
            }
            vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            loadedWhileSyncing shouldBe false
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
            vm.state.value.renewalJobs shouldBe listOf(job)
            vm.state.value.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
        }
    }

    test("a Save still running when an archive is imported leaves the form the import put aside") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val importedConfig = baseConfig.copy(renewalJobs = mapOf("nightly" to job))
            val saveHeld = CompletableDeferred<Unit>()
            val syncHeld = CompletableDeferred<Unit>()
            var imported = false
            var syncReadHeld = false
            var writes = 0
            coEvery { archive.importFullConfig(any()) } answers {
                imported = true
                Unit.right()
            }
            coEvery { configRepository.loadConfig() } coAnswers {
                if (imported && !syncReadHeld) {
                    syncReadHeld = true
                    syncHeld.await()
                }
                (if (imported) importedConfig else baseConfig).right()
            }
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } coAnswers {
                writes++
                if (writes == 1) saveHeld.await()
                Unit.right()
            }
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )
            vm.load()
            advanceUntilIdle()
            vm.updateState { it.copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
            vm.save()
            advanceUntilIdle()

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()
            saveHeld.complete(Unit)
            advanceUntilIdle()
            val writesBySave = writes

            vm.loaded.value shouldBe false
            vm.hasChanges.value shouldBe false
            vm.save()
            advanceUntilIdle()
            syncHeld.complete(Unit)
            advanceUntilIdle()

            writes shouldBe writesBySave
            vm.loaded.value shouldBe true
            vm.state.value.renewalJobs shouldBe listOf(job)
        }
    }

    test("an imported run time or log file that Save refuses is shown, and the OS scheduler job is left as it was") {
        runTest(testDispatcher) {
            val job = RenewalJob(name = "nightly", globs = listOf("/docs/**/*.pdf"))
            val refused = listOf(
                SchedulerConfig(logFilePath = "omnisign.log") to SettingsError.SchedulerLogFileNotAbsolute,
                SchedulerConfig(runAtHour = 24) to SettingsError.SchedulerTimeInvalid,
            )
            every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
            for ((schedulerConfig, refusal) in refused) {
                val archive = mockk<ConfigArchivePort>()
                coEvery { archive.importFullConfig(any()) } returns Unit.right()
                coEvery { configRepository.loadConfig() } returns
                    baseConfig.copy(renewalJobs = mapOf("nightly" to job), schedulerConfig = schedulerConfig).right()
                val vm = SettingsViewModel(
                    getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                    autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                    ioDispatcher = testDispatcher, configArchive = archive,
                )

                vm.importConfiguration(byteArrayOf(9))
                advanceUntilIdle()

                vm.state.value.error shouldBe refusal
                vm.state.value.renewalJobs shouldBe listOf(job)
                vm.state.value.schedulerStatus shouldBe SchedulerStatus.INSTALLED
            }
            verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { schedulerPort.uninstall() }
        }
    }

    test("an import without renewal jobs removes the OS scheduler job, though its log file is one Save refuses") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns
                baseConfig.copy(schedulerConfig = SchedulerConfig(logFilePath = "omnisign.log")).right()
            every { schedulerPort.status() } returns SchedulerStatus.NOT_INSTALLED
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore, schedulerPort,
                autoDetectedExecutablePath = "/opt/omnisign/bin/OmniSign",
                ioDispatcher = testDispatcher, configArchive = archive,
            )

            vm.importConfiguration(byteArrayOf(9))
            advanceUntilIdle()

            verify(exactly = 1) { schedulerPort.uninstall() }
            vm.state.value.error.shouldBeNull()
        }
    }

    test("onArchiveSaved shows an archive that could not be saved in the error banner") {
        runTest(testDispatcher) {
            val vm = SettingsViewModel(getConfig, setGlobalConfig, ioDispatcher = testDispatcher)

            vm.onArchiveSaved(SaveOutcome.Failed("Access is denied"))

            vm.state.value.error shouldBe SettingsError.ArchiveNotSaved("Access is denied")
        }
    }

    test("onArchiveSaved changes nothing for an archive saved, downloaded, or not saved at all") {
        runTest(testDispatcher) {
            val vm = SettingsViewModel(getConfig, setGlobalConfig, ioDispatcher = testDispatcher)
            val before = vm.state.value

            vm.onArchiveSaved(SaveOutcome.Saved("C:/backup/omnisign-config.zip"))
            vm.onArchiveSaved(SaveOutcome.SavedNameUnknown("omnisign-config.zip"))
            vm.onArchiveSaved(SaveOutcome.Cancelled)

            vm.state.value shouldBe before
        }
    }

    test("onArchiveChosen imports the archive read") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            coEvery { archive.importFullConfig(any()) } returns Unit.right()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.onArchiveChosen(ReadOutcome.Read(byteArrayOf(7)))
            advanceUntilIdle()

            coVerify(exactly = 1) { archive.importFullConfig(byteArrayOf(7)) }
            vm.state.value.error.shouldBeNull()
        }
    }

    test("onArchiveChosen shows an archive that could not be read in the error banner, and imports nothing") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )

            vm.onArchiveChosen(ReadOutcome.Failed("The cloud file provider is not running"))
            advanceUntilIdle()

            vm.state.value.error shouldBe SettingsError.ArchiveNotRead("The cloud file provider is not running")
            coVerify(exactly = 0) { archive.importFullConfig(any()) }
        }
    }

    test("onArchiveChosen changes nothing when the dialog was dismissed") {
        runTest(testDispatcher) {
            val archive = mockk<ConfigArchivePort>()
            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configArchive = archive,
                ioDispatcher = UnconfinedTestDispatcher(testDispatcher.scheduler),
            )
            val before = vm.state.value

            vm.onArchiveChosen(ReadOutcome.Cancelled)
            advanceUntilIdle()

            vm.state.value shouldBe before
            coVerify(exactly = 0) { archive.importFullConfig(any()) }
        }
    }

    test("load populates the trusted certificate baseline from the trust store") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val cert = TrustedCertificate(
                fingerprint = "sha256-ca",
                subjectDN = "CN=ca",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            )
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(cert).right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.trustedCertificates shouldHaveSize 1
            vm.state.value.trustedCertsAvailable shouldBe true
            vm.hasChanges.value shouldBe false
        }
    }

    test("save applies staged certificate additions and removals to the trust store") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.remove(TrustScope.Global, "sha256-old") } returns Unit.right()
            coEvery {
                trustStore.add(TrustScope.Global, any(), TrustedCertificateType.CA, "ca.pem")
            } returns TrustedCertificate(
                fingerprint = "sha256-new",
                subjectDN = "CN=new",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            ).right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    pendingTrustedCertRemovals = setOf("sha256-old"),
                    pendingTrustedCertAdds = listOf(
                        PendingTrustedCert(
                            source = "ca.pem",
                            type = TrustedCertificateType.CA,
                            bytes = byteArrayOf(1, 2, 3),
                            fingerprint = "sha256-new",
                            subjectDN = "CN=new",
                            notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                        ),
                    ),
                )
            }
            advanceUntilIdle()
            vm.hasChanges.value shouldBe true

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe true
            coVerify { trustStore.remove(TrustScope.Global, "sha256-old") }
            coVerify { trustStore.add(TrustScope.Global, any(), TrustedCertificateType.CA, "ca.pem") }
            vm.state.value.pendingTrustedCertAdds.shouldBeEmpty()
            vm.state.value.pendingTrustedCertRemovals.shouldBeEmpty()
        }
    }

    test("trusted certificates that cannot be read leave the store's error for the form, on load and after a save") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val failure = TrustStoreError.operationFailed(details = "disk error")
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            coEvery { trustStore.list(TrustScope.Global) } returns failure.left()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.state.value.trustedCertsReadError shouldBe failure.text
            vm.state.value.trustedCertificates.shouldBeEmpty()
            vm.hasChanges.value shouldBe false

            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            vm.load()
            advanceUntilIdle()

            vm.state.value.trustedCertsReadError.shouldBeNull()

            coEvery { trustStore.list(TrustScope.Global) } returns failure.left()
            vm.updateState { it.copy(ocspTimeout = "12345") }
            vm.save(onSuccess = {})
            advanceUntilIdle()

            vm.state.value.trustedCertsReadError shouldBe failure.text
            vm.hasChanges.value shouldBe false
        }
    }

    test("a staged certificate the trust store refuses shows the store's error as keyed text, to render in the UI's language") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { configRepository.getCurrentConfig() } returns baseConfig
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            val failure = TrustStoreError.storageFailed("Access is denied")
            coEvery { trustStore.add(TrustScope.Global, any(), any(), any()) } returns failure.left()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, configRepository, credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.updateState {
                it.copy(
                    pendingTrustedCertAdds = listOf(
                        PendingTrustedCert(
                            source = "ca.pem",
                            type = TrustedCertificateType.CA,
                            bytes = byteArrayOf(1, 2, 3),
                            fingerprint = "sha256-new",
                            subjectDN = "CN=new",
                            notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                        ),
                    ),
                )
            }

            var successCalled = false
            vm.save(onSuccess = { successCalled = true })
            advanceUntilIdle()

            successCalled shouldBe false
            vm.state.value.error shouldBe SettingsError.Domain(failure.text)
            (failure.text is LocalizableText.Keyed) shouldBe true
            vm.state.value.pendingTrustedCertAdds shouldHaveSize 1
        }
    }

    test("stageGlobalTrustedCert stages a new certificate with parsed metadata") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.inspect(any()) } returns TrustedCertificate(
                fingerprint = "sha256-new",
                subjectDN = "CN=New CA",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.ANY,
            ).right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.stageGlobalTrustedCert(byteArrayOf(1), TrustedCertificateType.CA, "new.pem")
            advanceUntilIdle()

            val staged = vm.state.value.pendingTrustedCertAdds
            staged shouldHaveSize 1
            staged.first().subjectDN shouldBe "CN=New CA"
            staged.first().fingerprint shouldBe "sha256-new"
            staged.first().type shouldBe TrustedCertificateType.CA
            vm.state.value.trustedCertAddError.shouldBeNull()
        }
    }

    test("stageGlobalTrustedCert reports already-trusted when the fingerprint is in the baseline") {
        runTest(testDispatcher) {
            val trustStore: TrustStore = mockk()
            val existing = TrustedCertificate(
                fingerprint = "sha256-dup",
                subjectDN = "CN=Existing",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            )
            coEvery { configRepository.loadConfig() } returns baseConfig.right()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(existing).right()
            coEvery { trustStore.inspect(any()) } returns existing.copy(type = TrustedCertificateType.ANY).right()

            val vm = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore,
                ioDispatcher = testDispatcher, trustStore = trustStore,
            )
            vm.load()
            advanceUntilIdle()

            vm.stageGlobalTrustedCert(byteArrayOf(9), TrustedCertificateType.CA, "dup.pem")
            advanceUntilIdle()

            vm.state.value.pendingTrustedCertAdds.shouldBeEmpty()
            vm.state.value.trustedCertAddError.shouldNotBeNull()
        }
    }

    test("names the trusted lists the refresh backend could not download or use, and none without a backend") {
        runTest(testDispatcher) {
            val unusable = LocalizableText.of(
                MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED, "1 trusted list", "www.gns.gov.pt",
            )
            val port: TrustedListRefreshPort = mockk {
                every { running } returns MutableStateFlow(emptySet())
                every { lastRefreshAt } returns MutableStateFlow(null)
                every { trustedListLoadProgress } returns MutableStateFlow(TrustedListLoadProgress())
                every { undownloadedLists } returns MutableStateFlow(listOf("eidas.gov.ie"))
                every { unusableLists } returns MutableStateFlow(listOf(unusable))
            }

            val withPort = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore,
                ioDispatcher = testDispatcher, trustedListRefreshPort = port,
            )
            val withoutPort = SettingsViewModel(
                getConfig, setGlobalConfig, credentialStore = credentialStore, ioDispatcher = testDispatcher,
            )

            withPort.trustedListsNotDownloaded.value shouldBe listOf("eidas.gov.ie")
            withoutPort.trustedListsNotDownloaded.value.shouldBeEmpty()
            withPort.trustedListsNotUsable.value shouldBe listOf(unusable)
            withoutPort.trustedListsNotUsable.value.shouldBeEmpty()
        }
    }
})

