package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import arrow.core.right
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.ui.toast.LocalToastService
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.certdetails_trust_add_tooltip
import omnisign.composeapp.generated.resources.settings_certadd_already_trusted
import org.jetbrains.compose.resources.getString
import kotlin.time.Instant

/**
 * UI tests for [CertificateDetailsDialog]: its add-to-trusted button reports what adding the certificate did, so a
 * certificate the trust store already trusts is reported as such, not as added, and its trust is left as it was.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class CertificateDetailsDialogTest : FunSpec({

	test("adding a certificate the global scope trusts as ANY says it is already trusted and writes nothing") {
		val trusted = TrustedCertificate(
			fingerprint = "sha256-0123",
			subjectDN = "CN=Test Root",
			notBefore = Instant.fromEpochSeconds(0),
			notAfter = Instant.fromEpochSeconds(4_000_000_000),
			type = TrustedCertificateType.ANY,
		)
		val store: TrustStore = mockk {
			coEvery { inspect(any()) } returns trusted.right()
			coEvery { list(TrustScope.Global) } returns listOf(trusted).right()
		}
		val toasts = ToastService(CoroutineScope(StandardTestDispatcher()))
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		val adder = TrustedCertificateAdder(
			activeProfileName = null,
			store = store,
			ioDispatcher = Dispatchers.Unconfined,
		)
		val addLabel = getString(Res.string.certdetails_trust_add_tooltip)
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(
					LocalUriHandler provides uriHandler,
					LocalToastService provides toasts,
					LocalTrustedCertificateAdder provides adder,
				) {
					CertificateDetailsDialog(
						chain = listOf(rootLink()),
						trustRole = TrustedCertificateType.CA,
						onDismiss = {},
					)
				}
			}

			onNodeWithContentDescription(addLabel).performClick()
			waitUntil(timeoutMillis = 5_000) { toasts.active.value != null }
		}

		toasts.active.value?.message?.text shouldBe ToastText.Resource(Res.string.settings_certadd_already_trusted)
		coVerify(exactly = 0) { store.add(any(), any(), any(), any()) }
		coVerify(exactly = 0) { store.setType(any(), any(), any()) }
		opened.shouldBeEmpty()
	}
})

/**
 * A self-signed root as the dialog lists it, with no detail sections; the mocked trust store never parses its bytes.
 */
private fun rootLink() = CertificateChainLink(
	commonName = "Test Root",
	subjectDN = "CN=Test Root",
	selfSigned = true,
	trustedVia = emptyList(),
	details = emptyList(),
	der = byteArrayOf(1, 2, 3),
)
