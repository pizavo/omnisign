package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import javax.smartcardio.CardException

/**
 * Verifies [PcscContextRecovery.isStaleContext] recognises the JDK stale-PC/SC-context
 * signature anywhere in the `cause` chain and rejects unrelated failures, and that
 * [PcscContextRecovery.resetContext] resets the context and empties the reader cache.
 *
 * The reset runs against [FakePcscTerminals], a stand-in with the static members of the
 * JDK's `PCSCTerminals`, so these tests never reach the real smart-card stack.
 */
class PcscContextRecoveryTest : FunSpec({

	val recovery = PcscContextRecovery()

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
