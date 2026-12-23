package cz.pizavo.omnisign.data.service

import arrow.core.right
import com.github.javakeyring.BackendNotSupportedException
import com.github.javakeyring.Keyring
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic

/**
 * Verifies that [KeyringCredentialStore] hands each keychain the exact text of a password and gives back the exact
 * text the keychain holds, the empty password and one with letters outside ASCII among them, so that a password an
 * earlier version stored is still read.
 *
 * Every keychain is a mock: java-keyring is played by one that keeps what it is given in a map, and the Secret Service
 * store by a mocked constructor, which answers that no provider is there unless a test says otherwise. No test creates
 * a backend of the machine running it.
 */
class KeyringCredentialStorePasswordTest : FunSpec({

	val passwords = listOf("s3cret", "", " padded ", "Řeřicha €")

	beforeTest {
		mockkConstructor(FreedesktopSecretServiceStore::class)
		every { anyConstructed<FreedesktopSecretServiceStore>().isAvailable } returns false
	}

	afterTest { unmockkConstructor(FreedesktopSecretServiceStore::class) }

	/** A store built while java-keyring gives [keyring], or no backend when it is `null`. */
	fun storeOver(keyring: Keyring?): KeyringCredentialStore {
		mockkStatic(Keyring::class)
		try {
			if (keyring == null) {
				every { Keyring.create() } throws BackendNotSupportedException("no keychain in tests")
			} else {
				every { Keyring.create() } returns keyring
			}
			return KeyringCredentialStore()
		} finally {
			unmockkStatic(Keyring::class)
		}
	}

	/** A java-keyring backend that keeps its passwords in [entries], under the service and the account. */
	fun keyringOver(entries: MutableMap<String, String>) = mockk<Keyring> {
		every { setPassword(any(), any(), any()) } answers {
			entries["${firstArg<String>()}/${secondArg<String>()}"] = thirdArg()
		}
		every { getPassword(any(), any()) } answers { entries["${firstArg<String>()}/${secondArg<String>()}"] }
	}

	test("the OS keychain is given a password's exact text, and nothing that names its wrapper") {
		val entries = mutableMapOf<String, String>()
		val store = storeOver(keyringOver(entries))

		passwords.forEachIndexed { index, password ->
			store.setPassword("omnisign-tsa", "account-$index", password.sensitive()).shouldBeRight()
		}

		entries shouldBe passwords.withIndex().associate { (index, password) ->
			"omnisign-tsa/account-$index" to password
		}
	}

	test("a password the OS keychain holds is read as it stands, and a missing one is told from an empty one") {
		val entries = passwords.withIndex().associate { (index, password) -> "omnisign-tsa/account-$index" to password }
		val store = storeOver(keyringOver(entries.toMutableMap()))

		passwords.forEachIndexed { index, password ->
			withClue(password) { store.getPassword("omnisign-tsa", "account-$index")?.value shouldBe password }
		}
		store.getPassword("omnisign-tsa", "unknown").shouldBeNull()
	}

	test("the Secret Service store is given the password, and its answer is given back, as they are") {
		every { anyConstructed<FreedesktopSecretServiceStore>().isAvailable } returns true
		val store = storeOver(null)

		passwords.forEach { password ->
			every {
				anyConstructed<FreedesktopSecretServiceStore>().setPassword("svc", "acct", password.sensitive())
			} returns Unit.right()
			every {
				anyConstructed<FreedesktopSecretServiceStore>().getPassword("svc", "acct")
			} returns password.sensitive()

			withClue(password) {
				store.setPassword("svc", "acct", password.sensitive()).shouldBeRight()
				store.getPassword("svc", "acct") shouldBe password.sensitive()
			}
		}
	}

	test("a password kept in memory is given back as it was") {
		val store = storeOver(null)

		passwords.forEach { password ->
			store.setPassword("svc", "acct", password.sensitive()).shouldBeRight()
			withClue(password) { store.getPassword("svc", "acct")?.value shouldBe password }
		}
	}
})
