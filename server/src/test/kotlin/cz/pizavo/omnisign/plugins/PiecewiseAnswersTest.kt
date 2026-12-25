package cz.pizavo.omnisign.plugins

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpResponse
import io.netty.handler.codec.http.HttpContent
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpResponse
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.LastHttpContent

/**
 * Verifies on a channel of its own which answers [PiecewiseAnswers] takes apart, that nothing of them is lost or
 * changed, that they stay in order, and that the bytes of an answer are let go of once it is out or cannot go out.
 */
class PiecewiseAnswersTest : FunSpec({

	/** An answer with a body of [size] bytes, each with the value of its place. */
	fun answer(size: Int): FullHttpResponse {
		val body = Unpooled.wrappedBuffer(ByteArray(size) { it.toByte() })
		val answer = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CREATED, body)
		answer.headers().set(HttpHeaderNames.CONTENT_LENGTH, size).set("X-Name", "value")
		return answer
	}

	/** Everything that has gone out so far. */
	fun EmbeddedChannel.sent(): List<Any> = generateSequence { readOutbound<Any>() }.toList()

	test("a large answer goes out as its head and pieces of 32 KiB, and counts as sent with the last of them") {
		val channel = EmbeddedChannel(PiecewiseAnswers())
		val answer = answer(LARGE_BYTES)
		val body = ByteBufUtil.getBytes(answer.content())
		val done = channel.newPromise()

		channel.write(answer, done)
		done.isDone shouldBe false
		channel.flush()

		val sent = channel.sent()
		val head = sent.first().shouldBeInstanceOf<HttpResponse>()
		(head is FullHttpResponse) shouldBe false
		head.protocolVersion() shouldBe HttpVersion.HTTP_1_1
		head.status() shouldBe HttpResponseStatus.CREATED
		head.headers() shouldBe answer.headers()
		val pieces = sent.drop(1).map { ByteBufUtil.getBytes((it as HttpContent).content()) }
		pieces.map { it.size } shouldContainExactly listOf(PIECE_BYTES, PIECE_BYTES, PIECE_BYTES, 1, 0)
		pieces.reduce(ByteArray::plus) shouldBe body
		sent.last().shouldBeInstanceOf<LastHttpContent>()
		sent.count { it is LastHttpContent } shouldBe 1
		done.isSuccess shouldBe true
		answer.refCnt() shouldBe 0
	}

	test("an answer that is no larger than a piece goes out as it is") {
		val channel = EmbeddedChannel(PiecewiseAnswers())
		val answer = answer(PIECE_BYTES)

		channel.writeAndFlush(answer).isSuccess shouldBe true

		channel.sent().single() shouldBeSameInstanceAs answer
	}

	test("the answers to requests that follow each other stay in their order") {
		val channel = EmbeddedChannel(PiecewiseAnswers())
		val second = answer(1)

		channel.write(answer(LARGE_BYTES))
		channel.write(second)
		channel.flush()

		val sent = channel.sent()
		sent.indexOfFirst { it is LastHttpContent } shouldBe sent.size - 2
		sent.last() shouldBeSameInstanceAs second
	}

	test("an answer that cannot go out any more is let go of") {
		val channel = EmbeddedChannel(PiecewiseAnswers())
		val answer = answer(LARGE_BYTES)
		val done = channel.newPromise()
		channel.write(answer, done)

		channel.close()

		done.isDone shouldBe true
		done.isSuccess shouldBe false
		answer.refCnt() shouldBe 0
	}
}) {
	companion object {

		/** The largest piece an answer goes out in. */
		private const val PIECE_BYTES = 32 * 1024

		/** Size of an answer that takes three whole pieces and one byte. */
		private const val LARGE_BYTES = 3 * PIECE_BYTES + 1
	}
}
