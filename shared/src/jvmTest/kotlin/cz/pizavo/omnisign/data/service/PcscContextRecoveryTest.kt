package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import org.slf4j.LoggerFactory
import java.security.Security
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminals

/**
 * Verifies [PcscContextRecovery.isStaleContext] recognises the JDK stale-PC/SC-context
 * signature anywhere in the `cause` chain and rejects unrelated failures, that
 * [PcscContextRecovery.resetContext] resets the context and empties the reader cache, and that
 * [PcscContextRecovery.openTerminals] builds a new terminal factory on every call.
 *
 * The reset runs against [FakePcscTerminals], a stand-in with the static members of the
 * JDK's `PCSCTerminals`, and the factories are [FakeTerminalFactorySpi] instances of a type
 * only this spec's provider offers, so these tests never reach the real smart-card stack.
 */
class PcscContextRecoveryTest : FunSpec({

	val recovery = PcscContextRecovery()

	beforeSpec { Security.addProvider(FakeTerminalFactorySpi.Registration()) }

	afterSpec { Security.removeProvider(FakeTerminalFactorySpi.NAME) }

	/**
	 * Make every [FakeTerminalFactorySpi] hand out [terminals], let factories be built again, and
	 * reset their count.
	 */
	fun resetFakeFactory(terminals: CardTerminals) {
		FakeTerminalFactorySpi.terminals = terminals
		FakeTerminalFactorySpi.failure = null
		FakeTerminalFactorySpi.built.set(0)
	}

	/** Run [block] and return every event the recovery's logger emitted meanwhile, down to DEBUG. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(PcscContextRecovery::class.java.name) as Logger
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

	test("openTerminals builds a new terminal factory on every call") {
		val terminals = mockk<CardTerminals>()
		resetFakeFactory(terminals)
		val opener = PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE)

		opener.openTerminals() shouldBeSameInstanceAs terminals
		opener.openTerminals() shouldBeSameInstanceAs terminals

		FakeTerminalFactorySpi.built.get() shouldBe 2
	}

	test("openTerminals returns null while no terminal factory can be built") {
		resetFakeFactory(mockk())
		FakeTerminalFactorySpi.failure = "SCARD_E_NO_SERVICE"

		PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE).openTerminals().shouldBeNull()
	}

	test("openTerminals logs a failure once, and again only after the readers have opened in between") {
		resetFakeFactory(mockk())
		val opener = PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE)

		val events = eventsLoggedDuring {
			FakeTerminalFactorySpi.failure = "SCARD_E_NO_SERVICE"
			repeat(3) { opener.openTerminals() }
			FakeTerminalFactorySpi.failure = null
			opener.openTerminals()
			FakeTerminalFactorySpi.failure = "SCARD_E_NO_SERVICE"
			opener.openTerminals()
		}

		events.map { it.level to it.formattedMessage } shouldBe List(2) {
			Level.DEBUG to "PC/SC stack unreachable; no ${FakeTerminalFactorySpi.TYPE} terminal factory could be built"
		}
	}

	test("openTerminals logs a failure whose PC/SC code differs from the one logged last") {
		resetFakeFactory(mockk())
		val opener = PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE)

		val events = eventsLoggedDuring {
			FakeTerminalFactorySpi.failure = "SCARD_E_NO_SERVICE"
			repeat(2) { opener.openTerminals() }
			FakeTerminalFactorySpi.failure = "SCARD_E_SERVICE_STOPPED"
			repeat(2) { opener.openTerminals() }
		}

		events.map { it.throwableProxy.cause.message } shouldBe listOf("SCARD_E_NO_SERVICE", "SCARD_E_SERVICE_STOPPED")
	}

	/**
	 * Give [FakePcscTerminals] an established context, a handle for the next one, and a cached
	 * reader built with the established context.
	 */
	fun establishFakeContext() {
		FakePcscTerminals.contextId = 7L
		FakePcscTerminals.nextContextId = 8L
		FakePcscTerminals.terminals.clear()
		FakePcscTerminals.terminals.clearedUnderClassMonitor = null
		FakePcscTerminals.terminals["Reader 0"] = "reader built with context 7"
	}

	test("resetContext re-establishes the context and empties the reader cache under the class monitor") {
		establishFakeContext()

		PcscContextRecovery(FakePcscTerminals::class.java.name).resetContext() shouldBe true

		FakePcscTerminals.contextId shouldBe 8L
		FakePcscTerminals.terminals.shouldBeEmpty()
		FakePcscTerminals.terminals.clearedUnderClassMonitor shouldBe true
	}

	test("resetContext empties the reader cache and reports the reset when no context can be established yet") {
		establishFakeContext()
		FakePcscTerminals.nextContextId = 0L

		PcscContextRecovery(FakePcscTerminals::class.java.name).resetContext() shouldBe true

		FakePcscTerminals.contextId shouldBe 0L
		FakePcscTerminals.terminals.shouldBeEmpty()
	}

	test("resetContext still reports the reset when the reader cache cannot be reached") {
		FakePcscTerminals.WithoutCache.contextId = 3L

		PcscContextRecovery(FakePcscTerminals.WithoutCache::class.java.name).resetContext() shouldBe true

		FakePcscTerminals.WithoutCache.contextId shouldBe 9L
	}

	test("resetContext reports failure, and leaves the reader cache, when the class has no context field") {
		establishFakeContext()

		PcscContextRecovery(String::class.java.name).resetContext() shouldBe false

		FakePcscTerminals.terminals shouldContainKey "Reader 0"
	}

	test("resetContext reports failure when the class cannot be loaded") {
		PcscContextRecovery("cz.pizavo.omnisign.data.service.MissingPcscTerminals").resetContext() shouldBe false
	}

	test("isStaleContext is true when the top-level message carries SCARD_E_NO_SERVICE") {
		recovery.isStaleContext(CardException("SCARD_E_NO_SERVICE")) shouldBe true
	}

	test("isStaleContext is true when a wrapped cause carries SCARD_E_SERVICE_STOPPED") {
		val error = CardException("list() failed", RuntimeException("SCARD_E_SERVICE_STOPPED"))
		recovery.isStaleContext(error) shouldBe true
	}

	test("isStaleContext is true for SCARD_E_INVALID_HANDLE nested several levels deep") {
		val root = IllegalStateException("SCARD_E_INVALID_HANDLE")
		val mid = RuntimeException("middleware failure", root)
		val top = CardException("list() failed", mid)
		recovery.isStaleContext(top) shouldBe true
	}

	test("isStaleContext is true for WINDOWS_ERROR_INVALID_HANDLE, Windows' answer for a handle it no longer knows") {
		val error = CardException("waitForChange() failed", RuntimeException("WINDOWS_ERROR_INVALID_HANDLE"))
		recovery.isStaleContext(error) shouldBe true
	}

	test("isStaleContext is false for an unrelated smart-card failure") {
		val error = CardException("Mute card", RuntimeException("boom"))
		recovery.isStaleContext(error) shouldBe false
	}

	test("isStaleContext is false and does not throw for a throwable without a message or cause") {
		recovery.isStaleContext(RuntimeException()) shouldBe false
	}

	test("isStaleContext is false for SCARD_E_NO_READERS_AVAILABLE — a healthy empty context, not a stale one") {
		val error = CardException("list() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))
		recovery.isStaleContext(error) shouldBe false
	}

	test("causeChainContains finds the code in a wrapped cause") {
		val error = CardException("waitForChange() failed", RuntimeException("SCARD_E_NO_READERS_AVAILABLE"))
		recovery.causeChainContains(error, PcscContextRecovery.NO_READERS_AVAILABLE) shouldBe true
	}

	test("causeChainContains is false when the code is absent from the whole chain") {
		val error = CardException("list() failed", RuntimeException("SCARD_E_SERVICE_STOPPED"))
		recovery.causeChainContains(error, PcscContextRecovery.NO_READERS_AVAILABLE) shouldBe false
	}

	test("NO_READERS_AVAILABLE constant matches the JDK PC/SC return-code token") {
		PcscContextRecovery.NO_READERS_AVAILABLE shouldBe "SCARD_E_NO_READERS_AVAILABLE"
	}
})
