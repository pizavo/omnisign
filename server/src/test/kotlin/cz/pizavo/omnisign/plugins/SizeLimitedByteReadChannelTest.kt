package cz.pizavo.omnisign.plugins

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [SizeLimitedByteReadChannel] passes the bytes of a body on up to its limit, and that the body behind
 * it stays open, for whoever discards the rest, when the limit is exceeded or its reader cancels it.
 */
class SizeLimitedByteReadChannelTest : FunSpec({

	val timeout = 10.seconds

	/** A body with [bytes] in it of which more may come. */
	suspend fun bodyWith(vararg bytes: Byte): ByteChannel = ByteChannel().apply {
		writeByteArray(bytes)
		flush()
	}

	test("a body as long as the limit passes whole, and ends where it ends").config(timeout = timeout) {
		val body = bodyWith(1, 2, 3)
		val limited = SizeLimitedByteReadChannel(body, maxBytes = 3)

		limited.readByteArray(2) shouldBe byteArrayOf(1, 2)
		limited.isClosedForRead shouldBe false
		body.flushAndClose()
		limited.isClosedForRead shouldBe false
		limited.readByteArray(1) shouldBe byteArrayOf(3)

		limited.readAvailable(ByteArray(1)) shouldBe -1
		limited.isClosedForRead shouldBe true
		limited.closedCause shouldBe null
	}

	test("a body that fails, fails its reader").config(timeout = timeout) {
		val body = bodyWith()
		val limited = SizeLimitedByteReadChannel(body, maxBytes = 3)
		val gone = IOException("gone")

		body.cancel(gone)

		limited.closedCause.shouldBeInstanceOf<IOException>().message shouldBe "gone"
		shouldThrow<IOException> { limited.readByteArray(1) }
	}

	test("one byte more than the limit fails every read, and leaves the body open").config(timeout = timeout) {
		val body = bodyWith(1, 2, 3, 4)
		val limited = SizeLimitedByteReadChannel(body, maxBytes = 3)

		repeat(2) { shouldThrow<PayloadTooLargeException> { limited.readByteArray(1) } }

		limited.isClosedForRead shouldBe true
		limited.closedCause.shouldBeInstanceOf<PayloadTooLargeException>()
		limited.cancel(IOException("no more"))
		limited.closedCause.shouldBeInstanceOf<PayloadTooLargeException>()
		body.shouldGoOn()
	}

	test("a reader that cancels it reads no more, and leaves the body open").config(timeout = timeout) {
		val body = bodyWith(1, 2, 3)
		val limited = SizeLimitedByteReadChannel(body, maxBytes = 10)
		limited.readByteArray(1) shouldBe byteArrayOf(1)
		val cause = IOException("no more")

		limited.cancel(cause)

		limited.isClosedForRead shouldBe true
		limited.closedCause shouldBeSameInstanceAs cause
		shouldThrow<IOException> { limited.readByteArray(1) }.message shouldBe "no more"
		body.shouldGoOn()
	}

	test("a reader that cancels it without a cause finds one").config(timeout = timeout) {
		val body = bodyWith(1)
		val limited = SizeLimitedByteReadChannel(body, maxBytes = 10)

		limited.cancel(null)

		limited.closedCause.shouldBeInstanceOf<IOException>().message shouldBe "The request body was cancelled"
		body.shouldGoOn()
	}
}) {
	companion object {

		/** Check that this body is open, and that another byte can arrive and be read after those that wait. */
		private suspend fun ByteChannel.shouldGoOn() {
			closedCause shouldBe null
			isClosedForRead shouldBe false
			writeByteArray(byteArrayOf(LAST_BYTE))
			flush()
			while (readByteArray(1).single() != LAST_BYTE) continue
		}

		/** A byte that the bodies of the tests do not begin with. */
		private const val LAST_BYTE: Byte = 9
	}
}
