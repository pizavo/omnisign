package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.javakeyring.BackendNotSupportedException
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import org.slf4j.LoggerFactory

/**
 * Verifies [KeyringCredentialStore]'s in-memory fallback and what it logs about it, that a
 * password the OS keychain refuses comes back as an error, and that a deletion it refuses is logged.
 *
 * `memoryOnlyStore` makes both keychain backends unavailable, so these tests run the fallback on
 * every OS and never touch the keychain of the machine running them; the refused write and the
 * refused deletion are played by a mock standing in for java-keyring. The java-keyring path itself
 * (Windows/macOS) depends on the host and its desktop session and is not unit-testable in isolation;
 * the text it is handed and gives back is checked on a mock by [KeyringCredentialStorePasswordTest], and the Linux
 * Secret Service store is tested on its own, against a mock provider, by [FreedesktopSecretServiceStoreTest].
 */
class KeyringCredentialStoreTest : FunSpec({

	val loggerName = "cz.pizavo.omnisign.data.service.KeyringCredentialStore"

	/**
	 * Build a store whose java-keyring and Secret Service backends both report themselves
	 * unavailable, as they do in a container.
	 */
	fun memoryOnlyStore(): KeyringCredentialStore {
		mockkStatic(Keyring::class)
		mockkConstructor(FreedesktopSecretServiceStore::class)
		try {
			every { Keyring.create() } throws BackendNotSupportedException("no keychain in tests")
			every { anyConstructed<FreedesktopSecretServiceStore>().isAvailable } returns false
			return KeyringCredentialStore()
		} finally {
			unmockkConstructor(FreedesktopSecretServiceStore::class)
			unmockkStatic(Keyring::class)
		}
	}

	/** Run [block] and return every event the store's logger emitted meanwhile, down to DEBUG. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(loggerName) as Logger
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

	test("keeps a password in memory, and says it does not persist, when no keychain is available") {
		val store = memoryOnlyStore()

		store.setPassword("svc", "acct", "secret".sensitive()).shouldBeRight()

		store.getPassword("svc", "acct") shouldBe "secret".sensitive()
		store.isPersistent.shouldBeFalse()
	}

	test("reports a password the OS keychain refuses to store, rather than throwing") {
		val keyring = mockk<Keyring> {
			every { setPassword(any(), any(), any()) } throws PasswordAccessException("Error code 1312")
		}
		mockkStatic(Keyring::class)
		val store = try {
			every { Keyring.create() } returns keyring
			KeyringCredentialStore()
		} finally {
			unmockkStatic(Keyring::class)
		}

		val error = store.setPassword("svc", "acct", "secret".sensitive()).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>()

		error.details shouldBe "Error code 1312"
		error.cause.shouldBeInstanceOf<PasswordAccessException>()
	}

	test("warns, with the keychain's reason, rather than throwing, when the OS keychain refuses to delete a password") {
		val keyring = mockk<Keyring> {
			every { deletePassword(any(), any()) } throws PasswordAccessException("Error code 5")
		}
		mockkStatic(Keyring::class)
		val store = try {
			every { Keyring.create() } returns keyring
			KeyringCredentialStore()
		} finally {
			unmockkStatic(Keyring::class)
		}

		val warnings = eventsLoggedDuring { store.deletePassword("svc", "acct") }.filter { it.level == Level.WARN }

		warnings.single().formattedMessage shouldBe
			"Failed to delete credential via the OS keychain for service=svc account=acct"
		warnings.single().throwableProxy.message shouldBe "Error code 5"
	}

	test("returns null for a password it never stored") {
		memoryOnlyStore().getPassword("svc", "missing").shouldBeNull()
	}

	test("deletes a stored password") {
		val store = memoryOnlyStore()
		store.setPassword("svc", "acct", "secret".sensitive())

		store.deletePassword("svc", "acct")

		store.getPassword("svc", "acct").shouldBeNull()
	}

	test("deleting a password it never stored is safe") {
		shouldNotThrowAny { memoryOnlyStore().deletePassword("svc", "ghost") }
	}

	test("logs the fallback at INFO when it is built, not as a warning") {
		val events = eventsLoggedDuring { memoryOnlyStore() }

		events.filter { it.level == Level.WARN }.shouldBeEmpty()
		events.filter { it.level == Level.INFO }.also { infos ->
			infos.shouldHaveSize(1)
			infos.single().formattedMessage shouldContain "no keyring service was found"
		}
	}

	test("stays quiet when passwords are only read") {
		val store = memoryOnlyStore()

		val events = eventsLoggedDuring { store.getPassword("omnisign-token", "token-1") }

		events.filter { it.level == Level.WARN }.shouldBeEmpty()
	}

	test("warns once, on the first password it keeps in memory") {
		val store = memoryOnlyStore()

		val events = eventsLoggedDuring {
			store.setPassword("svc", "first", "secret".sensitive())
			store.setPassword("svc", "second", "secret".sensitive())
		}

		events.filter { it.level == Level.WARN }.also { warnings ->
			warnings.shouldHaveSize(1)
			warnings.single().formattedMessage shouldContain "No keyring service was found"
			warnings.single().formattedMessage shouldContain "GNOME Keyring, KWallet or KeePassXC"
		}
	}

	test("builds against the host's own keychain without throwing") {
		shouldNotThrowAny { KeyringCredentialStore().isPersistent }
	}
})
