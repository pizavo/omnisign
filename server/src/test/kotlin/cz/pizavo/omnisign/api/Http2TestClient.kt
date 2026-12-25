package cz.pizavo.omnisign.api

import io.ktor.http.HttpStatusCode
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2Headers
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame
import io.netty.handler.codec.http2.DefaultHttp2PingFrame
import io.netty.handler.codec.http2.DefaultHttp2PriorityFrame
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.DefaultHttp2UnknownFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2Flags
import io.netty.handler.codec.http2.Http2FrameCodecBuilder
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2MultiplexHandler
import io.netty.handler.codec.http2.Http2PingFrame
import io.netty.handler.codec.http2.Http2ResetFrame
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap
import io.netty.handler.ssl.ApplicationProtocolConfig
import io.netty.handler.ssl.ApplicationProtocolNames
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslProvider
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.util.ReferenceCountUtil
import kotlinx.coroutines.CompletableDeferred
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One HTTP/2 connection over TLS to the server on [port] of this machine, whose streams say themselves what they send
 * and when, and whether they take their answers. An ordinary HTTP client ends each request and reads each answer.
 *
 * It trusts whatever certificate the server shows.
 *
 * @param port The port of the server's TLS connector.
 */
internal class Http2TestClient(port: Int) : AutoCloseable {

	private val unanswered = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()

	private val group = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())

	private val tls = SslContextBuilder.forClient()
		.sslProvider(SslProvider.JDK)
		.trustManager(InsecureTrustManagerFactory.INSTANCE)
		.applicationProtocolConfig(
			ApplicationProtocolConfig(
				ApplicationProtocolConfig.Protocol.ALPN,
				ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
				ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
				ApplicationProtocolNames.HTTP_2,
			),
		)
		.build()

	private val connection: Channel = Bootstrap()
		.group(group)
		.channel(NioSocketChannel::class.java)
		.handler(
			object : ChannelInitializer<SocketChannel>() {
				override fun initChannel(channel: SocketChannel) {
					channel.pipeline().addLast(
						tls.newHandler(channel.alloc(), "127.0.0.1", port),
						Http2FrameCodecBuilder.forClient().build(),
						Http2MultiplexHandler(ChannelInboundHandlerAdapter()),
						PingAnswers(),
					)
				}
			},
		)
		.connect("127.0.0.1", port)
		.sync()
		.channel()

	/**
	 * Open a stream with the head of a `POST` request for [path].
	 *
	 * @param headers The request's headers, by their names in lower case.
	 * @param takesAnswer Whether the stream reads its answer. One that does not leaves its flow-control window shut
	 *   once the server has filled it, until [Stream.takeAnswer].
	 */
	fun post(path: String, headers: Map<String, String> = emptyMap(), takesAnswer: Boolean = true): Stream =
		Stream(path, headers, takesAnswer)

	/**
	 * Send the server a ping. It reads what comes on a connection in order, so once it answers, it has read all that
	 * the streams had sent before.
	 *
	 * @return Completes once the answer is here.
	 */
	fun ping(): CompletableDeferred<Unit> {
		val answered = CompletableDeferred<Unit>()
		unanswered += answered
		connection.writeAndFlush(DefaultHttp2PingFrame(0))
		return answered
	}

	/** Close the connection, whatever its streams are at. Nothing happens when it has been closed before. */
	override fun close() {
		if (group.isShuttingDown) return
		connection.close().sync()
		group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
	}

	/** Takes the answers to the pings, which come in the order in which these were sent. */
	private inner class PingAnswers : ChannelInboundHandlerAdapter() {

		override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
			if (msg is Http2PingFrame && msg.ack()) unanswered.poll().complete(Unit)
			ctx.fireChannelRead(msg)
		}
	}

	/** One request and its answer. */
	inner class Stream internal constructor(path: String, headers: Map<String, String>, takesAnswer: Boolean) {

		private val content = ByteArrayOutputStream()

		private val sentBytes = AtomicInteger()

		/** The status of the answer, once its head has arrived. */
		val status = CompletableDeferred<HttpStatusCode>()

		/** The body of the answer, once all of it has arrived. It fails when the stream ends before that. */
		val body = CompletableDeferred<ByteArray>()

		/** The code with which the server reset the stream, once it has. */
		val reset = CompletableDeferred<Long>()

		private val channel: Http2StreamChannel = Http2StreamChannelBootstrap(connection)
			.handler(
				object : ChannelInitializer<Channel>() {
					override fun initChannel(channel: Channel) {
						channel.config().isAutoRead = takesAnswer
						channel.pipeline().addLast(AnswerReader())
					}
				},
			)
			.open()
			.sync()
			.now

		init {
			val head = DefaultHttp2Headers()
				.method("POST")
				.scheme("https")
				.authority("127.0.0.1")
				.path(path)
			headers.forEach { (name, value) -> head.add(name, value) }
			channel.writeAndFlush(DefaultHttp2HeadersFrame(head))
		}

		/** How many bytes of the body the server has let through so far. */
		val sent: Int
			get() = sentBytes.get()

		/** Send [bytes] as soon as the server's flow-control window lets them through, and end the body if [last]. */
		fun send(bytes: ByteArray, last: Boolean = false) {
			for (start in bytes.indices step FRAME_BYTES) {
				val end = minOf(start + FRAME_BYTES, bytes.size)
				val piece = Unpooled.wrappedBuffer(bytes, start, end - start)
				channel.write(DefaultHttp2DataFrame(piece, last && end == bytes.size)).addListener { result ->
					if (result.isSuccess) sentBytes.addAndGet(end - start)
				}
			}
			channel.flush()
		}

		/**
		 * Send [bytes] as [send] does, but each in a frame and a TLS record of its own. Those that the window does
		 * not let through at once are put together into larger frames.
		 */
		fun sendOneByOne(bytes: ByteArray) {
			channel.eventLoop().execute {
				for (byte in bytes) {
					channel.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(byteArrayOf(byte))))
						.addListener { result -> if (result.isSuccess) sentBytes.incrementAndGet() }
				}
			}
		}

		/**
		 * Send [count] times a frame with [size] bytes of a type that HTTP/2 does not know and a frame about the
		 * stream's priority. No flow-control window covers either.
		 */
		fun sendUncovered(count: Int, size: Int = FRAME_BYTES) {
			channel.eventLoop().execute {
				repeat(count) {
					val content = Unpooled.wrappedBuffer(ByteArray(size))
					channel.write(DefaultHttp2UnknownFrame(UNKNOWN_TYPE, Http2Flags(), content))
					channel.write(DefaultHttp2PriorityFrame(0, 16, false))
				}
				channel.flush()
			}
		}

		/** Send [bytes], which have to fit into one frame, and trailers behind them. */
		fun sendWithTrailers(bytes: ByteArray) {
			channel.write(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(bytes)))
			channel.writeAndFlush(DefaultHttp2HeadersFrame(DefaultHttp2Headers().add("x-checksum", "none"), true))
		}

		/** End the body. */
		fun end() {
			channel.writeAndFlush(DefaultHttp2DataFrame(true))
		}

		/** Give the request up, as a browser does whose user goes elsewhere. */
		fun cancel() {
			channel.writeAndFlush(DefaultHttp2ResetFrame(Http2Error.CANCEL))
		}

		/** Read the next piece of the answer, a frame or two, and let the server send as much again. */
		fun takeSome() {
			channel.read()
		}

		/** Read the rest of the answer as it comes. */
		fun takeAnswer() {
			channel.config().isAutoRead = true
		}

		/** Keeps what the server sends on the stream. */
		private inner class AnswerReader : ChannelInboundHandlerAdapter() {

			override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
				try {
					when (msg) {
						is Http2HeadersFrame -> {
							status.complete(HttpStatusCode.fromValue(msg.headers().status().toString().toInt()))
							if (msg.isEndStream) body.complete(content.toByteArray())
						}

						is Http2DataFrame -> {
							msg.content().readBytes(content, msg.content().readableBytes())
							if (msg.isEndStream) body.complete(content.toByteArray())
						}
					}
				} finally {
					ReferenceCountUtil.release(msg)
				}
			}

			override fun userEventTriggered(ctx: ChannelHandlerContext, event: Any) {
				if (event is Http2ResetFrame) {
					reset.complete(event.errorCode())
					body.completeExceptionally(IllegalStateException("The server reset the stream: $event"))
				}
				ctx.fireUserEventTriggered(event)
			}

			override fun channelInactive(ctx: ChannelHandlerContext) {
				body.completeExceptionally(IllegalStateException("The stream ended after ${content.size()} bytes"))
				ctx.fireChannelInactive()
			}
		}
	}

	private companion object {

		/** How many bytes one frame of a body carries at most: as many as HTTP/2 allows unless a server says more. */
		const val FRAME_BYTES = 16 * 1024

		/** A type of frame that HTTP/2 does not define, which a receiver ignores (RFC 9113, section 5.5). */
		const val UNKNOWN_TYPE: Byte = 0x42
	}
}
