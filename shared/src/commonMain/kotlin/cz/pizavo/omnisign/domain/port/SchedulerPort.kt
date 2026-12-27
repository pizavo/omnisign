package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.result.SchedulerStatus

/**
 * Platform-agnostic port for managing the OS-level daily renewal scheduler.
 *
 * On JVM the implementation delegates to `OsSchedulerService`
 * (systemd on Linux, launchd on macOS, Task Scheduler on Windows). Other platforms may leave
 * this port unregistered, in which case the scheduler controls are hidden in the UI.
 *
 * [install], [uninstall] and [status] return no error: what goes wrong comes as an exception.
 * Besides those [install] names, each of them may throw the platform's I/O exception, when a program
 * of the OS cannot be started or a file that describes the job cannot be read, written or deleted. A
 * caller has to be ready for either.
 */
interface SchedulerPort {

	/**
	 * Register (or replace) the daily renewal job in the OS scheduler.
	 *
	 * A job that is not registered yet is set up switched on. One the user switched off
	 * ([SchedulerStatus.SWITCHED_OFF]) gets the new program, time and log file and stays off, unless
	 * [switchOn] says that they want it on again.
	 *
	 * @param cliExecutablePath Absolute path to the OmniSign executable invoked each day.
	 * @param runAtHour Hour of day (0–23) at which the job should be triggered.
	 * @param runAtMinute Minute (0–59) at which the job should be triggered.
	 * @param logFilePath Optional append-only log file for renewal output.
	 * @param switchOn Whether the user asked for the job to be on, so that one they switched off runs again. It
	 *   has no default, so that every caller decides: nothing but the user's own request may switch it on.
	 * @throws IllegalStateException When the OS scheduler refuses the job. The message, untranslated
	 *   and often of several lines, holds the exit code of the command that failed and what that
	 *   command printed, on Linux and macOS also the command itself, and on macOS that the job
	 *   registered before is no longer loaded, where that is so. On Linux without a usable systemd
	 *   user instance the message says how to have the renewal run daily by other means instead.
	 * @throws IllegalArgumentException On Linux, when systemd can run no executable at
	 *   [cliExecutablePath], or cannot append to [logFilePath]; the message names the path and why.
	 */
	fun install(
		cliExecutablePath: String,
		runAtHour: Int = 2,
		runAtMinute: Int = 0,
		logFilePath: String? = null,
		switchOn: Boolean,
	)

	/**
	 * Remove the daily renewal job from the OS scheduler, switched on or off.
	 * Does nothing if the job is not currently registered.
	 *
	 * That the OS scheduler refuses is not reported by itself, as it refuses to remove a job that is not
	 * registered too; [status] tells whether the job is still there.
	 *
	 * @throws IllegalStateException When systemd on Linux or launchd on macOS says afterwards that the job
	 *   is still loaded, or systemd runs the user's services but cannot be asked; nothing of it is deleted
	 *   then. The message, untranslated, says what to do about it.
	 */
	fun uninstall()

	/**
	 * Tell whether the daily renewal job is registered in the OS scheduler, and whether the user switched it
	 * off there: with *Disable* in Task Scheduler on Windows, `systemctl --user disable` on Linux or
	 * `launchctl disable` on macOS. A job on Linux whose timer systemd cannot read counts as not installed,
	 * since registering it again repairs it. Where systemd or launchd cannot be asked, a job whose file is
	 * there counts as installed. Finding out may start a process, so call it off the main thread.
	 */
	fun status(): SchedulerStatus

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


