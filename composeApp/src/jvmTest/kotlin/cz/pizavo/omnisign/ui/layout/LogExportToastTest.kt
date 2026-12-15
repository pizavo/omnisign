package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.ui.platform.SaveOutcome
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.help_toast_logs_cancelled
import omnisign.composeapp.generated.resources.help_toast_logs_exported
import omnisign.composeapp.generated.resources.help_toast_logs_failed

/**
 * Verifies that [logExportToast] tells the user that the logs were exported, whether or not the name they were saved
 * under is known, that the export was cancelled only when no destination was chosen, and why it failed otherwise,
 * long enough for the reason to be read.
 */
class LogExportToastTest : FunSpec({

	test("tells that the logs were exported, whether or not the name they were saved under is known") {
		val exported = ToastMessage(ToastText.Resource(Res.string.help_toast_logs_exported))

		logExportToast(SaveOutcome.Saved("C:/support/omnisign-logs.zip")) shouldBe exported
		logExportToast(SaveOutcome.SavedNameUnknown("omnisign-logs.zip")) shouldBe exported
	}

	test("tells that the export was cancelled when no destination was chosen") {
		logExportToast(SaveOutcome.Cancelled) shouldBe
			ToastMessage(ToastText.Resource(Res.string.help_toast_logs_cancelled))
	}

	test("tells why the export failed rather than that it was cancelled, long enough for the reason to be read") {
		logExportToast(SaveOutcome.Failed("There is not enough space on the disk")) shouldBe ToastMessage(
			ToastText.Resource(Res.string.help_toast_logs_failed, listOf("There is not enough space on the disk")),
			duration = ToastDuration.Long,
		)
	}
})
