package cz.pizavo.omnisign.plugins

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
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
import io.netty.handler.codec.http2.DefaultHttp2PriorityFrame
import io.netty.handler.codec.http2.DefaultHttp2UnknownFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2Flags
import io.netty.handler.codec.http2.Http2ResetFrame
import io.netty.handler.codec.http2.Http2WindowUpdateFrame
import kotlin.random.Random

/**
 * Verifies [Http2BodyGate] on a channel of its own: when it opens the client's window and by how much, what it keeps
 * of a body until the handler behind it can take it, and what that handler gets.
 */
class Http2BodyGateTest : FunSpec({

	/** What the gate asks of the channel beside opening the window, in the order it does. */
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
			ctx.flush()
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

	/** A channel that reads only when it is told to, with the gate added once it is open. */
	fun channel(): EmbeddedChannel {
		val channel = EmbeddedChannel(Requests(), Reader())
		channel.config().isAutoRead = false
		channel.runPendingTasks()
		asked.clear()
		passedOn.clear()
		channel.pipeline().addBefore(channel.pipeline().context(Reader::class.java).name(), null, Http2BodyGate())
		return channel
	}

	/** Let a frame with [bytes] arrive, and check that the gate keeps no hold of it. */
	fun EmbeddedChannel.receive(vararg bytes: Byte, last: Boolean = false, padding: Int = 0) {
		val content = Unpooled.buffer().writeBytes(bytes)
		pipeline().fireChannelRead(DefaultHttp2DataFrame(content, last, padding))
		content.refCnt() shouldBe 0
	}

	/** The bytes of the oldest piece that was passed on, of which the gate hears then that it has been taken. */
	fun EmbeddedChannel.takePiece(): List<Byte> {
		val piece = passedOn.removeFirst().shouldBeInstanceOf<Http2DataFrame>()
		val bytes = ByteArray(piece.content().readableBytes()).also { piece.content().readBytes(it) }
		piece.release() shouldBe true
		runPendingTasks()
		return bytes.toList()
	}

	/** By how much the gate has opened the window since the last call, or `null` if it has not. */
	fun EmbeddedChannel.opened(): Int? = readOutbound<Http2WindowUpdateFrame>()?.windowSizeIncrement()

	test("before it takes the window over, it lets Netty open it for what came earlier, and sends that off") {
		channel()

		asked shouldContainExactly listOf("read", "flush")
	}

	test("the window opens for a piece once it has been taken, and what comes meanwhile waits for that") {
		val channel = channel()

		channel.receive(1, 2, 3)
		channel.receive(4, 5)
		channel.receive(6)

		passedOn.size shouldBe 1
		channel.opened().shouldBeNull()
		channel.takePiece() shouldBe listOf<Byte>(1, 2, 3)
		channel.opened() shouldBe 3
		channel.opened().shouldBeNull()
		channel.takePiece() shouldBe listOf<Byte>(4, 5, 6)
		channel.opened() shouldBe 3
		passedOn.shouldBeEmpty()

		channel.receive(7)
		channel.takePiece() shouldBe listOf<Byte>(7)
		channel.opened() shouldBe 1
	}

	test("as many frames as the window has bytes wait as one piece, without the buffers they came in") {
		val channel = channel()
		val bytes = Random(1).nextBytes(65_535)

		bytes.forEach { channel.receive(it) }

		passedOn.size shouldBe 1
		channel.takePiece() shouldBe bytes.take(1)
		passedOn.size shouldBe 1
		channel.takePiece() shouldBe bytes.drop(1)
		channel.opened() shouldBe 1
		channel.opened() shouldBe 65_534
	}

	test("the window opens at once for padding, which nobody reads") {
		val channel = channel()

		channel.receive(1, padding = 100)
		channel.opened() shouldBe 100

		channel.receive(padding = 50)
		channel.opened() shouldBe 50
		channel.takePiece() shouldBe listOf<Byte>(1)
		passedOn.shouldBeEmpty()
	}

	test("the end of the body comes with the last of its bytes, or alone when they have been taken") {
		val channel = channel()
		channel.receive(1)
		channel.receive(2, last = true)

		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe false
		channel.takePiece()
		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe true
		channel.takePiece() shouldBe listOf<Byte>(2)
		passedOn.shouldBeEmpty()

		val other = channel()
		other.receive(1)
		other.takePiece()
		other.receive(last = true)
		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe true
		other.takePiece() shouldBe emptyList()
		passedOn.shouldBeEmpty()
	}

	test("trailers are the end of the body, and go no further") {
		val channel = channel()
		channel.receive(1)

		channel.pipeline().fireChannelRead(DefaultHttp2HeadersFrame(DefaultHttp2Headers().add("name", "value"), true))

		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe false
		channel.takePiece() shouldBe listOf<Byte>(1)
		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe true
		channel.takePiece() shouldBe emptyList()
		passedOn.shouldBeEmpty()

		val other = channel()
		other.pipeline().fireChannelRead(DefaultHttp2HeadersFrame(DefaultHttp2Headers(), true))
		passedOn.single().shouldBeInstanceOf<Http2DataFrame>().isEndStream shouldBe true
	}

	test("anything that is no piece of the body passes as it is, also while a piece waits to be taken") {
		val channel = channel()
		val priority = DefaultHttp2PriorityFrame(0, 16, false)
		val unknown = DefaultHttp2UnknownFrame(0x42, Http2Flags())
		channel.receive(1)

		channel.pipeline().fireChannelRead(priority)
		channel.pipeline().fireChannelRead(unknown)

		passedOn[1] shouldBeSameInstanceAs priority
		passedOn[2] shouldBeSameInstanceAs unknown
		channel.opened().shouldBeNull()
	}

	test("a piece stays itself, and has been taken only when it is let go of, whatever is called on it before") {
		val channel = channel()
		channel.receive(1)

		val piece = passedOn.single().shouldBeInstanceOf<Http2DataFrame>()
		piece.touch() shouldBeSameInstanceAs piece
		piece.touch("hint") shouldBeSameInstanceAs piece
		piece.retain() shouldBeSameInstanceAs piece
		piece.retain(1) shouldBeSameInstanceAs piece
		piece.refCnt() shouldBe 3
		piece.release() shouldBe false
		piece.release() shouldBe false
		channel.runPendingTasks()
		channel.opened().shouldBeNull()

		channel.takePiece() shouldBe listOf<Byte>(1)
		channel.opened() shouldBe 1
	}

	test("the handler behind it gets the rest of the body when the stream closes, and hears of that as its end") {
		val channel = channel()
		channel.receive(1)
		channel.receive(2)

		channel.close()

		channel.takePiece() shouldBe listOf<Byte>(1)
		channel.takePiece() shouldBe listOf<Byte>(2)
		passedOn.size shouldBe 2
		passedOn[0].shouldBeInstanceOf<Http2ResetFrame>().errorCode() shouldBe Http2Error.NO_ERROR.code()
		passedOn[1] shouldBe "inactive"
		channel.opened().shouldBeNull()
	}
})
