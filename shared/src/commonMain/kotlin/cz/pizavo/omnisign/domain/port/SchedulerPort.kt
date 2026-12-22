package cz.pizavo.omnisign.domain.port

/**
 * Platform-agnostic port for managing the OS-level daily renewal scheduler.
 *
 * On JVM the implementation delegates to `OsSchedulerService`
 * (systemd on Linux, launchd on macOS, Task Scheduler on Windows). Other platforms may leave
 * this port unregistered, in which case the scheduler controls are hidden in the UI.
 */
interface SchedulerPort {

	/**
	 * Register (or replace) the daily renewal job in the OS scheduler.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable invoked each day.
	 * @param runAtHour Hour of day (0–23) at which the job should be triggered.
	 * @param runAtMinute Minute (0–59) at which the job should be triggered.
	 * @param logFilePath Optional append-only log file for renewal output.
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
	 */
	fun uninstall()

	/**
	 * Return `true` if the daily renewal job is currently registered in the OS scheduler, and on Linux
	 * `false` also where systemd says that the timer is registered but turned off, or that it cannot read
	 * it. A job turned off in Task Scheduler on Windows, or with `launchctl disable` on macOS, still
	 * counts as registered. Finding out may start a process, so call it off the main thread.
	 */
	fun isInstalled(): Boolean

	/**
	 * Return `true` if the OS scheduler can register the daily renewal job on this system at all,
	 * and `false` where [install] fails whatever it is given, as on Linux without a usable systemd
	 * user instance. Finding out may start a process, so call it off the main thread.
	 */
	fun isAvailable(): Boolean

	/**
	 * Return `true` if the daily renewal job stops running while the user is logged out until
	 * lingering is enabled for their account (`loginctl enable-linger`), as a systemd user timer on
	 * Linux does, so that a run missed meanwhile waits for their next login; `false` elsewhere and
	 * when it cannot be found out. Finding out may start a process, so call it off the main thread.
	 */
	fun needsLingering(): Boolean
}


