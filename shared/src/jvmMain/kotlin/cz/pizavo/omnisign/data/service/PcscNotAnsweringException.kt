package cz.pizavo.omnisign.data.service

/**
 * Thrown by [PcscCalls.within] for a call to the PC/SC stack that it gave up, or did not make as an earlier one still
 * hangs: the smart-card service, a reader or a card does not answer.
 *
 * @param what What the call does, such as `listing the readers`.
 */
internal class PcscNotAnsweringException(what: String) : RuntimeException("No answer to $what")
