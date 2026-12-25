package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import org.bouncycastle.crypto.CryptoServiceConstraintsException
import org.bouncycastle.crypto.CryptoServiceProperties
import org.bouncycastle.crypto.CryptoServicePurpose
import org.bouncycastle.crypto.CryptoServicesConstraints
import org.bouncycastle.crypto.CryptoServicesRegistrar
import org.bouncycastle.crypto.constraints.DefaultServiceProperties
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that BouncyCastle asks the current [DocumentWork] before it verifies a signature, through a
 * [VerificationWorkCheck] that leaves the constraints which applied before in place.
 */
class VerificationWorkCheckTest : FunSpec({

	/** A service that BouncyCastle is about to start for [purpose]. */
	fun service(purpose: CryptoServicePurpose): CryptoServiceProperties =
		DefaultServiceProperties("RSA", 112, null, purpose)

	/** The work of an operation whose time is used up. */
	fun usedUp() = DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock())

	val unlimited = CryptoServicesConstraints { }

	test("a verification ends the operation whose time is used up") {
		shouldThrow<DocumentTooCostlyError> {
			usedUp().run { VerificationWorkCheck(unlimited).check(service(CryptoServicePurpose.VERIFYING)) }
		}
	}

	test("anything but a verification goes on") {
		shouldNotThrowAny {
			usedUp().run {
				CryptoServicePurpose.entries.filter { it != CryptoServicePurpose.VERIFYING }
					.forEach { VerificationWorkCheck(unlimited).check(service(it)) }
			}
		}
	}

	test("a verification outside an operation goes on") {
		shouldNotThrowAny { VerificationWorkCheck(unlimited).check(service(CryptoServicePurpose.VERIFYING)) }
	}

	test("the constraints that applied before are asked for every service, and may refuse it") {
		val asked = mutableListOf<CryptoServicePurpose>()
		val earlier = CryptoServicesConstraints {
			asked += it.purpose
			if (it.purpose == CryptoServicePurpose.SIGNING) throw CryptoServiceConstraintsException("refused")
		}

		VerificationWorkCheck(earlier).check(service(CryptoServicePurpose.VERIFYING))
		shouldThrow<CryptoServiceConstraintsException> {
			VerificationWorkCheck(earlier).check(service(CryptoServicePurpose.SIGNING))
		}

		asked shouldContainExactly listOf(CryptoServicePurpose.VERIFYING, CryptoServicePurpose.SIGNING)
	}

	test("BouncyCastle itself asks once an operation has run") {
		DocumentWork(DocumentWorkLimits(1.seconds), WorkClock()).run { }

		shouldThrow<DocumentTooCostlyError> {
			usedUp().run { CryptoServicesRegistrar.checkConstraints(service(CryptoServicePurpose.VERIFYING)) }
		}
	}
})
