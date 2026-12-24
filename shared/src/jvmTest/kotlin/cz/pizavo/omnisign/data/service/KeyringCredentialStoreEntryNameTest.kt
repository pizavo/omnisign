package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.javakeyring.BackendNotSupportedException
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import org.slf4j.LoggerFactory

/**
 * Verifies that [KeyringCredentialStore] asks no keychain for an entry whose service or account holds a NUL
 * character, which the credential store of Windows would read up to that character and so take for another entry:
 * nothing is found under such a name, nothing is stored there, with an error that says why, and nothing is deleted.
 * Neither that error nor the log shows the name with a character that would garble it.
 *
 * Every keychain asked for such a name is a mock that answers no call, so a name that reached one would fail the
 * test: java-keyring is played by one [Keyring], and the Secret Service store by a mocked constructor. No test
 * creates a backend of the machine running it.
 */
class KeyringCredentialStoreEntryNameTest : FunSpec({

	val refusedNames = listOf(
		"omnisign-proxy" to "alice@proxy.example:3128\u0000@evil.example:3128",
		"omnisign-tsa" to "alice\u0000",
		"omnisign-tsa" to "\u0000alice",
		"omnisign-token" to "\u0000",
		"omnisign-proxy\u0000" to "alice",
	)

	val keyring = mockk<Keyring>()

	beforeTest {
		mockkConstructor(FreedesktopSecretServiceStore::class)
		every { anyConstructed<FreedesktopSecretServiceStore>().isAvailable } returns true
	}

	afterTest { unmockkConstructor(FreedesktopSecretServiceStore::class) }

	/** A store built while java-keyring gives [backend], or no backend when it is `null`. */
	fun storeOver(backend: Keyring?): KeyringCredentialStore {
		mockkStatic(Keyring::class)
		try {
			if (backend == null) {
				every { Keyring.create() } throws BackendNotSupportedException("no keychain in tests")
			} else {
				every { Keyring.create() } returns backend
			}
			return KeyringCredentialStore()
		} finally {
			unmockkStatic(Keyring::class)
		}
	}

	/** Each store under test, by the keychain it uses: java-keyring's, the Secret Service or none. */
	fun stores(): Map<String, KeyringCredentialStore> = mapOf(
		"java-keyring" to storeOver(keyring),
		"Secret Service" to storeOver(null),
		"memory" to run {
			every { anyConstructed<FreedesktopSecretServiceStore>().isAvailable } returns false
			storeOver(null)
		},
	)

	/** Check that no keychain was asked for anything. */
	fun verifyNoKeychainAsked() {
		verify { keyring wasNot Called }
		verify(exactly = 0) { anyConstructed<FreedesktopSecretServiceStore>().getPassword(any(), any()) }
		verify(exactly = 0) { anyConstructed<FreedesktopSecretServiceStore>().setPassword(any(), any(), any()) }
		verify(exactly = 0) { anyConstructed<FreedesktopSecretServiceStore>().deletePassword(any(), any()) }
	}

	/** Run [block] and return every event the store's logger emitted meanwhile, down to DEBUG. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger("cz.pizavo.omnisign.data.service.KeyringCredentialStore") as Logger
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

	test("no password is found under a name that holds a NUL, and no keychain is asked for one") {
		stores().forEach { (keychain, store) ->
			refusedNames.forEach { (service, account) ->
				withClue("$keychain: $service/$account") { store.getPassword(service, account).shouldBeNull() }
			}
		}
		verifyNoKeychainAsked()
	}

	test("no password is stored under a name that holds a NUL, and the error says why") {
		stores().forEach { (keychain, store) ->
			refusedNames.forEach { (service, account) ->
				withClue("$keychain: $service/$account") {
					val error = store.setPassword(service, account, "s3cret".sensitive()).shouldBeLeft()

					error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
					error.text shouldBe LocalizableText.of(MessageKey.CONFIG_PASSWORD_NAME_INVALID)
					error.message shouldContain "holds a hidden character (NUL)"
					error.toString() shouldNotContain "s3cret"
				}
			}
		}
		verifyNoKeychainAsked()
	}

	test("nothing is deleted under a name that holds a NUL, and one warning says so") {
		stores().forEach { (keychain, store) ->
			refusedNames.forEach { (service, account) ->
				withClue("$keychain: $service/$account") {
					val events = eventsLoggedDuring { store.deletePassword(service, account) }

					events.single().level shouldBe Level.WARN
					events.single().formattedMessage shouldContain "Did not delete"
				}
			}
		}
		verifyNoKeychainAsked()
	}

	test("a name kept in memory is left alone by one that goes on after a NUL") {
		val store = stores().getValue("memory")
		store.setPassword("omnisign-tsa", "alice", "s3cret".sensitive()).shouldBeRight()

		store.setPassword("omnisign-tsa", "alice\u0000", "other".sensitive()).shouldBeLeft()
		store.deletePassword("omnisign-tsa", "alice\u0000")

		store.getPassword("omnisign-tsa", "alice") shouldBe "s3cret".sensitive()
		store.getPassword("omnisign-tsa", "alice\u0000").shouldBeNull()
	}

	test("the error and the log write the name with escapes, so that no character of it garbles them") {
		val store = stores().getValue("java-keyring")
		val account = "alice\u0000\r\nWARN \u001b[2K\u202e@evil"
		val shown = "alice\\u0000\\u000d\\u000aWARN \\u001b[2K\\u202e@evil"

		val error = store.setPassword("omnisign-proxy", account, "s3cret".sensitive()).shouldBeLeft()
		val warning = eventsLoggedDuring { store.deletePassword("omnisign-proxy", account) }.single().formattedMessage

		error.details.shouldNotBeNull() shouldContain "'$shown'"
		warning shouldContain "service=omnisign-proxy account=$shown"
		(error.message + error.details + warning).toList()
			.filter { it.isISOControl() || it == '\u202e' }
			.shouldBeEmpty()
	}

	test("a deletion the keychain refuses is logged with the name written the same way") {
		val refusing = mockk<Keyring> {
			every { deletePassword(any(), any()) } throws PasswordAccessException("Error code 1168")
		}
		val store = storeOver(refusing)

		val event = eventsLoggedDuring { store.deletePassword("omnisign-tsa", "alice\r\nWARN") }.single()

		event.level shouldBe Level.WARN
		event.formattedMessage shouldEndWith "service=omnisign-tsa account=alice\\u000d\\u000aWARN"
		event.throwableProxy.message shouldBe "Error code 1168"
		verify(exactly = 1) { refusing.deletePassword("omnisign-tsa", "alice\r\nWARN") }
	}

	test("the error and the log show the server's URL in a name without the credentials in it") {
		val account = "alice@https://user:secret@host/path?key=token#x"
		val shown = "alice@https://...@host/path?..."
		val lacking = mockk<Keyring> {
			every { deletePassword(any(), any()) } answers {
				val (service, name) = args.map { it.toString() }
				throw PasswordAccessException("No stored credentials match $service account: $name")
			}
		}
		val store = storeOver(lacking)

		val refused = eventsLoggedDuring { store.deletePassword("omnisign-tsa", account) }.single()
		val plain = eventsLoggedDuring { store.deletePassword("omnisign-tsa", "alice@https://host/path") }.single()
		val unnamed = eventsLoggedDuring { store.deletePassword("omnisign-tsa", "$account\u0000") }.single()
		val error = store.setPassword("omnisign-tsa", "$account\u0000", "s3cret".sensitive()).shouldBeLeft()

		refused.formattedMessage shouldEndWith "service=omnisign-tsa account=$shown"
		refused.throwableProxy.message shouldBe "No stored credentials match omnisign-tsa account: $shown"
		refused.throwableProxy.stackTraceElementProxyArray.toList().shouldNotBeEmpty()
		plain.formattedMessage shouldEndWith "service=omnisign-tsa account=alice@https://host/path"
		plain.throwableProxy.message shouldBe "No stored credentials match omnisign-tsa account: alice@https://host/path"
		unnamed.formattedMessage shouldContain "account=$shown: no entry"
		error.details shouldBe "The password would be stored under '$shown'"
	}
})
