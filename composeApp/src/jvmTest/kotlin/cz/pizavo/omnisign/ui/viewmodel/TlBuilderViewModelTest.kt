package cz.pizavo.omnisign.ui.viewmodel

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.port.TrustedListCompilerPort
import cz.pizavo.omnisign.ui.model.AddressEditState
import cz.pizavo.omnisign.ui.model.ErrorMessage
import cz.pizavo.omnisign.ui.model.ServiceEditState
import cz.pizavo.omnisign.ui.model.TlBuilderDialogState
import cz.pizavo.omnisign.ui.model.TlValidationError
import cz.pizavo.omnisign.ui.model.TspEditState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.error_write_read_only
import org.jetbrains.compose.resources.getString
import kotlin.io.path.Path
import kotlin.uuid.Uuid

/**
 * Unit tests for [TlBuilderViewModel].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TlBuilderViewModelTest : FunSpec({

	val compilerPort: TrustedListCompilerPort = mockk()
	val testDispatcher = StandardTestDispatcher()

	/** The destination the save dialog would return, where the compilation writes the XML. */
	val outPath = "/output/test.xml"
	val writtenUri = "file:///output/test.xml"

	beforeTest {
		clearMocks(compilerPort)
		Dispatchers.setMain(testDispatcher)
	}

	afterTest {
		Dispatchers.resetMain()
	}

	test("open transitions to Editing state") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Idle>()

		vm.open {}

		vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Editing>()
	}

	test("open with default output dir pre-fills outputDirectory") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open("/some/dir") {}

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.outputDirectory shouldBe "/some/dir"
	}

	test("dismiss resets to Idle") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.dismiss()

		vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Idle>()
	}

	test("addTsp appends empty TSP to editing state") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.addTsp()
		vm.addTsp()

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.tsps shouldHaveSize 2
	}

	test("removeTsp removes the TSP with the id, and no other when it is asked twice") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		val (first, second) = List(2) { TspEditState() }
		vm.open {}
		vm.updateState { it.copy(tsps = listOf(first, second)) }

		repeat(2) {
			vm.removeTsp(first.id)

			(vm.state.value as TlBuilderDialogState.Editing).tsps shouldBe listOf(second)
		}
	}

	test("addService appends empty service to specified TSP") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.addTsp()
		vm.addService(0)
		vm.addService(0)

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.tsps[0].services shouldHaveSize 2
	}

	test("removeService removes the service with the id, and no other when it is asked twice") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		val (first, second, elsewhere) = List(3) { ServiceEditState() }
		val tsps = listOf(
			TspEditState(services = listOf(first, second)),
			TspEditState(services = listOf(elsewhere)),
		)
		vm.open {}
		vm.updateState { it.copy(tsps = tsps) }

		repeat(2) {
			vm.removeService(first.id)

			(vm.state.value as TlBuilderDialogState.Editing).tsps shouldBe
				listOf(tsps[0].copy(services = listOf(second)), tsps[1])
		}
	}

	test("two forms filled in alike have the same content, whatever ids their providers and services have") {
		val form = validEditingState()
		val alike = form.copy(
			tsps = form.tsps.map { tsp ->
				tsp.copy(services = tsp.services.map { it.copy(id = Uuid.random()) }, id = Uuid.random())
			},
		)

		(alike == form) shouldBe false
		alike.contentEquals(form) shouldBe true
		alike.copy(tsps = alike.tsps.map { it.copy(name = "Other") }).contentEquals(form) shouldBe false
	}

	test("compile with empty name shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.compile(outPath)

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.error shouldBe TlValidationError.NameRequired
	}

	test("compile without a scheme name shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState { validEditingState().copy(schemeName = "") }
		vm.compile(outPath)

		(vm.state.value as TlBuilderDialogState.Editing).error shouldBe TlValidationError.SchemeNameRequired
	}

	test("compile without a scheme information URI shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState { validEditingState().copy(schemeInformationUri = "") }
		vm.compile(outPath)

		(vm.state.value as TlBuilderDialogState.Editing).error shouldBe
			TlValidationError.SchemeInformationUriRequired
	}

	test("compile with an incomplete operator address shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState { validEditingState().copy(schemeOperatorAddress = testAddress.copy(country = "")) }
		vm.compile(outPath)

		(vm.state.value as TlBuilderDialogState.Editing).error shouldBe
			TlValidationError.SchemeOperatorAddressRequired
	}

	test("compile without a provider information URL names the provider") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState {
			val valid = validEditingState()
			valid.copy(tsps = valid.tsps.map { tsp -> tsp.copy(infoUrl = "") })
		}
		vm.compile(outPath)

		(vm.state.value as TlBuilderDialogState.Editing).error shouldBe
			TlValidationError.TspInfoUrlRequired("TSP One")
	}

	/** The form of [vm], which has to be open for editing. */
	fun formOf(vm: TlBuilderViewModel): TlBuilderDialogState.Editing =
		vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Editing>()

	/** A view model whose form Compile & Save has just refused, because its only provider has no information URL. */
	fun refusedForm(): TlBuilderViewModel {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		val form = validEditingState()
		vm.updateState { form.copy(tsps = form.tsps.map { it.copy(infoUrl = "") }) }
		vm.compile(outPath)
		formOf(vm).error shouldBe TlValidationError.TspInfoUrlRequired("TSP One")
		return vm
	}

	test("any change to the form clears why Compile & Save refused it") {
		/** Applies [change] to the form's only provider. */
		fun TlBuilderViewModel.updateTsp(change: (TspEditState) -> TspEditState) =
			updateState { form -> form.copy(tsps = form.tsps.map(change)) }

		val changes = mapOf<String, TlBuilderViewModel.() -> Unit>(
			"list name" to { updateState { it.copy(name = "other") } },
			"operator address" to {
				updateState { it.copy(schemeOperatorAddress = testAddress.copy(street = "Other")) }
			},
			"registration" to { updateState { it.copy(registerAfterCompile = !it.registerAfterCompile) } },
			"trade name" to { updateTsp { it.copy(tradeName = "Brand") } },
			"information URL" to { updateTsp { it.copy(infoUrl = "https://tsp.omnisign.test") } },
			"provider address" to { updateTsp { it.copy(address = testAddress.copy(street = "Other")) } },
			"added provider" to { addTsp() },
			"removed provider" to { removeTsp(formOf(this).tsps.single().id) },
			"added service" to { addService(0) },
			"removed service" to { removeService(formOf(this).tsps.single().services.first().id) },
		)

		changes.filter { (_, change) -> formOf(refusedForm().apply(change)).error != null }.keys.shouldBeEmpty()
	}

	test("opening and closing a provider's card keeps why Compile & Save refused the form") {
		val vm = refusedForm()

		repeat(2) {
			val wasOpen = formOf(vm).tsps.single().expanded
			vm.updateState { form -> form.copy(tsps = form.tsps.map { it.copy(expanded = !it.expanded) }) }

			formOf(vm).tsps.single().expanded shouldBe !wasOpen
			formOf(vm).error shouldBe TlValidationError.TspInfoUrlRequired("TSP One")
		}
	}

	test("compile with an incomplete provider address names the provider") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState {
			val valid = validEditingState()
			valid.copy(tsps = valid.tsps.map { tsp -> tsp.copy(address = testAddress.copy(street = "")) })
		}
		vm.compile(outPath)

		(vm.state.value as TlBuilderDialogState.Editing).error shouldBe
			TlValidationError.TspAddressRequired("TSP One")
	}

	test("the compiled draft carries the scheme fields and both addresses") {
		runTest(testDispatcher) {
			val draft = slot<CustomTrustedListDraft>()
			every { compilerPort.compileTo(capture(draft), any()) } returns writtenUri.right()
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }

			vm.compile(outPath)
			advanceUntilIdle()

			val compiled = draft.captured
			compiled.schemeName shouldBe "Test Scheme"
			compiled.schemeInformationUri shouldBe "https://omnisign.test/tl"
			compiled.schemeOperatorAddress?.streetAddress shouldBe "Technicka 2"
			compiled.schemeOperatorAddress?.electronicAddress shouldBe "mailto:tl@omnisign.test"
			compiled.trustServiceProviders.single().infoUrl shouldBe "https://tsp.omnisign.test"
			compiled.trustServiceProviders.single().address?.locality shouldBe "Praha"
		}
	}

	test("compile with empty TSPs shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState {
			it.copy(
				name = "test",
				territory = "CZ",
				schemeOperatorName = "Operator",
				schemeName = "Scheme",
				schemeInformationUri = "https://omnisign.test/tl",
				schemeOperatorAddress = testAddress,
			)
		}
		vm.compile(outPath)

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.error shouldBe TlValidationError.TspRequired
	}

	test("compile with incomplete service shows validation error") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.updateState {
			it.copy(
				name = "test",
				territory = "CZ",
				schemeOperatorName = "Operator",
				schemeName = "Scheme",
				schemeInformationUri = "https://omnisign.test/tl",
				schemeOperatorAddress = testAddress,
				tsps = listOf(
					TspEditState(
						name = "TSP1",
						infoUrl = "https://tsp.test",
						address = testAddress,
						services = listOf(ServiceEditState(name = "Svc1")),
					)
				),
			)
		}
		vm.compile(outPath)

		val editing = vm.state.value as TlBuilderDialogState.Editing
		editing.error shouldBe TlValidationError.ServiceTypeRequired("TSP1", "Svc1")
	}

	test("compile with valid data and successful compilation transitions to Success") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			vm.compile(outPath)

			advanceUntilIdle()

			val success = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>()
			success.outputFile shouldBe "/output/test.xml"
			val tlConfig = success.tlConfig
			tlConfig.shouldNotBeNull()
			tlConfig.name shouldBe "test"
			tlConfig.source shouldBe writtenUri

			verify(exactly = 1) { compilerPort.compileTo(any<CustomTrustedListDraft>(), eq("/output/test.xml")) }
		}
	}

	test("a list saved under a Windows path with spaces is registered under the URI the compiler returns") {
		runTest(testDispatcher) {
			val windowsPath = "C:\\Users\\Tester\\Trusted lists\\corp.xml"
			val compiledUri = "file:///C:/Users/Tester/Trusted%20lists/corp.xml"
			every { compilerPort.compileTo(any(), windowsPath) } returns compiledUri.right()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			vm.compile(windowsPath)

			advanceUntilIdle()

			val success = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>()
			success.outputFile shouldBe windowsPath
			success.tlConfig.shouldNotBeNull().source shouldBe compiledUri
		}
	}

	test("compile with registerAfterCompile=false returns null tlConfig") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState().copy(registerAfterCompile = false) }
			vm.compile(outPath)

			advanceUntilIdle()

			val success = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>()
			success.tlConfig.shouldBeNull()
		}
	}

	test("compile with compiler failure transitions to Error") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns ConfigurationError.SaveFailed(
				LocalizableText.Literal("Write failed")
			).left()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			vm.compile(outPath)

			advanceUntilIdle()

			val error = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>()
			error.content shouldBe ErrorMessage.Domain(LocalizableText.Literal("Write failed"), null)
		}
	}

	test("a list that cannot be written says why in the user's language, or names the JVM error that stopped it") {
		runTest(testDispatcher) {
			val refused = WriteRefusedException(Path(outPath), WriteRefusedException.Refusal.READ_ONLY)
			val missing = NoClassDefFoundError("java/nio/channels/FileChannel")
			every { compilerPort.compileTo(any(), any()) } returnsMany listOf(
				ConfigurationError.trustedListWriteFailed("Corp", outPath, refused.message.toString(), refused).left(),
				ConfigurationError.trustedListWriteFailed("Corp", outPath, "$missing", missing).left(),
			)
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState().copy(name = "Corp") }

			listOf(getString(Res.string.error_write_read_only), "$missing").forEach { reason ->
				vm.compile(outPath)
				advanceUntilIdle()

				vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>().content shouldBe ErrorMessage.Domain(
					ConfigurationError.trustedListWriteFailed("Corp", outPath, reason).text,
					null,
				)
				vm.backToForm()
			}
		}
	}

	test("compile without compiler port transitions to Error") {
		val vm = TlBuilderViewModel(compilerPort = null, testDispatcher)
		vm.open {}
		vm.updateState { validEditingState() }
		vm.compile(outPath)

		val error = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>()
		error.content shouldBe ErrorMessage.CompilerUnavailable
	}

	test("a failed compilation keeps the form, and Back to form returns to it as it was") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns ConfigurationError.SaveFailed(
				LocalizableText.Literal("Write failed")
			).left()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			val form = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Editing>()
			vm.compile(outPath)
			advanceUntilIdle()

			vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>().form shouldBe form
			vm.backToForm()

			vm.state.value shouldBe form
		}
	}

	test("Back to form returns to the form without the reason an earlier refusal gave, which no longer applies") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns ConfigurationError.SaveFailed(
				LocalizableText.Literal("Write failed")
			).left()
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			vm.addTsp()
			vm.compile(outPath)
			vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Editing>().error shouldBe
				TlValidationError.TspNameRequired(2)
			vm.removeTsp(formOf(vm).tsps[1].id)
			val form = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Editing>()

			vm.compile(outPath)
			advanceUntilIdle()
			vm.backToForm()

			vm.state.value shouldBe form.copy(error = null)
		}
	}

	test("Back to form leaves an error without a form, and every other state, as it is") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			val unavailable = TlBuilderViewModel(compilerPort = null, testDispatcher)
			unavailable.open {}
			unavailable.updateState { validEditingState() }
			unavailable.compile(outPath)
			val error = unavailable.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>()
			error.form.shouldBeNull()
			unavailable.backToForm()
			unavailable.state.value shouldBe error

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.backToForm()
			vm.state.value shouldBe TlBuilderDialogState.Idle
			vm.open {}
			vm.updateState { validEditingState() }
			val form = vm.state.value
			vm.backToForm()
			vm.state.value shouldBe form
			vm.compile(outPath)
			advanceUntilIdle()
			val success = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>()
			vm.backToForm()
			vm.state.value shouldBe success
		}
	}

	test("a list compiled for registration is added once, through the function the builder was opened with") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			val registered = mutableListOf<CustomTrustedListConfig>()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open { registered += it }
			vm.updateState { validEditingState() }
			vm.compile(outPath)
			advanceUntilIdle()

			val tlConfig = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>().tlConfig.shouldNotBeNull()
			registered shouldBe listOf(tlConfig)
			vm.dismiss()
			registered shouldHaveSize 1
		}
	}

	test("a second compile while the first one runs compiles and adds the list no second time") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			val registered = mutableListOf<CustomTrustedListConfig>()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open { registered += it }
			vm.updateState { validEditingState() }
			vm.compile(outPath)
			vm.compile(outPath)
			advanceUntilIdle()

			registered shouldHaveSize 1
			verify(exactly = 1) { compilerPort.compileTo(any(), any()) }
		}
	}

	test("a list compiled without registration, or not compiled, is added nowhere") {
		runTest(testDispatcher) {
			val registered = mutableListOf<CustomTrustedListConfig>()
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)

			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			vm.open { registered += it }
			vm.updateState { validEditingState().copy(registerAfterCompile = false) }
			vm.compile(outPath)
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>()

			every { compilerPort.compileTo(any(), any()) } returns ConfigurationError.SaveFailed(
				LocalizableText.Literal("Write failed")
			).left()
			vm.open { registered += it }
			vm.updateState { validEditingState() }
			vm.compile(outPath)
			advanceUntilIdle()
			vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>()

			registered.shouldBeEmpty()
		}
	}

	test("a list compiled after the builder is reopened is added through the function of the latest opening") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			val toSettings = mutableListOf<CustomTrustedListConfig>()
			val toProfile = mutableListOf<CustomTrustedListConfig>()

			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open { toSettings += it }
			vm.dismiss()
			vm.open { toProfile += it }
			vm.updateState { validEditingState() }
			vm.compile(outPath)
			advanceUntilIdle()

			toSettings.shouldBeEmpty()
			toProfile.single().name shouldBe "test"
		}
	}

	test("updateState applies the transform to the editing state") {
		val vm = TlBuilderViewModel(compilerPort, testDispatcher)
		vm.open {}
		vm.compile(outPath)
		val withError = vm.state.value as TlBuilderDialogState.Editing
		withError.error.shouldNotBeNull()

		vm.updateState { it.copy(name = "new-name", error = null) }
		val cleared = vm.state.value as TlBuilderDialogState.Editing
		cleared.error.shouldBeNull()
		cleared.name shouldBe "new-name"
	}

	test("an incomplete form says what is missing without asking where to save") {
		runTest(testDispatcher) {
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState().copy(schemeName = "") }
			var asked = 0
			vm.compileToChosenFile {
				asked++
				outPath
			}
			advanceUntilIdle()

			asked shouldBe 0
			(vm.state.value as TlBuilderDialogState.Editing).error shouldBe TlValidationError.SchemeNameRequired
			verify(exactly = 0) { compilerPort.compileTo(any(), any()) }
		}
	}

	test("a complete form asks where to save once and compiles into the file chosen") {
		runTest(testDispatcher) {
			every { compilerPort.compileTo(any(), any()) } returns writtenUri.right()
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			var asked = 0
			vm.compileToChosenFile {
				asked++
				outPath
			}
			advanceUntilIdle()

			asked shouldBe 1
			vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Success>().outputFile shouldBe outPath
			verify(exactly = 1) { compilerPort.compileTo(any(), eq(outPath)) }
		}
	}

	test("cancelling the save dialog compiles nothing and leaves the form as it was") {
		runTest(testDispatcher) {
			val vm = TlBuilderViewModel(compilerPort, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			val before = vm.state.value
			vm.compileToChosenFile { null }
			advanceUntilIdle()

			vm.state.value shouldBe before
			verify(exactly = 0) { compilerPort.compileTo(any(), any()) }
		}
	}

	test("without a compiler, Compile & Save says so without asking where to save") {
		runTest(testDispatcher) {
			val vm = TlBuilderViewModel(compilerPort = null, testDispatcher)
			vm.open {}
			vm.updateState { validEditingState() }
			var asked = 0
			vm.compileToChosenFile {
				asked++
				outPath
			}
			advanceUntilIdle()

			asked shouldBe 0
			val error = vm.state.value.shouldBeInstanceOf<TlBuilderDialogState.Error>()
			error.content shouldBe ErrorMessage.CompilerUnavailable
		}
	}
})

/**
 * The postal and electronic address ETSI TS 119612 requires of the scheme operator and of every
 * provider; the same value serves both in these specs.
 */
private val testAddress = AddressEditState(
	street = "Technicka 2",
	locality = "Praha",
	country = "CZ",
	electronicAddress = "mailto:tl@omnisign.test",
)

/**
 * Build a fully-populated [TlBuilderDialogState.Editing] state that passes validation.
 */
private fun validEditingState(): TlBuilderDialogState.Editing = TlBuilderDialogState.Editing(
	name = "test",
	territory = "CZ",
	schemeOperatorName = "Test Operator",
	schemeName = "Test Scheme",
	schemeInformationUri = "https://omnisign.test/tl",
	schemeOperatorAddress = testAddress,
	registerAfterCompile = true,
	tsps = listOf(
		TspEditState(
			name = "TSP One",
			infoUrl = "https://tsp.omnisign.test",
			address = testAddress,
			services = listOf(
				ServiceEditState(
					name = "CA Service",
					typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
					status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
					certificatePath = "/path/to/cert.pem",
				)
			),
		)
	),
)




