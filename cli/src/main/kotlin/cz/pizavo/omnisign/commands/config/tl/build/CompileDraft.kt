package cz.pizavo.omnisign.commands.config.tl.build

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.echoWriteFailure
import cz.pizavo.omnisign.cli.writeFailure
import cz.pizavo.omnisign.data.service.TrustedListCompiler
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Compile [draft] into [outputFile] with [compiler], and keep in the stored draft, through [manageTl],
 * when the status of each service began, so that every later list states the same start.
 *
 * A draft that cannot be compiled ends the command with status 1 and stays as it was. So does a list that
 * cannot be written, the only failure [compiler] reports as an [IOException], after stderr says why and what
 * became of the file there, as for every file a command writes ([echoWriteFailure]). A draft that
 * cannot be saved does not, since the list the user asked for is written: a warning on stderr asks the
 * user to compile it again before the draft is changed, as the draft does not know what that list says.
 */
internal suspend fun CliktCommand.compileDraft(
	draft: CustomTrustedListDraft,
	outputFile: Path,
	compiler: TrustedListCompiler,
	manageTl: ManageTrustedListsUseCase,
) {
	val dated = runCatching { compiler.compileTo(draft, outputFile) }.getOrElse {
		if (it !is IOException) failCompilation(it)
		echoWriteFailure(it.writeFailure(outputFile))
		throw ProgramResult(1)
	}
	if (dated == draft) return
	manageTl.keepStatusStarts(dated).onLeft {
		echo(
			"⚠️ The draft could not be saved: ${it.message}. The list states since when its services have their " +
				"status, and the draft lacks those dates. Once it can be saved, compile the list again before you " +
				"change the draft.",
			err = true,
		)
	}
}

/**
 * The path of the list to compile that [text] names, a file name made from the draft's or the user's answer. A text
 * that is no path on this system ends the command as a draft that cannot be compiled does.
 */
internal fun CliktCommand.compiledListPath(text: String): Path =
	try {
		Path(text)
	} catch (e: InvalidPathException) {
		failCompilation(e)
	}

/**
 * The source a list compiled into [outputFile] is registered with: the `file:` URL `config tl add` stores for that
 * file, and the desktop's builder too, so that the list has one address however it is registered.
 */
internal fun compiledListSource(outputFile: Path): String = outputFile.toAbsolutePath().normalize().toUri().toString()

/**
 * Say that the list could not be compiled because of [failure], and end the command with status 1.
 */
private fun CliktCommand.failCompilation(failure: Throwable): Nothing {
	echo("❌ Compilation failed: ${failure.message}", err = true)
	throw ProgramResult(1)
}
