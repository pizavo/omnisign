package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.domain.model.error.OperationError

/**
 * End the command with status 1 because the document it made is not complete for the PAdES level it was
 * asked for, without writing that document.
 *
 * Deliberately handled exactly like an operation that failed outright, for a signature as for an
 * extension: the requested level was not reached, or revocation data it needs could not be obtained, so
 * writing the bytes and printing a success would tell a script the document is stronger than it is. A
 * caller that wants a document below the level all the same can ask for the level it actually reached.
 *
 * @param summary What is incomplete, such as `Extension incomplete`, printed before the error's message.
 * @param error What the document lacks for the level.
 * @param warnings The warnings of the operation, which name the certificates involved, listed below the error.
 * @param json Whether the command's output is JSON; it is then [jsonResult] of [error] alone, on stdout.
 * @param jsonResult Encodes the command's JSON result around an error.
 * @throws ProgramResult with status 1, always.
 */
fun CliktCommand.failWithIncompleteResult(
	summary: String,
	error: OperationError,
	warnings: List<String>,
	json: Boolean,
	jsonResult: (JsonError) -> String,
): Nothing {
	if (json) {
		echo(jsonResult(error.toJsonError()))
	} else {
		echo("❌ $summary: ${error.message}", err = true)
		warnings.forEach { echo("  • $it", err = true) }
		echo("Nothing was written; the document is not complete for the requested level.", err = true)
	}
	throw ProgramResult(1)
}
