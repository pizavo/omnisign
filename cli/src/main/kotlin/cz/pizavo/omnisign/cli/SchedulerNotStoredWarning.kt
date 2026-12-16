package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.error.OperationError

/**
 * The warning `schedule install` prints on stderr when it has registered the daily renewal job but [error] kept
 * the program, run time and log file it registered the job with out of the configuration.
 *
 * The first line says that the job is installed and gives the error's message, and the error's details follow
 * when it has any. The last lines say what follows from it: the configuration may go on naming another program
 * for the job, such as the desktop app's, and the desktop app registers the job again for itself as it starts
 * when that program is gone. They then ask for `schedule install` to be run again, with the same options, once
 * the configuration can be saved.
 *
 * @param error The error of the read or the save of the configuration.
 * @return The warning, its lines joined by line breaks.
 */
fun schedulerNotStoredWarning(error: OperationError): String = buildList {
	add(
		"⚠️  The job is installed, but its program, run time and log file could not be saved in the " +
			"configuration: ${error.message}",
	)
	error.details?.let { add("   Details: $it") }
	add("   Until they are saved, the desktop app may register the job again for itself the next")
	add("   time it starts. Run 'omnisign schedule install' again, with the same options, once")
	add("   the configuration can be saved.")
}.joinToString("\n")
