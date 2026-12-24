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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.smartcardio.ATR
import javax.smartcardio.Card
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CardTerminals
import kotlin.io.path.absolutePathString
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies that [Pkcs11PcscCalaisResolver] opens the PC/SC readers anew for every enumeration and
 * for the retry after a stale context is reset, by default through the terminal factories of its
 * [PcscContextRecovery], and that it takes a card's PKCS#11 library from the registered card whose
 * ATR matches the card's under the entry's mask. It gives up on a reader that does not answer in
 * time, or on readers that cannot be listed in time, as every search for tokens waits for it, and it
 * still resolves the cards in the other readers when one hangs or fails. It expands the variables in a
 * registered path, unless a file has that very name, and logs a path once whose variables it cannot expand.
 *
 * The readers and cards are mocks, the registered cards and the function that expands variables are
 * passed in rather than taken from the Calais registry and from Windows, and the one terminal factory
 * built is a [FakeTerminalFactorySpi] of a type only this spec's provider offers, so these tests never
 * reach the real smart-card stack.
 */
class Pkcs11PcscCalaisResolverTest : FunSpec({

	timeout = 30_000

	val libraries = mutableListOf<Path>()

	beforeSpec { Security.addProvider(FakeTerminalFactorySpi.Registration()) }

	afterSpec {
		Security.removeProvider(FakeTerminalFactorySpi.NAME)
		libraries.forEach { it.deleteIfExists() }
	}

	afterEach { unmockkAll() }

	/** The path of a new empty file that stands in for a PKCS#11 library, deleted after the spec. */
	fun library(prefix: String = "omnisign-pkcs11-"): String =
		createTempFile(prefix, ".dll").also { libraries.add(it) }.absolutePathString()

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

	/** A reader named [name] that holds [card], which answers with [atr]. */
	fun readerWithCard(name: String, atr: ByteArray, card: Card = mockk(relaxUnitFun = true)): CardTerminal {
		every { card.atr } returns ATR(atr)
		val reader = mockk<CardTerminal>()
		every { reader.name } returns name
		every { reader.isCardPresent } returns true
		every { reader.connect("*") } returns card
		return reader
	}

	/** A resolver of a card that answers with [atr] in the one reader, among the [cards] registered. */
	fun resolver(
		atr: ByteArray,
		expandVariables: (String) -> String = { error("'$it' holds no variable") },
		cards: () -> Map<String, Map<String, Any>>,
	): Pkcs11PcscCalaisResolver {
		val reader = readerWithCard("Reader 0", atr)
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } returns listOf(reader)
		return Pkcs11PcscCalaisResolver(
			inertRecovery(),
			terminalsProvider = { terminals },
			calaisCards = cards,
			expandVariables = expandVariables,
		)
	}

	/** Resolve the libraries of a card that answers with [atr] in the one reader, among the [cards] registered. */
	fun resolve(atr: ByteArray, cards: () -> Map<String, Map<String, Any>>): List<String> =
		resolver(atr, cards = cards).resolvePkcs11Paths()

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

	test("resolvePkcs11Paths expands the variables in the path registered for a card") {
		val library = library()
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
		val cards = mapOf("Card" to mapOf("ATR" to atr.copyOf(), "Pkcs11Lib" to "%Vendor%.dll"))
		val expand = { path: String -> path.replace("%Vendor%", library.removeSuffix(".dll")) }

		val events = eventsLoggedDuring { resolver(atr, expand) { cards }.resolvePkcs11Paths() shouldBe listOf(library) }

		events.filter { it.level == Level.WARN }.shouldBeEmpty()
	}

	test("resolvePkcs11Paths expands the variables in a path it guesses at too") {
		val library = library()
		val cards = mapOf("Other card" to mapOf("ATR" to byteArrayOf(0x3B, 0x01), "Pkcs11Lib" to "%Vendor%"))

		resolver(byteArrayOf(0x3B, 0x02), { library }) { cards }.resolvePkcs11Paths() shouldBe listOf(library)
	}

	test("resolvePkcs11Paths takes a path that exists as it is written, even when it seems to hold a variable") {
		val library = library("omnisign-%Vendor%-")
		val other = library()
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
		val cards = mapOf("Card" to mapOf("ATR" to atr.copyOf(), "Pkcs11Lib" to library))

		resolver(atr, { other }) { cards }.resolvePkcs11Paths() shouldBe listOf(library)
	}

	listOf(
		"a variable Windows does not know" to { path: String -> path },
		"a path whose variables cannot be expanded" to { _: String -> throw UnsatisfiedLinkError("kernel32") },
	).forEach { (kind, expand) ->
		test("resolvePkcs11Paths leaves $kind as it is, and logs it once however often it looks") {
			val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
			val cards = mapOf("Card" to mapOf("ATR" to atr.copyOf(), "Pkcs11Lib" to "%Unknown%/pkcs11.dll"))
			val resolver = resolver(atr, expand) { cards }

			val events = eventsLoggedDuring { repeat(3) { resolver.resolvePkcs11Paths().shouldBeEmpty() } }

			val warnings = events.filter { it.level == Level.WARN }
			warnings.map { it.formattedMessage }.distinct() shouldBe listOf(
				"pcscCalais: could not expand every variable in '%Unknown%/pkcs11.dll', the library registered for " +
					"'Card'",
				"pcscCalais: reader='Reader 0' atr=3B021450 resolved to '%Unknown%/pkcs11.dll' but the file does not " +
					"exist on disk",
			)
			warnings.count { "could not expand" in it.formattedMessage } shouldBe 1
			warnings.first().throwableProxy?.className shouldBe
				runCatching { expand("") }.exceptionOrNull()?.let { it::class.java.name }
		}
	}

	/** Resolve the library registered for every card in [readers], each of which has 200 milliseconds to answer. */
	fun resolveWithin200Milliseconds(library: String, atr: ByteArray, readers: () -> List<CardTerminal>): List<String> {
		val terminals = mockk<CardTerminals>()
		every { terminals.list() } answers { readers() }
		return Pkcs11PcscCalaisResolver(
			inertRecovery(),
			terminalsProvider = { terminals },
			calaisCards = { mapOf("Card" to mapOf("ATR" to atr.copyOf(), "Pkcs11Lib" to library)) },
			readerTimeout = 200.milliseconds,
			expandVariables = { error("'$it' holds no variable") },
		).resolvePkcs11Paths()
	}

	mapOf<String, CardTerminal.(() -> Unit) -> Unit>(
		"whose card presence cannot be told" to { hang -> every { isCardPresent } answers { hang(); true } },
		"whose card does not connect" to { hang -> every { connect("*") } answers { hang(); mockk() } },
	).forEach { (kind, hangs) ->
		test("resolvePkcs11Paths gives up on a reader $kind, says so, and resolves the cards of the others") {
			val answer = CountDownLatch(1)
			val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
			val library = library()
			val hanging = readerWithCard("Reader 0", atr).apply { hangs { answer.await(10, TimeUnit.SECONDS) } }

			try {
				val events = eventsLoggedDuring {
					resolveWithin200Milliseconds(library, atr) {
						listOf(hanging, readerWithCard("Reader 1", atr))
					} shouldBe listOf(library)
				}

				events.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldBe
					listOf("pcscCalais: reading the card in 'Reader 0' took longer than 200ms; going on without it")
			} finally {
				answer.countDown()
			}
		}
	}

	test("resolvePkcs11Paths gives up on readers that cannot be listed in time, says so, and returns no paths") {
		val answer = CountDownLatch(1)

		try {
			val events = eventsLoggedDuring {
				resolveWithin200Milliseconds(library(), byteArrayOf(0x3B)) {
					answer.await(10, TimeUnit.SECONDS)
					emptyList()
				}.shouldBeEmpty()
			}

			events.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldBe
				listOf("pcscCalais: listing the readers took longer than 200ms; going on without it")
		} finally {
			answer.countDown()
		}
	}

	test("resolvePkcs11Paths logs a registered library that is not on disk, and disconnects the card without a reset") {
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
		val missing = library() + ".missing"
		val card = mockk<Card>(relaxUnitFun = true)

		val events = eventsLoggedDuring {
			resolveWithin200Milliseconds(missing, atr) { listOf(readerWithCard("Reader 0", atr, card)) }.shouldBeEmpty()
		}

		events.filter { it.level == Level.WARN }.map { it.formattedMessage } shouldBe listOf(
			"pcscCalais: reader='Reader 0' atr=3B021450 resolved to '$missing' but the file does not exist on disk",
		)
		verify(exactly = 1) { card.disconnect(false) }
	}

	test("resolvePkcs11Paths logs a reader whose card cannot be read, and resolves the cards of the others") {
		val atr = byteArrayOf(0x3B, 0x02, 0x14, 0x50)
		val library = library()
		val mute = readerWithCard("Reader 0", atr)
		every { mute.connect("*") } throws CardException("SCARD_W_UNRESPONSIVE_CARD")

		val events = eventsLoggedDuring {
			resolveWithin200Milliseconds(library, atr) { listOf(mute, readerWithCard("Reader 1", atr)) } shouldBe
				listOf(library)
		}

		val warning = events.single { it.level == Level.WARN }
		warning.formattedMessage shouldBe "pcscCalais: failed to probe reader 'Reader 0'"
		warning.throwableProxy.className shouldBe CardException::class.java.name
	}
})
