package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.exception.RequestTooSlowException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Verifies that [TimeLimitedByteReadChannel] lets nobody wait for a body longer than its limit, however steadily bytes
 * arrive, that what has arrived by then is not lost, and that the body behind it stays open for whoever discards the
 * rest.
 */
class TimeLimitedByteReadChannelTest : FunSpec({

	val timeout = 10.seconds
	val limit = 300.milliseconds

	/** Send [bytes] so that a reader sees them. */
	suspend fun ByteChannel.send(vararg bytes: Byte) {
		writeByteArray(bytes)
		flush()
	}

	test("a body that ends in time arrives whole, and its reader waits for each part").config(timeout = timeout) {
		val body = ByteChannel()
		val limited = TimeLimitedByteReadChannel(body, timeout)

		coroutineScope {
			launch {
				body.send(1, 2)
				delay(50.milliseconds)
				body.send(3)
				body.flushAndClose()
			}
			limited.toByteArray() shouldBe byteArrayOf(1, 2, 3)
		}

		limited.isClosedForRead shouldBe true
		limited.closedCause shouldBe null
	}

	test("a body that stops fails its reader once the limit is over, and stays open").config(timeout = timeout) {
		val body = ByteChannel()
		val limited = TimeLimitedByteReadChannel(body, limit)
		val started = TimeSource.Monotonic.markNow()
		body.send(1)

		shouldThrow<RequestTooSlowException> { limited.toByteArray() }

		started.elapsedNow() shouldBeGreaterThanOrEqualTo limit
		body.closedCause shouldBe null
		body.send(2)
		body.readByteArray(1) shouldBe byteArrayOf(2)
	}

	test("a body that goes on arriving a byte at a time fails its reader just as well").config(timeout = timeout) {
		val body = ByteChannel()
		val limited = TimeLimitedByteReadChannel(body, limit)
		val started = TimeSource.Monotonic.markNow()

		coroutineScope {
			val sending = launch {
				while (isActive) {
					body.send(1)
					delay(limit / 10)
				}
			}
			shouldThrow<RequestTooSlowException> { limited.toByteArray() }
			started.elapsedNow() shouldBeGreaterThanOrEqualTo limit
			started.elapsedNow() shouldBeLessThan timeout
			sending.cancelAndJoin()
		}
	}

	test("what has arrived is read after the limit too, and every wait for more fails").config(timeout = timeout) {
		val body = ByteChannel()
		body.send(1, 2, 3)
		val limited = TimeLimitedByteReadChannel(body, Duration.ZERO)

		limited.readByteArray(3) shouldBe byteArrayOf(1, 2, 3)

		repeat(2) { shouldThrow<RequestTooSlowException> { limited.awaitContent() } }
	}

	test("a body that has ended ends for a reader that comes after the limit").config(timeout = timeout) {
		val body = ByteChannel()
		body.send(1, 2, 3)
		body.flushAndClose()
		val limited = TimeLimitedByteReadChannel(body, Duration.ZERO)

		limited.readByteArray(3) shouldBe byteArrayOf(1, 2, 3)

		limited.awaitContent() shouldBe false
		limited.isClosedForRead shouldBe true
	}

	test("a body that fails, fails its reader with the same reason").config(timeout = timeout) {
		val body = ByteChannel()
		val limited = TimeLimitedByteReadChannel(body, timeout)

		body.cancel(IOException("gone"))

		shouldThrow<IOException> { limited.toByteArray() }.message shouldBe "gone"
	}
})
