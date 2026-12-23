package cz.pizavo.omnisign.data.service

/**
 * Signals that a complete draft could not be compiled into a trusted list, as when the certificate file of one of
 * its services cannot be read.
 *
 * @param listName The name of the list the draft defines.
 * @property failure What stopped the compilation.
 */
class TrustedListCompilationException(listName: String, val failure: Exception) :
	IllegalStateException("Failed to compile trusted list '$listName': ${failure.message}", failure)
