package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.service.http.commons.FileCacheDataLoader
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.util.Date

/**
 * Verifies that [DssTrustedListCompilerAdapter] returns a source DSS can load for the list it
 * wrote, tells a draft the compiler rejects from a list it could not write, and returns a JVM error
 * in the compiler or in the write rather than throwing it. What the desktop's trusted list builder can run into is
 * keyed, so that it shows in the user's language, with the reason the failure gave; the English says what the CLI
 * does. A list already in the file, which DSS may be reading meanwhile, is replaced whole or stays as it was.
 */
class DssTrustedListCompilerAdapterTest : FunSpec({

	val adapter = DssTrustedListCompilerAdapter(TrustedListCompiler())
	val tmpDir = tempdir()

	/** Write a throwaway self-signed certificate as DER under [fileName] and return its path. */
	fun certificatePath(fileName: String): String {
		val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
		val name = X500Name("CN=Adapter Test CA,O=OmniSign Test")
		val now = System.currentTimeMillis()
		val holder = JcaX509v3CertificateBuilder(
			name,
			BigInteger.valueOf(now),
			Date(now - 1000L),
			Date(now + 365L * 24 * 60 * 60 * 1000),
			name,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.private))
		val certificate = JcaX509CertificateConverter().getCertificate(holder)
		return File(tmpDir, fileName).also { it.writeBytes(certificate.encoded) }.absolutePath
	}

	val address = TrustedListAddress(
		streetAddress = "Technicka 2",
		locality = "Praha",
		countryName = "CZ",
		electronicAddress = "mailto:tl@omnisign.test",
	)

	/** A draft complete enough to compile, whose one service is anchored by [certificatePath]. */
	fun draft(name: String, certificatePath: String) = CustomTrustedListDraft(
		name = name,
		territory = "CZ",
		schemeOperatorName = "OmniSign Test Operator",
		schemeOperatorAddress = address,
		schemeName = "OmniSign internal trust anchors",
		schemeInformationUri = "https://omnisign.test/tl/about",
		trustServiceProviders = listOf(
			TrustServiceProviderDraft(
				name = "OmniSign Test TSP",
				tradeName = null,
				address = address,
				infoUrl = "https://tsp.omnisign.test",
				services = listOf(
					TrustServiceDraft(
						name = "Internal CA",
						typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
						status = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
						certificatePath = certificatePath,
					),
				),
			),
		),
	)

	test("the written list's source is one DSS loads, even under a path with spaces") {
		val target = File(tmpDir, "trusted lists/corp list.xml")

		val source = adapter.compileTo(draft("Corp", certificatePath("corp.der")), target.absolutePath)
			.shouldBeRight()

		val reader = CommonsDataLoader().apply { acceptedProtocols = listOf(Protocol.FILE) }
		val loader = FileCacheDataLoader(reader).apply { setFileCacheDirectory(tempdir()) }
		DSSUtils.toByteArray(loader.getDocument(source, true)) shouldBe target.readBytes()
	}

	test("a draft the compiler rejects is an invalid configuration named once, and nothing is written") {
		val target = File(tmpDir, "rejected.xml")
		val broken = draft("Broken list", File(tmpDir, "absent.der").absolutePath)

		val error = adapter.compileTo(broken, target.absolutePath).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()

		val failure = error.cause.shouldBeInstanceOf<TrustedListCompilationException>()
		val reason = failure.failure.message.shouldNotBeNull()
		reason shouldContain "absent.der"
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_COMPILE_FAILED, "Broken list", reason)
		error.message shouldBe "Failed to compile trusted list 'Broken list': $reason"
		error.message shouldBe failure.message
		target.exists() shouldBe false
	}

	test("compiling alone says once that a rejected draft failed to compile") {
		val broken = draft("Broken list", File(tmpDir, "missing.der").absolutePath)

		val error = adapter.compile(broken).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
		Regex("Failed to compile trusted list").findAll(error.message).count() shouldBe 1
	}

	test("an incomplete draft is an invalid configuration with the compiler's list of what is missing") {
		val error = adapter.compile(CustomTrustedListDraft(name = "Half finished", territory = "CZ")).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
		error.message shouldStartWith
			"Trusted list 'Half finished' cannot be compiled — ETSI TS 119612 requires: scheme operator name, "
	}

	test("a JVM error in the compiler is an invalid configuration that names the list and the error") {
		val compiler = mockk<TrustedListCompiler> {
			every { compile(any()) } throws NoClassDefFoundError("javax/lang/model/SourceVersion")
		}

		val error = DssTrustedListCompilerAdapter(compiler).compile(draft("Corp", "corp.der")).shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.InvalidConfiguration>()
		error.text shouldBe LocalizableText.of(
			MessageKey.CONFIG_TRUSTED_LIST_COMPILE_FAILED,
			"Corp",
			"java.lang.NoClassDefFoundError: javax/lang/model/SourceVersion",
		)
		error.message shouldBe "Failed to compile trusted list 'Corp': " +
			"java.lang.NoClassDefFoundError: javax/lang/model/SourceVersion"
		error.cause.shouldBeInstanceOf<NoClassDefFoundError>()
	}

	test("a compiled list that cannot be written is a save failure") {
		val occupied = File(tmpDir, "occupied").apply { mkdirs() }.absolutePath

		val error = adapter.compileTo(draft("Corp", certificatePath("occupied.der")), occupied).shouldBeLeft()
			.shouldBeInstanceOf<ConfigurationError.SaveFailed>()

		val refusal = error.cause.shouldBeInstanceOf<WriteRefusedException>()
		refusal.refusal shouldBe WriteRefusedException.Refusal.DIRECTORY
		val reason = refusal.message.toString()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_TRUSTED_LIST_WRITE_FAILED, "Corp", occupied, reason)
		error.message shouldBe "Failed to write trusted list 'Corp' to $occupied: $reason"
	}

	/** Compile a list into [target] while every write fails with [failure], and return the error that makes. */
	fun saveFailureOf(target: File, failure: Throwable): ConfigurationError.SaveFailed {
		val draft = draft("Corp", certificatePath("${target.name}.der"))
		mockkStatic("cz.pizavo.omnisign.data.file.FileReplacementKt")
		return try {
			every { replaceFileContents(any(), any()) } throws failure
			adapter.compileTo(draft, target.absolutePath).shouldBeLeft()
				.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		} finally {
			unmockkStatic("cz.pizavo.omnisign.data.file.FileReplacementKt")
		}
	}

	test("a write that fails leaves the list that was there as it was, and is the cause of the error") {
		val target = File(tmpDir, "kept.xml").apply { writeText("the list in use") }
		val failure = IOException("No space left on device")

		val error = saveFailureOf(target, failure)

		error.cause shouldBe failure
		error.message shouldBe "Failed to write trusted list 'Corp' to ${target.absolutePath}: No space left on device"
		target.readText() shouldBe "the list in use"
	}

	test("a JVM error in the write is a save failure that names the list and the error") {
		val target = File(tmpDir, "unwritten.xml")

		val error = saveFailureOf(target, NoClassDefFoundError("java/nio/channels/FileChannel"))

		error.message shouldBe "Failed to write trusted list 'Corp' to ${target.absolutePath}: " +
			"java.lang.NoClassDefFoundError: java/nio/channels/FileChannel"
		error.cause.shouldBeInstanceOf<NoClassDefFoundError>()
	}

	test("a list read while it is compiled again is read whole, and is replaced whole or not at all") {
		val target = File(tmpDir, "in-use.xml").apply { writeText("the list in use") }
		val draft = draft("Corp", certificatePath("in-use.der"))

		val (result, read) = target.inputStream().use { reader ->
			adapter.compileTo(draft, target.absolutePath) to reader.readBytes().decodeToString()
		}

		read shouldBe "the list in use"
		result.fold(
			ifLeft = {
				it.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
				target.readText() shouldBe "the list in use"
			},
			ifRight = { target.readText() shouldContain "</TrustServiceStatusList>" },
		)
	}
})
