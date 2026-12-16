package cz.pizavo.omnisign.data.service

import java.io.InputStream
import java.io.OutputStream
import java.lang.ProcessBuilder.Redirect
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Stand-in for the process of an external command, for specs that must not start a real one, that
 * treats its output streams as an operating system treats a child's pipes.
 *
 * The child writes [stdout] and [stderr] and then exits with [exitCode]. A pipe holds at most
 * [pipeCapacity] bytes, so while more than that of what the child writes into one is unread, the child
 * is blocked writing and cannot exit: a parent that waits for it before reading its output waits until
 * it gives up. Standard error is such a pipe only when [builder] leaves it one; a builder that sends it
 * elsewhere, as [Redirect.DISCARD] does, never holds the child up, and one that merges it into standard
 * output makes it part of that pipe. A child that [hangs] never exits on its own.
 *
 * @param builder The builder the process was started from, whose redirections decide the pipes.
 * @param stdout What the child writes to standard output.
 * @param stderr What the child writes to standard error.
 * @param exitCode The status the child exits with.
 * @param hangs Whether the child keeps running until it is killed.
 * @param pipeCapacity How many unread bytes a pipe holds before the child blocks writing to it.
 */
class FakePipedProcess(
	builder: ProcessBuilder,
	stdout: String,
	stderr: String = "",
	private val exitCode: Int = 0,
	private val hangs: Boolean = false,
	private val pipeCapacity: Int = LINUX_PIPE_CAPACITY,
) : Process() {

	/**
	 * The command line the process was started with.
	 */
	val command: List<String> = builder.command().toList()

	/**
	 * Whether the parent killed the child.
	 */
	@Volatile
	var destroyed: Boolean = false
		private set

	/**
	 * Whether the parent closed its end of the standard output pipe.
	 */
	val outputClosed: Boolean
		get() = output.closed

	private val exited = CountDownLatch(1)

	@Volatile
	private var status: Int? = null

	private val output = Pipe(if (builder.redirectErrorStream()) stdout + stderr else stdout)

	private val error = if (!builder.redirectErrorStream() && builder.redirectError() == Redirect.PIPE) {
		Pipe(stderr)
	} else {
		null
	}

	init {
		exitIfUnblocked()
	}

	override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

	override fun getInputStream(): InputStream = output

	override fun getErrorStream(): InputStream = error ?: InputStream.nullInputStream()

	override fun waitFor(): Int {
		exited.await()
		return exitValue()
	}

	override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)

	override fun exitValue(): Int = status ?: throw IllegalThreadStateException("The process has not exited")

	override fun isAlive(): Boolean = status == null

	override fun destroy() {
		destroyed = true
		exit(KILLED_STATUS)
	}

	override fun destroyForcibly(): Process {
		destroy()
		return this
	}

	/**
	 * Lets the child exit once neither pipe holds more than [pipeCapacity] unread bytes, unless it
	 * [hangs].
	 */
	private fun exitIfUnblocked() {
		if (!hangs && output.fitsUnread() && error?.fitsUnread() != false) exit(exitCode)
	}

	/**
	 * Ends the child with [code], unless it has already ended.
	 */
	@Synchronized
	private fun exit(code: Int) {
		if (status == null) {
			status = code
			exited.countDown()
		}
	}

	/**
	 * The reading end of a pipe the child has written [text] into, which lets the child exit once
	 * enough of it has been read.
	 */
	private inner class Pipe(text: String) : InputStream() {

		private val bytes = text.toByteArray()

		@Volatile
		private var position = 0

		/**
		 * Whether the parent closed this end of the pipe.
		 */
		@Volatile
		var closed: Boolean = false

		/**
		 * Whether no more than [pipeCapacity] bytes are left unread.
		 */
		fun fitsUnread(): Boolean = bytes.size - position <= pipeCapacity

		override fun close() {
			closed = true
		}

		override fun read(): Int {
			if (position >= bytes.size) return -1
			val byte = bytes[position++].toInt() and BYTE_MASK
			exitIfUnblocked()
			return byte
		}

		override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
			if (length == 0) return 0
			if (position >= bytes.size) return -1
			val count = minOf(length, bytes.size - position)
			bytes.copyInto(buffer, offset, position, position + count)
			position += count
			exitIfUnblocked()
			return count
		}
	}

	private companion object {

		/**
		 * How many bytes a pipe holds on Linux.
		 */
		const val LINUX_PIPE_CAPACITY = 65_536

		/**
		 * The status a shell reports for a process killed by `SIGKILL`.
		 */
		const val KILLED_STATUS = 137

		/**
		 * Keeps the low eight bits of a byte read as an [Int].
		 */
		const val BYTE_MASK = 0xFF
	}
}
