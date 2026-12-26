package cz.pizavo.omnisign.domain.model.result

/**
 * What the OS scheduler has of the daily renewal job.
 */
enum class SchedulerStatus {
	/**
	 * The OS scheduler has no job, or on Linux one whose timer systemd cannot read, which setting the job up again
	 * repairs.
	 */
	NOT_INSTALLED,

	/** The job is set up, and nothing says that it is switched off. */
	INSTALLED,

	/**
	 * The job is set up, but the user switched it off with the tools of their system, so it does not renew
	 * anything. It stays off until they ask for it to be switched on again.
	 */
	SWITCHED_OFF;

	/** Whether the OS scheduler has the job, switched on or off. */
	val isSetUp: Boolean
		get() = this != NOT_INSTALLED
}
