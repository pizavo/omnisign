package cz.pizavo.omnisign.data.service

import java.security.Provider
import java.util.concurrent.atomic.AtomicInteger
import javax.smartcardio.CardTerminals
import javax.smartcardio.TerminalFactorySpi

/**
 * Terminal factory of the test-only type [TYPE], which [PcscContextRecovery.openTerminals] builds
 * through [javax.smartcardio.TerminalFactory.getInstance] while [Registration] is installed, so that
 * its specs never build the JDK's `PC/SC` factory and never reach the real smart-card stack.
 *
 * Each instance counts itself in [built] and hands out [terminals]; while [failure] is set, the
 * constructor throws with that PC/SC code, as the JDK's factory does while the smart-card service is
 * down.  The state is static, so a spec sets it before each test.
 */
class FakeTerminalFactorySpi : TerminalFactorySpi() {

	init {
		failure?.let { error(it) }
		built.incrementAndGet()
	}

	override fun engineTerminals(): CardTerminals = checkNotNull(terminals) { "No terminals set" }

	/**
	 * Security provider that offers [FakeTerminalFactorySpi] as the terminal factory type [TYPE] and
	 * nothing else; a spec adds it before its tests and removes it after them.
	 */
	class Registration : Provider(NAME, "1.0", "OmniSign test terminal factory") {

		init {
			put("TerminalFactory.$TYPE", FakeTerminalFactorySpi::class.java.name)
		}
	}

	companion object {

		/**
		 * The terminal factory type that only [Registration] offers.
		 */
		const val TYPE = "OmniSign-Test"

		/**
		 * The name under which [Registration] is installed and removed.
		 */
		const val NAME = "OmniSignTestTerminals"

		/**
		 * The terminals every factory hands out.
		 */
		@Volatile
		var terminals: CardTerminals? = null

		/**
		 * The PC/SC code building a factory fails with, such as `SCARD_E_NO_SERVICE`, or `null`
		 * while factories can be built.
		 */
		@Volatile
		var failure: String? = null

		/**
		 * How many factories have been built.
		 */
		val built = AtomicInteger()
	}
}
