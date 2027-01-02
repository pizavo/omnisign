package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.InMemoryConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.disabledOverrideError
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.ui.model.ProfileEditState
import cz.pizavo.omnisign.ui.model.ProfileError
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Verifies that a save of [ProfileViewModel] writes only what the user changed when the CLI changes the configuration
 * while the profile editor is open: everything else in the profile, and in the rest of the configuration, is saved as
 * the CLI left it. The configuration is saved once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSaveBesideOtherProgramsTest : FunSpec({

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
	)
	val profile = ProfileConfig(
		name = "work",
		timestampServer = tsa,
		disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL),
		validation = ValidationConfig(customTrustedLists = listOf(list("a"), list("b"))),
	)
	val config = AppConfig(profiles = mapOf("work" to profile))

	/** The profile once the CLI changed every setting the user leaves alone in these tests. */
	val changedByCli = ProfileConfig(
		name = "work",
		description = "from the CLI",
		signatureLevel = SignatureLevel.PADES_BASELINE_T,
		timestampServer = otherTsa,
		ocsp = OcspConfig(timeout = 99),
		disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL, HashAlgorithm.RIPEMD160),
		validation = ValidationConfig(customTrustedLists = listOf(list("b", "example.net"), list("c"))),
	)

	val credentialStore: CredentialStore = mockk(relaxed = true)
	val trustStore: TrustStore = mockk()
	val testDispatcher = StandardTestDispatcher()

	beforeTest {
		clearMocks(credentialStore, trustStore)
		every { credentialStore.isPersistent } returns true
		every { credentialStore.setPassword(any(), any(), any()) } returns Unit.right()
		every { credentialStore.getPassword(any(), any()) } returns null
		every { trustStore.readOnly } returns false
		coEvery { trustStore.scopes() } returns emptySet<TrustScope>().right()
		coEvery { trustStore.list(any()) } returns emptyList<TrustedCertificate>().right()
		Dispatchers.setMain(testDispatcher)
	}

	afterTest {
		Dispatchers.resetMain()
	}

	/** The panel's view model over [repository], as the desktop app builds it, with the editor open. */
	fun TestScope.editing(repository: InMemoryConfigRepository): ProfileViewModel {
		val vm = ProfileViewModel(
			ManageProfileUseCase(repository, trustStore),
			GetConfigUseCase(repository),
			credentialStore = credentialStore,
			trustStore = trustStore,
			ioDispatcher = testDispatcher,
		)
		advanceUntilIdle()
		vm.startEdit("work")
		advanceUntilIdle()
		return vm
	}

	test("a save puts only what the user changed onto what the CLI changed meanwhile") {
		val cases = mapOf<String, Pair<(ProfileEditState) -> ProfileEditState, (ProfileConfig) -> ProfileConfig>>(
			"a single value" to Pair(
				{ it.copy(hashAlgorithm = HashAlgorithm.SHA384) },
				{ it.copy(hashAlgorithm = HashAlgorithm.SHA384) },
			),
			"a value both changed" to Pair({ it.copy(description = "mine") }, { it.copy(description = "mine") }),
			"the disabled algorithms" to Pair(
				{ it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.SHA3_256)) },
				{ it.copy(disabledHashAlgorithms = setOf(HashAlgorithm.RIPEMD160, HashAlgorithm.SHA3_256)) },
			),
			"the trusted lists" to Pair(
				{ it.copy(customTrustedLists = listOf(list("a"), list("b"), list("d"))) },
				{
					it.copy(
						validation = ValidationConfig(
							customTrustedLists = listOf(list("b", "example.net"), list("c"), list("d")),
						),
					)
				},
			),
			"the timeout of the server the CLI replaced" to Pair(
				{ it.copy(timestampTimeout = "9000") },
				{ it.copy(timestampServer = otherTsa.copy(timeout = 9_000)) },
			),
			"the username of the server the CLI replaced" to Pair(
				{ it.copy(timestampUsername = "carol") },
				{ it.copy(timestampServer = tsa.copy(username = "carol")) },
			),
		)
		for ((name, case) in cases) {
			val (user, saved) = case
			withClue(name) {
				runTest(testDispatcher) {
					val repository = InMemoryConfigRepository(config)
					val vm = editing(repository)
					val stored = AppConfig(
						global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA512),
						profiles = mapOf("other" to ProfileConfig(name = "other"), "work" to changedByCli),
						activeProfile = "other",
					)
					repository.stored = stored
					vm.updateEditState(user)

					vm.saveEdit()
					advanceUntilIdle()

					repository.stored shouldBe stored.copy(profiles = stored.profiles + ("work" to saved(changedByCli)))
					repository.saves shouldBe 1
					vm.state.value.editState.shouldBeNull()
				}
			}
		}
	}

	test("a save that disables the algorithm the CLI has given the profile is refused, and stores no password") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			val stored = AppConfig(profiles = mapOf("work" to profile.copy(hashAlgorithm = HashAlgorithm.SHA384)))
			repository.stored = stored
			vm.updateEditState {
				it.copy(
					disabledHashAlgorithms = it.disabledHashAlgorithms + HashAlgorithm.SHA384,
					timestampPassword = Sensitive("secret"),
				)
			}

			vm.saveEdit()
			advanceUntilIdle()

			val refusal = ProfileConfig(
				name = "work",
				hashAlgorithm = HashAlgorithm.SHA384,
				disabledHashAlgorithms = setOf(HashAlgorithm.SHA384),
			).disabledOverrideError().shouldNotBeNull()
			vm.state.value.editState?.error shouldBe ProfileError.Domain(refusal.text)
			repository.stored shouldBe stored
			verify(exactly = 0) { credentialStore.setPassword(any(), any(), any()) }
		}
	}

	test("an editor left open for a certificate shows what was saved, and the next save writes none of it again") {
		runTest(testDispatcher) {
			val scope = TrustScope.Profile("work")
			val failure = TrustStoreError.storageFailed("Access is denied")
			coEvery { trustStore.remove(scope, "sha256-old") } returns failure.left() andThen Unit.right()
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			repository.stored = AppConfig(profiles = mapOf("work" to profile.copy(description = "from the CLI")))
			every { credentialStore.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, tsa.credentialKey!!) } returns
				Sensitive("secret")
			vm.updateEditState {
				it.copy(
					hashAlgorithm = HashAlgorithm.SHA384,
					timestampPassword = Sensitive("secret"),
					pendingTrustedCertRemovals = setOf("sha256-old"),
				)
			}

			vm.saveEdit()
			advanceUntilIdle()

			val open = vm.state.value.editState.shouldNotBeNull()
			open.error shouldBe ProfileError.Domain(failure.text)
			open.saving shouldBe false
			open.description shouldBe "from the CLI"
			open.hashAlgorithm shouldBe HashAlgorithm.SHA384
			open.timestampPassword shouldBe Sensitive("")
			open.hasStoredPassword shouldBe true
			open.pendingTrustedCertRemovals shouldBe setOf("sha256-old")
			vm.hasEditChanges.value shouldBe true
			vm.updateEditState { it.copy(pendingTrustedCertRemovals = emptySet()) }
			advanceUntilIdle()
			vm.hasEditChanges.value shouldBe false
			vm.updateEditState { it.copy(pendingTrustedCertRemovals = setOf("sha256-old")) }

			val changedAgain = AppConfig(profiles = mapOf("work" to changedByCli))
			repository.stored = changedAgain
			vm.saveEdit()
			advanceUntilIdle()

			repository.stored shouldBe changedAgain
			vm.state.value.editState.shouldBeNull()
			verify(exactly = 1) { credentialStore.setPassword(any(), any(), any()) }
		}
	}

	test("edits made while a save runs stay in an editor left open for a certificate, and the next save writes them") {
		runTest(testDispatcher) {
			val failure = CompletableDeferred<TrustStoreError>()
			coEvery { trustStore.remove(TrustScope.Profile("work"), "sha256-old") } coAnswers { failure.await().left() }
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			repository.stored = AppConfig(profiles = mapOf("work" to changedByCli))
			vm.updateEditState {
				it.copy(hashAlgorithm = HashAlgorithm.SHA384, pendingTrustedCertRemovals = setOf("sha256-old"))
			}

			vm.saveEdit()
			advanceUntilIdle()
			vm.updateEditState { it.copy(description = "mine") }
			failure.complete(TrustStoreError.storageFailed("Access is denied"))
			advanceUntilIdle()

			val open = vm.state.value.editState.shouldNotBeNull()
			open.description shouldBe "mine"
			open.timestampUrl shouldBe otherTsa.url
			open.hasStoredPassword shouldBe false
			vm.updateEditState { it.copy(pendingTrustedCertRemovals = emptySet()) }
			advanceUntilIdle()
			vm.hasEditChanges.value shouldBe true
			vm.saveEdit()
			advanceUntilIdle()

			repository.stored.profiles shouldBe
				mapOf("work" to changedByCli.copy(hashAlgorithm = HashAlgorithm.SHA384, description = "mine"))
		}
	}

	test("a save whose certificates fail leaves alone an editor that was left and opened again meanwhile") {
		runTest(testDispatcher) {
			val stored = AppConfig(profiles = config.profiles + ("other" to ProfileConfig(name = "other")))
			for (reopened in listOf("work", "other", null)) {
				withClue(reopened) {
					val failure = CompletableDeferred<TrustStoreError>()
					coEvery { trustStore.remove(TrustScope.Profile("work"), "sha256-old") } coAnswers {
						failure.await().left()
					}
					val vm = editing(InMemoryConfigRepository(stored))
					vm.updateEditState { it.copy(pendingTrustedCertRemovals = setOf("sha256-old")) }
					vm.saveEdit()
					advanceUntilIdle()
					vm.cancelEdit()
					reopened?.let { vm.startEdit(it) }
					advanceUntilIdle()
					val open = vm.state.value

					failure.complete(TrustStoreError.storageFailed("Access is denied"))
					advanceUntilIdle()

					vm.state.value shouldBe open
					vm.state.value.editState?.profileName shouldBe reopened
				}
			}
		}
	}
})
