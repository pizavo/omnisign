package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.InMemoryConfigRepository
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomPkcs11Library
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.SchedulerConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.disabledDefaultError
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.port.SchedulerPort
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.SetGlobalConfigUseCase
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.SettingsError
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.File

/**
 * Verifies that a save of [SettingsViewModel] writes only what the user changed when the CLI changes the
 * configuration while the settings dialog is open: everything else is saved as the CLI left it, the dialog shows it,
 * and the OS scheduler follows it. The configuration is saved once, whole.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSaveBesideOtherProgramsTest : FunSpec({

	/**
	 * What the CLI and the user change at the same time.
	 *
	 * @property name What they change, for the message of a failure.
	 * @property cli The change the CLI makes to the stored configuration while the dialog is open.
	 * @property user The change the user makes in the dialog.
	 * @property saved What the save then makes of the configuration the CLI left.
	 */
	class Case(
		val name: String,
		val cli: (AppConfig) -> AppConfig,
		val user: (GlobalConfigEditState) -> GlobalConfigEditState,
		val saved: (AppConfig) -> AppConfig,
	)

	/** This configuration with its global settings changed by [change]. */
	fun AppConfig.global(change: GlobalConfig.() -> GlobalConfig) = copy(global = global.change())

	/** This configuration with its global validation settings changed by [change]. */
	fun AppConfig.validation(change: ValidationConfig.() -> ValidationConfig) =
		global { copy(validation = validation.change()) }

	/** A renewal job of one file, whose buffer is there to be changed. */
	fun job(name: String, days: Int = 90) =
		RenewalJob(name = name, globs = listOf("/docs/$name.pdf"), renewalBufferDays = days)

	/** A trusted list whose host is there to be changed. */
	fun list(name: String, host: String = "example.com") = CustomTrustedListConfig(name, "https://$host/$name.xml")

	val tsa = TimestampServerConfig(
		url = "https://tsa.example.com",
		username = "alice",
		credentialKey = TimestampServerConfig.credentialKeyFor("https://tsa.example.com", "alice"),
	)
	val otherTsa = TimestampServerConfig(
		url = "https://tsa.example.org",
		username = "bob",
		credentialKey = TimestampServerConfig.credentialKeyFor("https://tsa.example.org", "bob"),
		timeout = 7_000,
		hashAlgorithm = HashAlgorithm.SHA384,
	)
	val userProxy = HttpProxyConfig(
		host = "proxy.example",
		port = 3128,
		username = "alice",
		credentialKey = HttpProxyConfig.credentialKeyFor("proxy.example", 3128, "alice"),
	)
	val otherProxy = HttpProxyConfig(
		host = "other.example",
		port = 8080,
		username = "bob",
		credentialKey = HttpProxyConfig.credentialKeyFor("other.example", 8080, "bob"),
		bypassHosts = listOf("localhost"),
	)
	val library = CustomPkcs11Library("token", "/opt/token.so")
	val program = "/opt/omnisign/bin/OmniSign"
	val logFile = File("renewal.log").absolutePath

	val config = AppConfig(
		global = GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL, HashAlgorithm.RIPEMD160),
			timestampServer = tsa,
			proxy = userProxy,
			validation = ValidationConfig(
				policyType = ValidationPolicyType.DEFAULT_ETSI,
				checkRevocation = true,
				allowExpiredCertificate = false,
				useEuLotl = true,
				alertIfNotEuLotl = false,
				customTrustedLists = listOf(list("a"), list("b")),
			),
			customPkcs11Libraries = listOf(library),
		),
		renewalJobs = mapOf("a" to job("a"), "b" to job("b")),
		schedulerConfig = SchedulerConfig(cliExecutablePath = program),
	)

	/** A change of the user that touches none of the settings the CLI changes. */
	val somethingElse: (GlobalConfigEditState) -> GlobalConfigEditState = { it.copy(crlTimeout = "1234") }

	/** What [somethingElse] makes of a stored configuration. */
	fun AppConfig.withSomethingElse() = global { copy(crl = CrlConfig(timeout = 1_234)) }

	/** What the CLI changes while the user changes [somethingElse], which then stays as the CLI left it. */
	fun kept(name: String, cli: (AppConfig) -> AppConfig) = Case(name, cli, somethingElse, AppConfig::withSomethingElse)

	val cases = listOf(
		kept("a single value") {
			it.global { copy(defaultHashAlgorithm = HashAlgorithm.SHA512, ocsp = OcspConfig(timeout = 99)) }
				.validation { copy(checkRevocation = false, useEuLotl = false) }
		},
		kept("the disabled algorithms") {
			it.global {
				copy(
					disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL, HashAlgorithm.SHA3_256),
					disabledEncryptionAlgorithms = setOf(EncryptionAlgorithm.DSA),
				)
			}
		},
		kept("the named things") {
			it.validation { copy(customTrustedLists = listOf(list("b", "example.net"), list("c"))) }
				.global { copy(customPkcs11Libraries = emptyList()) }
				.copy(renewalJobs = mapOf("b" to job("b", 10), "c" to job("c")))
		},
		kept("the timestamp server") { it.global { copy(timestampServer = otherTsa) } },
		kept("the timestamp server, which is gone") { it.global { copy(timestampServer = null) } },
		kept("the proxy") { it.global { copy(proxy = otherProxy) } },
		kept("the proxy, which is gone") { it.global { copy(proxy = null) } },
		kept("the signature level") { it.global { copy(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T) } },
		kept("the dates of expired algorithms") {
			it.validation {
				copy(
					algorithmConstraints =
						AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("MD5" to "2030-01-01")),
				)
			}
		},
		kept("the daily run") {
			it.copy(
				schedulerConfig = it.schedulerConfig.copy(runAtHour = 5, runAtMinute = 55, logFilePath = logFile),
			)
		},
		kept("profiles, which the dialog does not show") {
			it.copy(profiles = mapOf("work" to ProfileConfig(name = "work")), activeProfile = "work")
		},
		Case(
			"the disabled algorithms, both of them",
			cli = { it.global { copy(disabledHashAlgorithms = disabledHashAlgorithms + HashAlgorithm.SHA3_256) } },
			user = {
				it.copy(
					disabledHashAlgorithms =
						it.disabledHashAlgorithms - HashAlgorithm.WHIRLPOOL + HashAlgorithm.SHA3_384,
				)
			},
			saved = {
				it.global {
					copy(
						disabledHashAlgorithms =
							setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256, HashAlgorithm.SHA3_384),
					)
				}
			},
		),
		Case(
			"the trusted lists and the renewal jobs, both of them",
			cli = {
				it.validation { copy(customTrustedLists = listOf(list("b"), list("a"), list("cli"))) }
					.copy(renewalJobs = mapOf("a" to job("a", 10), "b" to job("b"), "cli" to job("cli")))
			},
			user = {
				it.copy(
					customTrustedLists = listOf(list("b", "user.example"), list("user")),
					renewalJobs = listOf(job("a"), job("user")),
				)
			},
			saved = {
				it.validation {
					copy(customTrustedLists = listOf(list("b", "user.example"), list("cli"), list("user")))
				}.copy(renewalJobs = mapOf("a" to job("a", 10), "cli" to job("cli"), "user" to job("user")))
			},
		),
		Case(
			"the timeout of a server the CLI replaced",
			cli = { it.global { copy(timestampServer = otherTsa) } },
			user = { it.copy(timestampTimeout = "9000") },
			saved = { it.global { copy(timestampServer = otherTsa.copy(timeout = 9_000)) } },
		),
		Case(
			"the username of a server the CLI replaced",
			cli = { it.global { copy(timestampServer = otherTsa) } },
			user = { it.copy(timestampUsername = "carol") },
			saved = { it.global { copy(timestampServer = tsa.copy(username = "carol")) } },
		),
		Case(
			"the hosts reached without a proxy the CLI replaced",
			cli = { it.global { copy(proxy = otherProxy) } },
			user = { it.copy(proxy = it.proxy.copy(bypassHosts = "intranet")) },
			saved = { it.global { copy(proxy = otherProxy.copy(bypassHosts = listOf("intranet"))) } },
		),
		Case(
			"the port of a proxy the CLI replaced",
			cli = { it.global { copy(proxy = otherProxy) } },
			user = { it.copy(proxy = it.proxy.copy(port = "3129")) },
			saved = {
				it.global {
					copy(
						proxy = userProxy.copy(port = 3129, credentialKey = null, bypassHosts = listOf("localhost")),
					)
				}
			},
		),
		Case(
			"the minute of the daily run",
			cli = { it.copy(schedulerConfig = it.schedulerConfig.copy(runAtHour = 5, runAtMinute = 55)) },
			user = { it.copy(schedulerMinute = "15") },
			saved = { it.copy(schedulerConfig = it.schedulerConfig.copy(runAtHour = 2, runAtMinute = 15)) },
		),
	)

	val credentialStore: CredentialStore = mockk(relaxed = true)
	val schedulerPort: SchedulerPort = mockk(relaxed = true)
	val testDispatcher = StandardTestDispatcher()

	/** The dialog's view model over [repository], as the desktop app builds it. */
	fun viewModel(repository: InMemoryConfigRepository, trustStore: TrustStore? = null) = SettingsViewModel(
		GetConfigUseCase(repository),
		SetGlobalConfigUseCase(repository),
		credentialStore = credentialStore,
		schedulerPort = schedulerPort,
		autoDetectedExecutablePath = program,
		ioDispatcher = testDispatcher,
		trustStore = trustStore,
	)

	beforeTest {
		clearMocks(credentialStore, schedulerPort)
		every { credentialStore.isPersistent } returns true
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		every { credentialStore.getPassword(any(), any()) } returns null
		every { schedulerPort.isAvailable() } returns true
		every { schedulerPort.status() } returns SchedulerStatus.INSTALLED
		Dispatchers.setMain(testDispatcher)
	}

	afterTest {
		Dispatchers.resetMain()
	}

	test("a save puts only what the user changed onto what the CLI changed meanwhile, and the dialog then shows both") {
		for (case in cases) {
			withClue(case.name) {
				runTest(testDispatcher) {
					val repository = InMemoryConfigRepository(config)
					val vm = viewModel(repository)
					vm.load()
					advanceUntilIdle()
					val changedByCli = case.cli(config)
					repository.stored = changedByCli
					vm.updateState(case.user)

					var closed = false
					vm.save(onSuccess = { closed = true })
					advanceUntilIdle()

					repository.stored shouldBe case.saved(changedByCli)
					repository.saves shouldBe 1
					closed shouldBe true
					vm.hasChanges.value shouldBe false
					val shown = vm.state.value
					vm.load()
					advanceUntilIdle()
					shown.contentEquals(vm.state.value) shouldBe true
					shown.availableProfiles shouldBe vm.state.value.availableProfiles
				}
			}
		}
	}

	test("the daily job follows what is stored after a save, also where the CLI changed it") {
		/** What the scheduler is told for a save of [user] while the CLI makes [cli]. */
		fun TestScope.save(
			cli: (AppConfig) -> AppConfig,
			user: (GlobalConfigEditState) -> GlobalConfigEditState,
		) {
			clearMocks(schedulerPort, answers = false)
			val repository = InMemoryConfigRepository(config)
			val vm = viewModel(repository)
			vm.load()
			advanceUntilIdle()
			repository.stored = cli(config)
			vm.updateState(user)
			vm.save()
			advanceUntilIdle()
		}
		runTest(testDispatcher) {
			save(
				cli = {
					it.copy(
						schedulerConfig =
							SchedulerConfig(program, runAtHour = 5, runAtMinute = 55, logFilePath = logFile),
					)
				},
				user = somethingElse,
			)
			verify(exactly = 1) { schedulerPort.install(program, 5, 55, logFile, false) }

			save(cli = { it.copy(renewalJobs = it.renewalJobs + ("cli" to job("cli"))) }, user = {
				it.copy(renewalJobs = emptyList())
			})
			verify(exactly = 1) { schedulerPort.install(program, 2, 0, null, false) }
			verify(exactly = 0) { schedulerPort.uninstall() }

			save(cli = { it.copy(renewalJobs = emptyMap()) }, user = somethingElse)
			verify(exactly = 0) { schedulerPort.install(any(), any(), any(), any(), any()) }
			verify(exactly = 1) { schedulerPort.uninstall() }
		}
	}

	test("a save that disables the algorithm the CLI has made the default is refused, and stores no password") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = viewModel(repository)
			vm.load()
			advanceUntilIdle()
			val changedByCli = config.global { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
			repository.stored = changedByCli
			vm.updateState {
				it.copy(
					disabledHashAlgorithms = it.disabledHashAlgorithms + HashAlgorithm.SHA512,
					timestampPassword = Sensitive("secret"),
				)
			}

			vm.save()
			advanceUntilIdle()

			val refusal = changedByCli.global { copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA512)) }
				.global.disabledDefaultError().shouldNotBeNull()
			vm.state.value.error shouldBe SettingsError.Domain(refusal.text)
			repository.stored shouldBe changedByCli
			verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		}
	}

	test("the dialog asks the credential store about a timestamp server and a proxy the CLI has put in since") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = viewModel(repository)
			vm.load()
			advanceUntilIdle()
			repository.stored = config.global { copy(timestampServer = otherTsa, proxy = otherProxy) }
			every {
				credentialStore.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, otherTsa.credentialKey!!)
			} returns Sensitive("secret")
			every {
				credentialStore.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, otherProxy.credentialKey!!)
			} returns Sensitive("secret")
			vm.updateState(somethingElse)
			vm.save()
			advanceUntilIdle()

			vm.state.value.timestampUrl shouldBe otherTsa.url
			vm.state.value.keepsStoredPassword shouldBe true
			vm.state.value.proxy.host shouldBe otherProxy.host
			vm.state.value.proxy.keepsStoredPassword shouldBe true
			vm.hasChanges.value shouldBe false
		}
	}

	test("edits made while a save runs stay in the form beside what the CLI changed, and the next save writes them") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = viewModel(repository)
			vm.load()
			advanceUntilIdle()
			val changedByCli = config.global { copy(ocsp = OcspConfig(timeout = 99), timestampServer = otherTsa) }
				.copy(renewalJobs = config.renewalJobs + ("cli" to job("cli")))
			repository.stored = changedByCli
			vm.updateState(somethingElse)

			var closed = false
			vm.save(onSuccess = { closed = true })
			vm.updateState {
				it.copy(
					defaultHashAlgorithm = HashAlgorithm.SHA384,
					timestampTimeout = "9000",
					renewalJobs = it.renewalJobs + job("later"),
				)
			}
			advanceUntilIdle()

			closed shouldBe false
			repository.stored shouldBe changedByCli.withSomethingElse()
			vm.state.value.ocspTimeout shouldBe "99"
			vm.state.value.timestampUrl shouldBe otherTsa.url
			vm.state.value.timestampTimeout shouldBe "9000"
			vm.state.value.renewalJobs.map { it.name } shouldBe listOf("a", "b", "cli", "later")
			vm.hasChanges.value shouldBe true

			vm.save()
			advanceUntilIdle()
			repository.stored shouldBe changedByCli.withSomethingElse()
				.global {
					copy(
						defaultHashAlgorithm = HashAlgorithm.SHA384,
						timestampServer = otherTsa.copy(timeout = 9_000),
					)
				}
				.copy(renewalJobs = changedByCli.renewalJobs + ("later" to job("later")))
			vm.hasChanges.value shouldBe false
		}
	}

	test("a save whose certificate changes failed is not repeated for the settings it has saved") {
		runTest(testDispatcher) {
			val trustStore: TrustStore = mockk()
			coEvery { trustStore.list(TrustScope.Global) } returns emptyList<TrustedCertificate>().right()
			val failure = TrustStoreError.storageFailed("Access is denied")
			coEvery { trustStore.remove(TrustScope.Global, "sha256-old") } returns failure.left() andThen Unit.right()
			val repository = InMemoryConfigRepository(config)
			val vm = viewModel(repository, trustStore)
			vm.load()
			advanceUntilIdle()
			vm.updateState {
				it.copy(
					defaultHashAlgorithm = HashAlgorithm.SHA384,
					timestampPassword = Sensitive("secret"),
					pendingTrustedCertRemovals = setOf("sha256-old"),
				)
			}
			vm.save()
			advanceUntilIdle()

			vm.state.value.error shouldBe SettingsError.Domain(failure.text)
			vm.state.value.pendingTrustedCertRemovals shouldBe setOf("sha256-old")
			vm.hasChanges.value shouldBe true
			repository.stored.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384

			repository.stored = config.global { copy(defaultHashAlgorithm = HashAlgorithm.SHA512) }
			var closed = false
			vm.save(onSuccess = { closed = true })
			advanceUntilIdle()

			closed shouldBe true
			repository.stored.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
			verify(exactly = 1) { credentialStore.setPassword(any(), any(), any()) }
		}
	}
})
