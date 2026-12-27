package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.data.trust.certFingerprint
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.RenewalJob
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.port.RenewalLock
import cz.pizavo.omnisign.domain.port.RenewalRunRecordStore
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.CheckArchivalRenewalUseCase
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Verifies that signing, extending and the renewal check stop at a trust store that cannot be read
 * instead of going on without the certificates it holds, before a key is opened or a timestamp
 * requested, that a store whose index can be read but one of whose certificates cannot stops them
 * too, and that a store which was never used stops none of them.
 */
class UnreadableTrustStoreTest : FunSpec({

	val scene = autoClose(LoopbackSigning(tempdir()))
	val signer = scene.signer("Signer")
	val config = ResolvedConfig.resolve(scene.global(), null, null).getOrNull()!!

	/** A store that trusts both authorities of [scene] and whose index was damaged afterwards, with the index. */
	suspend fun damagedStore(): Pair<TrustStore, File> {
		val directory = scene.trustStoreDirectory(scene.signerCa, scene.timestampCa)
		val index = File(directory, "contents.cbor")
		index.writeText("damaged")
		return FileTrustStore(directory.toPath()) to index
	}

	/** Check that this error is the store's own about [index], which names the file and what to do. */
	fun OperationError.shouldNameUnreadable(index: File) {
		shouldBeInstanceOf<TrustStoreError.StorageFailed>()
		text shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_INDEX_UNREADABLE, index.absolutePath)
	}

	/**
	 * A store that trusts both authorities of [scene], whose index can be read and the file of whose
	 * certificate of the signers' authority [spoil] has spoilt.
	 */
	suspend fun storeLackingSignerCa(spoil: (File) -> Unit): TrustStore {
		val directory = scene.trustStoreDirectory(scene.signerCa, scene.timestampCa)
		spoil(File(directory, "${certFingerprint(scene.signerCa.encoded)}.der"))
		return FileTrustStore(directory.toPath())
	}

	/** Check that this error is the store's own about the certificate of the signers' authority alone. */
	fun OperationError.shouldNameSignerCa() {
		shouldBeInstanceOf<TrustStoreError.StorageFailed>()
		text shouldBe LocalizableText.of(
			MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE, scene.signerCa.subjectX500Principal.name,
		)
		details.shouldNotBeNull() shouldContain certFingerprint(scene.signerCa.encoded)
	}

	/** The document [signer] signed at [level] while the store could be read. */
	suspend fun signedAt(level: SignatureLevel, leaf: TestPki.Leaf = signer): ByteArray =
		scene.signing(leaf, scene.trusting(scene.signerCa, scene.timestampCa))
			.signDocument(scene.parameters(leaf, level))
			.shouldBeRight().outputBytes

	SignatureLevel.entries.forEach { level ->
		test("signing at ${level.name} fails with the store's error before the token is opened") {
			val (store, index) = damagedStore()
			val opened = scene.tokensOpened.get()
			val requested = scene.tsa.requestedDigests.size

			scene.signing(signer, store).signDocument(scene.parameters(signer, level)).shouldBeLeft()
				.shouldNameUnreadable(index)

			scene.tokensOpened.get() shouldBe opened
			scene.tsa.requestedDigests shouldHaveSize requested
		}
	}

	test("signing with a key from a file fails with the store's error before the file is opened") {
		val (store, index) = damagedStore()
		val parameters = scene.parameters(signer, PADES_BASELINE_B)
			.copy(keystoreFile = File(tempdir(), "missing.p12").absolutePath)

		scene.signing(signer, store).signDocument(parameters).shouldBeLeft().shouldNameUnreadable(index)
	}

	listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
		test("extending to ${level.name} fails with the store's error before a timestamp is requested") {
			val signed = signedAt(PADES_BASELINE_B)
			val (store, index) = damagedStore()
			val requested = scene.tsa.requestedDigests.size

			scene.archiving(store).extendDocument(ArchivingParameters(signed, "contract.pdf", level, config))
				.shouldBeLeft().shouldNameUnreadable(index)

			scene.tsa.requestedDigests shouldHaveSize requested
		}
	}

	test("the inspection for the timestamp dialog fails with the store's error") {
		val signed = signedAt(PADES_BASELINE_T)
		val (store, index) = damagedStore()

		scene.archiving(store).getDocumentTimestampInfo(signed, config).shouldBeLeft().shouldNameUnreadable(index)
	}

	listOf<Pair<String, (File) -> Unit>>(
		"missing" to { file -> check(file.delete()) },
		"damaged" to { file -> file.writeText("junk") },
	).forEach { (state, spoil) ->
		test("signing fails at every level, before the token is opened, when one trusted certificate is $state") {
			val store = storeLackingSignerCa(spoil)
			val opened = scene.tokensOpened.get()
			val requested = scene.tsa.requestedDigests.size

			SignatureLevel.entries.forEach { level ->
				scene.signing(signer, store).signDocument(scene.parameters(signer, level)).shouldBeLeft()
					.shouldNameSignerCa()
			}

			scene.tokensOpened.get() shouldBe opened
			scene.tsa.requestedDigests shouldHaveSize requested
		}

		test("extending fails, before a timestamp is requested, when one trusted certificate is $state") {
			val signed = signedAt(PADES_BASELINE_B)
			val store = storeLackingSignerCa(spoil)
			val requested = scene.tsa.requestedDigests.size

			listOf(PADES_BASELINE_T, PADES_BASELINE_LT, PADES_BASELINE_LTA).forEach { level ->
				scene.archiving(store).extendDocument(ArchivingParameters(signed, "contract.pdf", level, config))
					.shouldBeLeft().shouldNameSignerCa()
			}

			scene.tsa.requestedDigests shouldHaveSize requested
		}

		test("the inspection for the timestamp dialog fails when one trusted certificate is $state") {
			val signed = signedAt(PADES_BASELINE_T)

			scene.archiving(storeLackingSignerCa(spoil)).getDocumentTimestampInfo(signed, config).shouldBeLeft()
				.shouldNameSignerCa()
		}

		test("the renewal check fails when one trusted certificate is $state") {
			val file = File(tempdir(), "contract.pdf").apply { writeBytes(signedAt(PADES_BASELINE_T)) }

			scene.archiving(storeLackingSignerCa(spoil))
				.needsArchivalRenewal(file.absolutePath, resolvedConfig = config).shouldBeLeft().shouldNameSignerCa()
		}
	}

	test("a store that was never used stops neither signing, extending nor the inspections") {
		/** A store whose directory does not exist. */
		fun unused(): TrustStore = FileTrustStore(File(tempdir(), "trusted-certs").toPath())

		val signed = scene.signing(signer, unused()).signDocument(scene.parameters(signer, PADES_BASELINE_B))
			.shouldBeRight()
		signed.signatureLevel shouldBe PADES_BASELINE_B.name

		val extended = scene.archiving(unused())
			.extendDocument(ArchivingParameters(signed.outputBytes, "contract.pdf", PADES_BASELINE_T, config))
			.shouldBeRight()
		extended.achievedLevel shouldBe PADES_BASELINE_T

		scene.archiving(unused()).getDocumentTimestampInfo(extended.outputBytes, config).shouldBeRight()
			.level shouldBe PADES_BASELINE_T
		val file = File(tempdir(), "contract.pdf").apply { writeBytes(extended.outputBytes) }
		scene.archiving(unused()).needsArchivalRenewal(file.absolutePath, resolvedConfig = config).shouldBeRight()
			.need shouldBe RenewalNeed.NEEDED
	}

	test("a renewal run reports each document as an error with the store's reason, one it had found fine included") {
		val archive = tempdir()
		val document = File(archive, "contract.pdf").apply { writeBytes(signedAt(PADES_BASELINE_T)) }
		val before = document.readBytes()
		val foundFine = File(archive, "sealed.pdf").apply { writeBytes(before) }
		val (store, index) = damagedStore()
		val cache = FileRenewalCheckCache(tempdir().toPath().resolve("cache.json"))
		cache.put(
			foundFine.absolutePath,
			RenewalCheckCacheEntry(
				sizeBytes = foundFine.length(),
				lastModifiedMillis = foundFine.lastModified(),
				earliestRenewalAt = Clock.System.now() + 3650.days,
				profile = null,
				profileRecorded = true,
				untrustedTimestampsPassedOver = true,
			),
		)
		val job = RenewalJob(name = "archive", globs = listOf(archive.absolutePath.replace('\\', '/') + "/*.pdf"))
		val configuration = mockk<ConfigRepository> {
			coEvery { loadConfig() } returns
				AppConfig(global = scene.global(PADES_BASELINE_LTA), renewalJobs = mapOf("archive" to job)).right()
		}
		val repository = scene.archiving(store, cache)
		val renewal = RenewBatchUseCase(
			CheckArchivalRenewalUseCase(repository), ExtendDocumentUseCase(repository), configuration,
			mockk<RenewalLock> { every { tryAcquire() } returns AutoCloseable {} },
			mockk<RenewalRunRecordStore>(relaxed = true),
		)

		val result = renewal().shouldNotBeNull()

		val reason = TrustStoreError.indexUnreadable(index.absolutePath).message
		result.jobs.single().files.map { it.status to it.message } shouldBe
			List(2) { RenewFileStatus.Status.ERROR to reason }
		document.readBytes() shouldBe before
	}
})
