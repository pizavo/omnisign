package cz.pizavo.omnisign.ui.layout

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.CA
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.TSA
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import cz.pizavo.omnisign.ui.model.TrustedCertificateAddOutcome
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Instant

/**
 * Unit tests for [TrustedCertificateAdder]: adding a certificate from the certificate-details dialog never takes a role
 * away from it. A certificate trusted where it is added, as ANY or in the role asked for, is left as it is and reported
 * as already trusted; one trusted there in the other role becomes trusted as ANY; and in a profile without a reference
 * to it, the role the global scope gives it counts as the role it has. Each write is reported as a change, for a list
 * of the trusted certificates to reload, and nothing else is.
 */
class TrustedCertificateAdderTest : FunSpec({

	test("a certificate trusted nowhere is added to the global scope in the role asked for") {
		val store = storeWith()

		addThrough(store, CA) shouldBe TrustedCertificateAddOutcome.Added

		coVerify(exactly = 1) { store.add(TrustScope.Global, DER, CA, "validation report") }
		coVerify(exactly = 0) { store.setType(any(), any(), any()) }
	}

	test("a certificate the global scope trusts as ANY or in the role asked for is left as it is") {
		for ((held, asked) in listOf(ANY to CA, ANY to TSA, CA to CA, TSA to TSA)) {
			val store = storeWith(global = held)

			addThrough(store, asked) shouldBe TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.AlreadyTrusted)

			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
			coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		}
	}

	test("a certificate the global scope trusts in the other role becomes trusted as ANY there") {
		for ((held, asked) in listOf(TSA to CA, CA to TSA)) {
			val store = storeWith(global = held)

			addThrough(store, asked) shouldBe TrustedCertificateAddOutcome.Widened(held)

			coVerify(exactly = 1) { store.setType(TrustScope.Global, FINGERPRINT, ANY) }
			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
		}
	}

	test("a certificate the profile trusts as ANY or in the role asked for is reported as trusted in the profile") {
		for ((held, asked) in listOf(ANY to CA, CA to CA, TSA to TSA)) {
			val store = storeWith(inProfile = held)

			addThrough(store, asked, toProfile = true) shouldBe
				TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.AlreadyTrustedInProfile)

			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
			coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		}
	}

	test("a certificate the profile trusts in the other role becomes ANY there, whatever the global scope gives it") {
		for (global in listOf(null, ANY, CA)) {
			val store = storeWith(global = global, inProfile = TSA)

			addThrough(store, CA, toProfile = true) shouldBe TrustedCertificateAddOutcome.Widened(TSA)

			coVerify(exactly = 1) { store.setType(PROFILE, FINGERPRINT, ANY) }
			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
		}
	}

	test("in a profile without a reference, a global role that covers the one asked for leaves the profile as it is") {
		for ((held, asked) in listOf(ANY to CA, ANY to TSA, CA to CA, TSA to TSA)) {
			val store = storeWith(global = held)

			addThrough(store, asked, toProfile = true) shouldBe
				TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.AlreadyTrusted)

			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
			coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		}
	}

	test("in a profile without a reference, a global role that is the other one gives the profile a reference as ANY") {
		for ((held, asked) in listOf(TSA to CA, CA to TSA)) {
			val store = storeWith(global = held)

			addThrough(store, asked, toProfile = true) shouldBe TrustedCertificateAddOutcome.Widened(held)

			coVerify(exactly = 1) { store.add(PROFILE, DER, ANY, "validation report") }
			coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		}
	}

	test("a certificate trusted nowhere is added to the profile in the role asked for") {
		val store = storeWith()

		addThrough(store, TSA, toProfile = true) shouldBe TrustedCertificateAddOutcome.Added

		coVerify(exactly = 1) { store.add(PROFILE, DER, TSA, "validation report") }
	}

	test("with no profile selected, adding to the active profile adds to the global scope") {
		val store = storeWith(inProfile = TSA)
		val adder = TrustedCertificateAdder(
			activeProfileName = null,
			store = store,
			ioDispatcher = Dispatchers.Unconfined,
		)

		adder.add(DER, toActiveProfile = true, type = CA) shouldBe TrustedCertificateAddOutcome.Added

		coVerify(exactly = 1) { store.add(TrustScope.Global, DER, CA, "validation report") }
	}

	test("a trust store failure is reported with its message, and nothing is written after it") {
		val failure = TrustStoreError.StorageFailed(LocalizableText.Literal("Disk full")).left()
		val failed =
			TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.Domain(LocalizableText.Literal("Disk full")))

		val unreadable = storeWith().also { coEvery { it.inspect(any()) } returns failure }
		addThrough(unreadable, CA) shouldBe failed
		coVerify(exactly = 0) { unreadable.list(any()) }

		for (listed in listOf(PROFILE, TrustScope.Global)) {
			val store = storeWith().also { coEvery { it.list(listed) } returns failure }
			addThrough(store, CA, toProfile = true) shouldBe failed
			coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
			coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		}

		val refusingAdd = storeWith().also { coEvery { it.add(any(), any(), any(), any()) } returns failure }
		addThrough(refusingAdd, CA) shouldBe failed

		val refusingType = storeWith(global = TSA).also { coEvery { it.setType(any(), any(), any()) } returns failure }
		addThrough(refusingType, CA) shouldBe failed
	}

	test("each write reports one change, whether the certificate was added or given both roles") {
		for ((store, toProfile) in listOf(
			storeWith() to false,
			storeWith(global = TSA) to false,
			storeWith(global = TSA) to true,
			storeWith(inProfile = TSA) to true,
		)) {
			var changes = 0

			addThrough(store, CA, toProfile) { changes++ }

			changes shouldBe 1
		}
	}

	test("a certificate left as it is and a trust store failure report no change") {
		val failure = TrustStoreError.operationFailed().left()
		for (store in listOf(
			storeWith(global = ANY),
			storeWith(global = CA),
			storeWith().also { coEvery { it.inspect(any()) } returns failure },
			storeWith().also { coEvery { it.add(any(), any(), any(), any()) } returns failure },
			storeWith(global = TSA).also { coEvery { it.setType(any(), any(), any()) } returns failure },
		)) {
			var changes = 0

			addThrough(store, CA) { changes++ }

			changes shouldBe 0
		}
	}

	test("a write reports its change even when the dialog that asked for it has closed meanwhile") {
		var changes = 0
		val dialog = Job()
		val store = storeWith().also {
			coEvery { it.add(any(), any(), any(), any()) } answers {
				dialog.cancel()
				certificate(CA).right()
			}
		}

		CoroutineScope(dialog + Dispatchers.Default).launch { addThrough(store, CA) { changes++ } }.join()

		changes shouldBe 1
	}
})

/** The DER bytes of the certificate these specs add; the mocked store never parses them. */
private val DER = byteArrayOf(1, 2, 3)

/** The fingerprint the mocked store reads [DER] as. */
private const val FINGERPRINT = "sha256-0123"

/** The scope of the active profile these specs add to. */
private val PROFILE = TrustScope.Profile("Work")

/**
 * The certificate with [FINGERPRINT] as a scope trusting it in the role [type] lists it.
 */
private fun certificate(type: TrustedCertificateType) = TrustedCertificate(
	fingerprint = FINGERPRINT,
	subjectDN = "CN=Test Root",
	notBefore = Instant.fromEpochSeconds(0),
	notAfter = Instant.fromEpochSeconds(4_000_000_000),
	type = type,
)

/**
 * A trust store that reads any bytes as the certificate with [FINGERPRINT], whose global scope trusts it in the role
 * [global] and whose [PROFILE] scope in the role [inProfile], `null` meaning not at all, and whose writes succeed.
 */
private fun storeWith(global: TrustedCertificateType? = null, inProfile: TrustedCertificateType? = null): TrustStore =
	mockk {
		coEvery { inspect(any()) } returns certificate(ANY).right()
		coEvery { list(TrustScope.Global) } returns listOfNotNull(global?.let(::certificate)).right()
		coEvery { list(PROFILE) } returns listOfNotNull(inProfile?.let(::certificate)).right()
		coEvery { add(any(), any(), any(), any()) } answers { certificate(thirdArg()).right() }
		coEvery { setType(any(), any(), any()) } returns Unit.right()
	}

/**
 * Add [DER] in the role [type] through an adder over [store] whose active profile is [PROFILE], to that profile when
 * [toProfile] is `true` and to the global scope otherwise, with [onChanged] told of each write.
 */
private suspend fun addThrough(
	store: TrustStore,
	type: TrustedCertificateType,
	toProfile: Boolean = false,
	onChanged: () -> Unit = {},
) = TrustedCertificateAdder(
	activeProfileName = PROFILE.name,
	store = store,
	ioDispatcher = Dispatchers.Unconfined,
	onChanged = onChanged,
).add(DER, toActiveProfile = toProfile, type = type)
