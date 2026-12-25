package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.api.exception.ServerBusyException
import cz.pizavo.omnisign.api.exception.TooManyDocumentRequestsException
import cz.pizavo.omnisign.config.DocumentRequestsConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [DocumentRequestPlaces]: that one client holds no more places than it may and all together no more than
 * there are, whom a refusal blames, and that a place comes back however its request ends.
 */
class DocumentRequestPlacesTest : FunSpec({

	val alice = ClientKey.User(providerName = "university", userId = "alice")
	val bob = ClientKey.User(providerName = "university", userId = "bob")
	val carol = ClientKey.User(providerName = "university", userId = "carol")

	/** Let [client] hold [count] places until the returned requests are cancelled. */
	fun CoroutineScope.occupy(places: DocumentRequestPlaces, client: ClientKey, count: Int): List<Job> = List(count) {
		launch(start = CoroutineStart.UNDISPATCHED) { places.hold(client) { awaitCancellation() } }
	}

	test("a client gets as many places as it may hold, and another client still gets one") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 5, perClient = 2))
		coroutineScope {
			val held = occupy(places, alice, 2)

			val refusal = shouldThrow<TooManyDocumentRequestsException> { places.hold(alice) { "taken" } }

			refusal.limit shouldBe 2
			places.hold(bob) { "taken" } shouldBe "taken"
			places.placesByClient() shouldBe mapOf(alice to 2)
			held.forEach { it.cancel() }
		}
	}

	test("nobody gets a place while all clients together hold every one") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 3, perClient = 2))
		coroutineScope {
			val held = occupy(places, alice, 2) + occupy(places, bob, 1)

			shouldThrow<ServerBusyException> { places.hold(bob) { "taken" } }
			shouldThrow<ServerBusyException> { places.hold(carol) { "taken" } }

			places.placesByClient() shouldBe mapOf(alice to 2, bob to 1)
			held.forEach { it.cancel() }
		}
	}

	test("a client that holds all it may hears of its own limit, even when every place is taken") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 2, perClient = 2))
		coroutineScope {
			val held = occupy(places, alice, 2)

			shouldThrow<TooManyDocumentRequestsException> { places.hold(alice) { "taken" } }

			held.forEach { it.cancel() }
		}
	}

	test("a place comes back when its request is answered, fails or is cancelled") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 1))

		places.hold(alice) { places.placesByClient() } shouldBe mapOf(alice to 1)
		places.placesByClient() shouldBe emptyMap()

		shouldThrow<IllegalStateException> { places.hold(alice) { error("failed") } }
		places.placesByClient() shouldBe emptyMap()

		coroutineScope { occupy(places, alice, 1).single().cancelAndJoin() }
		places.placesByClient() shouldBe emptyMap()
	}

	test("a place whose answer is still on its way to the client comes back once that has ended too") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 3))
		val held = mapOf(alice to 1)

		val answer = Job()
		places.hold(alice, answer) { "answered" } shouldBe "answered"
		places.placesByClient() shouldBe held
		answer.complete()
		places.placesByClient() shouldBe emptyMap()

		val refusal = Job()
		shouldThrow<IllegalStateException> { places.hold(alice, refusal) { error("failed") } }
		places.placesByClient() shouldBe held
		refusal.complete()
		places.placesByClient() shouldBe emptyMap()

		val early = Job()
		places.hold(alice, early) {
			early.complete()
			places.placesByClient()
		} shouldBe held
		places.placesByClient() shouldBe emptyMap()
	}

	test("a client gets a place again as soon as one of its others comes back") {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 4, perClient = 2))
		coroutineScope {
			val (first, second) = occupy(places, alice, 2)

			first.cancelAndJoin()

			places.placesByClient() shouldBe mapOf(alice to 1)
			places.hold(alice) { places.placesByClient() } shouldBe mapOf(alice to 2)
			second.cancel()
		}
	}

	test("requests from many threads at once never hold more places than there are").config(timeout = 30.seconds) {
		val places = DocumentRequestPlaces(DocumentRequestsConfig(total = 5, perClient = 3))
		val start = CompletableDeferred<Unit>()
		val held = AtomicInteger()
		withContext(Dispatchers.Default) {
			repeat(2_000) { number ->
				launch {
					start.await()
					runCatching {
						places.hold(if (number % 2 == 0) alice else bob) {
							held.incrementAndGet() shouldBeInRange 1..5
							places.placesByClient().values.forEach { it shouldBeInRange 1..3 }
							yield()
							held.decrementAndGet()
						}
					}.onFailure { failure ->
						val refused = failure is TooManyDocumentRequestsException || failure is ServerBusyException
						if (!refused) throw failure
					}
				}
			}
			start.complete(Unit)
		}
		places.placesByClient() shouldBe emptyMap()
	}
})
