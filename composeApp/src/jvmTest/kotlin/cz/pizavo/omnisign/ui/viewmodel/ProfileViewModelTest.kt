package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.data.repository.FileConfigRepository
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.lumo.components.TriToggleState
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.store
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProfileError
import cz.pizavo.omnisign.ui.model.ProfilePanelMode
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Unit tests for [ProfileViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModelTest : FunSpec({

    val configRepository = savingConfigRepository()
    val profileScopes: TrustStore = mockk {
        every { readOnly } returns false
        coEvery { scopes() } returns emptySet<TrustScope>().right()
    }
    val manageProfile = ManageProfileUseCase(configRepository, profileScopes)
    val getConfig = GetConfigUseCase(configRepository)
    val testDispatcher = StandardTestDispatcher()
    val configDir = tempdir()

    /** A profile that overrides nothing. */
    fun profile(name: String, description: String? = null) = ProfileConfig(
        name = name,
        description = description,
    )

    beforeTest {
        clearMocks(configRepository)
        configRepository.changesBySaving()
        Dispatchers.setMain(testDispatcher)
    }

    afterTest {
        Dispatchers.resetMain()
    }

    test("initial refresh loads profiles and active profile") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf(
                    "dev" to profile("dev", "Development"),
                    "prod" to profile("prod"),
                ),
                activeProfile = "dev",
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            val state = vm.state.value
            state.profiles shouldHaveSize 2
            state.activeProfile shouldBe "dev"
            state.loading shouldBe false
            state.error.shouldBeNull()
        }
    }

    test("refresh reports a configuration that cannot be read and lists no profile, not one read earlier either") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns
                    ConfigurationError.LoadFailed(LocalizableText.Literal("disk error")).left()
            coEvery { configRepository.getCurrentConfig() } returns
                    AppConfig(profiles = mapOf("dev" to profile("dev")), activeProfile = "dev")

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            val state = vm.state.value
            state.profiles.shouldBeEmpty()
            state.activeProfile.shouldBeNull()
            state.loading shouldBe false
            state.configUnreadable shouldBe true
            state.error shouldBe ProfileError.Domain(LocalizableText.Literal("disk error"))
        }
    }

    test("startCreate opens no new-profile row while the configuration cannot be read") {
        runTest(testDispatcher) {
            coEvery { configRepository.loadConfig() } returns
                    ConfigurationError.LoadFailed(LocalizableText.Literal("disk error")).left()
            coEvery { configRepository.getCurrentConfig() } returns AppConfig()

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startCreate()

            vm.state.value.creatingNew shouldBe false
            vm.state.value.error shouldBe ProfileError.Domain(LocalizableText.Literal("disk error"))
        }
    }

    test("a refresh that cannot read the configuration closes the new-profile row and lists no profile") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")), activeProfile = "dev")
            coEvery { configRepository.loadConfig() } returnsMany listOf(
                config.right(),
                ConfigurationError.LoadFailed(LocalizableText.Literal("disk error")).left(),
            )
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startCreate()
            vm.refresh()
            advanceUntilIdle()

            val state = vm.state.value
            state.creatingNew shouldBe false
            state.profiles.shouldBeEmpty()
            state.activeProfile.shouldBeNull()
            state.configUnreadable shouldBe true
        }
    }

    test("a refresh that reads the configuration again lists its profiles and lets a profile be added") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")), activeProfile = "dev")
            coEvery { configRepository.loadConfig() } returnsMany listOf(
                ConfigurationError.LoadFailed(LocalizableText.Literal("disk error")).left(),
                config.right(),
            )
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.refresh()
            advanceUntilIdle()
            vm.startCreate()

            val state = vm.state.value
            state.configUnreadable shouldBe false
            state.error.shouldBeNull()
            state.profiles.map { it.name } shouldBe listOf("dev")
            state.activeProfile shouldBe "dev"
            state.creatingNew shouldBe true
        }
    }

    test("toggleActive activates an inactive profile") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
                activeProfile = null,
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val captured = slot<String?>()
            coEvery { configRepository.setActiveProfile(captureNullable(captured)) } returns Unit.right()

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.state.value.activeProfile.shouldBeNull()

            vm.toggleActive("dev")
            advanceUntilIdle()

            vm.state.value.activeProfile shouldBe "dev"
            captured.captured shouldBe "dev"
        }
    }

    test("toggleActive deactivates an already-active profile") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
                activeProfile = "dev",
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val captured = slot<String?>()
            coEvery { configRepository.setActiveProfile(captureNullable(captured)) } returns Unit.right()

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.state.value.activeProfile shouldBe "dev"

            vm.toggleActive("dev")
            advanceUntilIdle()

            vm.state.value.activeProfile.shouldBeNull()
            captured.captured.shouldBeNull()
        }
    }

    test("delete removes a profile and refreshes") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                profiles = mapOf(
                    "dev" to profile("dev"),
                    "prod" to profile("prod"),
                ),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.state.value.profiles shouldHaveSize 2

            vm.delete("dev")
            advanceUntilIdle()

            saved.captured.profiles.keys shouldBe setOf("prod")
            vm.state.value.profiles shouldHaveSize 1
            vm.state.value.profiles.first().name shouldBe "prod"
        }
    }

    test("delete sets error when profile does not exist") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.delete("ghost")
            advanceUntilIdle()

            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("delete reloads the list and shows the error when the profile is removed but its trusted certificates cannot be dropped") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev"), "prod" to profile("prod")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }
            val failingScopes: TrustStore = mockk {
                every { readOnly } returns false
                coEvery { scopes() } returns setOf<TrustScope>(TrustScope.Profile("dev")).right()
                coEvery { clearProfileScope("dev") } returns
                    TrustStoreError.operationFailed(details = "index not writable").left()
            }
            val vm = ProfileViewModel(
                ManageProfileUseCase(configRepository, failingScopes),
                getConfig,
                ioDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            vm.delete("dev")
            advanceUntilIdle()

            saved.captured.profiles.keys shouldBe setOf("prod")
            vm.state.value.profiles.map { it.name } shouldBe listOf("prod")
            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("empty profile list shows no profiles") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            val state = vm.state.value
            state.profiles.shouldBeEmpty()
            state.activeProfile.shouldBeNull()
            state.loading shouldBe false
        }
    }

    test("startCreate sets creatingNew to true") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.state.value.creatingNew shouldBe false

            vm.startCreate()

            vm.state.value.creatingNew shouldBe true
            vm.state.value.error.shouldBeNull()
        }
    }

    test("cancelCreate sets creatingNew to false") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startCreate()
            vm.state.value.creatingNew shouldBe true

            vm.cancelCreate()

            vm.state.value.creatingNew shouldBe false
            vm.state.value.error.shouldBeNull()
        }
    }

    test("confirmCreate with blank name sets error and keeps creatingNew true") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startCreate()
            vm.confirmCreate("   ")
            advanceUntilIdle()

            vm.state.value.creatingNew shouldBe true
            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("confirmCreate with valid name creates profile and hides creation row") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig()
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startCreate()
            vm.state.value.creatingNew shouldBe true

            vm.confirmCreate("new-profile")
            advanceUntilIdle()

            vm.state.value.creatingNew shouldBe false
            vm.state.value.profiles shouldHaveSize 1
            vm.state.value.profiles.first().name shouldBe "new-profile"
            vm.state.value.error.shouldBeNull()
        }
    }

    test("confirmCreate trims whitespace from name") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig()
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startCreate()
            vm.confirmCreate("  trimmed  ")
            advanceUntilIdle()

            vm.state.value.profiles.first().name shouldBe "trimmed"
        }
    }

    test("confirmCreate refuses a name a stored profile has, keeps the row open and leaves that profile alone") {
        runTest(testDispatcher) {
            val thesis = ProfileConfig(name = "thesis", hashAlgorithm = HashAlgorithm.SHA512)
            val config = AppConfig(profiles = mapOf("thesis" to thesis))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startCreate()
            vm.confirmCreate(" thesis ")
            advanceUntilIdle()

            val state = vm.state.value
            state.error shouldBe ProfileError.Domain(LocalizableText.of(MessageKey.CONFIG_PROFILE_EXISTS, "thesis"))
            state.creatingNew shouldBe true
            state.profiles shouldBe listOf(thesis)
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
        }
    }

    test("confirmCreate refuses the name none in any case, as the word for no profile, and keeps the row open") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startCreate()
            vm.confirmCreate(" None ")
            advanceUntilIdle()

            val state = vm.state.value
            state.error shouldBe
                ProfileError.Domain(LocalizableText.of(MessageKey.CONFIG_PROFILE_NAME_RESERVED, "None"))
            state.creatingNew shouldBe true
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
        }
    }

    test("startEdit loads profile and switches to Editing mode") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev", "Development")),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            val state = vm.state.value
            state.mode shouldBe ProfilePanelMode.Editing("dev")
            val editState = state.editState.shouldNotBeNull()
            editState.profileName shouldBe "dev"
            editState.description shouldBe "Development"
            state.error.shouldBeNull()
        }
    }

    test("startEdit sets error for unknown profile") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("missing")
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Listing
            vm.state.value.error.shouldNotBeNull()
        }
    }

    test("cancelEdit returns to Listing mode") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()
            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")

            vm.cancelEdit()

            vm.state.value.mode shouldBe ProfilePanelMode.Listing
            vm.state.value.editState.shouldBeNull()
            vm.state.value.error.shouldBeNull()
        }
    }

    test("updateEditState applies transform to editState") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "Updated desc") }

            vm.state.value.editState.shouldNotBeNull()
            vm.state.value.editState!!.description shouldBe "Updated desc"
        }
    }

    test("updateEditState is no-op when not in edit mode") {
        runTest(testDispatcher) {
            val config = AppConfig()
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "should not apply") }

            vm.state.value.editState.shouldBeNull()
        }
    }

    test("saveEdit persists changes and returns to Listing") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "New description", hashAlgorithm = HashAlgorithm.SHA512) }
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Listing
            vm.state.value.editState.shouldBeNull()
            val savedProfile = saved.captured.profiles["dev"]
            savedProfile.shouldNotBeNull()
            savedProfile.description shouldBe "New description"
            savedProfile.hashAlgorithm shouldBe HashAlgorithm.SHA512
        }
    }

    test("saveEdit with validation error keeps Editing mode and shows the error as keyed text, to render in the UI's language") {
        runTest(testDispatcher) {
            val devProfile = ProfileConfig(
                name = "dev",
                hashAlgorithm = HashAlgorithm.SHA256,
            )
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to devProfile),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    hashAlgorithm = HashAlgorithm.SHA256,
                    disabledHashAlgorithms = setOf(HashAlgorithm.SHA256),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")
            vm.state.value.editState.shouldNotBeNull()
            val error = ConfigurationError.profileDisablesOwnHash("dev", "SHA256")
            vm.state.value.editState!!.error shouldBe ProfileError.Domain(error.localizableText())
            (error.localizableText() is LocalizableText.Keyed) shouldBe true
            vm.state.value.editState!!.saving shouldBe false
        }
    }

    test("startEdit sets hasStoredPassword when credential exists") {
        runTest(testDispatcher) {
            val tsaProfile = ProfileConfig(
                name = "tsa-profile",
                timestampServer = TimestampServerConfig(
                    url = "https://tsa.example.com",
                    username = "user1",
                    credentialKey = "user1",
                ),
            )
            val config = AppConfig(profiles = mapOf("tsa-profile" to tsaProfile))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.getPassword("omnisign-tsa", "user1") } returns Sensitive("secret")

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("tsa-profile")
            advanceUntilIdle()

            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.hasStoredPassword shouldBe true
            editState.timestampPassword shouldBe Sensitive("")
        }
    }

    test("startEdit says no TSA password is stored for a server that names another's, and saveEdit drops its key") {
        runTest(testDispatcher) {
            val tsa = TimestampServerConfig(
                url = "https://tsa.example.com",
                username = "user1",
                credentialKey = "user1@https://other.example.com",
            )
            val config = AppConfig(profiles = mapOf("dev" to profile("dev").copy(timestampServer = tsa)))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns true
            io.mockk.every { credStore.getPassword(any(), any()) } returns Sensitive("secret")

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.hasStoredPassword shouldBe false
            editState.keepsStoredPassword shouldBe false
            io.mockk.verify(exactly = 0) { credStore.getPassword(any(), any()) }

            vm.updateEditState { it.copy(description = "edited") }
            vm.saveEdit()
            advanceUntilIdle()

            saved.captured.profiles.getValue("dev").timestampServer shouldBe tsa.copy(credentialKey = null)
        }
    }

    test("saveEdit stores TSA password in credential store") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val credStore: CredentialStore = mockk(relaxed = true)
            io.mockk.every { credStore.isPersistent } returns true
            io.mockk.every { credStore.getPassword(any(), any()) } returns null
            io.mockk.every { credStore.setPassword(any(), any(), any()) } returns Unit.right()

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            val key = "admin@https://tsa.example.com"
            io.mockk.verify {
                credStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, Sensitive("s3cret"))
            }
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("saveEdit stores no TSA password entered for a timestamp server the save leaves out") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val credStore: CredentialStore = mockk(relaxed = true)
            io.mockk.every { credStore.getPassword(any(), any()) } returns null

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    timestampEnabled = false,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
            saved.captured.profiles["dev"]?.timestampServer.shouldBeNull()
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("saveEdit keeps editing and saves nothing when the credential store does not keep the TSA password") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns true
            io.mockk.every { credStore.getPassword(any(), any()) } returns null
            io.mockk.every { credStore.setPassword(any(), any(), any()) } returns
                ConfigurationError.passwordStoreFailed("The keyring is locked").left()

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")
            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.error shouldBe ProfileError.Domain(
                ConfigurationError.passwordStoreFailed("The keyring is locked").localizableText(),
            )
            editState.saving shouldBe false
        }
    }

    test("saveEdit stores no TSA password for a profile that is refused, and shows why") {
        val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
        val unreadable = ConfigurationError.unreadable("/cfg/config.json")
        val ownHashDisabled = ConfigurationError.profileDisablesOwnHash("dev", HashAlgorithm.SHA256.name)
        for (refusal in listOf(ownHashDisabled, unreadable)) {
            runTest(testDispatcher) {
                clearMocks(configRepository)
                configRepository.changesBySaving()
                var readable = true
                coEvery { configRepository.loadConfig() } answers {
                    if (readable) config.right() else unreadable.left()
                }
                coEvery { configRepository.getCurrentConfig() } returns config
                coEvery { configRepository.saveConfig(any()) } returns Unit.right()
                val credStore: CredentialStore = mockk()
                io.mockk.every { credStore.isPersistent } returns true
                io.mockk.every { credStore.getPassword(any(), any()) } returns null
                io.mockk.every { credStore.setPassword(any(), any(), any()) } returns Unit.right()
                val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
                advanceUntilIdle()
                vm.startEdit("dev")
                advanceUntilIdle()
                readable = refusal != unreadable

                vm.updateEditState {
                    it.copy(
                        hashAlgorithm = HashAlgorithm.SHA256,
                        disabledHashAlgorithms =
                            if (refusal == ownHashDisabled) setOf(HashAlgorithm.SHA256) else emptySet(),
                        timestampEnabled = true,
                        timestampUrl = "https://tsa.example.com",
                        timestampUsername = "admin",
                        timestampPassword = Sensitive("s3cret"),
                    )
                }
                vm.saveEdit()
                advanceUntilIdle()

                io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
                coVerify(exactly = 0) { configRepository.saveConfig(any()) }
                val editState = vm.state.value.editState.shouldNotBeNull()
                editState.error shouldBe ProfileError.Domain(refusal.text)
                editState.saving shouldBe false
                editState.timestampPassword shouldBe Sensitive("s3cret")
            }
        }
    }

    test("saveEdit refuses a TSA password the credential store keeps in memory only, and stores and saves nothing") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns false
            io.mockk.every { credStore.getPassword(any(), any()) } returns null

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")
            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.error shouldBe ProfileError.TsaPasswordNotKept
            editState.saving shouldBe false
            editState.timestampPassword shouldBe Sensitive("s3cret")
        }
    }

    test("saveEdit saves a profile without a new TSA password even when the store keeps passwords in memory only") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns false
            io.mockk.every { credStore.getPassword(any(), any()) } returns null

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    description = "edited",
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
            saved.captured.profiles["dev"]?.description shouldBe "edited"
            saved.captured.profiles["dev"]?.timestampServer?.credentialKey.shouldBeNull()
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("saveEdit saves the rest of the profile once a refused TSA password is cleared, as the refusal advises") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns false
            io.mockk.every { credStore.getPassword(any(), any()) } returns null

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    description = "edited",
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()
            vm.state.value.editState?.error shouldBe ProfileError.TsaPasswordNotKept

            vm.updateEditState { it.copy(timestampPassword = Sensitive("")) }
            vm.saveEdit()
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 1) { configRepository.saveConfig(any()) }
            val stored = saved.captured.profiles.getValue("dev")
            stored.description shouldBe "edited"
            stored.timestampServer?.url shouldBe "https://tsa.example.com"
            stored.timestampServer?.username shouldBe "admin"
            stored.timestampServer?.credentialKey.shouldBeNull()
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("startEdit reads the stored TSA password on the IO dispatcher") {
        runTest(testDispatcher) {
            val tsaProfile = ProfileConfig(
                name = "tsa-profile",
                timestampServer = TimestampServerConfig(
                    url = "https://tsa.example.com",
                    username = "user1",
                    credentialKey = "user1",
                ),
            )
            val config = AppConfig(profiles = mapOf("tsa-profile" to tsaProfile))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.getPassword("omnisign-tsa", "user1") } returns Sensitive("secret")
            val keyringDispatcher = StandardTestDispatcher(TestCoroutineScheduler())

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = keyringDispatcher)
            advanceUntilIdle()

            vm.startEdit("tsa-profile")
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.getPassword(any(), any()) }

            keyringDispatcher.scheduler.advanceUntilIdle()
            advanceUntilIdle()

            io.mockk.verify { credStore.getPassword("omnisign-tsa", "user1") }
            vm.state.value.editState.shouldNotBeNull().hasStoredPassword shouldBe true
        }
    }

    test("saveEdit stores the TSA password on the IO dispatcher, and saves only after it") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns true
            io.mockk.every { credStore.setPassword(any(), any(), any()) } returns Unit.right()
            val keyringDispatcher = StandardTestDispatcher(TestCoroutineScheduler())

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = keyringDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()
            keyringDispatcher.scheduler.advanceUntilIdle()
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            io.mockk.verify(exactly = 0) { credStore.setPassword(any(), any(), any()) }
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }

            keyringDispatcher.scheduler.advanceUntilIdle()
            advanceUntilIdle()

            val key = "admin@https://tsa.example.com"
            io.mockk.verify {
                credStore.setPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key, Sensitive("s3cret"))
            }
            saved.captured.profiles["dev"]?.timestampServer?.credentialKey shouldBe key
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("refresh propagates global disabled algorithms to state") {
        runTest(testDispatcher) {
            val config = AppConfig(
                global = GlobalConfig(
                    disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL),
                    disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
                ),
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            val state = vm.state.value
            state.globalDisabledHashAlgorithms.shouldContainExactlyInAnyOrder(
                HashAlgorithm.RIPEMD160, HashAlgorithm.WHIRLPOOL,
            )
            state.globalDisabledEncryptionAlgorithms.shouldContainExactlyInAnyOrder(
                EncryptionAlgorithm.DSA,
            )
        }
    }

    test("refresh with no disabled algorithms yields empty sets") {
        runTest(testDispatcher) {
            val config = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            val state = vm.state.value
            state.globalDisabledHashAlgorithms.shouldBeEmpty()
            state.globalDisabledEncryptionAlgorithms.shouldBeEmpty()
        }
    }

    test("hasEditChanges is false right after entering edit mode") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.hasEditChanges.value shouldBe false
        }
    }

    test("hasEditChanges becomes true when a field is modified") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "changed") }
            advanceUntilIdle()

            vm.hasEditChanges.value shouldBe true
        }
    }

    test("hasEditChanges reverts to false when field is restored to original value") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "changed") }
            advanceUntilIdle()
            vm.hasEditChanges.value shouldBe true

            vm.updateEditState { it.copy(description = "") }
            advanceUntilIdle()
            vm.hasEditChanges.value shouldBe false
        }
    }

    test("hasEditChanges resets to false after cancelEdit") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "changed") }
            advanceUntilIdle()
            vm.hasEditChanges.value shouldBe true

            vm.cancelEdit()
            advanceUntilIdle()
            vm.hasEditChanges.value shouldBe false
        }
    }

    test("startEdit loads profile-scoped custom trusted lists into editState") {
        runTest(testDispatcher) {
            val tl = CustomTrustedListConfig(
                name = "profile-tl",
                source = "https://example.com/profile-tl.xml",
                signingCertPath = "/path/to/cert.pem",
            )
            val config = AppConfig(
                profiles = mapOf(
                    "dev" to ProfileConfig(
                        name = "dev",
                        validation = ValidationConfig(customTrustedLists = listOf(tl)),
                    ),
                ),
            )
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.customTrustedLists shouldHaveSize 1
            editState.customTrustedLists.first().name shouldBe "profile-tl"
        }
    }

    test("saveEdit persists profile-scoped custom trusted lists") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val tl = CustomTrustedListConfig(
                name = "new-tl",
                source = "https://example.com/new-tl.xml",
            )

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(customTrustedLists = listOf(tl)) }
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Listing
            val savedProfile = saved.captured.profiles["dev"].shouldNotBeNull()
            savedProfile.validation.shouldNotBeNull()
            savedProfile.validation!!.customTrustedLists shouldHaveSize 1
            savedProfile.validation!!.customTrustedLists.first().name shouldBe "new-tl"
        }
    }

    test("saveEdit clears validation when both trusted certificates and trusted lists are removed") {
        runTest(testDispatcher) {
            val tl = CustomTrustedListConfig(
                name = "old-tl",
                source = "https://example.com/old-tl.xml",
            )
            var currentConfig = AppConfig(
                profiles = mapOf(
                    "dev" to ProfileConfig(
                        name = "dev",
                        validation = ValidationConfig(customTrustedLists = listOf(tl)),
                    ),
                ),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(customTrustedLists = emptyList()) }
            vm.saveEdit()
            advanceUntilIdle()

            val savedProfile = saved.captured.profiles["dev"].shouldNotBeNull()
            savedProfile.validation.shouldBeNull()
        }
    }

    test("saveEdit keeps validation when only trusted lists remain") {
        runTest(testDispatcher) {
            val tl = CustomTrustedListConfig(
                name = "keep-tl",
                source = "https://example.com/keep-tl.xml",
            )
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    customTrustedLists = listOf(tl),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            val savedProfile = saved.captured.profiles["dev"].shouldNotBeNull()
            savedProfile.validation.shouldNotBeNull()
            savedProfile.validation!!.customTrustedLists shouldHaveSize 1
            savedProfile.validation!!.trustedCertificates.shouldBeEmpty()
        }
    }

    test("startEdit loads the profile trust scope baseline") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val trustStore: TrustStore = mockk()
            val cert = TrustedCertificate(
                fingerprint = "sha256-dev",
                subjectDN = "CN=dev-ca",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            )
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns listOf(cert).right()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.trustedCertificates shouldHaveSize 1
            editState.trustedCertsAvailable shouldBe true
            vm.hasEditChanges.value shouldBe false
        }
    }

    test("startEdit keeps the store's error when the profile's trusted certificates cannot be read") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val failure = TrustStoreError.operationFailed(details = "disk error")
            val trustStore: TrustStore = mockk()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns failure.left()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.state.value.editState?.trustedCertsReadError shouldBe failure.text
            vm.hasEditChanges.value shouldBe false

            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns emptyList<TrustedCertificate>().right()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.state.value.editState.shouldNotBeNull().trustedCertsReadError.shouldBeNull()
        }
    }

    test("saveEdit applies staged certificate additions and removals to the profile scope") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }
            val trustStore: TrustStore = mockk()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.remove(TrustScope.Profile("dev"), "sha256-old") } returns Unit.right()
            coEvery {
                trustStore.add(TrustScope.Profile("dev"), any(), TrustedCertificateType.CA, "ca.pem")
            } returns TrustedCertificate(
                fingerprint = "sha256-new",
                subjectDN = "CN=new",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            ).right()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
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
            vm.hasEditChanges.value shouldBe true

            vm.saveEdit()
            advanceUntilIdle()

            coVerify { trustStore.remove(TrustScope.Profile("dev"), "sha256-old") }
            coVerify { trustStore.add(TrustScope.Profile("dev"), any(), TrustedCertificateType.CA, "ca.pem") }
            vm.state.value.mode shouldBe ProfilePanelMode.Listing
        }
    }

    test("stageEditedProfileTrustedCert stages a new certificate with parsed metadata") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val trustStore: TrustStore = mockk()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns emptyList<TrustedCertificate>().right()
            coEvery { trustStore.inspect(any()) } returns TrustedCertificate(
                fingerprint = "sha256-new",
                subjectDN = "CN=New CA",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.ANY,
            ).right()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.stageEditedProfileTrustedCert(byteArrayOf(1), TrustedCertificateType.CA, "new.pem")
            advanceUntilIdle()

            val es = vm.state.value.editState.shouldNotBeNull()
            es.pendingTrustedCertAdds shouldHaveSize 1
            es.pendingTrustedCertAdds.first().subjectDN shouldBe "CN=New CA"
            es.pendingTrustedCertAdds.first().type shouldBe TrustedCertificateType.CA
            es.trustedCertAddError.shouldBeNull()
        }
    }

    test("stageEditedProfileTrustedCert reports already-trusted when the fingerprint is in the baseline") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            val trustStore: TrustStore = mockk()
            val existing = TrustedCertificate(
                fingerprint = "sha256-dup",
                subjectDN = "CN=Existing",
                notBefore = Instant.parse("2024-01-01T00:00:00Z"),
                notAfter = Instant.parse("2030-01-01T00:00:00Z"),
                type = TrustedCertificateType.CA,
            )
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns listOf(existing).right()
            coEvery { trustStore.inspect(any()) } returns existing.copy(type = TrustedCertificateType.ANY).right()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.stageEditedProfileTrustedCert(byteArrayOf(9), TrustedCertificateType.CA, "dup.pem")
            advanceUntilIdle()

            val es = vm.state.value.editState.shouldNotBeNull()
            es.pendingTrustedCertAdds.shouldBeEmpty()
            es.trustedCertAddError.shouldNotBeNull()
        }
    }

    test("saveEdit keeps the settings the editor does not show") {
        runTest(testDispatcher) {
            val legacy = ProfileConfig(
                name = "legacy",
                signatureLevel = SignatureLevel.PADES_BASELINE_T,
                ocsp = OcspConfig(timeout = 5000),
                crl = CrlConfig(timeout = 7000),
                validation = ValidationConfig(
                    policyType = ValidationPolicyType.CUSTOM_FILE,
                    customPolicyPath = "policy.xml",
                    algorithmConstraints = AlgorithmConstraintsConfig(
                        expirationLevel = AlgorithmConstraintLevel.WARN,
                        expirationDateOverrides = mapOf("RIPEMD160" to "2030-01-01"),
                    ),
                ),
            )
            var currentConfig = AppConfig(profiles = mapOf("legacy" to legacy))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("legacy")
            advanceUntilIdle()

            vm.updateEditState { it.copy(description = "Qualified") }
            vm.saveEdit()
            advanceUntilIdle()

            saved.captured.profiles["legacy"] shouldBe legacy.copy(description = "Qualified")
        }
    }

    test("the panel gets the global trusted lists") {
        runTest(testDispatcher) {
            val lists = listOf(CustomTrustedListConfig("national", "https://tl.omnisign.test/tl.xml"))
            val config = AppConfig(global = GlobalConfig(validation = ValidationConfig(customTrustedLists = lists)))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.state.value.globalTrustedLists shouldBe lists
        }
    }

    test("the panel gets the global level, and saveEdit resolves a timestamp toggle left on Inherit against it") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                global = GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
                profiles = mapOf("dev" to profile("dev")),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.state.value.globalSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState { it.copy(signatureTimestampOverride = TriToggleState.ENABLED) }
            vm.saveEdit()
            advanceUntilIdle()

            saved.captured.profiles["dev"].shouldNotBeNull().signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
        }
    }

    test("no profile is created while the configuration's folder is away, and once it is back none is lost") {
        runTest(testDispatcher) {
            val folder = configDir.toPath().resolve("folder-away")
            folder.writeText("a file where the folder of the configuration should be")
            val configFile = folder.resolve("config.json")
            val repository = FileConfigRepository(configFile, testDispatcher)
            val vm = ProfileViewModel(
                ManageProfileUseCase(repository, profileScopes),
                GetConfigUseCase(repository),
                ioDispatcher = testDispatcher,
            )
            advanceUntilIdle()
            val notCreated = ProfileError.Domain(
                LocalizableText.of(MessageKey.CONFIG_NOT_CREATED, configFile.toAbsolutePath().toString()),
            )
            vm.state.value.error shouldBe notCreated
            vm.state.value.configUnreadable shouldBe true

            vm.confirmCreate("new")
            advanceUntilIdle()
            vm.state.value.error shouldBe notCreated

            folder.deleteExisting()
            val stored = AppConfig(GlobalConfig(pkcs11ProbeTimeoutSeconds = 77), mapOf("work" to profile("work")))
            FileConfigRepository(configFile, testDispatcher).store(stored).shouldBeRight()
            vm.confirmCreate("new")
            advanceUntilIdle()

            vm.state.value.error.shouldBeNull()
            vm.state.value.configUnreadable shouldBe false
            FileConfigRepository(configFile, testDispatcher).loadConfig().shouldBeRight() shouldBe
                    stored.copy(profiles = stored.profiles + ("new" to profile("new")))
        }
    }

    test("saveEdit keeps what the CLI saved to the configuration file while the form was open") {
        runTest(testDispatcher) {
            val configFile = configDir.toPath().resolve("config.json")
            val desktopRepository = FileConfigRepository(configFile, testDispatcher)
            desktopRepository.store(
                AppConfig(profiles = mapOf("dev" to ProfileConfig(name = "dev", ocsp = OcspConfig(timeout = 5000)))),
            ).shouldBeRight()
            val vm = ProfileViewModel(
                ManageProfileUseCase(desktopRepository, profileScopes),
                GetConfigUseCase(desktopRepository),
                ioDispatcher = testDispatcher,
            )
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            val cliRepository = FileConfigRepository(configFile, testDispatcher)
            val cliConfig = cliRepository.loadConfig().shouldBeRight()
            cliRepository.store(
                cliConfig.copy(
                    global = cliConfig.global.copy(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
                    profiles = mapOf("dev" to ProfileConfig(name = "dev"), "work" to ProfileConfig(name = "work")),
                ),
            ).shouldBeRight()

            vm.updateEditState { it.copy(description = "Edited", signatureTimestampOverride = TriToggleState.ENABLED) }
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Listing
            val onDisk = FileConfigRepository(configFile, testDispatcher).loadConfig().shouldBeRight()
            onDisk.global.defaultSignatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
            onDisk.profiles.keys shouldBe setOf("dev", "work")
            onDisk.profiles["dev"] shouldBe ProfileConfig(
                name = "dev",
                description = "Edited",
                signatureLevel = SignatureLevel.PADES_BASELINE_LTA,
            )
        }
    }

    test("saveEdit saves nothing and keeps the form open with the error when the configuration cannot be read again") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            val failure = ConfigurationError.LoadFailed(LocalizableText.Literal("disk error"))
            var readFails = false
            coEvery { configRepository.loadConfig() } answers { if (readFails) failure.left() else config.right() }
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            readFails = true
            vm.updateEditState { it.copy(description = "Edited") }
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")
            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.error shouldBe ProfileError.Domain(failure.localizableText())
            editState.saving shouldBe false
            coVerify(exactly = 0) { configRepository.saveConfig(any()) }
        }
    }

    test("saveEdit reads the configuration after the TSA password is stored, so what was saved meanwhile is kept") {
        runTest(testDispatcher) {
            var currentConfig = AppConfig(
                profiles = mapOf("dev" to ProfileConfig(name = "dev", ocsp = OcspConfig(timeout = 5000))),
            )
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }
            val credStore: CredentialStore = mockk()
            io.mockk.every { credStore.isPersistent } returns true
            io.mockk.every { credStore.setPassword(any(), any(), any()) } answers {
                currentConfig = currentConfig.copy(
                    global = currentConfig.global.copy(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_LTA),
                    profiles = mapOf("dev" to ProfileConfig(name = "dev")),
                )
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, credStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
                it.copy(
                    signatureTimestampOverride = TriToggleState.ENABLED,
                    timestampEnabled = true,
                    timestampUrl = "https://tsa.example.com",
                    timestampUsername = "admin",
                    timestampPassword = Sensitive("s3cret"),
                )
            }
            vm.saveEdit()
            advanceUntilIdle()

            val dev = saved.captured.profiles["dev"].shouldNotBeNull()
            dev.ocsp.shouldBeNull()
            dev.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
        }
    }

    test("saveEdit saves a profile removed while the form was open again, with the settings it was loaded with") {
        runTest(testDispatcher) {
            val dev = ProfileConfig(name = "dev", ocsp = OcspConfig(timeout = 5000))
            var currentConfig = AppConfig(profiles = mapOf("dev" to dev, "other" to profile("other")))
            coEvery { configRepository.loadConfig() } answers { currentConfig.right() }
            coEvery { configRepository.getCurrentConfig() } answers { currentConfig }
            val saved = slot<AppConfig>()
            coEvery { configRepository.saveConfig(capture(saved)) } answers {
                currentConfig = saved.captured
                Unit.right()
            }

            val vm = ProfileViewModel(manageProfile, getConfig, ioDispatcher = testDispatcher)
            advanceUntilIdle()
            vm.startEdit("dev")
            advanceUntilIdle()

            currentConfig = currentConfig.copy(profiles = mapOf("other" to profile("other")))
            vm.updateEditState { it.copy(description = "Edited") }
            vm.saveEdit()
            advanceUntilIdle()

            saved.captured.profiles.keys shouldBe setOf("other", "dev")
            saved.captured.profiles["dev"] shouldBe dev.copy(description = "Edited")
        }
    }

    test("a staged certificate the trust store refuses shows the store's error as keyed text, to render in the UI's language") {
        runTest(testDispatcher) {
            val config = AppConfig(profiles = mapOf("dev" to profile("dev")))
            coEvery { configRepository.loadConfig() } returns config.right()
            coEvery { configRepository.getCurrentConfig() } returns config
            coEvery { configRepository.saveConfig(any()) } returns Unit.right()
            val trustStore: TrustStore = mockk()
            coEvery { trustStore.list(TrustScope.Profile("dev")) } returns emptyList<TrustedCertificate>().right()
            val failure = TrustStoreError.storageFailed("Access is denied")
            coEvery { trustStore.add(TrustScope.Profile("dev"), any(), any(), any()) } returns failure.left()

            val vm = ProfileViewModel(manageProfile, getConfig, null, trustStore, ioDispatcher = testDispatcher)
            advanceUntilIdle()

            vm.startEdit("dev")
            advanceUntilIdle()

            vm.updateEditState {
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
            vm.saveEdit()
            advanceUntilIdle()

            vm.state.value.mode shouldBe ProfilePanelMode.Editing("dev")
            val editState = vm.state.value.editState.shouldNotBeNull()
            editState.error shouldBe ProfileError.Domain(failure.text)
            (failure.text is LocalizableText.Keyed) shouldBe true
            editState.saving shouldBe false
        }
    }
})
