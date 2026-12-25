package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.result.RenewBatchResult
import cz.pizavo.omnisign.domain.model.result.RenewJobResult
import cz.pizavo.omnisign.domain.model.result.StalenessAlert
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.mockk
import io.mockk.verify
import java.util.Locale

/**
 * Verifies [RenewalNotifier] fires exactly one correctly-branded notification per notifying job
 * along the partial-failure / failure / completion ladder, raises the run-wide lock-error,
 * configuration-error and staleness notifications independently of the per-job opt-in, and stays
 * silent for dry-runs, opted-out jobs, and jobs where nothing was renewed. A fixed locale is injected
 * so the asserted text is independent of the machine's default locale, and Czech- and Slovak-locale
 * notifiers confirm the bundle is actually resolved per locale.
 */
class RenewalNotifierTest : FunSpec({

	val notificationService: OsNotificationService = mockk(relaxed = true)
	val notifier = RenewalNotifier(notificationService) { Locale.ENGLISH }
	val czechNotifier = RenewalNotifier(notificationService) { Locale.forLanguageTag("cs") }
	val slovakNotifier = RenewalNotifier(notificationService) { Locale.forLanguageTag("sk") }
	val configErrorReason = "The configuration file /home/user/.config/omnisign/config.json cannot be read. " +
		"Fix the file, or move it elsewhere to start over from the defaults (Unexpected JSON token at offset 7)"

	beforeTest { clearMocks(notificationService) }

	test("sends a critical partial-failure notification when some files renewed and others errored") {
		notifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 2, errors = 1, notify = true))),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("OmniSign") && it.contains("partial failure") && it.contains("job") },
				any(),
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("sends a critical failure notification when only errors occurred") {
		notifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 0, errors = 3, notify = true))),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Renewal failed") },
				any(),
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("sends a single critical lock-error notification when the renewal lock could not be acquired") {
		notifier.notify(RenewBatchResult(lockError = "lock file unwritable"))
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("OmniSign") && it.contains("could not start") },
				match { it.contains("lock file unwritable") },
				eq(NotificationUrgency.CRITICAL),
			)
		}
		verify(exactly = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("sends a single critical configuration-error notification when the configuration could not be loaded") {
		notifier.notify(RenewBatchResult(configError = configErrorReason))
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("OmniSign") && it.contains("could not start") },
				eq(
					"$configErrorReason. No renewal job ran and no files were re-timestamped — repair the configuration " +
						"file and check the log.",
				),
				eq(NotificationUrgency.CRITICAL),
			)
		}
		verify(exactly = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("sends a normal completion notification when files renewed cleanly") {
		notifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 4, errors = 0, notify = true))),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Renewal complete") },
				any(),
				eq(NotificationUrgency.NORMAL),
			)
		}
	}

	test("sends nothing when every file was skipped") {
		notifier.notify(
			RenewBatchResult(
				skipped = 5,
				jobs = listOf(RenewJobResult(name = "job", renewed = 0, errors = 0, notify = true)),
			),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("sends nothing for a job that opted out of notifications") {
		notifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 2, errors = 1, notify = false))),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("sends nothing for a dry-run") {
		notifier.notify(
			RenewBatchResult(
				dryRun = true,
				jobs = listOf(RenewJobResult(name = "job", renewed = 2, errors = 0, notify = true)),
			),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("notifies each notifying job independently") {
		notifier.notify(
			RenewBatchResult(
				jobs = listOf(
					RenewJobResult(name = "a", renewed = 1, errors = 0, notify = true),
					RenewJobResult(name = "b", renewed = 0, errors = 1, notify = true),
					RenewJobResult(name = "c", renewed = 1, errors = 0, notify = false),
				),
			),
		)
		verify(exactly = 1) { notificationService.notify(match { it.contains("(a)") }, any(), eq(NotificationUrgency.NORMAL)) }
		verify(exactly = 1) { notificationService.notify(match { it.contains("(b)") }, any(), eq(NotificationUrgency.CRITICAL)) }
		verify(exactly = 0) { notificationService.notify(match { it.contains("(c)") }, any(), any()) }
	}

	test("renders Czech title and body for a clean completion when the locale is Czech") {
		czechNotifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 4, errors = 0, notify = true))),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Obnova dokončena") && it.contains("job") },
				match { it.contains("Úspěšně obnoveno") },
				eq(NotificationUrgency.NORMAL),
			)
		}
	}

	test("renders the Czech failure title and body for an all-errors job") {
		czechNotifier.notify(
			RenewBatchResult(jobs = listOf(RenewJobResult(name = "job", renewed = 0, errors = 2, notify = true))),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Obnova selhala") },
				match { it.contains("dlouhodobá platnost") },
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("renders the Czech configuration-error title and body when the locale is Czech") {
		czechNotifier.notify(RenewBatchResult(configError = configErrorReason))
		verify(exactly = 1) {
			notificationService.notify(
				eq("OmniSign – Obnovu nelze spustit"),
				eq(
					"$configErrorReason. Žádná úloha obnovy neproběhla a žádné soubory nebyly obnoveny – " +
						"opravte konfigurační soubor a zkontrolujte protokol.",
				),
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("renders the Slovak configuration-error title and body when the locale is Slovak") {
		slovakNotifier.notify(RenewBatchResult(configError = configErrorReason))
		verify(exactly = 1) {
			notificationService.notify(
				eq("OmniSign – Obnovu nemožno spustiť"),
				eq(
					"$configErrorReason. Žiadna úloha obnovy neprebehla a žiadne súbory neboli obnovené – " +
						"opravte konfiguračný súbor a skontrolujte protokol.",
				),
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("renders the Czech lock-error title and body when the locale is Czech") {
		czechNotifier.notify(RenewBatchResult(lockError = "soubor zámku nelze zapsat"))
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Obnovu nelze spustit") },
				match { it.contains("zámek obnovy") },
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("raises a critical notification for newly terminal documents, alongside the job outcome") {
		notifier.notify(
			RenewBatchResult(
				jobs = listOf(
					RenewJobResult(
						name = "job",
						renewed = 1,
						unrecoverable = 3,
						newlyUnrecoverable = 2,
						notify = true,
					),
				),
			),
		)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("no longer be preserved") },
				match { it.contains("2") },
				eq(NotificationUrgency.CRITICAL),
			)
		}
		verify(exactly = 1) { notificationService.notify(match { it.contains("complete") }, any(), eq(NotificationUrgency.NORMAL)) }
		verify(exactly = 2) { notificationService.notify(any(), any(), any()) }
	}

	test("says nothing about terminal documents that were already reported") {
		notifier.notify(
			RenewBatchResult(
				jobs = listOf(
					RenewJobResult(name = "job", unrecoverable = 4, newlyUnrecoverable = 0, notify = true),
				),
			),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("respects the per-job opt-out for terminal documents") {
		notifier.notify(
			RenewBatchResult(
				jobs = listOf(
					RenewJobResult(name = "job", unrecoverable = 1, newlyUnrecoverable = 1, notify = false),
				),
			),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("sends nothing about terminal documents on a dry-run") {
		notifier.notify(
			RenewBatchResult(
				dryRun = true,
				jobs = listOf(
					RenewJobResult(name = "job", unrecoverable = 1, newlyUnrecoverable = 1, notify = true),
				),
			),
		)
		verify(exactly = 0) { notificationService.notify(any(), any(), any()) }
	}

	test("announces newly lost signatures by a notification of their own, in every language") {
		val titles = mutableListOf<String>()
		val bodies = mutableListOf<String>()
		val result = RenewBatchResult(
			jobs = listOf(
				RenewJobResult(name = "job", newlyUnrecoverable = 1, newlyLostSignatures = 2, notify = true),
				RenewJobResult(name = "silent", newlyLostSignatures = 1, notify = false),
				RenewJobResult(name = "calm", notify = true),
			),
		)

		listOf(notifier, czechNotifier, slovakNotifier).forEach { it.notify(result) }

		verify(exactly = 6) {
			notificationService.notify(capture(titles), capture(bodies), eq(NotificationUrgency.CRITICAL))
		}
		titles.filterIndexed { index, _ -> index % 2 == 1 } shouldBe listOf(
			"OmniSign — Signatures can no longer be preserved: job",
			"OmniSign – Podpisy již nelze uchovat: job",
			"OmniSign – Podpisy už nemožno uchovať: job",
		)
		bodies.filterIndexed { index, _ -> index % 2 == 1 }.zip(
			listOf(
				"2 signature(s) passed the deadline",
				"platnosti podpisového certifikátu: 2.",
				"platnosti podpisového certifikátu: 2.",
			),
		).forEach { (body, part) -> body shouldContain part }
	}

	test("sends a single critical staleness notification when renewal has gone too long without success") {
		notifier.notify(RenewBatchResult(stalenessAlert = StalenessAlert(daysWithoutSuccess = 21)))
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("OmniSign") && it.contains("needs attention") },
				eq(
					"No run of every renewal job has succeeded in 21 day(s). Documents may not be re-timestamped in " +
						"time — check the scheduler and the log."
				),
				eq(NotificationUrgency.CRITICAL),
			)
		}
		verify(exactly = 1) { notificationService.notify(any(), any(), any()) }
	}

	test("the staleness notification of a run that worked speaks only of the jobs it left out, in every language") {
		val bodies = mutableListOf<String>()
		val result = RenewBatchResult(
			jobs = listOf(RenewJobResult(name = "contracts", renewed = 1, notify = false)),
			stalenessAlert = StalenessAlert(daysWithoutSuccess = 21, jobsLeftOut = listOf("Obec {1}", "it's")),
		)
		listOf(notifier, czechNotifier, slovakNotifier).forEach { it.notify(result) }
		verify(exactly = 3) { notificationService.notify(any(), capture(bodies), eq(NotificationUrgency.CRITICAL)) }

		bodies shouldBe listOf(
			"No run of every renewal job has succeeded in 21 day(s), and this run left out: Obec {1}, it's. Their " +
				"documents may not be re-timestamped in time — check the scheduler and the log.",
			"Počet dní, po které neproběhly úspěšně všechny úlohy obnovy: 21. Tento běh vynechal: Obec {1}, it's. " +
				"Jejich dokumenty se nemusí přerazítkovat včas – zkontrolujte plánovač a protokol.",
			"Počet dní, počas ktorých neprebehli úspešne všetky úlohy obnovy: 21. Tento beh vynechal: Obec {1}, " +
				"it's. Ich dokumenty nemusia dostať novú časovú pečiatku včas – skontrolujte plánovač a protokol.",
		)
	}

	test("the staleness notification names five of the jobs a run left out at most") {
		val bodies = mutableListOf<String>()
		for (count in listOf(5, 6)) {
			val leftOut = (1..count).map { "job$it" }
			notifier.notify(RenewBatchResult(stalenessAlert = StalenessAlert(21, jobsLeftOut = leftOut)))
		}
		verify(exactly = 2) { notificationService.notify(any(), capture(bodies), any()) }

		bodies[0] shouldContain "left out: job1, job2, job3, job4, job5. Their"
		bodies[1] shouldContain "left out: job1, job2, job3, job4, job5, …. Their"
	}

	test("fires the staleness notification on top of a per-job failure") {
		notifier.notify(
			RenewBatchResult(
				jobs = listOf(RenewJobResult(name = "job", renewed = 0, errors = 2, notify = true)),
				stalenessAlert = StalenessAlert(daysWithoutSuccess = 30),
			),
		)
		verify(exactly = 1) { notificationService.notify(match { it.contains("Renewal failed") }, any(), eq(NotificationUrgency.CRITICAL)) }
		verify(exactly = 1) { notificationService.notify(match { it.contains("needs attention") }, any(), eq(NotificationUrgency.CRITICAL)) }
		verify(exactly = 2) { notificationService.notify(any(), any(), any()) }
	}

	test("renders the Czech staleness title and body when the locale is Czech") {
		czechNotifier.notify(RenewBatchResult(stalenessAlert = StalenessAlert(daysWithoutSuccess = 21)))
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("Obnova vyžaduje pozornost") },
				eq(
					"Počet dní, po které neproběhly úspěšně všechny úlohy obnovy: 21. Dokumenty se nemusí " +
						"přerazítkovat včas – zkontrolujte plánovač a protokol."
				),
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("raises a critical notification for runs that keep being interrupted") {
		notifier.runsKeepBeingInterrupted(3)
		verify(exactly = 1) {
			notificationService.notify(
				match { it.contains("OmniSign") && it.contains("keeps being interrupted") },
				match { it.contains("3") && it.contains("before they could finish") },
				eq(NotificationUrgency.CRITICAL),
			)
		}
	}

	test("renders the Czech and Slovak interrupted-run bodies as a count, whose words agree with any number of runs") {
		val titles = mutableListOf<String>()
		val bodies = mutableListOf<String>()
		czechNotifier.runsKeepBeingInterrupted(3)
		slovakNotifier.runsKeepBeingInterrupted(3)
		verify(exactly = 2) {
			notificationService.notify(capture(titles), capture(bodies), eq(NotificationUrgency.CRITICAL))
		}

		titles shouldBe listOf("OmniSign – Obnova se opakovaně přerušuje", "OmniSign – Obnova sa opakovane prerušuje")
		bodies shouldBe listOf(
			"Počet po sobě přerušených běhů obnovy: 3. Skončily dřív, než mohly doběhnout, nejspíš restartem " +
				"nebo vypnutím. Od té doby se nic nepřerazítkovalo – zkontrolujte plánovač a protokol.",
			"Počet po sebe prerušených behov obnovy: 3. Skončili sa skôr, než mohli dobehnúť, najskôr " +
				"reštartom alebo vypnutím. Odvtedy nebol žiadny súbor opatrený novou časovou pečiatkou – " +
				"skontrolujte plánovač a protokol.",
		)
	}

	test("renders the Slovak staleness body in Slovak terms, with a time stamp as pečiatka") {
		val bodies = mutableListOf<String>()
		slovakNotifier.notify(RenewBatchResult(stalenessAlert = StalenessAlert(daysWithoutSuccess = 21)))
		verify(exactly = 1) {
			notificationService.notify(
				eq("OmniSign – Obnova vyžaduje pozornosť"),
				capture(bodies),
				eq(NotificationUrgency.CRITICAL),
			)
		}

		bodies shouldBe listOf(
			"Počet dní, počas ktorých neprebehli úspešne všetky úlohy obnovy: 21. Dokumenty nemusia dostať novú " +
				"časovú pečiatku včas – skontrolujte plánovač a protokol.",
		)
	}
})
