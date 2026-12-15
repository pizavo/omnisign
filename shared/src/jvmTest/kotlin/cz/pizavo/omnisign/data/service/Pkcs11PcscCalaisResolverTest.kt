package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import java.security.Security
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals

/**
 * Verifies that [Pkcs11PcscCalaisResolver] opens the PC/SC readers anew for every enumeration and
 * for the retry after a stale context is reset, by default through the terminal factories of its
 * [PcscContextRecovery].
 *
 * The readers are mocks without a card, so the resolver never reads the Calais registry, and the
 * one terminal factory built is a [FakeTerminalFactorySpi] of a type only this spec's provider
 * offers, so these tests never reach the real smart-card stack.
 */
class Pkcs11PcscCalaisResolverTest : FunSpec({

	beforeSpec { Security.addProvider(FakeTerminalFactorySpi.Registration()) }

	afterSpec { Security.removeProvider(FakeTerminalFactorySpi.NAME) }

	afterEach { unmockkAll() }

	/** A reader named [name] without a card, which the resolver lists but never connects to. */
	fun emptyReader(name: String): CardTerminal = mockk<CardTerminal>().also {
		every { it.name } returns name
		every { it.isCardPresent } returns false
	}

	/**
	 * A recovery that classifies failures as the real one does but reaches neither the JDK's
	 * context nor its terminal factories: its reset finds no class, and no provider offers its
	 * terminal type.
	 */
	fun inertRecovery() = PcscContextRecovery(
		terminalsClassName = "cz.pizavo.omnisign.data.service.MissingPcscTerminals",
		terminalType = "OmniSign-None",
	)

	test("resolvePkcs11Paths opens the readers through a terminal factory of its recovery by default") {
		val reader = emptyReader("Reader 0")
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		FakeTerminalFactorySpi.terminals = terminals
		FakeTerminalFactorySpi.failure = null

		Pkcs11PcscCalaisResolver(PcscContextRecovery(terminalType = FakeTerminalFactorySpi.TYPE))
			.resolvePkcs11Paths()
			.shouldBeEmpty()

		verify { reader.isCardPresent }
	}

	test("resolvePkcs11Paths opens the readers anew on every call") {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(emptyReader("Reader 0"))
		var opened = 0
		val resolver = Pkcs11PcscCalaisResolver(inertRecovery()) {
			opened++
			terminals
		}

		resolver.resolvePkcs11Paths().shouldBeEmpty()
		resolver.resolvePkcs11Paths().shouldBeEmpty()

		opened shouldBe 2
	}

	test("resolvePkcs11Paths lists the readers of newly opened terminals after a stale context is reset") {
		val stale = mockk<CardTerminals>()
		every { stale.list() } throws CardException("list() failed", RuntimeException("SCARD_E_SERVICE_STOPPED"))
		val reader = emptyReader("Reader 0")
		val reopened = mockk<CardTerminals>()
		every { reopened.list() } returns listOf(reader)
		val recovery = spyk(inertRecovery())
		every { recovery.resetContext() } returns true
		val opened = ArrayDeque(listOf(stale, reopened))

		Pkcs11PcscCalaisResolver(recovery) { opened.removeFirst() }.resolvePkcs11Paths().shouldBeEmpty()

		verify(exactly = 1) { recovery.resetContext() }
		verify { reader.isCardPresent }
	}

	test("resolvePkcs11Paths returns no paths, and resets nothing, while the PC/SC stack is unreachable") {
		val recovery = spyk(inertRecovery())

		Pkcs11PcscCalaisResolver(recovery) { null }.resolvePkcs11Paths().shouldBeEmpty()

		verify(exactly = 0) { recovery.resetContext() }
	}
})
