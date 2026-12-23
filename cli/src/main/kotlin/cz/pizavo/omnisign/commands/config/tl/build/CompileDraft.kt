package cz.pizavo.omnisign.commands.config.tl.build

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.data.service.TrustedListCompiler
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import java.io.File

/**
 * Compile [draft] into [outputFile] with [compiler], and keep in the stored draft, through [manageTl],
 * when the status of each service began, so that every later list states the same start.
 *
 * A draft that cannot be compiled ends the command with status 1 and stays as it was. A draft that
 * cannot be saved does not, since the list the user asked for is written: a warning on stderr asks the
 * user to compile it again before the draft is changed, as the draft does not know what that list says.
 */
internal suspend fun CliktCommand.compileDraft(
	draft: CustomTrustedListDraft,
	outputFile: File,
	compiler: TrustedListCompiler,
	manageTl: ManageTrustedListsUseCase,
) {
	val dated = runCatching { compiler.compileTo(draft, outputFile) }
		.getOrElse { e -> echo("❌ Compilation failed: ${e.message}", err = true); throw ProgramResult(1) }
	if (dated == draft) return
	manageTl.upsertDraft(dated).onLeft {
		echo(
			"⚠️ The draft could not be saved: ${it.message}. The list states since when its services have their " +
				"status, and the draft lacks those dates. Once it can be saved, compile the list again before you " +
				"change the draft.",
			err = true,
		)
	}
}
