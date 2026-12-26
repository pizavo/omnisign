package cz.pizavo.omnisign.ui.model

/**
 * A saved document's assignment to a renewal job.
 *
 * @property jobName Name of the job the document was assigned to.
 * @property schedulerSwitchedOff Whether the user switched off the OS scheduler job that runs the renewal
 *   jobs, so that this one does not run either before it is switched on again.
 */
data class RenewalJobAssignment(
	val jobName: String,
	val schedulerSwitchedOff: Boolean = false,
)
