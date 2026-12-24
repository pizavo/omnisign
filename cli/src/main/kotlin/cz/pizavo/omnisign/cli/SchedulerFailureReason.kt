package cz.pizavo.omnisign.cli

import java.nio.file.FileSystemException

/**
 * Why the OS scheduler could not be asked or told something, for the sentence that reports it: the message of
 * [error], which names the program that could not be started, or the file of the job that could not be deleted
 * with the reason the file system gives none for ([withReason]).
 *
 * @param error What a function of [cz.pizavo.omnisign.data.service.OsSchedulerService] threw.
 * @return The reason, without a line break or a space around it.
 */
internal fun schedulerFailureReason(error: Exception): String {
	val named = (error as? FileSystemException)?.withReason() ?: error
	return named.message?.trim().takeUnless { it.isNullOrEmpty() } ?: "the OS scheduler gave no reason"
}
