package cz.pizavo.omnisign.plugins

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2Headers
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2ResetFrame

/**
 * Verifies [Http2BodyGate] on a channel of its own: when it asks for more of a body and when it does not, what it
 * counts, and what the handler behind it gets.
 */
class Http2BodyGateTest : FunSpec({

	/** What the gate asks of the channel, in the order it does. */
	val asked = mutableListOf<String>()

	/** What the handler behind the gate got. */
	val passedOn = mutableListOf<Any>()

	/** Stands between the channel and the gate. */
	class Requests : ChannelOutboundHandlerAdapter() {

		override fun read(ctx: ChannelHandlerContext) {
			asked += "read"
		}

		override fun flush(ctx: ChannelHandlerContext) {
			asked += "flush"
		}
	}

	/** Stands behind the gate, as Ktor does. */
	class Reader : ChannelInboundHandlerAdapter() {

		override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
			passedOn += msg
		}

		override fun channelInactive(ctx: ChannelHandlerContext) {
			passedOn += "inactive"
		}
	}

	/** A channel with the gate that reads only when it is told to. */
	fun channel(): EmbeddedChannel {
		val channel = EmbeddedChannel(Requests(), Http2BodyGate(), Reader())
		channel.config().isAutoRead = false
		channel.runPendingTasks()
		asked.clear()
		passedOn.clear()
		return channel
	}

	/** Let a frame with [size] bytes arrive. */
	fun EmbeddedChannel.receive(size: Int) {
		pipeline().fireChannelRead(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(ByteArray(size))))
	}

	/** Let go of the oldest frame that was passed on, as Ktor does once its bytes are with the reader. */
	fun EmbeddedChannel.passOne() {
		(passedOn.removeFirst() as Http2DataFrame).release()
		runPendingTasks()
	}

	test("it asks for more while less than 64 KiB wait, and holds back once as much does") {
		val channel = channel()
		channel.receive(65_279)
		channel.read()
		asked shouldContainExactly listOf("read")
		channel.passOne()
		asked shouldContainExactly listOf("read")

		channel.receive(65_280)
		channel.read()

		asked shouldContainExactly listOf("read")
	}

	test("it asks for what it held back as soon as less waits, once, and sends the message about it off") {
		val channel = channel()
		repeat(5) { channel.receive(32 * 1024 - 256) }
		channel.read()
		repeat(3) { channel.passOne() }
		asked.shouldBeEmpty()

		channel.passOne()
		asked shouldContainExactly listOf("read", "flush")

		channel.passOne()
		asked shouldContainExactly listOf("read", "flush")
	}

	test("a body in tiny frames is held back too, long before their bytes make 64 KiB") {
		val channel = channel()
		repeat(255) { channel.receive(1) }
		channel.read()
		asked shouldContainExactly listOf("read")

		channel.receive(1)
		channel.read()

		asked shouldContainExactly listOf("read")
	}

	test("a frame arrives as it is, and counts until it is let go of, whatever is called on it before") {
		val channel = channel()
		val frame = DefaultHttp2DataFrame(Unpooled.wrappedBuffer(ByteArray(64 * 1024) { it.toByte() }), true)
		channel.pipeline().fireChannelRead(frame)
		channel.read()

		val passed = passedOn.single().shouldBeInstanceOf<Http2DataFrame>()
		passed.touch() shouldBeSameInstanceAs passed
		passed.touch("hint") shouldBeSameInstanceAs passed
		passed.retain() shouldBeSameInstanceAs passed
		passed.retain(1) shouldBeSameInstanceAs passed
		frame.refCnt() shouldBe 3
		passed.release(2) shouldBe false
		passed.content().readableBytes() shouldBe 64 * 1024
		passed.isEndStream shouldBe true
		asked.shouldBeEmpty()

		frame.retain()
		passed.release() shouldBe false
		channel.runPendingTasks()

		asked shouldContainExactly listOf("read", "flush")
		passed.release() shouldBe true
		frame.refCnt() shouldBe 0
	}

	test("anything that is no piece of the body passes as it is") {
		val channel = channel()
		val head = DefaultHttp2HeadersFrame(DefaultHttp2Headers())

		channel.pipeline().fireChannelRead(head)

		passedOn.single() shouldBeSameInstanceAs head
	}

	test("the handler behind it hears that the stream has closed as the end of the body, and before it closes") {
		val channel = channel()

		channel.close()

		passedOn.size shouldBe 2
		passedOn[0].shouldBeInstanceOf<Http2ResetFrame>().errorCode() shouldBe Http2Error.NO_ERROR.code()
		passedOn[1] shouldBe "inactive"
	}
})
