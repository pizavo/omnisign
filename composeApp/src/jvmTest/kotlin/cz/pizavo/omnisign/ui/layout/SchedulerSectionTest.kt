package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.result.RenewalRunError
import cz.pizavo.omnisign.domain.model.result.RenewalRunOutcome
import cz.pizavo.omnisign.domain.model.result.RenewalRunRecord
import cz.pizavo.omnisign.domain.model.result.SchedulerStatus
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.formattedDateTime
import cz.pizavo.omnisign.ui.platform.isLinuxName
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_log_file_optional
import omnisign.composeapp.generated.resources.scheduler_log_file_placeholder_windows
import omnisign.composeapp.generated.resources.scheduler_needs_lingering
import omnisign.composeapp.generated.resources.scheduler_no_run_finished
import omnisign.composeapp.generated.resources.scheduler_outcome_failed
import omnisign.composeapp.generated.resources.scheduler_outcome_interrupted
import omnisign.composeapp.generated.resources.scheduler_run_interrupted
import omnisign.composeapp.generated.resources.scheduler_switch_on_label
import omnisign.composeapp.generated.resources.settings_error_scheduler_log_file_not_absolute
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.time.Instant

/**
 * UI tests for [SchedulerSection]: the log file field marks a path that is not absolute with the reason the
 * settings cannot be saved until it is one, and its example is a path it accepts; a job that stops running while
 * the user is logged out is called out, and on each operating system the section says what holds there for a job
 * that is installed or that the next save installs; a job the user switched off is called out instead, in the
 * language of the UI, with a checkbox that asks for it to be switched on wherever a save can do that; the marker
 * the first run saves before any run has finished never shows as an interrupted last run; the last run's outcome
 * and a missing last success read in the language of the UI; and the errors of a failed run name their job, a long
 * list of them cut short.
 */
@OptIn(ExperimentalTestApi::class)
class SchedulerSectionTest : FunSpec({

	test("a log file that is not an absolute path is marked until it is one") {
		val logLabel = getString(Res.string.label_log_file_optional)
		val notAbsolute = getString(Res.string.settings_error_scheduler_log_file_not_absolute)
		val absolute = Path("renew.log").absolutePathString()
		var state by mutableStateOf(GlobalConfigEditState(schedulerLogFile = "renew.log"))
		runComposeUiTest {
			setContent {
				Column { SchedulerSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNodeWithText(notAbsolute).assertExists()

			onNode(hasSetTextAction() and hasText(logLabel)).performTextReplacement(absolute)
			onNodeWithText(notAbsolute).assertDoesNotExist()
		}

		state.schedulerLogFile shouldBe absolute
	}

	test("a job that stops while the user is logged out is called out, with how to keep it running") {
		val lingering = getString(Res.string.scheduler_needs_lingering)
		runComposeUiTest {
			setContent {
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(
							schedulerStatus = SchedulerStatus.INSTALLED,
							schedulerNeedsLingering = true,
						),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText(lingering).assertExists()
		}
		runComposeUiTest {
			setContent {
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(schedulerStatus = SchedulerStatus.INSTALLED),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText(lingering).assertDoesNotExist()
		}
	}

	/**
	 * Show the section on the operating system whose JVM calls it [osName], under the UI language [tag] and with
	 * [state], and check that it shows [shown], when given, and none of [hidden]. The JVM's default locale is
	 * restored afterwards.
	 */
	fun checkNoticeOn(osName: String, tag: String, state: GlobalConfigEditState, shown: String?, hidden: List<String>) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						Column {
							SchedulerSection(state = state, onFieldChange = {}, isLinux = isLinuxName(osName))
						}
					}
				}
				shown?.let { onNodeWithText(it).assertExists() }
				hidden.forEach { onNodeWithText(it).assertDoesNotExist() }
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	/** In each UI language, that renewal needs a login, and what it needs on Linux to do without one. */
	val notices = mapOf(
		"en" to ("Renewal runs only while you are logged in to this computer." to
				"While you are logged out, renewal runs only if 'loginctl enable-linger' was run for your account."),
		"cs" to ("Obnova běží jen tehdy, když jste přihlášeni k tomuto počítači." to
				"Když jste odhlášeni, obnova běží jen tehdy, pokud byl pro váš účet spuštěn příkaz " +
				"„loginctl enable-linger“."),
		"sk" to ("Obnova beží len vtedy, keď ste prihlásení na tomto počítači." to
				"Keď ste odhlásení, obnova beží len vtedy, ak bol pre váš účet spustený príkaz " +
				"„loginctl enable-linger“."),
	)
	val jobs = listOf(RenewalJob(name = "nightly", globs = listOf("/archive/*.pdf")))

	listOf("Windows 11", "Mac OS X").forEach { osName ->
		test("on $osName the section says that renewal runs only while the user is logged in") {
			notices.forEach { (tag, texts) ->
				val (needsLogin, needsLingering) = texts
				val hidden = listOf(needsLingering)
				checkNoticeOn(osName, tag, GlobalConfigEditState(renewalJobs = jobs), needsLogin, hidden)
				checkNoticeOn(
					osName,
					tag,
					GlobalConfigEditState(renewalJobs = jobs, schedulerStatus = SchedulerStatus.INSTALLED),
					needsLogin,
					hidden,
				)
				checkNoticeOn(
					osName,
					tag,
					GlobalConfigEditState(schedulerStatus = SchedulerStatus.INSTALLED),
					needsLogin,
					hidden,
				)
			}
		}
	}

	test("on Linux the section says what a job the next save installs needs to run after a logout") {
		notices.forEach { (tag, texts) ->
			val (needsLogin, needsLingering) = texts
			checkNoticeOn("Linux", tag, GlobalConfigEditState(renewalJobs = jobs), needsLingering, listOf(needsLogin))
			checkNoticeOn(
				"Linux",
				tag,
				GlobalConfigEditState(renewalJobs = jobs, schedulerStatus = SchedulerStatus.INSTALLED),
				shown = null,
				hidden = listOf(needsLogin, needsLingering),
			)
		}
	}

	test("without renewal jobs and an installed job, the section says nothing about logging in") {
		val (needsLogin, needsLingering) = notices.getValue("en")
		listOf("Windows 11", "Mac OS X", "Linux").forEach { osName ->
			checkNoticeOn(osName, "en", GlobalConfigEditState(), null, listOf(needsLogin, needsLingering))
		}
	}

	test("a job the user switched off is called out in the language of the UI, and nothing is said about logging in") {
		val switchedOff = mapOf(
			"en" to "Renewal does not run, because the scheduler's job on this computer is switched off.",
			"cs" to "Obnova neběží, protože úloha plánovače na tomto počítači je vypnutá.",
			"sk" to "Obnova nebeží, pretože úloha plánovača na tomto počítači je vypnutá.",
		)
		val state = GlobalConfigEditState(renewalJobs = jobs, schedulerStatus = SchedulerStatus.SWITCHED_OFF)
		listOf("Windows 11", "Mac OS X", "Linux").forEach { osName ->
			switchedOff.forEach { (tag, notice) ->
				checkNoticeOn(osName, tag, state, notice, notices.getValue(tag).toList())
			}
		}
		listOf(SchedulerStatus.INSTALLED, SchedulerStatus.NOT_INSTALLED).forEach { status ->
			checkNoticeOn("Linux", "en", state.copy(schedulerStatus = status), null, listOf(switchedOff.getValue("en")))
		}
	}

	test("the status line names each of the three states and only that one") {
		val lines = mapOf(
			SchedulerStatus.NOT_INSTALLED to "Scheduler is not installed",
			SchedulerStatus.INSTALLED to "Scheduler is installed",
			SchedulerStatus.SWITCHED_OFF to "Scheduler is switched off",
		)
		lines.forEach { (status, line) ->
			checkNoticeOn("Linux", "en", GlobalConfigEditState(schedulerStatus = status), line, lines.values - line)
		}
	}

	test("a job the user switched off can be switched on with the next save, which the checkbox asks for") {
		val switchOn = getString(Res.string.scheduler_switch_on_label)
		var state by mutableStateOf(
			GlobalConfigEditState(
				renewalJobs = jobs,
				schedulerAutoDetectedPath = "/opt/omnisign/bin/OmniSign",
				schedulerStatus = SchedulerStatus.SWITCHED_OFF,
			)
		)
		runComposeUiTest {
			setContent {
				Column { SchedulerSection(state = state, onFieldChange = { state = it(state) }) }
			}
			onNodeWithText(switchOn).assertExists()
			onAllNodes(isToggleable()).onFirst().assert(isOff()).performClick()
		}

		state.schedulerSwitchOn.shouldBeTrue()
	}

	test("nothing offers to switch the job on where a save cannot or need not do it") {
		val switchOn = "Switch the scheduler on when I save"
		val state = GlobalConfigEditState(
			renewalJobs = jobs,
			schedulerAutoDetectedPath = "/opt/omnisign/bin/OmniSign",
			schedulerStatus = SchedulerStatus.SWITCHED_OFF,
		)
		listOf(
			state.copy(renewalJobs = emptyList()),
			state.copy(schedulerAutoDetectedPath = null),
			state.copy(schedulerStatus = SchedulerStatus.INSTALLED),
			state.copy(schedulerStatus = SchedulerStatus.NOT_INSTALLED),
		).forEach { checkNoticeOn("Linux", "en", it, shown = null, hidden = listOf(switchOn)) }
		checkNoticeOn("Linux", "en", state, shown = switchOn, hidden = emptyList())
	}

	test("the last run still shows for a job the user switched off, though no renewal job is left") {
		val line = "Last successful run: never"
		val state = GlobalConfigEditState(
			renewalRunRecord = RenewalRunRecord(
				lastRunAt = Instant.parse("2026-07-01T02:00:00Z"),
				outcome = RenewalRunOutcome.FAILED,
			),
		)
		checkNoticeOn("Linux", "en", state.copy(schedulerStatus = SchedulerStatus.SWITCHED_OFF), line, emptyList())
		checkNoticeOn("Linux", "en", state.copy(schedulerStatus = SchedulerStatus.NOT_INSTALLED), null, listOf(line))
	}

	test("the marker the first run saves before any run has finished reads as no run yet, not as an interrupted one") {
		val noRun = getString(Res.string.scheduler_no_run_finished)
		val interrupted = getString(Res.string.scheduler_outcome_interrupted)
		val started = Instant.parse("2026-12-17T02:00:00Z")
		val marker = RenewalRunRecord(
			lastRunAt = started,
			outcome = RenewalRunOutcome.INTERRUPTED,
			firstRunAt = started,
			runStartedAt = started,
		)
		runComposeUiTest {
			setContent {
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(
							schedulerStatus = SchedulerStatus.INSTALLED,
							renewalRunRecord = marker,
							renewalRunInFlight = true,
						),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText(noRun).assertExists()
			onNodeWithText(interrupted, substring = true).assertDoesNotExist()
		}
	}

	test("a run the next run found killed reads as the last run, interrupted") {
		val noRun = getString(Res.string.scheduler_no_run_finished)
		val interrupted = getString(Res.string.scheduler_outcome_interrupted)
		val started = Instant.parse("2026-12-16T02:00:00Z")
		val dead = RenewalRunRecord(
			lastRunAt = started,
			outcome = RenewalRunOutcome.INTERRUPTED,
			firstRunAt = started,
			failuresSinceSuccess = 1,
			runStartedAt = Instant.parse("2026-12-17T02:00:00Z"),
			consecutiveInterruptions = 1,
		)
		runComposeUiTest {
			setContent {
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(
							schedulerStatus = SchedulerStatus.INSTALLED,
							renewalRunRecord = dead,
							renewalRunInFlight = true,
						),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText(noRun).assertDoesNotExist()
			onNodeWithText("— $interrupted (", substring = true).assertExists()
		}
	}

	test("a run that could not start still leaves the killed one before it in sight") {
		val failed = getString(Res.string.scheduler_outcome_failed)
		val started = Instant.parse("2026-12-16T02:00:00Z")
		val lockedOut = RenewalRunRecord(
			lastRunAt = Instant.parse("2026-12-17T02:00:00Z"),
			outcome = RenewalRunOutcome.FAILED,
			failureReason = "disk full",
			failuresSinceSuccess = 1,
			runStartedAt = started,
		)
		runComposeUiTest {
			var neverFinished = ""
			setContent {
				neverFinished = stringResource(Res.string.scheduler_run_interrupted, started.formattedDateTime())
				Column {
					SchedulerSection(
						state = GlobalConfigEditState(
							schedulerStatus = SchedulerStatus.INSTALLED,
							renewalRunRecord = lockedOut,
							renewalRunInFlight = false,
						),
						onFieldChange = {},
					)
				}
			}
			onNodeWithText("— $failed (", substring = true).assertExists()
			onNodeWithText(neverFinished).assertExists()
		}
	}

	/**
	 * Show the section under the UI language [tag] with each of [sentences]' outcomes as the last run's, one that
	 * has had no success before it, and check that the status reads as the sentence given for the outcome, called
	 * with the run's date as the UI writes it, and that it says [neverSucceeded]. The JVM's default locale, which
	 * the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun checkStatusIn(tag: String, neverSucceeded: String, sentences: Map<RenewalRunOutcome, (String) -> String>) {
		val finished = Instant.parse("2026-12-17T02:00:00Z")
		val locale = Locale.getDefault()
		try {
			sentences.forEach { (outcome, sentence) ->
				var date = ""
				runComposeUiTest {
					setContent {
						CompositionLocalProvider(LocalAppLocale provides tag) {
							date = finished.formattedDateTime()
							Column {
								SchedulerSection(
									state = GlobalConfigEditState(
										schedulerStatus = SchedulerStatus.INSTALLED,
										renewalRunRecord = RenewalRunRecord(
											lastRunAt = finished,
											outcome = outcome,
											checked = 5,
											renewed = 1,
											errors = 1,
											consecutiveInterruptions = 1,
										),
									),
									onFieldChange = {},
								)
							}
						}
					}
					onNodeWithText(sentence(date)).assertExists()
					onNodeWithText(neverSucceeded).assertExists()
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("the last run's outcome and a missing last success read in the language of the UI") {
		checkStatusIn(
			"en",
			"Last successful run: never",
			mapOf(
				RenewalRunOutcome.SUCCESS to { "Last run: $it — success (checked 5, renewed 1, errors 1)" },
				RenewalRunOutcome.COMPLETED_WITH_ERRORS to
						{ "Last run: $it — completed with errors (checked 5, renewed 1, errors 1)" },
				RenewalRunOutcome.FAILED to { "Last run: $it — failed (checked 5, renewed 1, errors 1)" },
				RenewalRunOutcome.INTERRUPTED to { "Last run: $it — interrupted (checked 5, renewed 1, errors 1)" },
			),
		)
		checkStatusIn(
			"cs",
			"Poslední úspěšné spuštění: zatím žádné",
			mapOf(
				RenewalRunOutcome.SUCCESS to
						{ "Poslední spuštění: $it – úspěšné (zkontrolováno 5, obnoveno 1, chyby 1)" },
				RenewalRunOutcome.COMPLETED_WITH_ERRORS to
						{ "Poslední spuštění: $it – dokončené s chybami (zkontrolováno 5, obnoveno 1, chyby 1)" },
				RenewalRunOutcome.FAILED to
						{ "Poslední spuštění: $it – neúspěšné (zkontrolováno 5, obnoveno 1, chyby 1)" },
				RenewalRunOutcome.INTERRUPTED to
						{ "Poslední spuštění: $it – přerušené (zkontrolováno 5, obnoveno 1, chyby 1)" },
			),
		)
		checkStatusIn(
			"sk",
			"Posledné úspešné spustenie: zatiaľ žiadne",
			mapOf(
				RenewalRunOutcome.SUCCESS to
						{ "Posledné spustenie: $it – úspešné (skontrolované 5, obnovené 1, chyby 1)" },
				RenewalRunOutcome.COMPLETED_WITH_ERRORS to
						{ "Posledné spustenie: $it – dokončené s chybami (skontrolované 5, obnovené 1, chyby 1)" },
				RenewalRunOutcome.FAILED to
						{ "Posledné spustenie: $it – neúspešné (skontrolované 5, obnovené 1, chyby 1)" },
				RenewalRunOutcome.INTERRUPTED to
						{ "Posledné spustenie: $it – prerušené (skontrolované 5, obnovené 1, chyby 1)" },
			),
		)
	}

	/**
	 * Show the section under the UI language [tag] with a last run that failed on [errors], and check that it
	 * shows each of [shown] and nothing that contains one of [hidden]. The JVM's default locale is restored
	 * afterwards.
	 */
	fun checkErrorsIn(
		tag: String,
		errors: List<RenewalRunError>,
		shown: List<String>,
		hidden: List<String> = emptyList(),
	) {
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						Column {
							SchedulerSection(
								state = GlobalConfigEditState(
									schedulerStatus = SchedulerStatus.INSTALLED,
									renewalRunRecord = RenewalRunRecord(
										lastRunAt = Instant.parse("2026-12-17T02:00:00Z"),
										outcome = RenewalRunOutcome.COMPLETED_WITH_ERRORS,
										errors = errors.size,
										errorDetails = errors,
										failuresSinceSuccess = 1,
									),
								),
								onFieldChange = {},
							)
						}
					}
				}
				shown.forEach { onNodeWithText(it).assertExists() }
				hidden.forEach { onNodeWithText(it, substring = true).assertDoesNotExist() }
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("the errors of a failed run name their job, for a file and for a configuration alike") {
		val errors = listOf(
			RenewalRunError(path = "/archive/contract.pdf", message = "tsa down", job = "nightly"),
			RenewalRunError(path = "", message = "Profile 'archive' does not exist", job = "weekly"),
			RenewalRunError(path = "/archive/older.pdf", message = "recorded without a job"),
		)
		listOf("en" to "Job", "cs" to "Úloha", "sk" to "Úloha").forEach { (tag, job) ->
			checkErrorsIn(
				tag,
				errors,
				shown = listOf(
					"$job nightly: /archive/contract.pdf: tsa down",
					"$job weekly: Profile 'archive' does not exist",
					"/archive/older.pdf: recorded without a job",
				),
			)
		}
	}

	test("a failed run's status lists five errors and counts the rest") {
		val errors = (1..10).map { RenewalRunError(path = "/archive/$it.pdf", message = "tsa down", job = "nightly") }
		val listed = (1..5).map { "/archive/$it.pdf: tsa down" }

		checkErrorsIn("en", errors.take(5), listed.map { "Job nightly: $it" }, hidden = listOf("more error"))
		checkErrorsIn(
			"en",
			errors.take(6),
			listed.map { "Job nightly: $it" } + "1 more error in the last run.",
			hidden = listOf("/archive/6.pdf"),
		)
		checkErrorsIn("cs", errors, listOf("5 dalších chyb v posledním spuštění."), hidden = listOf("/archive/6.pdf"))
		checkErrorsIn("sk", errors, listOf("5 ďalších chýb v poslednom spustení."), hidden = listOf("/archive/6.pdf"))
	}

	test("the log file's example is a path the field accepts, the one for Windows written with backslashes") {
		getString(Res.string.scheduler_log_file_placeholder_windows) shouldBe
				"C:\\Users\\user\\AppData\\Local\\omnisign\\renew.log"
		val example = getString(schedulerLogFileExample())
		GlobalConfigEditState(schedulerLogFile = example).isSchedulerLogFileValid.shouldBeTrue()
	}
})
