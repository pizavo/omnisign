package cz.pizavo.omnisign.api

import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Clients that send requests to a [DocumentOperationLimiter] in the virtual time of a test, end them and cancel them,
 * one event at a time.
 *
 * After each event, [settle] lets the limiter react and compares the operations that run with those that have to,
 * which this class works out by itself: it stamps the moment each client's wait starts, and gives a free turn to the
 * client with the fewest operations running, then the earliest stamp. It also checks what the rule is there for,
 * whatever the stamps say: no more than [maxConcurrent] operations run, no turn is free while anyone waits, nobody
 * passes over a client with nothing running twice, and the limiter remembers no client that has nothing running or
 * waiting.
 *
 * @param scope The test, whose scheduler runs everything.
 * @param maxConcurrent The limit of the limiter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimulatedClients(private val scope: TestScope, private val maxConcurrent: Int) {

	private val limiter = DocumentOperationLimiter(maxConcurrent, StandardTestDispatcher(scope.testScheduler))

	private val waitStarted = mutableMapOf<ClientKey, Int>()
	private var moment = 0

	private val inOperation = mutableListOf<Request>()
	private val startedSinceSettled = mutableListOf<Request>()
	private val passedOverBy = mutableMapOf<ClientKey, List<ClientKey>>()

	/** The requests that have to be waiting, in the order they came. */
	val waiting = mutableListOf<Request>()

	/** The requests whose operations have to be running, in the order they got their turns. */
	val running = mutableListOf<Request>()

	/**
	 * One request.
	 *
	 * @property client Who sent it.
	 * @property blocking Whether its operation goes on when the call is cancelled, as blocking work does, until it is
	 *   ended, rather than ending with the call.
	 */
	class Request(val client: ClientKey, val blocking: Boolean) {

		/** Completed when the operation is to end, with an exception when it is to fail. */
		val end = CompletableDeferred<Unit>()

		/** Run by the call as soon as the limiter has let go of it, before anything else can run. */
		var onLeft: () -> Unit = {}

		/** The call that carries it out. */
		lateinit var call: Job
	}

	/** Let [client] send a request, whose operation is [blocking]. */
	fun send(client: ClientKey, blocking: Boolean = true): Request {
		val request = Request(client, blocking)
		request.call = scope.backgroundScope.launch {
			try {
				limiter.execute(client) { operate(request) }
			} catch (_: IOException) {
			} finally {
				request.onLeft()
			}
		}
		if (waiting.none { it.client == client }) startWait(client)
		waiting += request
		giveTurn()
		settle()
		return request
	}

	/** End the operation of [request], which runs: it returns, or throws when [failing]. */
	fun end(request: Request, failing: Boolean = false) {
		if (failing) request.end.completeExceptionally(IOException("Unreadable upload")) else request.end.complete(Unit)
		stop(request)
		giveTurn()
		settle()
	}

	/** Cancel the call of [request], which waits or runs. A blocking operation that runs goes on until it is ended. */
	fun cancel(request: Request) {
		request.call.cancel()
		if (!waiting.remove(request) && !request.blocking) stop(request)
		giveTurn()
		settle()
	}

	/**
	 * End the operation of [request], which runs, and cancel the call that gets its turn once it has got it, but
	 * before its operation starts.
	 */
	fun endAndCancelNext(request: Request) {
		stop(request)
		val next = giveTurn()
		if (next != null) {
			request.onLeft = { next.call.cancel() }
			passedOverBy.remove(next.client)
			stop(next)
			giveTurn()
		}
		request.end.complete(Unit)
		settle()
		if (next != null) startedSinceSettled shouldNotContain next
	}

	/** Let everything that is due happen, then compare what runs with what has to run. */
	private fun settle() {
		startedSinceSettled.clear()
		scope.runCurrent()

		inOperation shouldContainExactlyInAnyOrder running
		inOperation.size shouldBeLessThanOrEqual maxConcurrent
		if (waiting.isNotEmpty()) inOperation.size shouldBe maxConcurrent
		limiter.operationsByClient() shouldBe (running + waiting).groupingBy { it.client }.eachCount()

		val passedOver = waiting.map { it.client }.toSet() - running.map { it.client }.toSet()
		passedOverBy.keys.retainAll(passedOver)
		for (client in passedOver) {
			val by = passedOverBy[client].orEmpty() + startedSinceSettled.map { it.client }
			by.shouldBeUnique()
			passedOverBy[client] = by
		}
	}

	/** The operation of [request]: go on until it is ended, or, unless it is blocking, until the call is cancelled. */
	private suspend fun operate(request: Request) {
		inOperation += request
		startedSinceSettled += request
		try {
			if (request.blocking) withContext(NonCancellable) { request.end.await() } else request.end.await()
		} finally {
			inOperation -= request
		}
	}

	/** Note that the turn of [request] has ended. */
	private fun stop(request: Request) {
		running -= request
		startWait(request.client)
	}

	/** Note that the wait of [client] starts now. */
	private fun startWait(client: ClientKey) {
		waitStarted[client] = moment++
	}

	/** Note who gets the next turn, if one is free and anyone waits, and return the request that gets it. */
	private fun giveTurn(): Request? {
		if (running.size == maxConcurrent) return null
		val next = waiting.distinctBy { it.client }.minWithOrNull(
			compareBy({ first -> running.count { it.client == first.client } }, { waitStarted.getValue(it.client) }),
		) ?: return null
		waiting -= next
		running += next
		startWait(next.client)
		return next
	}
}
