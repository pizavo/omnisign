package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.InMemoryConfigRepository
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProfileError
import cz.pizavo.omnisign.ui.model.ProfilePanelMode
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
import kotlin.time.Instant

/**
 * Verifies what [ProfileViewModel] does with a profile editor that the user goes on using while a save of it runs,
 * as one does that waits for the keyring to be unlocked: what was typed meanwhile is never lost, and an editor that
 * was left is neither brought back nor closed by the save, whose failure the profile list then shows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileEditsDuringSaveTest : FunSpec({

	val tsa = TimestampServerConfig(
		url = "https://tsa.example.com",
		username = "alice",
		credentialKey = TimestampServerConfig.credentialKeyFor("https://tsa.example.com", "alice"),
	)
	val work = ProfileConfig(name = "work", timestampServer = tsa)
	val other = ProfileConfig(name = "other")
	val config = AppConfig(profiles = mapOf("work" to work, "other" to other))
	val scope = TrustScope.Profile("work")

	/** A certificate the trust store holds for the profile. */
	fun trusted(fingerprint: String) = TrustedCertificate(
		fingerprint = fingerprint,
		subjectDN = "CN=$fingerprint",
		notBefore = Instant.parse("2024-01-01T00:00:00Z"),
		notAfter = Instant.parse("2030-01-01T00:00:00Z"),
		type = TrustedCertificateType.CA,
	)

	/** A certificate staged in the form, to be added with the next save. */
	fun staged(fingerprint: String) = PendingTrustedCert(
		source = "$fingerprint.pem",
		type = TrustedCertificateType.CA,
		bytes = fingerprint.encodeToByteArray(),
		fingerprint = fingerprint,
		subjectDN = "CN=$fingerprint",
		notAfter = Instant.parse("2030-01-01T00:00:00Z"),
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

	test("edits made while a save runs stay in the editor, unsaved, and the next save writes them") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			every { credentialStore.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, tsa.credentialKey!!) } returns
				Sensitive("secret")
			vm.updateEditState {
				it.copy(hashAlgorithm = HashAlgorithm.SHA384, timestampPassword = Sensitive("secret"))
			}

			vm.saveEdit()
			vm.updateEditState { it.copy(description = "typed meanwhile") }
			advanceUntilIdle()

			val saved = work.copy(hashAlgorithm = HashAlgorithm.SHA384)
			repository.stored shouldBe config.copy(profiles = mapOf("work" to saved, "other" to other))
			vm.state.value.profiles shouldBe listOf(saved, other)
			vm.state.value.mode shouldBe ProfilePanelMode.Editing("work")
			val open = vm.state.value.editState.shouldNotBeNull()
			open.saving shouldBe false
			open.error.shouldBeNull()
			open.description shouldBe "typed meanwhile"
			open.hashAlgorithm shouldBe HashAlgorithm.SHA384
			open.timestampPassword shouldBe Sensitive("")
			open.hasStoredPassword shouldBe true
			vm.hasEditChanges.value shouldBe true

			vm.saveEdit()
			advanceUntilIdle()

			repository.stored.profiles["work"] shouldBe saved.copy(description = "typed meanwhile")
			vm.state.value.editState.shouldBeNull()
			vm.state.value.mode shouldBe ProfilePanelMode.Listing
			verify(exactly = 1) { credentialStore.setPassword(any(), any(), any()) }
		}
	}

	test("an edit taken back while a save runs leaves the value the save wrote to be changed back") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			vm.updateEditState { it.copy(description = "a mistake") }

			vm.saveEdit()
			vm.updateEditState { it.copy(description = "") }
			advanceUntilIdle()

			repository.stored.profiles["work"]?.description shouldBe "a mistake"
			vm.state.value.editState.shouldNotBeNull().description shouldBe ""
			vm.hasEditChanges.value shouldBe true
			vm.saveEdit()
			advanceUntilIdle()

			repository.stored shouldBe config
			vm.state.value.editState.shouldBeNull()
		}
	}

	test("certificates a save stored are no longer staged in an editor that stays open, one staged meanwhile is") {
		runTest(testDispatcher) {
			coEvery { trustStore.list(scope) } returns listOf(trusted("sha256-old")).right()
			coEvery { trustStore.remove(scope, "sha256-old") } returns Unit.right()
			coEvery { trustStore.add(scope, any(), any(), any()) } returns trusted("sha256-new").right()
			val vm = editing(InMemoryConfigRepository(config))
			vm.updateEditState {
				it.copy(
					pendingTrustedCertRemovals = setOf("sha256-old"),
					pendingTrustedCertAdds = listOf(staged("sha256-new")),
				)
			}

			vm.saveEdit()
			coEvery { trustStore.list(scope) } returns listOf(trusted("sha256-new")).right()
			vm.updateEditState {
				it.copy(
					pendingTrustedCertRemovals = it.pendingTrustedCertRemovals + "sha256-other",
					pendingTrustedCertAdds = it.pendingTrustedCertAdds + staged("sha256-later"),
				)
			}
			advanceUntilIdle()

			val open = vm.state.value.editState.shouldNotBeNull()
			open.trustedCertificates shouldBe listOf(trusted("sha256-new"))
			open.trustedCertsReadError.shouldBeNull()
			open.pendingTrustedCertRemovals shouldBe setOf("sha256-other")
			open.pendingTrustedCertAdds.map { it.fingerprint } shouldBe listOf("sha256-later")
			vm.hasEditChanges.value shouldBe true
			vm.updateEditState {
				it.copy(pendingTrustedCertRemovals = emptySet(), pendingTrustedCertAdds = emptyList())
			}
			advanceUntilIdle()
			vm.hasEditChanges.value shouldBe false
		}
	}

	test("an editor that stays open says when the certificates cannot be read after the save") {
		runTest(testDispatcher) {
			coEvery { trustStore.add(scope, any(), any(), any()) } returns trusted("sha256-new").right()
			val vm = editing(InMemoryConfigRepository(config))
			vm.updateEditState { it.copy(pendingTrustedCertAdds = listOf(staged("sha256-new"))) }

			vm.saveEdit()
			val failure = TrustStoreError.storageFailed("Access is denied")
			coEvery { trustStore.list(scope) } returns failure.left()
			vm.updateEditState { it.copy(description = "typed meanwhile") }
			advanceUntilIdle()

			val open = vm.state.value.editState.shouldNotBeNull()
			open.trustedCertificates shouldBe emptyList()
			open.trustedCertsReadError shouldBe failure.text
			open.pendingTrustedCertAdds shouldBe emptyList()
			open.error.shouldBeNull()
		}
	}

	test("edits made while a save runs that is then refused stay in the editor beside the error") {
		runTest(testDispatcher) {
			val failure = ConfigurationError.saveFailed("Access is denied")
			val repository = InMemoryConfigRepository(config).apply { saveFailure = failure }
			val vm = editing(repository)
			vm.updateEditState { it.copy(hashAlgorithm = HashAlgorithm.SHA384) }

			vm.saveEdit()
			vm.updateEditState { it.copy(description = "typed meanwhile") }
			advanceUntilIdle()

			val open = vm.state.value.editState.shouldNotBeNull()
			open.saving shouldBe false
			open.error shouldBe ProfileError.Domain(failure.text)
			open.description shouldBe "typed meanwhile"
			open.hashAlgorithm shouldBe HashAlgorithm.SHA384
			repository.stored shouldBe config
			repository.saveFailure = null
			vm.saveEdit()
			advanceUntilIdle()

			repository.stored.profiles["work"] shouldBe
				work.copy(hashAlgorithm = HashAlgorithm.SHA384, description = "typed meanwhile")
			vm.state.value.editState.shouldBeNull()
		}
	}

	test("a second save does not start while one runs") {
		runTest(testDispatcher) {
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			vm.updateEditState { it.copy(description = "once") }

			vm.saveEdit()
			vm.saveEdit()
			advanceUntilIdle()

			repository.saves shouldBe 1
			vm.state.value.editState.shouldBeNull()
		}
	}

	test("a save leaves alone an editor that was left or opened again since, and the list shows why it failed") {
		val refused = ConfigurationError.saveFailed("Access is denied")
		val certificateRefused = TrustStoreError.storageFailed("The disk is full")
		for (error in listOf(refused, certificateRefused, null)) {
			for (reopened in listOf("work", "other", null)) {
				withClue("$error, $reopened") {
					runTest(testDispatcher) {
						coEvery { trustStore.remove(scope, "sha256-old") } returns
							if (error == certificateRefused) certificateRefused.left() else Unit.right()
						val turn = CompletableDeferred<Unit>()
						val repository = InMemoryConfigRepository(config).apply {
							beforeSave = { turn.await() }
							saveFailure = refused.takeIf { error == refused }
						}
						val vm = editing(repository)
						vm.updateEditState {
							it.copy(description = "saved", pendingTrustedCertRemovals = setOf("sha256-old"))
						}
						vm.saveEdit()
						advanceUntilIdle()
						vm.cancelEdit()
						reopened?.let { vm.startEdit(it) }
						advanceUntilIdle()
						vm.updateEditState { it.copy(description = "typed since") }
						val open = vm.state.value

						turn.complete(Unit)
						advanceUntilIdle()

						val stored = if (error == refused) work else work.copy(description = "saved")
						repository.stored shouldBe config.copy(profiles = mapOf("work" to stored, "other" to other))
						vm.state.value.profiles shouldBe listOf(stored, other)
						vm.state.value.mode shouldBe open.mode
						vm.state.value.editState shouldBe open.editState
						vm.state.value.editState?.profileName shouldBe reopened
						vm.hasEditChanges.value shouldBe (reopened != null)
						vm.cancelEdit()
						vm.state.value.error shouldBe error?.let { ProfileError.Domain(it.localizableText()) }
					}
				}
			}
		}
	}

	test("a form loaded again while a save of it runs is left alone by that save") {
		runTest(testDispatcher) {
			val turn = CompletableDeferred<Unit>()
			val vm = editing(InMemoryConfigRepository(config).apply { beforeSave = { turn.await() } })
			val loaded = vm.state.value.editState
			vm.updateEditState { it.copy(description = "saved") }
			vm.saveEdit()
			advanceUntilIdle()
			vm.startEdit("work")
			advanceUntilIdle()
			vm.state.value.editState shouldBe loaded

			turn.complete(Unit)
			advanceUntilIdle()

			vm.state.value.editState shouldBe loaded
			vm.state.value.profiles shouldBe listOf(work.copy(description = "saved"), other)
			vm.hasEditChanges.value shouldBe false
		}
	}

	test("a save of an editor that was left does not end the save of the same profile's editor opened since") {
		runTest(testDispatcher) {
			val failure = CompletableDeferred<TrustStoreError>()
			coEvery { trustStore.remove(scope, "sha256-old") } coAnswers { failure.await().left() }
			val repository = InMemoryConfigRepository(config)
			val vm = editing(repository)
			vm.updateEditState { it.copy(pendingTrustedCertRemovals = setOf("sha256-old")) }
			vm.saveEdit()
			advanceUntilIdle()
			vm.cancelEdit()
			vm.startEdit("work")
			advanceUntilIdle()
			vm.updateEditState { it.copy(description = "the second save") }

			failure.complete(TrustStoreError.storageFailed("Access is denied"))
			vm.saveEdit()
			advanceUntilIdle()

			repository.stored.profiles["work"]?.description shouldBe "the second save"
			vm.state.value.editState.shouldBeNull()
		}
	}
})
