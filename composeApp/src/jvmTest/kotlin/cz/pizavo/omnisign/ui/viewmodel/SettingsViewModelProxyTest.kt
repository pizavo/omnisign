package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.changesBySaving
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.savingConfigRepository
import cz.pizavo.omnisign.ui.model.ProxyEditState
import cz.pizavo.omnisign.ui.model.SettingsError
import io.kotest.assertions.withClue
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
 * store cannot keep it. A timestamp server password entered with it is stored only with it, and neither
 * is while the settings cannot be saved. The UI preferences are faked, so that no save reaches the real
 * ones.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelProxyTest : FunSpec({

	val configRepository = savingConfigRepository()
	val credentialStore: CredentialStore = mockk(relaxed = true)
	val testDispatcher = StandardTestDispatcher()
	val storedKey = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice")
	val configured = HttpProxyConfig(host = "proxy.example", port = 3128, username = "alice", credentialKey = storedKey)
	val saved = mutableListOf<AppConfig>()

	beforeTest {
		clearMocks(configRepository, credentialStore)
		configRepository.changesBySaving()
		saved.clear()
		every { credentialStore.isPersistent } returns true
		every { credentialStore.getPassword(any(), any()) } returns null
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		coEvery { configRepository.saveConfig(capture(saved)) } returns Unit.right()
		mockkStatic(::loadUseNativeTitleBar, ::saveUseNativeTitleBar)
		every { loadUseNativeTitleBar() } returns null
		every { saveUseNativeTitleBar(any()) } returns true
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

	/**
	 * Keep the passwords [credentialStore] is given in [passwords], by service and account. The store refuses
	 * every proxy password with [refusal], unless that is `null`.
	 */
	fun keepPasswords(
		passwords: MutableMap<Pair<String, String>, Sensitive<String>>,
		refusal: ConfigurationError?,
	) {
		every { credentialStore.getPassword(any(), any()) } answers { passwords[firstArg<String>() to secondArg()] }
		every { credentialStore.deletePassword(any(), any()) } answers {
			passwords.remove(firstArg<String>() to secondArg<String>())
		}
		every { credentialStore.setPassword(any(), any(), any()) } answers {
			if (refusal != null && firstArg<String>() == HttpProxyConfig.CREDENTIAL_SERVICE) {
				refusal.left()
			} else {
				passwords[firstArg<String>() to secondArg()] = thirdArg()
				Unit.right()
			}
		}
	}

	/** Enter a new timestamp server password and a new proxy password in the form of [vm], which has both servers. */
	fun enterBothPasswords(vm: SettingsViewModel) = vm.updateState {
		it.copy(
			timestampPassword = Sensitive("new tsa"),
			proxy = it.proxy.copy(password = Sensitive("new proxy")),
		)
	}

	val timestampServer = TimestampServerConfig(url = "https://tsa.example.com", username = "user1")
	val timestampEntry = TimestampServerConfig.CREDENTIAL_SERVICE to
		TimestampServerConfig.credentialKeyFor("https://tsa.example.com", "user1")
	val bothServers = GlobalConfig(timestampServer = timestampServer, proxy = configured)

	test("a save stores the timestamp server's password and the proxy's when both are entered") {
		runTest(testDispatcher) {
			configure(bothServers)
			val passwords = mutableMapOf<Pair<String, String>, Sensitive<String>>()
			keepPasswords(passwords, refusal = null)
			val vm = newViewModel()
			vm.load()
			advanceUntilIdle()
			enterBothPasswords(vm)

			vm.save()
			advanceUntilIdle()

			vm.state.value.error.shouldBeNull()
			passwords shouldBe mapOf(
				timestampEntry to Sensitive("new tsa"),
				(HttpProxyConfig.CREDENTIAL_SERVICE to storedKey) to Sensitive("new proxy"),
			)
			saved.single().global.timestampServer?.credentialKey shouldBe timestampEntry.second
		}
	}

	test("a save stores no password while the settings are refused or the configuration cannot be read") {
		val unreadable = ConfigurationError.unreadable("/cfg/config.json")
		val hashDisabled = ConfigurationError.cannotDisableDefaultHash(HashAlgorithm.SHA256.name)
		for (refusal in listOf(hashDisabled, unreadable)) {
			withClue(refusal.message) {
				runTest(testDispatcher) {
					configure(bothServers)
					val vm = newViewModel()
					vm.load()
					advanceUntilIdle()
					enterBothPasswords(vm)
					if (refusal == unreadable) {
						coEvery { configRepository.loadConfig() } returns unreadable.left()
					} else {
						vm.updateState { it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA256)) }
					}

					var closed = false
					vm.save(onSuccess = { closed = true })
					advanceUntilIdle()

					vm.state.value.error shouldBe SettingsError.Domain(refusal.text)
					vm.state.value.saving shouldBe false
					vm.state.value.timestampPassword shouldBe Sensitive("new tsa")
					vm.state.value.proxy.password shouldBe Sensitive("new proxy")
					verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
					saved.shouldBeEmpty()
					closed shouldBe false
				}
			}
		}
	}

	test("a proxy password the store does not keep leaves the timestamp server's password as it was") {
		val failure = ConfigurationError.passwordStoreFailed("The password is too long")
		val (service, key) = timestampEntry
		for (before in listOf(emptyMap(), mapOf(timestampEntry to Sensitive("old tsa")))) {
			withClue(before) {
				runTest(testDispatcher) {
					clearMocks(credentialStore, answers = false)
					configure(bothServers)
					val passwords = before.toMutableMap()
					keepPasswords(passwords, refusal = failure)
					val vm = newViewModel()
					vm.load()
					advanceUntilIdle()
					enterBothPasswords(vm)

					vm.save()
					advanceUntilIdle()

					verify { credentialStore.setPassword(service, key, Sensitive("new tsa")) }
					passwords shouldBe before
					vm.state.value.error shouldBe
						SettingsError.ProxyPasswordNotStored(failure.text, tsaPasswordStored = false)
					vm.state.value.timestampPassword shouldBe Sensitive("new tsa")
					saved.shouldBeEmpty()
				}
			}
		}
	}

	test("a timestamp server password that cannot be taken back is said to be stored") {
		val failure = ConfigurationError.passwordStoreFailed("The keyring is locked")
		val old = mapOf(timestampEntry to Sensitive("old tsa"))
		val none = emptyMap<Pair<String, String>, Sensitive<String>>()
		val (service, key) = timestampEntry

		/** Refuse to store the old password again. */
		fun refuseOldPassword() {
			every { credentialStore.setPassword(service, key, Sensitive("old tsa")) } returns failure.left()
		}

		/** Leave a password in the store when it is to be deleted. */
		fun ignoreDeletion() {
			every { credentialStore.deletePassword(service, key) } just Runs
		}

		/** Find no password, as while the keyring is locked. */
		fun findNothing() {
			every { credentialStore.getPassword(service, key) } returns null
		}

		val cases = listOf(old to ::refuseOldPassword, none to ::ignoreDeletion, none to ::findNothing)
		for ((before, breakStore) in cases) {
			withClue(breakStore.name) {
				runTest(testDispatcher) {
					clearMocks(credentialStore, answers = false)
					configure(bothServers)
					val passwords = before.toMutableMap()
					keepPasswords(passwords, refusal = failure)
					breakStore()
					val vm = newViewModel()
					vm.load()
					advanceUntilIdle()
					enterBothPasswords(vm)

					vm.save()
					advanceUntilIdle()

					passwords shouldBe mapOf(timestampEntry to Sensitive("new tsa"))
					vm.state.value.error shouldBe
						SettingsError.ProxyPasswordNotStored(failure.text, tsaPasswordStored = true)
					saved.shouldBeEmpty()
				}
			}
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
