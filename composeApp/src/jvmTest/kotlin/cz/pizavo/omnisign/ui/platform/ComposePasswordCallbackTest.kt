package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread

/**
 * Unit tests for [ComposePasswordCallback]: prompts asked for at once are shown one after another, each caller gets
 * the answer given to its own prompt, exactly as it was given, none stays shown once answered, and an answer to a
 * prompt already answered reaches no other.
 *
 * The callback blocks the thread that asks, as it blocks the signing layer's, so each prompt is asked for on a
 * thread of its own, and every wait is bounded, so that a callback that never answers fails a test rather than hang
 * it.
 */
class ComposePasswordCallbackTest : FunSpec({

	test("prompts asked for at once are shown one after another, each answered on its own, and none is left shown") {
		val callback = ComposePasswordCallback()
		val first = callback.askOnThread("PIN of card A", "Card A")
		val firstRequest = callback.nextRequest(after = null)
		val second = callback.askOnThread("PIN of card B", "Card B")
		delay(300)

		callback.request.value shouldBeSameInstanceAs firstRequest
		callback.complete(firstRequest, "1111".sensitive())
		withTimeout(5_000) { first.await() } shouldBe "1111".sensitive()

		val secondRequest = callback.nextRequest(after = firstRequest)
		secondRequest.prompt shouldBe LocalizableText.Literal("PIN of card B")
		secondRequest.title shouldBe LocalizableText.Literal("Card B")
		callback.complete(secondRequest, "2222".sensitive())
		withTimeout(5_000) { second.await() } shouldBe "2222".sensitive()
		callback.request.value.shouldBeNull()
	}

	test("an answer to a prompt already answered, as from a second click, reaches no other prompt") {
		val callback = ComposePasswordCallback()
		val first = callback.askOnThread("PIN of card A", "Card A")
		val firstRequest = callback.nextRequest(after = null)
		callback.complete(firstRequest, "1111".sensitive())
		withTimeout(5_000) { first.await() } shouldBe "1111".sensitive()

		val second = callback.askOnThread("PIN of card B", "Card B")
		val secondRequest = callback.nextRequest(after = firstRequest)
		callback.complete(firstRequest, "1111".sensitive())
		delay(300)

		second.isCompleted shouldBe false
		callback.complete(secondRequest, null)
		withTimeout(5_000) { second.await() } shouldBe null
	}

	test("two prompts with the same text are told apart, so that each gets a dialog of its own") {
		val callback = ComposePasswordCallback()
		val first = callback.askOnThread("PIN of card A", "Card A")
		val firstRequest = callback.nextRequest(after = null)
		callback.complete(firstRequest, "1111".sensitive())
		withTimeout(5_000) { first.await() }

		val second = callback.askOnThread("PIN of card A", "Card A")
		val secondRequest = callback.nextRequest(after = firstRequest)

		secondRequest shouldNotBe firstRequest
		callback.complete(secondRequest, "1111".sensitive())
		withTimeout(5_000) { second.await() } shouldBe "1111".sensitive()
	}

	test("the caller gets the exact text of the answer, an empty one told from a cancelled prompt") {
		val callback = ComposePasswordCallback()
		var shown: PasswordDialogRequest? = null
		for (answer in listOf("Řeřicha €", " padded ", "", null)) {
			val asked = callback.askOnThread("Password of the keystore", "Keystore")
			val request = callback.nextRequest(after = shown).also { shown = it }

			callback.complete(request, answer?.sensitive())

			withTimeout(5_000) { asked.await() }?.value shouldBe answer
		}
	}
})

/**
 * Asks for a password on a daemon thread of its own, as the signing layer asks from a thread the callback blocks,
 * and gives the answer once that thread has it.
 */
private fun ComposePasswordCallback.askOnThread(
	prompt: String,
	title: String,
): CompletableDeferred<Sensitive<String>?> {
	val answer = CompletableDeferred<Sensitive<String>?>()
	thread(isDaemon = true) {
		answer.complete(requestPassword(LocalizableText.Literal(prompt), LocalizableText.Literal(title)))
	}
	return answer
}

/**
 * The first prompt the callback shows that is not [after], waited for at most five seconds.
 */
private suspend fun ComposePasswordCallback.nextRequest(after: PasswordDialogRequest?): PasswordDialogRequest =
	withTimeout(5_000) { request.filterNotNull().first { it !== after } }
