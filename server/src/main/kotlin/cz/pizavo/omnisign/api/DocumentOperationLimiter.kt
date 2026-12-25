package cz.pizavo.omnisign.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs the API's document operations, which read an uploaded file and have DSS validate, sign,
 * extend or inspect it, on [Dispatchers.IO], at most [maxConcurrent] at a time, and shares the turns
 * out among the clients that ask for them.
 *
 * Ktor's Netty engine runs calls on a few call threads, by default one per processor, and pins each
 * connection to one of them. A document operation blocks the thread it runs on while DSS parses the
 * PDF and fetches revocation data, issuer certificates and timestamps over the network. On a call
 * thread, it would stall every other call pinned to that thread until it finished, health checks
 * and session refreshes included.
 *
 * [Dispatchers.IO] has threads to spare for blocking work, but it would lift the bound that the call
 * threads used to set on how many operations run at once, and each operation holds its document, of
 * up to `maxFileSize`, and what DSS builds from it in memory. The operations are therefore held to
 * [maxConcurrent]; any further ones wait, suspended, for a turn, with their uploads still on disk. How
 * many there can be is up to the [DocumentRequestPlaces].
 *
 * A free turn goes to the waiting client with the fewest operations running, and among equals to the
 * one that has waited longest, whose requests take its turns in the order they came. A client's wait
 * starts anew whenever it gets a turn or one of its operations ends. Counted from the arrival of its
 * oldest request instead, a client with a long queue would always come before a later one. A client
 * that has nothing running is therefore passed over at most once by each client that began to wait
 * before it, and by none that came later, however many requests the others have waiting. While nobody
 * else waits, one client may take every turn.
 *
 * @param maxConcurrent The most document operations that run at once; at least 1.
 * @param dispatcher Where the operations run; tests pass one that runs in virtual time.
 */
class DocumentOperationLimiter(
	private val maxConcurrent: Int,
	private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

	init {
		require(maxConcurrent >= 1) { "At least one document operation must be allowed to run, not $maxConcurrent" }
	}

	private val lock = Any()

	/**
	 * The operations of every client that has one running or waiting, guarded by [lock]. The map keeps the order in
	 * which its entries were put in, and [startWaitAnew] puts a client in again, so of the clients that wait, the
	 * one that has waited longest comes first.
	 */
	private val clients = LinkedHashMap<ClientKey, ClientOperations>()

	/**
	 * Run [operation] on [Dispatchers.IO] when it is [client]'s turn, and return its result.
	 *
	 * Read the upload inside [operation], so that a request waiting for its turn holds no document in
	 * memory, and respond outside it, so that a slow client cannot keep other requests waiting.
	 *
	 * A call that is cancelled while it waits gives up its place, and one cancelled just as it gets its
	 * turn passes the turn on. An operation cancelled while it runs keeps its turn until its blocking
	 * work has ended, since it holds its document in memory until then.
	 *
	 * @param client Whom the operation counts against (see [clientKey]).
	 * @param operation The blocking work: reading the upload and running the use case on it.
	 * @return What [operation] returns.
	 */
	suspend fun <T> execute(client: ClientKey, operation: suspend () -> T): T {
		val turn = CompletableDeferred<Unit>()
		join(client, turn)?.complete(Unit)
		try {
			turn.await()
			return withContext(dispatcher) { operation() }
		} finally {
			leave(client, turn)?.complete(Unit)
		}
	}

	/** How many operations each client has, running and waiting together. A client that has none is not listed. */
	internal fun operationsByClient(): Map<ClientKey, Int> =
		synchronized(lock) { clients.mapValues { (_, operations) -> operations.running + operations.waiting.size } }

	/**
	 * Let [client] wait for [turn].
	 *
	 * @return The turn that has come with it, to be completed, or `null` when none is free.
	 */
	private fun join(client: ClientKey, turn: CompletableDeferred<Unit>): CompletableDeferred<Unit>? =
		synchronized(lock) {
			val operations = clients.getOrPut(client) { ClientOperations() }
			if (operations.waiting.isEmpty()) startWaitAnew(client, operations)
			operations.waiting.addLast(turn)
			takeNextTurn()
		}

	/**
	 * End [turn] of [client], or give up its place when it has not come yet.
	 *
	 * @return The turn that comes next, to be completed, or `null` when none is free or nobody waits.
	 */
	private fun leave(client: ClientKey, turn: CompletableDeferred<Unit>): CompletableDeferred<Unit>? =
		synchronized(lock) {
			val operations = clients.getValue(client)
			if (!operations.waiting.remove(turn)) {
				operations.running--
				startWaitAnew(client, operations)
			}
			if (operations.running == 0 && operations.waiting.isEmpty()) clients.remove(client)
			takeNextTurn()
		}

	/**
	 * Take the next turn out of its client's queue and count it as running, unless [maxConcurrent] operations run
	 * already or nobody waits. A change frees one turn at most, so one call after each keeps every turn in use.
	 * Called with [lock] held.
	 */
	private fun takeNextTurn(): CompletableDeferred<Unit>? {
		if (clients.values.sumOf { it.running } >= maxConcurrent) return null
		val (client, operations) = clients.entries
			.filter { (_, operations) -> operations.waiting.isNotEmpty() }
			.minByOrNull { (_, operations) -> operations.running }
			?: return null
		operations.running++
		startWaitAnew(client, operations)
		return operations.waiting.removeFirst()
	}

	/** Put [client] behind every other client, as the one whose wait started last. Called with [lock] held. */
	private fun startWaitAnew(client: ClientKey, operations: ClientOperations) {
		clients.remove(client)
		clients[client] = operations
	}

	/** The operations of one client. */
	private class ClientOperations {

		/** The turns its requests wait for, in the order they came. */
		val waiting = ArrayDeque<CompletableDeferred<Unit>>()

		/** How many of its operations have their turn. */
		var running = 0
	}
}
