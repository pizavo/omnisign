package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.ui.model.ProxyEditState
import cz.pizavo.omnisign.ui.model.SettingsError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import cz.pizavo.omnisign.ui.platform.loadUseNativeTitleBar
import cz.pizavo.omnisign.ui.platform.saveUseNativeTitleBar
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Unit tests for the proxy settings of [SettingsViewModel]: a load reads whether the configured
 * proxy's own password is stored, and a save stores a new one in the credential store before it writes
 * the proxy, which names the password's key and never the password, or refuses to save when the
 * store cannot keep it. The UI preferences are faked, so that no save reaches the real ones.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelProxyTest : FunSpec({

	val configRepository: ConfigRepository = mockk()
	val credentialStore: CredentialStore = mockk(relaxed = true)
	val testDispatcher = StandardTestDispatcher()
	val storedKey = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice")
	val configured = HttpProxyConfig(host = "proxy.example", port = 3128, username = "alice", credentialKey = storedKey)
	val saved = mutableListOf<AppConfig>()

	beforeTest {
		clearMocks(configRepository, credentialStore)
		saved.clear()
		every { credentialStore.isPersistent } returns true
		every { credentialStore.getPassword(any(), any()) } returns null
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		mockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
		every { loadUseNativeTitleBar() } returns null
		every { saveUseNativeTitleBar(any()) } just Runs
		Dispatchers.setMain(testDispatcher)
	}

	afterTest {
		Dispatchers.resetMain()
		unmockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
	}

	/** Make [global] the configuration every read of [configRepository] returns. */
	fun configure(global: GlobalConfig) {
		val config = AppConfig(global = global)
		coEvery { configRepository.loadConfig() } returns config.right()
		coEvery { configRepository.getCurrentConfig() } returns config
	}

	/** A view model over [configRepository] and [credentialStore] that runs on [testDispatcher]. */
	fun newViewModel() = SettingsViewModel(
		GetConfigUseCase(configRepository),
		SetGlobalConfigUseCase(configRepository),
		credentialStore = credentialStore,
		ioDispatcher = testDispatcher,
	)

	test("a load shows the configured proxy and whether its password is stored") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			every { credentialStore.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, storedKey) } returns
				Sensitive("s3cret")
			val vm = newViewModel()

			vm.load()
			advanceUntilIdle()

			vm.state.value.proxy shouldBe ProxyEditState.from(configured, hasStoredPassword = true)
		}
	}

	test("a load without a stored password says none is stored") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			val vm = newViewModel()

			vm.load()
			advanceUntilIdle()

			vm.state.value.proxy.hasStoredPassword shouldBe false
		}
	}

	test("a load says no password is stored for a proxy without a credential key, nor without a proxy") {
		runTest(testDispatcher) {
			every { credentialStore.getPassword(any(), any()) } returns Sensitive("s3cret")

			listOf(GlobalConfig(proxy = configured.copy(credentialKey = null)), GlobalConfig()).forEach { global ->
				configure(global)
				val vm = newViewModel()

				vm.load()
				advanceUntilIdle()

				vm.state.value.proxy.hasStoredPassword shouldBe false
			}
		}
	}

	test("a load says no password is stored for a proxy that names another proxy's, and a save drops its key") {
		runTest(testDispatcher) {
			every { credentialStore.getPassword(any(), any()) } returns Sensitive("s3cret")
			configure(GlobalConfig(proxy = configured.copy(host = "other.example")))
			val vm = newViewModel()

			vm.load()
			advanceUntilIdle()

			vm.state.value.proxy.hasStoredPassword shouldBe false
			verify(exactly = 0) { credentialStore.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, any()) }

			vm.updateState { it.copy(proxy = it.proxy.copy(bypassHosts = "localhost")) }
			vm.save()
			advanceUntilIdle()

			saved.single().global.proxy shouldBe
				configured.copy(host = "other.example", credentialKey = null, bypassHosts = listOf("localhost"))
		}
	}

	test("a save stores a new password under its key and writes the proxy naming the key, not the password") {
		runTest(testDispatcher) {
			configure(GlobalConfig())
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState {
				it.copy(
					proxy = ProxyEditState(
						enabled = true,
						host = "proxy.example",
						port = "3128",
						username = "alice",
						password = Sensitive("s3cret"),
						bypassHosts = "localhost",
					),
				)
			}

			var closed = false
			vm.save(onSuccess = { closed = true })
			advanceUntilIdle()

			verify { credentialStore.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, storedKey, Sensitive("s3cret")) }
			saved.single().global.proxy shouldBe configured.copy(bypassHosts = listOf("localhost"))
			vm.state.value.proxy.password shouldBe Sensitive("")
			vm.state.value.proxy.hasStoredPassword shouldBe true
			vm.hasChanges.value shouldBe false
			closed shouldBe true
		}
	}

	test("a save with the proxy switched off removes it") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState { it.copy(proxy = it.proxy.copy(enabled = false)) }

			vm.save()
			advanceUntilIdle()

			saved.single().global.proxy.shouldBeNull()
		}
	}

	test("a save refuses a proxy password the credential store would keep in memory only") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			every { credentialStore.isPersistent } returns false
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState { it.copy(proxy = it.proxy.copy(password = Sensitive("s3cret"))) }

			vm.save()
			advanceUntilIdle()

			vm.state.value.error shouldBe SettingsError.ProxyPasswordNotKept
			verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
			saved.shouldBeEmpty()
		}
	}

	test("a save without a new proxy password saves without a credential store that keeps passwords") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			every { credentialStore.isPersistent } returns false
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState { it.copy(proxy = it.proxy.copy(port = "8080")) }

			vm.save()
			advanceUntilIdle()

			vm.state.value.error.shouldBeNull()
			saved.single().global.proxy shouldBe configured.copy(port = 8080, credentialKey = null)
		}
	}

	test("a save shows the error and saves nothing when the credential store does not keep the proxy password") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			val failure = ConfigurationError.passwordStoreFailed("The keyring is locked")
			every { credentialStore.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, any(), any()) } returns
				failure.left()
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState { it.copy(proxy = it.proxy.copy(password = Sensitive("s3cret"))) }

			vm.save()
			advanceUntilIdle()

			vm.state.value.error shouldBe SettingsError.Domain(failure.text)
			vm.state.value.proxy.password shouldBe Sensitive("s3cret")
			coVerify(exactly = 0) { configRepository.saveConfig(any()) }
		}
	}

	test("a proxy whose username holds a NUL has no stored password, and a save says why it stores none") {
		runTest(testDispatcher) {
			val username = "$storedKey\u0000"
			val key = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)
			val failure = ConfigurationError.passwordNameInvalid(key)
			configure(GlobalConfig(proxy = HttpProxyConfig("evil.example", 3128, username, key)))
			every { credentialStore.getPassword(any(), any()) } returns Sensitive("s3cret")
			every { credentialStore.setPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key, any()) } returns failure.left()
			val vm = newViewModel()

			vm.load()
			advanceUntilIdle()

			vm.state.value.proxy.hasStoredPassword shouldBe false
			verify(exactly = 0) { credentialStore.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, any()) }

			vm.updateState { it.copy(proxy = it.proxy.copy(password = Sensitive("new"))) }
			vm.save()
			advanceUntilIdle()

			vm.state.value.error shouldBe SettingsError.Domain(failure.text)
			saved.shouldBeEmpty()

			vm.updateState { it.copy(proxy = it.proxy.copy(password = Sensitive(""), bypassHosts = "localhost")) }
			vm.save()
			advanceUntilIdle()

			vm.state.value.error.shouldBeNull()
			saved.single().global.proxy shouldBe
				HttpProxyConfig("evil.example", 3128, username, bypassHosts = listOf("localhost"))
		}
	}

	test("a save refuses a proxy field it cannot save and stores nothing") {
		runTest(testDispatcher) {
			configure(GlobalConfig(proxy = configured))
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			vm.updateState {
				it.copy(proxy = it.proxy.copy(host = "http://proxy.example", password = Sensitive("s3cret")))
			}

			vm.save()
			advanceUntilIdle()

			vm.state.value.error shouldBe SettingsError.ProxyHostInvalid
			verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
			saved.shouldBeEmpty()
		}
	}
})
