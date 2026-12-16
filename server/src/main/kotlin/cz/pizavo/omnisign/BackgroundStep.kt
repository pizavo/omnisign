package cz.pizavo.omnisign

import kotlinx.coroutines.CancellationException

/**
 * Run [block], a step of one of the server's background jobs, and hand an exception it fails with to
 * [onFailure], which reports it, so that the failure ends the step rather than the server.
 *
 * A [CancellationException] is no failure: it is how the job learns that the server is stopping. It is
 * thrown on rather than reported, so the job ends quietly at once, as structured cancellation expects,
 * instead of logging a warning and carrying on after the step.
 *
 * @param onFailure Reports the exception [block] failed with.
 * @param block The step.
 */
internal suspend fun runBackgroundStep(onFailure: (Exception) -> Unit, block: suspend () -> Unit) {
	try {
		block()
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		onFailure(e)
	}
}
