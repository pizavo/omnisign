package cz.pizavo.omnisign.data.service

/**
 * Abstraction over the OS-level task scheduler used to register a single daily
 * `omnisign renew` job.
 *
 * Only one system-wide job is needed because `omnisign renew` iterates all configured
 * [cz.pizavo.omnisign.domain.model.config.RenewalJob] entries in a single run.
 * Platform-specific implementations use systemd user timers (Linux), launchd LaunchAgents
 * (macOS), or Task Scheduler (Windows) via [ProcessBuilder]; no external library is required.
 */
interface OsSchedulerService {
	/**
	 * Register (or replace) the daily renewal job in the OS scheduler.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable (CLI or desktop app)
	 *   that will be called each day.
	 * @param runAtHour Hour of day (0–23) at which the job should be triggered.
	 * @param runAtMinute Minute (0–59) at which the job should be triggered.
	 * @param logFilePath Optional path to an append-only log file.  When supplied, the
	 *   scheduler redirects stdout and stderr of each run to this file.
	 */
	fun install(
		cliExecutablePath: String,
		runAtHour: Int = 2,
		runAtMinute: Int = 0,
		logFilePath: String? = null,
	)
	
	/**
	 * Remove the daily renewal job from the OS scheduler.
	 * Does nothing if the job is not currently registered.
	 *
	 * Where systemd or launchd says afterwards that the job is still loaded, or systemd runs the user's
	 * services but cannot be asked, nothing of it is deleted, so that removing it can be tried again. A job
	 * that Task Scheduler refuses to remove is not reported, as it refuses to remove one that is not there
	 * too; [isInstalled] tells whether it is.
	 *
	 * @throws IllegalStateException When systemd still runs the job's timer or may do so, or launchd still
	 *   has the job loaded; the message says so in one sentence, and what to do about it.
	 * @throws java.io.IOException When a file of the job cannot be deleted, or, on Windows and macOS, a
	 *   command of the system cannot be started.
	 */
	fun uninstall()
	
	/**
	 * Return true if the daily renewal job is currently registered in the OS scheduler, and on Linux
	 * false also where systemd says that the timer is registered but turned off, or that it cannot read
	 * it. A job turned off in Task Scheduler on Windows, or with `launchctl disable` on macOS, still
	 * counts as registered. Finding out may start a process.
	 */
	fun isInstalled(): Boolean

	/**
	 * Return true if the OS scheduler can register the daily renewal job on this system at all, and
	 * false where [install] fails whatever it is given, as on Linux without a usable systemd user
	 * instance.
	 *
	 * The default suits the schedulers every installation of the OS has, Task Scheduler on Windows
	 * and launchd on macOS; the systemd implementation probes for a user instance instead.
	 */
	fun isAvailable(): Boolean = true

	/**
	 * Return true if the daily renewal job stops running while the user is logged out because
	 * lingering is off for their account, as a systemd user timer does: the user's service manager,
	 * and the timer with it, runs only while they have a session, unless `loginctl enable-linger`
	 * keeps it running. A run missed while they are logged out then waits for their next login.
	 *
	 * The default suits the schedulers that have no such setting, Task Scheduler on Windows and
	 * launchd on macOS; the systemd implementation asks `loginctl`, and finding out may start a
	 * process. False also when it cannot be found out.
	 */
	fun needsLingering(): Boolean = false

	companion object {
		/** Identifier for the registered job — the Windows task name and the systemd unit base name. */
		const val JOB_TAG = "omnisign-renewal"
	}
}

