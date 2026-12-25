package cz.pizavo.omnisign.data.repository

/**
 * Ends a document operation that needs more computing time than its [DocumentWorkLimits] allow.
 *
 * It is an [Error] because DSS catches an [Exception] in many places, logs it and goes on with less, which would
 * let the work continue and leave out what it was about. Only [DocumentWork] throws it, and [withinWorkLimits]
 * turns it into the error of the operation's own family.
 */
class DocumentTooCostlyError(message: String) : Error(message)
