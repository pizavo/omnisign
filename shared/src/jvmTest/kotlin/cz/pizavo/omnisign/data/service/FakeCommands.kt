package cz.pizavo.omnisign.data.service

import java.io.IOException

/**
 * Stand-in for the commands a scheduler service runs, for specs that must not start a process. It notes the command
 * line of each in [calls] and starts it as a [FakePipedProcess] that writes and exits with what [firstAnswers] or
 * [answers] holds for that line, or writes nothing and succeeds.
 *
 * @param onCall Called with each command line before it is answered, so that a spec can look at what the service has
 *   done by then.
 */
class FakeCommands(private val onCall: (String) -> Unit = {}) : (ProcessBuilder) -> Process {

	/** The command line of every command started, in order. */
	val calls: MutableList<String> = mutableListOf()

	/** The exit code and the output of the commands that do not simply succeed, by command line. */
	val answers: MutableMap<String, Pair<Int, String>> = mutableMapOf()

	/** The exit codes and outputs that a command line gives first, one each time and in order, before [answers]. */
	val firstAnswers: MutableMap<String, MutableList<Pair<Int, String>>> = mutableMapOf()

	/** The programs that cannot be started, as one that is not installed. */
	val missing: MutableSet<String> = mutableSetOf()

	override fun invoke(builder: ProcessBuilder): Process {
		val program = builder.command().first()
		val call = builder.command().joinToString(" ")
		calls += call
		if (program in missing) throw IOException("Cannot run program \"$program\"")
		onCall(call)
		val (exitCode, output) = firstAnswers[call]?.removeFirstOrNull() ?: answers[call] ?: (0 to "")
		return FakePipedProcess(builder, stdout = output, exitCode = exitCode)
	}
}
