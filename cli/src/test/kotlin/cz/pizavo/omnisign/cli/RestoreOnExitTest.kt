package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [RestoreOnExit] restores exactly once, on close or from its shutdown hook, and that its shutdown hook
 * is registered from creation until close.
 */
class RestoreOnExitTest : FunSpec({

	test("the shutdown hook is registered until close, which restores once however often it is called") {
		var restores = 0
		val restore = RestoreOnExit { restores++ }
		Runtime.getRuntime().removeShutdownHook(restore.hook) shouldBe true
		Runtime.getRuntime().addShutdownHook(restore.hook)
		restore.close()
		restore.close()
		restores shouldBe 1
		Runtime.getRuntime().removeShutdownHook(restore.hook) shouldBe false
	}

	test("the shutdown hook restores if the JVM exits first, and close does not restore again") {
		var restores = 0
		val restore = RestoreOnExit { restores++ }
		restore.hook.run()
		restores shouldBe 1
		restore.close()
		restores shouldBe 1
	}
})
