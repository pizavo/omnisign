package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.lumo.LumoTheme
import io.github.vinceglb.filekit.PlatformFile
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.trustedcerts_cd_add
import omnisign.composeapp.generated.resources.trustedcerts_label_certificate_file
import omnisign.composeapp.generated.resources.trustedcerts_read_failed
import org.jetbrains.compose.resources.getString
import java.io.File
import java.io.IOException

/**
 * UI tests for [TrustedCertificateAddForm]: the certificate file is read without holding up the window, with the add
 * button disabled meanwhile. A file that has been read is staged and leaves the form empty, unless another path was
 * typed meanwhile; one that cannot be read is reported and leaves the form as it was; and a form closed meanwhile
 * stages nothing. The paths are typed: no test opens the file picker.
 */
@OptIn(ExperimentalTestApi::class)
class TrustedCertificateAddFormTest : FunSpec({

	val dir = tempdir()

	/**
	 * The add button.
	 */
	fun ComposeUiTest.addButton(description: String): SemanticsNodeInteraction =
		onNodeWithContentDescription(description)

	/**
	 * The field the certificate's path is typed into, under [label].
	 */
	fun ComposeUiTest.pathField(label: String): SemanticsNodeInteraction = onNode(hasSetTextAction() and hasText(label))

	/**
	 * Whether the field under [label] holds [path].
	 */
	fun ComposeUiTest.fieldHolds(label: String, path: String): Boolean =
		onAllNodes(hasSetTextAction() and hasText(label) and hasText(path)).fetchSemanticsNodes().isNotEmpty()

	test("while the file is read, the button is disabled and nothing is staged; then it is, and the form is empty") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val read = CompletableDeferred<ByteArray?>()
		val asked = mutableListOf<Pair<PlatformFile?, String>>()
		val staged = mutableListOf<Triple<List<Byte>, TrustedCertificateType, String>>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						TrustedCertificateAddForm(
							onAdd = { bytes, type, source -> staged += Triple(bytes.toList(), type, source) },
							readFile = { picked, path ->
								asked += picked to path
								read.await()
							},
						)
					}
				}
			}
			addButton(add).assertIsNotEnabled()
			pathField(label).performTextInput(" //server/share/ca.pem ")
			addButton(add).performClick()
			waitForIdle()

			asked shouldBe listOf(null to "//server/share/ca.pem")
			staged.shouldBeEmpty()
			addButton(add).assertIsNotEnabled()

			read.complete(byteArrayOf(1, 2, 3))
			waitUntil(timeoutMillis = 5_000) { staged.isNotEmpty() }

			staged shouldBe
				listOf(Triple(listOf<Byte>(1, 2, 3), TrustedCertificateType.ANY, "//server/share/ca.pem"))
			waitForIdle()
			fieldHolds(label, " //server/share/ca.pem ") shouldBe false
			addButton(add).assertIsNotEnabled()
			pathField(label).performTextInput("next.pem")
			fieldHolds(label, "next.pem") shouldBe true
			addButton(add).assertIsEnabled()
		}
	}

	test("the type chosen for one certificate is staged with it, and not kept for the next one") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val types = mutableListOf<TrustedCertificateType>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						TrustedCertificateAddForm(
							onAdd = { _, type, _ -> types += type },
							readFile = { _, _ -> byteArrayOf(1) },
						)
					}
				}
			}
			onNodeWithText("ANY").performClick()
			onNodeWithText("TSA").performClick()
			waitForIdle()
			pathField(label).performTextInput("first.pem")
			addButton(add).performClick()
			waitUntil(timeoutMillis = 5_000) { types.size == 1 }
			waitForIdle()
			pathField(label).performTextInput("second.pem")
			addButton(add).performClick()
			waitUntil(timeoutMillis = 5_000) { types.size == 2 }

			types shouldBe listOf(TrustedCertificateType.TSA, TrustedCertificateType.ANY)
		}
	}

	test("a path typed while another file is read stays in the form") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val read = CompletableDeferred<ByteArray?>()
		val sources = mutableListOf<String>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						TrustedCertificateAddForm(
							onAdd = { _, _, source -> sources += source },
							readFile = { _, _ -> read.await() },
						)
					}
				}
			}
			pathField(label).performTextInput("first.pem")
			addButton(add).performClick()
			waitForIdle()
			pathField(label).performTextReplacement("second.pem")

			read.complete(byteArrayOf(1))
			waitUntil(timeoutMillis = 5_000) { sources.isNotEmpty() }
			waitForIdle()

			sources shouldBe listOf("first.pem")
			fieldHolds(label, "second.pem") shouldBe true
			addButton(add).assertIsEnabled()
		}
	}

	test("a file that cannot be read is reported, and the typed path can be corrected") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val prefix = getString(Res.string.trustedcerts_read_failed)
		val errors = mutableListOf<String>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						TrustedCertificateAddForm(
							onAdd = { _, _, _ -> error("Nothing was read") },
							onError = { errors += it },
							readFile = { _, _ -> throw IOException("The network path was not found") },
						)
					}
				}
			}
			pathField(label).performTextInput("//server/share/ca.pem")
			addButton(add).performClick()
			waitUntil(timeoutMillis = 5_000) { errors.isNotEmpty() }
			waitForIdle()

			errors shouldBe listOf("$prefix The network path was not found")
			fieldHolds(label, "//server/share/ca.pem") shouldBe true
			addButton(add).assertIsEnabled()
		}
	}

	test("a failure without a message is reported by its type") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val prefix = getString(Res.string.trustedcerts_read_failed)
		val errors = mutableListOf<String>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						TrustedCertificateAddForm(
							onAdd = { _, _, _ -> error("Nothing was read") },
							onError = { errors += it },
							readFile = { _, _ -> throw IOException() },
						)
					}
				}
			}
			pathField(label).performTextInput("ca.pem")
			addButton(add).performClick()
			waitUntil(timeoutMillis = 5_000) { errors.isNotEmpty() }
		}

		errors shouldBe listOf("$prefix IOException")
	}

	test("a form closed while the file is read stages nothing and reports nothing") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val read = CompletableDeferred<ByteArray?>()
		val reported = mutableListOf<String>()
		var readEnded = false
		var open by mutableStateOf(true)
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column {
						if (open) {
							TrustedCertificateAddForm(
								onAdd = { _, _, source -> reported += source },
								onError = { reported += it },
								readFile = { _, _ ->
									try {
										read.await()
									} finally {
										readEnded = true
									}
								},
							)
						}
					}
				}
			}
			pathField(label).performTextInput("ca.pem")
			addButton(add).performClick()
			waitForIdle()

			open = false
			waitForIdle()
			read.complete(byteArrayOf(1))
			waitUntil(timeoutMillis = 5_000) { readEnded }
			waitForIdle()
		}

		reported.shouldBeEmpty()
	}

	test("a typed path is read from the disk") {
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val file = File(dir, "typed.pem").apply { writeBytes(byteArrayOf(7, 8, 9)) }
		val staged = mutableListOf<List<Byte>>()
		runComposeUiTest {
			setContent {
				LumoTheme {
					Column { TrustedCertificateAddForm(onAdd = { bytes, _, _ -> staged += bytes.toList() }) }
				}
			}
			pathField(label).performTextInput(file.path)
			addButton(add).performClick()
			waitUntil(timeoutMillis = 5_000) { staged.isNotEmpty() }
		}

		staged shouldBe listOf(listOf<Byte>(7, 8, 9))
	}

	test("a picked file is read itself, not the path the field shows for it") {
		val picked = File(dir, "picked.pem").apply { writeBytes(byteArrayOf(4, 5)) }

		readChosenCertificate(PlatformFile(picked), "shown.pem") shouldBe byteArrayOf(4, 5)
	}
})
