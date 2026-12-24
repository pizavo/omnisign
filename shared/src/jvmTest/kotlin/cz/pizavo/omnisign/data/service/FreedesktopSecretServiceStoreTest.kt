package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.freedesktop.dbus.DBusPath
import org.purejava.secret.api.DBusMessageHandler.DBusResult
import org.purejava.secret.api.EncryptedSession
import org.purejava.secret.api.Secret
import org.purejava.secret.api.errors.DBusCallException
import org.purejava.secret.api.errors.SecretIsLockedException
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import org.purejava.secret.api.Pair as DBusPair

/**
 * Verifies how [FreedesktopSecretServiceStore] reads, stores and deletes a password, with a mock of
 * [SecretServiceClient] playing the Secret Service provider, so that no test reaches a session bus or the
 * keyring of the machine running it.
 *
 * The provider may lock the default collection, and lock an item on its own while the collection is unlocked,
 * as KeePassXC does when it asks the user to confirm each access. Like real providers, it refuses to read or
 * delete a locked item, and unlocks an object once the user confirms the prompt it shows. It may also refuse
 * to open the encrypted session a read or a store needs, and the store closes on it every session it opened.
 */
class FreedesktopSecretServiceStoreTest : FunSpec({

	val noObject = DBusPath("/")
	val collection = DBusPath("/org/freedesktop/secrets/collection/login")
	val item = DBusPath("/org/freedesktop/secrets/collection/login/7")
	val prompt = DBusPath("/org/freedesktop/secrets/prompt/u1")
	val sessionPath = DBusPath("/org/freedesktop/secrets/session/s1")
	val attributes = mapOf("service" to "omnisign-tsa", "account" to "alice")

	/**
	 * A provider whose default collection holds the password `s3cret` of `omnisign-tsa` and `alice`, played by
	 * the mock [client].
	 *
	 * @property collectionLocked Whether the default collection is locked.
	 * @property itemLocked Whether the item holding the password is locked, though the collection is not.
	 * @property confirms Whether the user confirms the prompt the provider shows to unlock an object; a
	 *   confirmed prompt unlocks the objects it was shown for, a dismissed one leaves them locked.
	 * @property stored Whether the provider still holds the item.
	 */
	class Provider(
		var collectionLocked: Boolean = false,
		var itemLocked: Boolean = false,
		val confirms: Boolean = true,
		var stored: Boolean = true,
	) {
		/** The client the store makes its calls through. */
		val client = mockk<SecretServiceClient>()

		/** The encrypted session every call of the store opens. */
		val session = mockk<EncryptedSession>()

		/** The secrets the store had the session encrypt, to store them. */
		val encryptedSecrets = mutableListOf<Secret>()

		/** The secrets the provider handed the store, encrypted for its session. */
		val handedSecrets = mutableListOf<Secret>()

		/** The sessions the store closed on the provider, by path, in the order it closed them. */
		val closedSessions = mutableListOf<DBusPath>()

		/** The objects the last unlock was asked for, which the next confirmed prompt unlocks. */
		private var unlocking: List<DBusPath> = emptyList()

		init {
			every { session.session } returns sessionPath
			every { session.decrypt(any()) } answers { "s3cret".toCharArray() }
			every { session.encrypt(any<CharSequence>()) } answers {
				Secret(sessionPath, byteArrayOf(1, 2, 3)).also { encryptedSecrets += it }
			}
			justRun { session.clear() }
			justRun { session.initialize() }
			every { session.openSession() } returns true
			justRun { session.generateSessionKey() }
			every { client.isAvailable() } returns true
			every { client.newSession() } returns session
			every { client.closeSession(any()) } answers { closedSessions += firstArg<DBusPath>() }
			every { client.readAlias("default") } returns DBusResult.Success(collection)
			every { client.isCollectionLocked(collection) } answers { DBusResult.Success(collectionLocked) }
			every { client.searchItems(collection, attributes) } answers {
				DBusResult.Success(if (stored) listOf(item) else emptyList())
			}
			every { client.isItemLocked(item) } answers { DBusResult.Success(itemLocked) }
			every { client.unlock(any()) } answers {
				unlocking = firstArg()
				DBusResult.Success(DBusPair(emptyList(), prompt))
			}
			every { client.completePrompt(prompt, 2.minutes) } answers {
				if (confirms) {
					if (collection in unlocking) collectionLocked = false
					if (item in unlocking) itemLocked = false
					unlocking.map { it.path }
				} else {
					null
				}
			}
			every { client.getSecret(item, sessionPath) } answers {
				if (itemLocked) throw SecretIsLockedException("GetSecret", item.path, null)
				Secret(sessionPath, byteArrayOf(4, 5, 6)).also { handedSecrets += it }
			}
			every { client.deleteItem(item) } answers {
				if (itemLocked) {
					DBusResult.Failure(SecretIsLockedException("Delete", item.path, null))
				} else {
					stored = false
					DBusResult.Success(noObject)
				}
			}
		}

		/** A store that makes its calls on this provider. */
		fun store() = FreedesktopSecretServiceStore(client)
	}

	/** Run [block] and return every event the store's logger emitted meanwhile, down to DEBUG. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(FreedesktopSecretServiceStore::class.java.name) as Logger
		val previousLevel = logbackLogger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		logbackLogger.level = Level.DEBUG
		try {
			block()
		} finally {
			logbackLogger.level = previousLevel
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

	/** The messages of the warnings among [events]. */
	fun warningsIn(events: List<ILoggingEvent>): List<String> =
		events.filter { it.level == Level.WARN }.map { it.formattedMessage }

	test("reads a password from an unlocked item without asking the provider to unlock anything") {
		val provider = Provider()

		provider.store().getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()

		verify(exactly = 0) { provider.client.unlock(any()) }
	}

	test("reads a password whose item the provider keeps locked once the user confirms the unlock prompt") {
		val provider = Provider(itemLocked = true)

		provider.store().getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()

		verifyOrder {
			provider.client.unlock(listOf(item))
			provider.client.completePrompt(prompt, 2.minutes)
			provider.client.getSecret(item, sessionPath)
		}
	}

	test("deletes a password whose item the provider keeps locked once the user confirms the unlock prompt") {
		val provider = Provider(itemLocked = true)

		val warnings = warningsIn(eventsLoggedDuring { provider.store().deletePassword("omnisign-tsa", "alice") })

		provider.stored.shouldBeFalse()
		warnings.shouldBeEmpty()
		verifyOrder {
			provider.client.unlock(listOf(item))
			provider.client.deleteItem(item)
		}
	}

	test("neither reads nor deletes an item that stays locked because the user dismissed the prompt, and says so") {
		val provider = Provider(itemLocked = true, confirms = false)
		val store = provider.store()

		val readWarnings = warningsIn(eventsLoggedDuring { store.getPassword("omnisign-tsa", "alice").shouldBeNull() })
		val deleteWarnings = warningsIn(eventsLoggedDuring { store.deletePassword("omnisign-tsa", "alice") })

		provider.stored.shouldBeTrue()
		verify(exactly = 0) { provider.client.getSecret(any(), any()) }
		verify(exactly = 0) { provider.client.deleteItem(any()) }
		readWarnings.single() shouldContain "Did not read credential via Secret Service"
		readWarnings.single() shouldContain "its item stayed locked"
		deleteWarnings.single() shouldContain "Did not delete credential via Secret Service"
		deleteWarnings.single() shouldContain "its item stayed locked"
	}

	test("gives up on an item the provider refuses to unlock, and says why") {
		val provider = Provider(itemLocked = true)
		every { provider.client.unlock(listOf(item)) } returns DBusResult.Failure(DBusCallException("refused", null))

		val warnings = warningsIn(eventsLoggedDuring {
			provider.store().getPassword("omnisign-tsa", "alice").shouldBeNull()
		})

		verify(exactly = 0) { provider.client.completePrompt(any(), any()) }
		verify(exactly = 0) { provider.client.getSecret(any(), any()) }
		warnings shouldHaveSize 2
		warnings[0] shouldContain "Failed to unlock the Secret Service object ${item.path}"
		warnings[1] shouldContain "its item stayed locked"
	}

	test("unlocks a locked item without a prompt when the provider needs none") {
		val provider = Provider(itemLocked = true)
		every { provider.client.unlock(listOf(item)) } answers {
			provider.itemLocked = false
			DBusResult.Success(DBusPair(listOf(item), noObject))
		}

		provider.store().getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()

		verify(exactly = 0) { provider.client.completePrompt(any(), any()) }
	}

	test("unlocks a locked default collection once the user confirms the prompt, and reads the password") {
		val provider = Provider(collectionLocked = true)

		provider.store().getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()

		verifyOrder {
			provider.client.unlock(listOf(collection))
			provider.client.completePrompt(prompt, 2.minutes)
			provider.client.searchItems(collection, attributes)
		}
	}

	test("reads nothing from a default collection that stays locked, and looks for no item in it") {
		val provider = Provider(collectionLocked = true, confirms = false)

		provider.store().getPassword("omnisign-tsa", "alice").shouldBeNull()

		verify(exactly = 0) { provider.client.searchItems(any(), any()) }
	}

	test("reads nothing, and unlocks nothing, when there is no default collection or no item") {
		val withoutAlias = Provider()
		every { withoutAlias.client.readAlias("default") } returns DBusResult.Success(noObject)
		val failingAlias = Provider()
		every { failingAlias.client.readAlias("default") } returns DBusResult.Failure(DBusCallException("gone", null))
		val withoutItem = Provider(itemLocked = true, stored = false)

		for (provider in listOf(withoutAlias, failingAlias, withoutItem)) {
			provider.store().getPassword("omnisign-tsa", "alice").shouldBeNull()
			verify(exactly = 0) { provider.client.unlock(any()) }
		}
	}

	test("reads nothing, and finds nothing to delete, when no provider answers") {
		val provider = Provider()
		every { provider.client.isAvailable() } returns false
		val store = provider.store()

		store.getPassword("omnisign-tsa", "alice").shouldBeNull()
		store.deletePassword("omnisign-tsa", "alice")

		provider.stored.shouldBeTrue()
		store.isAvailable.shouldBeFalse()
		store.isPersistent.shouldBeFalse()
	}

	test("reads nothing when the provider hands back no secret") {
		val provider = Provider()
		every { provider.client.getSecret(item, sessionPath) } returns null

		provider.store().getPassword("omnisign-tsa", "alice").shouldBeNull()
	}

	test("reads nothing, and says why, when a call to the provider fails") {
		val provider = Provider()
		every { provider.client.getSecret(item, sessionPath) } throws DBusCallException("bus gone", null)

		val warnings = warningsIn(eventsLoggedDuring {
			provider.store().getPassword("omnisign-tsa", "alice").shouldBeNull()
		})

		warnings.single() shouldBe
			"Failed to lookup credential via Secret Service for service=omnisign-tsa account=alice"
	}

	test("clears the secret it read, the secret it stored and the session each travelled through") {
		val provider = Provider()
		every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } returns
			DBusResult.Success(DBusPair(item, noObject))
		val store = provider.store()

		store.getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()
		store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeRight()

		provider.handedSecrets.single().secretValue.toList() shouldBe listOf<Byte>(0, 0, 0)
		provider.encryptedSecrets.single().secretValue.toList() shouldBe listOf<Byte>(0, 0, 0)
		verify(exactly = 2) { provider.session.clear() }
	}

	test("closes on the provider each session it opened, once the password travelled through it") {
		val provider = Provider()
		every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } returns
			DBusResult.Success(DBusPair(item, noObject))
		val store = provider.store()

		store.getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()
		store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeRight()

		provider.closedSessions shouldBe listOf(sessionPath, sessionPath)
		verifyOrder {
			provider.session.initialize()
			provider.session.openSession()
			provider.session.generateSessionKey()
			provider.client.getSecret(item, sessionPath)
			provider.session.clear()
			provider.client.closeSession(sessionPath)
			provider.session.initialize()
			provider.session.openSession()
			provider.session.generateSessionKey()
			provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true)
			provider.session.clear()
			provider.client.closeSession(sessionPath)
		}
	}

	test("says the provider refused to open a session, rather than failing for want of the session's key") {
		val provider = Provider()
		every { provider.session.openSession() } returns false
		every { provider.session.session } returns null
		val store = provider.store()

		val readEvents = eventsLoggedDuring { store.getPassword("omnisign-tsa", "alice").shouldBeNull() }
		val storeError = store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()

		val refusal = "The Secret Service provider refused to open an encrypted session"
		storeError.shouldBeInstanceOf<ConfigurationError.SaveFailed>().details shouldBe refusal
		readEvents.single { it.level == Level.WARN }.throwableProxy.message shouldBe refusal
		verify(exactly = 0) { provider.session.generateSessionKey() }
		verify(exactly = 0) { provider.client.readAlias(any()) }
		verify(exactly = 2) { provider.session.clear() }
		provider.closedSessions.shouldBeEmpty()
	}

	test("keeps the password it read, and says why, when the provider fails to close the session") {
		val provider = Provider()
		every { provider.client.closeSession(sessionPath) } throws DBusCallException("bus gone", null)

		val warnings = warningsIn(eventsLoggedDuring {
			provider.store().getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()
		})

		warnings.single() shouldBe "Failed to close the Secret Service session ${sessionPath.path}"
	}

	test("closes the session when the work in it fails, and reports that failure rather than hiding it") {
		val provider = Provider()
		every { provider.client.getSecret(item, sessionPath) } throws DBusCallException("bus gone", null)
		every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } throws
			DBusCallException("bus gone while storing", null)
		val store = provider.store()

		val readEvents = eventsLoggedDuring { store.getPassword("omnisign-tsa", "alice").shouldBeNull() }
		val storeError = store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()

		provider.closedSessions shouldBe listOf(sessionPath, sessionPath)
		readEvents.single { it.level == Level.WARN }.throwableProxy.message shouldBe "bus gone"
		storeError.shouldBeInstanceOf<ConfigurationError.SaveFailed>().details shouldBe "bus gone while storing"
	}

	test("deletes an item the provider asks the user to confirm deleting, and warns when they do not confirm") {
		val deletePrompt = DBusPath("/org/freedesktop/secrets/prompt/d1")
		val confirming = Provider()
		val dismissing = Provider()
		for (provider in listOf(confirming, dismissing)) {
			every { provider.client.deleteItem(item) } returns DBusResult.Success(deletePrompt)
		}
		every { confirming.client.completePrompt(deletePrompt, 2.minutes) } returns emptyList()
		every { dismissing.client.completePrompt(deletePrompt, 2.minutes) } returns null

		val confirmedWarnings = warningsIn(eventsLoggedDuring {
			confirming.store().deletePassword("omnisign-tsa", "alice")
		})
		val dismissedWarnings = warningsIn(eventsLoggedDuring {
			dismissing.store().deletePassword("omnisign-tsa", "alice")
		})

		confirmedWarnings.shouldBeEmpty()
		dismissedWarnings.single() shouldBe "Did not delete credential via Secret Service for service=omnisign-tsa " +
			"account=alice: the deletion was not confirmed"
	}

	test("warns, rather than throwing, when the provider refuses to delete an item or a call fails") {
		val refusing = Provider()
		every { refusing.client.deleteItem(item) } returns DBusResult.Failure(DBusCallException("refused", null))
		val failing = Provider()
		every { failing.client.searchItems(collection, attributes) } throws DBusCallException("bus gone", null)
		val expected = "Failed to delete credential via Secret Service for service=omnisign-tsa account=alice"

		val refusedWarnings = warningsIn(eventsLoggedDuring {
			refusing.store().deletePassword("omnisign-tsa", "alice")
		})
		val failedWarnings = warningsIn(eventsLoggedDuring {
			failing.store().deletePassword("omnisign-tsa", "alice")
		})

		refusedWarnings.single() shouldBe expected
		failedWarnings.single() shouldBe expected
	}

	test("names the entry in every warning on one line and without the credentials in the server's URL") {
		val account = "alice\r\nWARN@https://user:secret@host/path?key=token#x"
		val entry = "service=omnisign-tsa account=alice\\u000d\\u000aWARN@https://...@host/path?..."

		/** The warning [call] logs on a store whose [provider] holds the item of [account]. */
		fun warningOf(provider: Provider, call: FreedesktopSecretServiceStore.() -> Unit): String {
			every { provider.client.searchItems(collection, any()) } returns DBusResult.Success(listOf(item))
			return warningsIn(eventsLoggedDuring { provider.store().call() }).single()
		}
		val failing = Provider().apply {
			every { client.getSecret(item, sessionPath) } throws DBusCallException("bus gone", null)
			every { client.deleteItem(item) } throws DBusCallException("bus gone", null)
		}
		val refusing = Provider().apply {
			every { client.deleteItem(item) } returns DBusResult.Failure(DBusCallException("refused", null))
		}
		val unconfirmed = Provider(confirms = false).apply {
			every { client.deleteItem(item) } returns DBusResult.Success(prompt)
		}
		val locked = Provider(itemLocked = true, confirms = false)

		warningOf(failing) { getPassword("omnisign-tsa", account) } shouldBe
			"Failed to lookup credential via Secret Service for $entry"
		warningOf(failing) { deletePassword("omnisign-tsa", account) } shouldBe
			"Failed to delete credential via Secret Service for $entry"
		warningOf(refusing) { deletePassword("omnisign-tsa", account) } shouldBe
			"Failed to delete credential via Secret Service for $entry"
		warningOf(unconfirmed) { deletePassword("omnisign-tsa", account) } shouldBe
			"Did not delete credential via Secret Service for $entry: the deletion was not confirmed"
		warningOf(locked) { getPassword("omnisign-tsa", account) } shouldBe
			"Did not read credential via Secret Service for $entry: its item stayed locked"
	}

	test("stores a password in the default collection, replacing the item that held the old one") {
		val provider = Provider()
		every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } returns
			DBusResult.Success(DBusPair(item, noObject))
		val store = provider.store()

		store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeRight()

		store.isAvailable.shouldBeTrue()
		store.isPersistent.shouldBeTrue()
	}

	test("stores and reads a password's exact text, an empty one and one with letters outside ASCII among them") {
		for (password in listOf("s3cret", "", " padded ", "Řeřicha €")) {
			val provider = Provider()
			val encrypted = mutableListOf<String>()
			every { provider.session.encrypt(any<CharSequence>()) } answers {
				encrypted += firstArg<CharSequence>().toString()
				Secret(sessionPath, byteArrayOf(1, 2, 3))
			}
			every { provider.session.decrypt(any()) } answers { password.toCharArray() }
			every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } returns
				DBusResult.Success(DBusPair(item, noObject))
			val store = provider.store()

			store.setPassword("omnisign-tsa", "alice", password.sensitive()).shouldBeRight()

			encrypted shouldBe listOf(password)
			store.getPassword("omnisign-tsa", "alice")?.value shouldBe password
		}
	}

	test("stores a password whose item a prompt creates only when the user confirms it") {
		val createPrompt = DBusPath("/org/freedesktop/secrets/prompt/c1")
		val confirming = Provider()
		val dismissing = Provider()
		for (provider in listOf(confirming, dismissing)) {
			every { provider.client.createItem(collection, "omnisign-tsa/alice", attributes, any(), true) } returns
				DBusResult.Success(DBusPair(noObject, createPrompt))
		}
		every { confirming.client.completePrompt(createPrompt, 2.minutes) } returns listOf(item.path)
		every { dismissing.client.completePrompt(createPrompt, 2.minutes) } returns null

		confirming.store().setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeRight()
		dismissing.store().setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			.details shouldBe "The Secret Service provider did not create the item holding the password"
	}

	test("reports a password the provider refuses to store, a missing collection, and an absent provider") {
		val refusing = Provider()
		every { refusing.client.createItem(any(), any(), any(), any(), any()) } returns
			DBusResult.Failure(DBusCallException("refused", null))
		val withoutCollection = Provider()
		every { withoutCollection.client.readAlias("default") } returns DBusResult.Success(noObject)
		val absent = Provider()
		every { absent.client.isAvailable() } returns false

		refusing.store().setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>().details shouldBe "refused"
		withoutCollection.store().setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			.details shouldContain "default Secret Service collection"
		absent.store().setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
			.details shouldContain "No Secret Service provider"
	}
})
