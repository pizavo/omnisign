package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.SettingsCategory
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import java.util.Locale

/**
 * UI tests for the Algorithm Expiry panel of [SettingsDialog]: a row for each algorithm the validation policy lets
 * expire, locked until the user has agreed to the expert mode, which ends with the dialog, a question before an
 * algorithm is accepted for longer, a way back to the policy for each date of the user's own, and a save that writes
 * the dates chosen and keeps everything else.
 *
 * The policy is a fake one whose dates lie so far ahead that the day the tests run on does not matter, and nothing is
 * read from or written to a file.
 */
@OptIn(ExperimentalTestApi::class)
class AlgorithmExpirySettingsTest : FunSpec({

	val small = ExpiringAlgorithm("RSA", 1900, LocalDate(2100, 1, 1), latestDate = LocalDate(2103, 6, 1))
	val large = ExpiringAlgorithm("RSA", 3000, LocalDate(2103, 6, 1))
	val hash = ExpiringAlgorithm("SHA224", null, LocalDate(2101, 5, 1))
	val policy = listOf(hash, small, large)

	val constraints = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.WARN,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
		expirationDateOverrides = mapOf("MD5" to "2099-12-31", "RSA:1900" to "2102-02-02"),
	)
	val stored = GlobalConfig(
		disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL),
		validation = ValidationConfig(
			policyType = ValidationPolicyType.DEFAULT_ETSI,
			checkRevocation = true,
			allowExpiredCertificate = false,
			useEuLotl = true,
			alertIfNotEuLotl = true,
			algorithmConstraints = constraints,
		),
	)

	val entry = "Algorithm Expiry"
	val policyEntry = "Policy & Trust"
	val locked = "These settings are locked, as a wrong value can do harm."
	val question = "Accept this algorithm longer?"
	val accept = "Accept it longer"
	val follow = "Follow the validation policy"
	val open = "Open Settings"

	/** The label of the option for [date], the policy's own where [ofPolicy]. */
	fun until(date: String, ofPolicy: Boolean = false): String =
		if (ofPolicy) "Until $date, as in the validation policy" else "Until $date"

	/** The line below a row with a date of the user's own, where the policy has [date]. */
	fun policyAccepts(date: String): String =
		"This date is from your settings. The validation policy accepts this algorithm until $date."

	/** [stored] with [dates] as the dates of the user's own. */
	fun storedWith(vararg dates: Pair<String, String>): GlobalConfig = stored.copy(
		validation = stored.validation.copy(
			algorithmConstraints = constraints.copy(expirationDateOverrides = dates.toMap()),
		),
	)

	/**
	 * Open the settings of [config] on [category], run [steps] on them, and return what the dialog has saved: one
	 * configuration for each click on Save. Closing the dialog, which a save does too, leaves a text that opens it
	 * again with what is stored by then. The algorithms are read with [read], in the language [tag] and with dates in
	 * [dateFormat]. The form is view-only with [readOnly], and while it is [loading]. The JVM's default locale, which
	 * the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun savedAfter(
		config: GlobalConfig = GlobalConfig(),
		category: SettingsCategory = SettingsCategory.AlgorithmExpiry,
		readOnly: Boolean = false,
		loading: Boolean = false,
		tag: String = "en",
		dateFormat: DateFormat = DateFormat.ISO_8601,
		read: (suspend (ValidationPolicyType, String) -> OperationResult<List<ExpiringAlgorithm>>)? =
			{ _, _ -> policy.right() },
		steps: ComposeUiTest.() -> Unit,
	): List<GlobalConfig> {
		val saved = mutableListOf<GlobalConfig>()
		val locale = Locale.getDefault()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) = error("No link is opened in these tests")
		}
		try {
			runComposeUiTest {
				setContent {
					var current by remember { mutableStateOf(config) }
					var state by remember { mutableStateOf(GlobalConfigEditState.from(config)) }
					var shown by remember { mutableStateOf(true) }
					CompositionLocalProvider(
						LocalAppLocale provides tag,
						LocalAppDateFormat provides dateFormat,
						LocalUriHandler provides uriHandler,
					) {
						LumoTheme {
							BasicText(
								text = open,
								modifier = Modifier.clickable {
									state = GlobalConfigEditState.from(current)
									shown = true
								},
							)
							if (shown) {
								SettingsDialog(
									state = state,
									hasChanges = !state.contentEquals(GlobalConfigEditState.from(current)),
									onFieldChange = { transform -> state = transform(state) },
									onSave = {
										current = state.appliedTo(current)
										saved += current
										shown = false
									},
									onDismiss = { shown = false },
									initialCategory = category,
									readOnly = readOnly,
									loading = loading,
									readExpiringAlgorithms = read,
								)
							}
						}
					}
				}
				waitForIdle()
				steps()
				waitForIdle()
			}
		} finally {
			Locale.setDefault(locale)
		}
		return saved
	}

	/** Turn on the expert mode. */
	fun ComposeUiTest.unlock() {
		onNodeWithText("Turn on expert mode").performClick()
		onNodeWithText("I understand, turn it on").performClick()
		waitForIdle()
	}

	/**
	 * Pick [option] in the dropdown that shows [current], long enough after any click before that this one does not
	 * count as the second of a double click.
	 */
	fun ComposeUiTest.choose(current: String, option: String) {
		mainClock.advanceTimeBy(1_000)
		onNodeWithText(current).performScrollTo().performClick()
		waitForIdle()
		onNodeWithText(option).performScrollTo().performClick()
		waitForIdle()
	}

	test("the rows show the dates that apply, locked, until the user agrees, and are locked again once it is closed") {
		savedAfter(stored) {
			onNodeWithText("Until when OmniSign accepts algorithms that are going to expire.").assertExists()
			for (ending in listOf<ComposeUiTest.() -> Unit>(
				{ onNodeWithText("Cancel").performClick() },
				{ onNodeWithContentDescription("Close settings").performClick() },
				{
					choose(until("2101-05-01", ofPolicy = true), until("2102-01-01"))
					onNodeWithText(accept).performClick()
					onNodeWithText("Save").performClick()
				},
			)) {
				for (name in listOf("SHA224", "RSA, from 1900 bits", "RSA, from 3000 bits")) {
					onNodeWithText(name).assertExists()
				}
				onNodeWithText(locked).assertExists()
				onNodeWithText(until("2101-05-01", ofPolicy = true)).assertIsNotEnabled().performClick()
				onNodeWithText(until("2102-02-02")).assertIsNotEnabled()
				onNodeWithText(until("2103-06-01", ofPolicy = true)).assertIsNotEnabled()
				onNodeWithText(until("2102-01-01")).assertDoesNotExist()

				unlock()

				onNodeWithText(locked).assertDoesNotExist()
				onNodeWithText(until("2101-05-01", ofPolicy = true)).assertIsEnabled()
				ending()
				waitForIdle()
				onNodeWithText("RSA, from 1900 bits").assertDoesNotExist()
				onNodeWithText(open).performClick()
				waitForIdle()
			}
			onNodeWithText(locked).assertExists()
			onNodeWithText(until("2102-01-01")).assertIsNotEnabled()
		}
	}

	test("a later date is asked about and counts only once it is accepted, and turning the mode off keeps it") {
		val policyDate = until("2101-05-01", ofPolicy = true)
		val later = until("2104-01-01")
		savedAfter(stored) {
			unlock()
			choose(policyDate, later)
			onNodeWithText(question).assertExists()
			onNodeWithText(
				"SHA224: the validation policy accepts it until 2101-05-01, you chose 2104-01-01.\n\n" +
					"After the date in the validation policy, other programs may reject signatures, timestamps and " +
					"certificates with this algorithm, although OmniSign still shows them as valid. That includes " +
					"documents you sign yourself.",
			).assertExists()
			onAllNodesWithText("Cancel").assertCountEquals(2)[1].performClick()
			waitForIdle()

			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText(policyDate).assertExists()
			onNodeWithText("Save").assertIsNotEnabled()

			choose(policyDate, later)
			onNodeWithText(accept).performClick()
			waitForIdle()

			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText(later).assertIsEnabled()
			onNodeWithText("Turn off").performScrollTo().performClick()
			waitForIdle()

			onNodeWithText(later).assertIsNotEnabled()
			onNodeWithText("Save").assertIsEnabled().performClick()
		} shouldBe listOf(storedWith("MD5" to "2099-12-31", "RSA:1900" to "2102-02-02", "SHA224" to "2104-01-01"))
	}

	test("the policy's date and an earlier one ask nothing, and a change that is undone leaves nothing to save") {
		savedAfter(stored) {
			unlock()
			choose(until("2102-02-02"), until("2101-01-01"))
			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText("Save").assertIsEnabled()

			choose(until("2101-01-01"), until("2100-01-01", ofPolicy = true))
			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText("Save").assertIsEnabled().performClick()
		} shouldBe listOf(storedWith("MD5" to "2099-12-31"))

		savedAfter {
			unlock()
			choose(until("2101-05-01", ofPolicy = true), until("2102-01-01"))
			onNodeWithText(accept).performClick()
			waitForIdle()
			onNodeWithText("Save").assertIsEnabled()
			choose(until("2102-01-01"), until("2101-05-01", ofPolicy = true))
			onNodeWithText("Save").assertIsNotEnabled()
			choose(until("2101-05-01", ofPolicy = true), until("2102-01-01"))
			onNodeWithText(accept).performClick()
			waitForIdle()
			onNodeWithText("Cancel").performClick()
		}.shouldBeEmpty()
	}

	test("the dates offered end where the policy's date for the next larger key does, and hold the user's own") {
		savedAfter(stored) {
			unlock()
			onNodeWithText(until("2102-02-02")).performScrollTo().performClick()
			waitForIdle()
			for (option in listOf(
				until("2100-01-01", ofPolicy = true), until("2101-01-01"), until("2102-01-01"), until("2103-01-01"),
			)) {
				onNodeWithText(option).assertExists()
			}
			onAllNodesWithText(until("2102-02-02")).assertCountEquals(2)
			onNodeWithText(until("2104-01-01")).assertDoesNotExist()
		}
	}

	test("a date that comes from another one in the settings is shown, with where to go in place of a choice") {
		savedAfter(storedWith("RSA" to "2099-02-02")) {
			unlock()
			onAllNodesWithText(until("2099-02-02")).assertCountEquals(2)
			onAllNodesWithText(until("2099-02-02"))[0].assertIsNotEnabled()
			onAllNodesWithText(
				"This date follows from another one in your settings. To choose one here, use " +
					"\"Follow the validation policy\" under \"Policy & Trust\" first.",
			).assertCountEquals(2)
			onNodeWithText(until("2101-05-01", ofPolicy = true)).assertIsEnabled()
		}
	}

	test("a row with a date of its own can follow the policy again while the mode is off, and only that one does") {
		val pss = ExpiringAlgorithm("RSASSA-PSS", 1900, LocalDate(2100, 1, 1))
		val own = storedWith(
			"MD5" to "2099-12-31",
			"SHA224" to "2101-05-01",
			"RSASSA_PSS:1900" to "2102-02-02",
			"RSA:3000" to "2102-03-03",
		)
		savedAfter(own, read = { _, _ -> (policy + pss).right() }) {
			for (date in listOf("2101-05-01", "2103-06-01", "2100-01-01")) {
				onNodeWithText(policyAccepts(date)).assertExists()
			}
			onNodeWithText(until("2101-05-01", ofPolicy = true)).assertExists()
			onNodeWithText("Save").assertIsNotEnabled()

			onAllNodesWithText(follow).assertCountEquals(3)[0].performScrollTo().performClick()
			waitForIdle()

			onNodeWithText(policyAccepts("2101-05-01")).assertDoesNotExist()
			onNodeWithText(until("2101-05-01", ofPolicy = true)).assertIsNotEnabled()
			onNodeWithText("Save").assertIsEnabled()

			onAllNodesWithText(follow).assertCountEquals(2)[1].performScrollTo().performClick()
			waitForIdle()

			onNodeWithText(question).assertDoesNotExist()
			onNodeWithText(locked).assertExists()
			onNodeWithText(until("2102-02-02")).assertDoesNotExist()
			onAllNodesWithText(until("2100-01-01", ofPolicy = true)).assertCountEquals(2)
			onNodeWithText(until("2102-03-03")).assertExists()
			onAllNodesWithText(follow).assertCountEquals(1)
			onNodeWithText("Save").performClick()
		} shouldBe listOf(storedWith("MD5" to "2099-12-31", "RSA:3000" to "2102-03-03"))
	}

	test("a date chosen since can be taken back by following the policy again, which leaves nothing to save") {
		savedAfter {
			onNodeWithText(follow).assertDoesNotExist()
			unlock()
			choose(until("2101-05-01", ofPolicy = true), until("2102-01-01"))
			onNodeWithText(accept).performClick()
			waitForIdle()
			onNodeWithText(policyAccepts("2101-05-01")).assertExists()
			onNodeWithText("Save").assertIsEnabled()

			onNodeWithText(follow).performScrollTo().performClick()
			waitForIdle()

			onNodeWithText(until("2101-05-01", ofPolicy = true)).assertIsEnabled()
			onNodeWithText(follow).assertDoesNotExist()
			onNodeWithText("Save").assertIsNotEnabled()
		}.shouldBeEmpty()
	}

	test("an algorithm that follows the policy again has the date of another policy chosen after that") {
		val custom = storedWith("SHA224" to "2101-05-01", "RSA:3000" to "2103-06-01").let {
			it.copy(
				validation = it.validation.copy(
					policyType = ValidationPolicyType.CUSTOM_FILE,
					customPolicyPath = "C:/policies/old.xml",
				),
			)
		}
		val moved = LocalDate(2104, 7, 8)
		savedAfter(
			custom,
			read = { _, path ->
				(if (path == "C:/policies/old.xml") policy else policy.map { it.copy(date = moved) }).right()
			},
		) {
			onAllNodesWithText(follow).assertCountEquals(2)[0].performClick()
			waitForIdle()
			onNodeWithText(policyEntry).performClick()
			waitForIdle()
			onNode(hasSetTextAction() and hasText("C:/policies/old.xml"))
				.performScrollTo().performTextReplacement("C:/policies/new.xml")
			waitForIdle()
			onNodeWithText(entry).performClick()
			waitForIdle()

			onAllNodesWithText(until("2104-07-08", ofPolicy = true)).assertCountEquals(2)
			onNodeWithText(until("2103-06-01")).assertExists()
			onNodeWithText(policyAccepts("2104-07-08")).assertExists()
			onNodeWithText(follow).assertExists()
		}
	}

	test("a form that is read-only or still loading lets no algorithm follow the policy again") {
		for ((readOnly, loading) in listOf(true to false, false to true)) {
			savedAfter(stored, readOnly = readOnly, loading = loading) {
				onNodeWithText(follow).assertIsNotEnabled().performClick()
				waitForIdle()
				onNodeWithText(until("2102-02-02")).assertExists()
			}
		}
		savedAfter(stored) { onNodeWithText(follow).assertIsEnabled() }
	}

	test("following the validation policy resets every row, and a date chosen after that is saved") {
		savedAfter(stored, SettingsCategory.ValidationPolicy) {
			onNodeWithText("RSA, from 1900 bits: accepted until 2102-02-02").assertExists()
			onNodeWithText(entry).performClick()
			waitForIdle()
			unlock()
			choose(until("2101-05-01", ofPolicy = true), until("2104-01-01"))
			onNodeWithText(accept).performClick()
			waitForIdle()

			onNodeWithText(policyEntry).performClick()
			waitForIdle()
			onNodeWithText("SHA224: accepted until 2104-01-01").assertExists()
			onNodeWithText(follow).performScrollTo().performClick()
			waitForIdle()
			onNodeWithText(follow).assertDoesNotExist()
			onNodeWithText("OmniSign will follow the validation policy once you save.").assertExists()
			onNodeWithText("RSA, from 1900 bits: accepted until 2102-02-02").assertExists()
			onNodeWithText("SHA224: accepted until 2104-01-01").assertDoesNotExist()

			onNodeWithText(entry).performClick()
			waitForIdle()
			for (date in listOf("2101-05-01", "2100-01-01", "2103-06-01")) {
				onNodeWithText(until(date, ofPolicy = true)).assertExists()
			}
			choose(until("2100-01-01", ofPolicy = true), until("2101-01-01"))
			onNodeWithText(accept).performClick()
			waitForIdle()

			onNodeWithText(policyEntry).performClick()
			waitForIdle()
			onNodeWithText("RSA, from 1900 bits: accepted until 2101-01-01").assertExists()
			onNodeWithText(follow).assertExists()
			onNodeWithText("Save").performClick()
		} shouldBe listOf(
			stored.copy(
				validation = stored.validation.copy(
					algorithmConstraints = AlgorithmConstraintsConfig(
						expirationDateOverrides = mapOf("RSA:1900" to "2101-01-01"),
					),
				),
			),
		)
	}

	test("the rows are those of the policy chosen in the dialog, before it is saved") {
		val reads = mutableListOf<Pair<ValidationPolicyType, String>>()
		val custom = stored.copy(
			validation = stored.validation.copy(
				policyType = ValidationPolicyType.CUSTOM_FILE,
				customPolicyPath = "C:/policies/first.xml",
			),
		)
		val read: suspend (ValidationPolicyType, String) -> OperationResult<List<ExpiringAlgorithm>> = { type, path ->
			reads += type to path
			when (path) {
				"C:/policies/first.xml" -> listOf(ExpiringAlgorithm("DSA", 2048, LocalDate(2110, 1, 1))).right()
				"C:/policies/none.xml" -> emptyList<ExpiringAlgorithm>().right()
				else -> ValidationError.policyFileUnreadable(path).left()
			}
		}
		savedAfter(custom, read = read) {
			onNodeWithText("DSA, from 2048 bits").assertExists()
			onNodeWithText(until("2110-01-01", ofPolicy = true)).assertExists()
			onNodeWithText("SHA224").assertDoesNotExist()

			for ((path, text) in listOf(
				"C:/policies/none.xml" to "The validation policy has no algorithm that is going to expire.",
				"C:/policies/lost.xml" to
					"The policy file 'C:/policies/lost.xml' does not exist or cannot be read",
			)) {
				onNodeWithText(policyEntry).performClick()
				waitForIdle()
				onNode(hasSetTextAction() and hasText("C:/policies/", substring = true))
					.performScrollTo().performTextReplacement(path)
				waitForIdle()
				onNodeWithText(entry).performClick()
				waitForIdle()
				onNodeWithText(text, substring = true).assertExists()
				onNodeWithText(locked).assertDoesNotExist()
				onNodeWithText("DSA, from 2048 bits").assertDoesNotExist()
			}
		}.shouldBeEmpty()
		reads shouldBe listOf("first", "none", "lost").map {
			ValidationPolicyType.CUSTOM_FILE to "C:/policies/$it.xml"
		}
	}

	test("the entry is there only where the configuration can be changed and the policy be read") {
		savedAfter(category = SettingsCategory.ValidationPolicy, readOnly = true) {
			onNodeWithText("Trusted Certificates").assertExists()
			onNodeWithText(entry).assertDoesNotExist()
			onNodeWithText(locked).assertDoesNotExist()
		}
		savedAfter(category = SettingsCategory.ValidationPolicy, read = null) {
			onNodeWithText("Trusted Certificates").assertExists()
			onNodeWithText(entry).assertDoesNotExist()
		}
		savedAfter(category = SettingsCategory.ValidationPolicy) {
			onNodeWithText(entry).assertExists()
			onNodeWithText(locked).assertDoesNotExist()
		}
	}

	for ((tag, texts) in mapOf(
		"en" to listOf(
			"RSA, from 1900 bits",
			"Until Fri, 1 January 2100, as in the validation policy",
			"Until Sat, 1 January 2101",
			"RSA, from 1900 bits: the validation policy accepts it until Fri, 1 January 2100, you chose " +
				"Sat, 1 January 2101.",
			"Cancel",
			"This date is from your settings. The validation policy accepts this algorithm until Fri, 1 January 2100.",
			"Accept it longer",
			"Turn on expert mode",
			"I understand, turn it on",
			"Turn off",
			follow,
		),
		"cs" to listOf(
			"RSA, klíče od 1900 bitů",
			"Do pá 1. ledna 2100, podle zásad ověřování platnosti",
			"Do so 1. ledna 2101",
			"RSA, klíče od 1900 bitů: podle zásad ověřování platnosti se přijímá do pá 1. ledna 2100, " +
				"zvolili jste so 1. ledna 2101.",
			"Zrušit",
			"Toto datum je z vašeho nastavení. Podle zásad ověřování platnosti se tento algoritmus přijímá do pá " +
				"1. ledna 2100.",
			"Přijímat déle",
			"Zapnout expertní režim",
			"Rozumím, zapnout",
			"Vypnout",
			"Řídit se zásadami ověřování platnosti",
		),
		"sk" to listOf(
			"RSA, kľúče od 1900 bitov",
			"Do pi 1. januára 2100, podľa politiky validácie",
			"Do so 1. januára 2101",
			"RSA, kľúče od 1900 bitov: podľa politiky validácie sa prijíma do pi 1. januára 2100, " +
				"zvolili ste so 1. januára 2101.",
			"Zrušiť",
			"Tento dátum je z vašich nastavení. Podľa politiky validácie sa tento algoritmus prijíma do pi " +
				"1. januára 2100.",
			"Prijímať dlhšie",
			"Zapnúť expertný režim",
			"Rozumiem, zapnúť",
			"Vypnúť",
			"Riadiť sa politikou validácie",
		),
	)) {
		test("the rows and the question are in the app's language, with every button in full: $tag") {
			val (name, policyDate, later, dates, cancel) = texts
			val (accepting, turnOn, agree, turnOff, followPolicy) = texts.takeLast(5)
			savedAfter(tag = tag, dateFormat = DateFormat.SYSTEM, read = { _, _ -> listOf(small).right() }) {
				onNodeWithText(name).assertExists()
				assertShownInFull(turnOn, onOneLine = true)
				onNodeWithText(turnOn).performClick()
				onNodeWithText(agree).performClick()
				assertShownInFull(turnOff, onOneLine = true)
				assertShownInFull(policyDate, onOneLine = true)
				choose(policyDate, later)
				onNodeWithText(dates, substring = true).assertExists()
				onAllNodesWithText(cancel).assertCountEquals(2)
				assertShownInFull(accepting, onOneLine = true)
				onNodeWithText(accepting).performClick()
				waitForIdle()
				assertShownInFull(texts[5])
				assertShownInFull(followPolicy, onOneLine = true)
			}
		}
	}
})
