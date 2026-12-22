package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Verifies that [DssTokenService.discoverTokens] waits for the discovery in flight to finish before it lists the
 * tokens that discovery cached, and that a listing cancelled while it waits ends cancelled rather than with a failed
 * discovery, which a signature would report as finding no certificate. The discoverer is a MockK [Pkcs11Discoverer]
 * whose running flag the spec sets; the services that would probe a library are strict mocks, which no test reaches.
 */
class DssTokenServiceDiscoverTokensTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-LIST", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A token service whose discoverer is running while [running] holds `true`, and has cached [cached]. */
	fun service(running: MutableStateFlow<Boolean>, cached: List<TokenInfo> = emptyList()) = DssTokenService(
		mockk<PasswordCallback>(),
		pkcs11Discoverer = mockk {
			every { discoveryRunning } returns running
			every { getCachedTokens() } returns cached
		},
		probeCache = mockk(),
		candidateCollector = mockk(),
		prober = mockk(),
	)

	test("a listing waits for the discovery in flight, then lists the tokens it cached") {
		val running = MutableStateFlow(true)
		val listing = async { service(running, listOf(card)).discoverTokens() }
		running.subscriptionCount.first { it > 0 }

		listing.isCompleted shouldBe false
		running.value = false

		listing.await().shouldBeRight().filter { it.type == TokenType.PKCS11 } shouldBe listOf(card)
	}

	test("a listing cancelled while a discovery runs ends cancelled, not with a failed discovery") {
		val running = MutableStateFlow(true)
		var outcome: OperationResult<List<TokenInfo>>? = null
		val listing = launch { outcome = service(running).discoverTokens() }
		running.subscriptionCount.first { it > 0 }

		listing.cancelAndJoin()

		listing.isCancelled shouldBe true
		outcome.shouldBeNull()
	}
})
