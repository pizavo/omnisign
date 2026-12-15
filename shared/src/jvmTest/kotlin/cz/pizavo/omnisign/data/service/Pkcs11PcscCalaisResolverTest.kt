package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.security.Security
import javax.smartcardio.ATR
import javax.smartcardio.Card
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import kotlin.io.path.absolutePathString
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists

/**
 * Verifies that [Pkcs11PcscCalaisResolver] opens the PC/SC readers anew for every enumeration and
 * for the retry after a stale context is reset, by default through the terminal factories of its
 * [PcscContextRecovery], and that it takes a card's PKCS#11 library from the registered card whose
 * ATR matches the card's under the entry's mask.
 *
 * The readers and cards are mocks, the registered cards are passed in rather than read from the
 * Calais registry, and the one terminal factory built is a [FakeTerminalFactorySpi] of a type only
 * this spec's provider offers, so these tests never reach the real smart-card stack.
 */
class Pkcs11PcscCalaisResolverTest : FunSpec({

	val libraries = mutableListOf<Path>()

	beforeSpec { Security.addProvider(FakeTerminalFactorySpi.Registration()) }

	afterSpec {
		Security.removeProvider(FakeTerminalFactorySpi.NAME)
		libraries.forEach { it.deleteIfExists() }
	}

	afterEach { unmockkAll() }

	/** The path of a new empty file that stands in for a PKCS#11 library, deleted after the spec. */
	fun library(): String = createTempFile("omnisign-pkcs11-", ".dll").also { libraries.add(it) }.absolutePathString()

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

	/** Resolve the libraries of a card that answers with [atr] in the one reader, among the [cards] registered. */
	fun resolve(atr: ByteArray, cards: () -> Map<String, Map<String, Any>>): List<String> {
		val card = mockk<Card>(relaxUnitFun = true)
		every { card.atr } returns ATR(atr)
		val reader = mockk<CardTerminal>()
		every { reader.name } returns "Reader 0"
		every { reader.isCardPresent } returns true
		every { reader.connect("*") } returns card
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		return Pkcs11PcscCalaisResolver(inertRecovery(), terminalsProvider = { terminals }, calaisCards = cards)
			.resolvePkcs11Paths()
	}

	/** Run [block] and return every event the resolver's logger emitted meanwhile, down to INFO. */
	fun eventsLoggedDuring(block: () -> Unit): List<ILoggingEvent> {
		val logbackLogger = LoggerFactory.getLogger(Pkcs11PcscCalaisResolver::class.java.name) as Logger
		val previousLevel = logbackLogger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		logbackLogger.level = Level.INFO
		try {
			block()
		} finally {
			logbackLogger.level = previousLevel
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.toList()
	}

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
		val resolver = Pkcs11PcscCalaisResolver(inertRecovery(), terminalsProvider = {
			opened++
			terminals
		})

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

		Pkcs11PcscCalaisResolver(recovery, terminalsProvider = { opened.removeFirst() })
			.resolvePkcs11Paths()
			.shouldBeEmpty()

		verify(exactly = 1) { recovery.resetContext() }
		verify { reader.isCardPresent }
	}

	test("resolvePkcs11Paths returns no paths, and resets nothing, while the PC/SC stack is unreachable") {
		val recovery = spyk(inertRecovery())

		Pkcs11PcscCalaisResolver(recovery, terminalsProvider = { null }).resolvePkcs11Paths().shouldBeEmpty()

		verify(exactly = 0) { recovery.resetContext() }
	}

	test("resolvePkcs11Paths takes the library of the registered card whose ATR matches the card's under its mask") {
		val family = library()
		val atr = byteArrayOf(0x3B, 0x7F, 0x96.toByte(), 0x00, 0x00, 0x80.toByte(), 0x31, 0x12)
		val cards = mapOf(
			"Shorter card" to mapOf("ATR" to atr.copyOf(7), "ATRMask" to ByteArray(7) { -1 }, "Pkcs11Lib" to library()),
			"Card family" to mapOf(
				"ATR" to atr.copyOf().also { it[7] = 0 },
				"ATRMask" to byteArrayOf(-1, -1, -1, -1, -1, -1, -1, 0),
				"Pkcs11Lib" to family,
			),
		)

		val events = eventsLoggedDuring { resolve(atr) { cards } shouldBe listOf(family) }

		events.map { it.level to it.formattedMessage } shouldContain (
			Level.INFO to "pcscCalais: atr=3B7F960000803112 matches the registered card 'Card family'"
		)
	}

	test("resolvePkcs11Paths takes, among entries without a mask, only the one whose ATR is equal in every byte") {
		val exact = library()
		val atr = byteArrayOf(0x3B, 0x6E, 0x00, 0x00, 0x80.toByte(), 0x31, 0x80.toByte(), 0x66)
		val cards = mapOf(
			"Near miss" to mapOf("ATR" to atr.copyOf().also { it[7] = 0x67 }, "Pkcs11Lib" to library()),
			"Exact" to mapOf("ATR" to atr.copyOf(), "Pkcs11Lib" to exact),
		)

		resolve(atr) { cards } shouldBe listOf(exact)
	}

	test("resolvePkcs11Paths never takes the Crypto Provider of a registered card for its library") {
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
		val cards = mapOf("Minidriver card" to mapOf("ATR" to atr.copyOf(), "Crypto Provider" to library()))

		resolve(atr) { cards }.shouldBeEmpty()
	}

	test("resolvePkcs11Paths logs a guess at the first registered library on disk when no registered card matches") {
		val guessed = library()
		val atr = byteArrayOf(0x3B, 0x8F.toByte(), 0x80.toByte(), 0x01)
		val cards = mapOf(
			"Uninstalled" to mapOf("ATR" to byteArrayOf(0x3B, 0x01), "Pkcs11Lib" to "$guessed.missing"),
			"Other vendor" to mapOf("ATR" to byteArrayOf(0x3B, 0x02), "Pkcs11Lib" to guessed),
			"Malformed mask" to mapOf("ATR" to atr.copyOf(), "ATRMask" to ByteArray(5), "Pkcs11Lib" to library()),
		)

		val events = eventsLoggedDuring { resolve(atr) { cards } shouldBe listOf(guessed) }

		events.map { it.level to it.formattedMessage } shouldContain (
			Level.INFO to "pcscCalais: atr=3B8F8001 matches no registered card; guessing '$guessed', the PKCS#11 " +
				"library registered for 'Other vendor'"
		)
	}

	test("resolvePkcs11Paths logs a Calais registry it cannot read, and resolves the card to no library") {
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)

		val events = eventsLoggedDuring { resolve(atr) { error("Access is denied.") }.shouldBeEmpty() }

		events.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldBe listOf(
			"pcscCalais: could not read the Calais registry",
			"pcscCalais: reader='Reader 0' atr=3B021450 - no matching Pkcs11Lib in Calais registry",
		)
	}
})
