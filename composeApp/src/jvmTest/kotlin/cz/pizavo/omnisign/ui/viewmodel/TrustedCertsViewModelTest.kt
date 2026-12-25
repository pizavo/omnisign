package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.time.Instant

/**
 * Unit tests for the read-only [TrustedCertsViewModel] overview panel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrustedCertsViewModelTest : FunSpec({

    val configRepository: ConfigRepository = mockk()
    val trustStore: TrustStore = mockk()
    val getConfig = GetConfigUseCase(configRepository)
    val testDispatcher = StandardTestDispatcher()

    /** A stored certificate whose fingerprint and subject carry [fingerprint], trusted as [type]. */
    fun cert(fingerprint: String, type: TrustedCertificateType = TrustedCertificateType.CA) =
        TrustedCertificate(
            fingerprint = "sha256-$fingerprint",
            subjectDN = "CN=$fingerprint",
            notBefore = Instant.parse("2024-01-01T00:00:00Z"),
            notAfter = Instant.parse("2030-01-01T00:00:00Z"),
            type = type,
        )

    beforeTest {
        clearMocks(configRepository, trustStore)
        every { trustStore.readOnly } returns false
        Dispatchers.setMain(testDispatcher)
    }

    afterTest {
        Dispatchers.resetMain()
    }

    test("refresh loads global certificates when no active profile") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns AppConfig().right()
            coEvery { trustStore.list(TrustScope.Global) } returns
                    listOf(cert("global-ca"), cert("global-tsa", TrustedCertificateType.TSA)).right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.profileName.shouldBeNull()
            state.profileCertificates.shouldBeEmpty()
            state.globalCertificates.orEmpty() shouldHaveSize 2
            state.globalCertificates.orEmpty()[0].subjectDN shouldBe "CN=global-ca"
            state.available shouldBe true
            state.loading shouldBe false
            state.error.shouldBeNull()
            state.configError.shouldBeNull()
        }
    }

    test("refresh loads both profile and global certificates") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to ProfileConfig(name = "dev")),
                activeProfile = "dev",
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(cert("global-ca")).right()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns listOf(cert("profile-ca")).right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.profileName shouldBe "dev"
            state.profileCertificates.orEmpty() shouldHaveSize 1
            state.profileCertificates.orEmpty().first().subjectDN shouldBe "CN=profile-ca"
            state.globalCertificates.orEmpty() shouldHaveSize 1
            state.globalCertificates.orEmpty().first().subjectDN shouldBe "CN=global-ca"
        }
    }

    test("refresh yields empty lists when store has no certificates") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns AppConfig().right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.profileCertificates.shouldBeEmpty()
            state.globalCertificates.shouldBeEmpty()
            state.loading shouldBe false
        }
    }

    test("a store that cannot be read leaves its error for the panel to show in the user's language, and no list") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns AppConfig().right()
            coEvery { trustStore.list(TrustScope.Global) } returns
                    TrustStoreError.operationFailed(details = "disk error").left()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.error shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED)
            state.globalCertificates.shouldBeNull()
            state.loading shouldBe false
        }
    }

    test("a profile scope that cannot be read is reported beside the global certificates") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns
                    AppConfig(profiles = mapOf("dev" to ProfileConfig(name = "dev")), activeProfile = "dev").right()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(cert("global-ca")).right()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns TrustStoreError.operationFailed().left()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.error shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED)
            state.globalCertificates.orEmpty() shouldHaveSize 1
            state.profileCertificates.shouldBeNull()
        }
    }

    test("a configuration that cannot be read is reported beside the global certificates until it can be") {
        runTest(testDispatcher) {
            val unreadable = ConfigurationError.unreadable("/cfg/config.json")
            coEvery { configRepository.loadConfig() } returns unreadable.left()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(cert("g")).right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            vm.state.value.configError shouldBe unreadable.text
            vm.state.value.error.shouldBeNull()
            vm.state.value.profileName.shouldBeNull()
            vm.state.value.globalCertificates.orEmpty() shouldHaveSize 1
            vm.state.value.loading shouldBe false

            coEvery { configRepository.loadConfig() } returns
                    AppConfig(profiles = mapOf("dev" to ProfileConfig(name = "dev")), activeProfile = "dev").right()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns listOf(cert("profile-ca")).right()
            vm.refresh()
            vm.state.value.loading shouldBe true
            vm.state.value.configError.shouldBeNull()
            advanceUntilIdle()

            vm.state.value.configError.shouldBeNull()
            vm.state.value.profileName shouldBe "dev"
            vm.state.value.profileCertificates.orEmpty() shouldHaveSize 1
        }
    }

    test("a server that cannot be reached is reported for the configuration and for the certificates") {
        runTest(testDispatcher) {
            val noConfiguration = ConfigurationError.loadFromServerFailed(details = "Failed to fetch")
            val noCertificates = TrustStoreError.operationFailed(details = "Failed to fetch")
            every { trustStore.readOnly } returns true
            coEvery { configRepository.loadConfig() } returns noConfiguration.left()
            coEvery { trustStore.list(TrustScope.Global) } returns noCertificates.left()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.refresh()
            advanceUntilIdle()

            vm.state.value.configError shouldBe noConfiguration.text
            vm.state.value.error shouldBe noCertificates.text
            vm.state.value.globalCertificates.shouldBeNull()
        }
    }

    test("a read-only store is marked read-only from the start, while its certificates load, and after") {
        runTest(testDispatcher) {
            every { trustStore.readOnly } returns true
            coEvery { configRepository.loadConfig() } returns AppConfig().right()
            coEvery { trustStore.list(TrustScope.Global) } returns listOf(cert("server-ca")).right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.state.value.available shouldBe true
            vm.state.value.readOnly shouldBe true

            vm.refresh()
            vm.state.value.loading shouldBe true
            vm.state.value.readOnly shouldBe true

            advanceUntilIdle()
            vm.state.value.globalCertificates.orEmpty() shouldHaveSize 1
            vm.state.value.readOnly shouldBe true
        }
    }

    test("a store the app can change is not marked read-only") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns AppConfig().right()
            coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()

            val vm = TrustedCertsViewModel(getConfig, trustStore)
            vm.state.value.readOnly shouldBe false

            vm.refresh()
            advanceUntilIdle()
            vm.state.value.readOnly shouldBe false
        }
    }

    test("refresh marks panel unavailable when no trust store is wired in") {
        runTest(testDispatcher) {
            val vm = TrustedCertsViewModel(getConfig, trustStore = null)
            vm.state.value.available shouldBe false

            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.available shouldBe false
            state.readOnly shouldBe false
            state.globalCertificates.shouldBeEmpty()
            state.loading shouldBe false
        }
    }
})
