package cz.pizavo.omnisign

import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.io.IOException
import java.security.KeyStore

/**
 * Verifies that [loadKeyStore] opens the keystore of the server's TLS certificate with exactly the password it is
 * given, as PKCS#12 or JKS after the name of the file, and names a file that does not exist.
 *
 * The keystores are written for each test and hold no entry. The password protects them all the same: a file opened
 * with another one is refused.
 */
class LoadKeyStoreTest : FunSpec({

	val password = " Keystore 1234 "

	/** A file called [name] with an empty keystore of the given [type] in it, protected by the password. */
	fun keyStoreFile(name: String, type: String): File = File(tempdir(), name).also { file ->
		val keyStore = KeyStore.getInstance(type).apply { load(null, null) }
		file.outputStream().use { keyStore.store(it, password.toCharArray()) }
	}

	test("a keystore opens with the exact password, spaces around it included, and with no other") {
		for ((name, type) in listOf("tls.p12" to "PKCS12", "tls.pfx" to "PKCS12", "tls.jks" to "JKS")) {
			val path = keyStoreFile(name, type).path

			withClue(name) {
				loadKeyStore(path, password.sensitive()).type shouldBe type
				shouldThrow<IOException> { loadKeyStore(path, password.trim().sensitive()) }
			}
		}
	}

	test("a keystore file that does not exist is named") {
		val path = File(tempdir(), "missing.p12").path

		shouldThrow<IllegalArgumentException> { loadKeyStore(path, password.sensitive()) }.message shouldContain path
	}
})
