package cz.pizavo.omnisign.data.trust

import cz.pizavo.omnisign.data.file.InterProcessLock
import cz.pizavo.omnisign.data.file.InterProcessLockTest
import cz.pizavo.omnisign.data.denyLookingUp
import cz.pizavo.omnisign.data.denyReading
import cz.pizavo.omnisign.data.file.moveOver
import cz.pizavo.omnisign.data.posixZipFileSystem
import cz.pizavo.omnisign.data.withoutAtomicMoves
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.IOException
import java.math.BigInteger
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.io.path.createDirectory
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.fileAttributesViewOrNull
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies [FileTrustStore]: content-addressed storage, per-scope references, per-reference type,
 * dedup, reference-counted GC, scope resolution, an index that cannot be read or whose existence
 * cannot be told, which every operation refuses while it leaves the directory as it was, a missing
 * index that is put back, a certificate file that cannot be read or looked up, which can still be
 * referenced, the entry of one that is missing, damaged or cannot be read, which stays in the index
 * and fails the resolution of its scope, and the details of an error that an I/O failure causes.
 *
 * Two stores over one directory stand for two processes: each works on what the other one wrote, a certificate
 * that one removes while the other resolves its scope is no unreadable one, and a change waits for that of the
 * other. [InterProcessLockTest] says how far two locks in one JVM are like those of two processes.
 *
 * The tests of a file this user may not read or look up deny it through ACLs on Windows and
 * through the POSIX permissions elsewhere, and do not run as root, whom the permissions do not
 * stop. The tests of a certificate file whose existence cannot be told run only where ACLs can hide
 * one file: elsewhere that takes the search permission of its directory, which hides the index too.
 */
@OptIn(ExperimentalSerializationApi::class)
class FileTrustStoreTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val root = tempdir().toPath()

	fun selfSigned(cn: String): X509Certificate {
		val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
		val name = X500Name("CN=$cn,O=OmniSign Test")
		val now = System.currentTimeMillis()
		val builder = JcaX509v3CertificateBuilder(
			name,
			BigInteger.valueOf(now),
			Date(now - 1000L),
			Date(now + 365L * 24 * 60 * 60 * 1000),
			name,
			keyPair.public,
		)
		val signer = JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.private)
		return JcaX509CertificateConverter().getCertificate(builder.build(signer))
	}

	fun der(cn: String): ByteArray = selfSigned(cn).encoded

	fun pem(der: ByteArray): ByteArray {
		val base64 = Base64.encode(der).chunked(64).joinToString("\n")
		return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n".toByteArray()
	}

	fun newDir(): Path = createTempDirectory(root, "store")

	fun newStore() = FileTrustStore(newDir())

	/** The lock that a store over [dir] takes for a change, as another process would hold it. */
	fun lockOf(dir: Path) = InterProcessLock(dir.resolve("contents.lock"), "trust store")

	fun indexUnreadable(dir: Path): LocalizableText =
		LocalizableText.of(MessageKey.TRUSTSTORE_INDEX_UNREADABLE, dir.resolve("contents.cbor").toAbsolutePath().toString())

	fun contentsOf(dir: Path): Map<String, List<Byte>> =
		dir.listDirectoryEntries().associate { it.name to it.readBytes().toList() }

	fun cborText(text: String): ByteArray = byteArrayOf((0x60 + text.length).toByte()) + text.toByteArray()

	fun ByteArray.indicesOf(part: ByteArray): List<Int> =
		(0..size - part.size).filter { start -> part.indices.all { this[start + it] == part[it] } }

	fun ByteArray.replacingOnce(old: ByteArray, new: ByteArray): ByteArray {
		val at = indicesOf(old)
		at shouldHaveSize 1
		return copyOfRange(0, at.single()) + new + copyOfRange(at.single() + old.size, size)
	}

	test("add stores a content-addressed file and lists it") {
		val store = newStore()
		val added = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.ANY).shouldBeRight()
		added.fingerprint shouldStartWith "sha256-"
		added.type shouldBe TrustedCertificateType.ANY
		store.list(TrustScope.Global).shouldBeRight().map { it.fingerprint } shouldBe listOf(added.fingerprint)
	}

	test("fingerprint is the algorithm-prefixed SHA-256 of the DER") {
		val store = newStore()
		val bytes = der("Root")
		val added = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()
		val expected = "sha256-" + MessageDigest.getInstance("SHA-256").digest(bytes)
			.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
		added.fingerprint shouldBe expected
	}

	test("the same cert in two scopes is stored once and listed in each") {
		val store = newStore()
		val bytes = der("Shared")
		store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()
		val profile = TrustScope.Profile("p")
		store.add(profile, bytes, TrustedCertificateType.TSA).shouldBeRight()
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 1
		store.list(profile).shouldBeRight() shouldHaveSize 1
		store.resolve(profile).shouldBeRight() shouldHaveSize 1
	}

	test("PEM and DER of the same cert deduplicate") {
		val store = newStore()
		val bytes = der("Root")
		val a = store.add(TrustScope.Global, bytes, TrustedCertificateType.ANY).shouldBeRight()
		val b = store.add(TrustScope.Global, pem(bytes), TrustedCertificateType.ANY).shouldBeRight()
		b.fingerprint shouldBe a.fingerprint
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 1
	}

	test("type is per reference: CA in global, TSA in a profile") {
		val store = newStore()
		val bytes = der("Shared")
		store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()
		val profile = TrustScope.Profile("p")
		store.add(profile, bytes, TrustedCertificateType.TSA).shouldBeRight()
		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.CA
		store.list(profile).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
	}

	test("resolve unions global and the active scope, with the scope type overriding") {
		val store = newStore()
		val shared = der("Shared")
		store.add(TrustScope.Global, shared, TrustedCertificateType.CA).shouldBeRight()
		store.add(TrustScope.Global, der("GlobalOnly"), TrustedCertificateType.ANY).shouldBeRight()
		val profile = TrustScope.Profile("p")
		val sharedFp = store.add(profile, shared, TrustedCertificateType.TSA).shouldBeRight().fingerprint
		val anchors = store.resolve(profile).shouldBeRight()
		anchors shouldHaveSize 2
		anchors.single { it.fingerprint == sharedFp }.type shouldBe TrustedCertificateType.TSA
	}

	test("remove drops the reference and GCs the file when the last reference goes") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.ANY).shouldBeRight().fingerprint
		store.remove(TrustScope.Global, fp).shouldBeRight()
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 0
		dir.resolve("$fp.der").exists() shouldBe false
	}

	test("remove keeps the file while another scope still references it") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val bytes = der("Shared")
		val fp = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val profile = TrustScope.Profile("p")
		store.add(profile, bytes, TrustedCertificateType.TSA).shouldBeRight()
		store.remove(TrustScope.Global, fp).shouldBeRight()
		dir.resolve("$fp.der").exists() shouldBe true
		store.list(profile).shouldBeRight() shouldHaveSize 1
	}

	test("clearProfileScope removes the scope and GCs solely-referenced certs") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val profile = TrustScope.Profile("p")
		val fp = store.add(profile, der("ProfileOnly"), TrustedCertificateType.ANY).shouldBeRight().fingerprint
		store.clearProfileScope("p").shouldBeRight()
		store.list(profile).shouldBeRight() shouldHaveSize 0
		dir.resolve("$fp.der").exists() shouldBe false
	}

	test("setType changes the per-scope type") {
		val store = newStore()
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.ANY).shouldBeRight().fingerprint
		store.setType(TrustScope.Global, fp, TrustedCertificateType.TSA).shouldBeRight()
		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
	}

	/** The certificate of this error, the only one it names, and the path and the reason its details give. */
	fun OperationError.shouldNameUnreadable(dir: Path, certificate: TrustedCertificate, reason: String) {
		shouldBeInstanceOf<TrustStoreError.StorageFailed>()
		text shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE, certificate.subjectDN)
		details shouldBe "${dir.resolve("${certificate.fingerprint}.der").toAbsolutePath()}: $reason"
	}

	listOf<Triple<String, String, (Path) -> Unit>>(
		Triple("missing", "NoSuchFileException", Path::deleteExisting),
		Triple("damaged", "does not hold the certificate it is named after") { it.writeBytes(byteArrayOf(1, 2, 3)) },
	).forEach { (state, reason, spoil) ->
		test("a certificate whose file is $state when the store loads stays in the index, and in the list") {
			val dir = newDir()
			val added = FileTrustStore(dir)
				.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
			spoil(dir.resolve("${added.fingerprint}.der"))
			val index = dir.resolve("contents.cbor").readBytes()

			repeat(2) {
				val store = FileTrustStore(dir)
				store.list(TrustScope.Global).shouldBeRight() shouldBe listOf(added)
				store.resolve(TrustScope.Global).shouldBeLeft().shouldNameUnreadable(dir, added, reason)
			}

			dir.resolve("contents.cbor").readBytes() shouldBe index
		}

		test("adding a certificate again whose file is $state writes the file anew") {
			val dir = newDir()
			val bytes = der("Root")
			val fp = FileTrustStore(dir)
				.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
			spoil(dir.resolve("$fp.der"))

			val store = FileTrustStore(dir)
			store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()

			store.resolve(TrustScope.Global).shouldBeRight().single().der shouldBe bytes
		}

		test("a certificate whose file is $state can be removed, after which its scope resolves without it") {
			val dir = newDir()
			val fp = FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA)
				.shouldBeRight().fingerprint
			spoil(dir.resolve("$fp.der"))

			val store = FileTrustStore(dir)
			store.remove(TrustScope.Global, fp).shouldBeRight()

			store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 0
			store.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 0
			dir.resolve("$fp.der").exists() shouldBe false
		}

		test("resolve fails once a certificate file is $state, and resolveReadable gives the others and names it") {
			val dir = newDir()
			val store = FileTrustStore(dir)
			val spoilt = store.add(TrustScope.Global, der("Spoilt"), TrustedCertificateType.CA).shouldBeRight()
			val intact = der("Intact")
			store.add(TrustScope.Global, intact, TrustedCertificateType.CA).shouldBeRight()
			spoil(dir.resolve("${spoilt.fingerprint}.der"))

			store.resolve(TrustScope.Global).shouldBeLeft().shouldNameUnreadable(dir, spoilt, reason)
			val readable = store.resolveReadable(TrustScope.Global).shouldBeRight()
			readable.anchors.map { it.der.toList() } shouldBe listOf(intact.toList())
			readable.unreadable.map { it.fingerprint to it.subjectDN } shouldBe
				listOf(spoilt.fingerprint to spoilt.subjectDN)
		}
	}

	test("resolve fails for a certificate of the scope it is asked for, and names every one it cannot read") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val work = TrustScope.Profile("work")
		val shared = store.add(TrustScope.Global, der("Shared"), TrustedCertificateType.CA).shouldBeRight()
		val first = store.add(work, der("First"), TrustedCertificateType.CA).shouldBeRight()
		val second = store.add(work, der("Second"), TrustedCertificateType.TSA).shouldBeRight()
		listOf(first, second).forEach { dir.resolve("${it.fingerprint}.der").deleteExisting() }

		listOf(TrustScope.Global, TrustScope.Profile("home")).forEach { scope ->
			store.resolve(scope).shouldBeRight().map { it.fingerprint } shouldBe listOf(shared.fingerprint)
		}
		store.resolve(work).shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>().text shouldBe
			LocalizableText.of(
				MessageKey.TRUSTSTORE_CERTIFICATES_UNREADABLE, "${first.subjectDN}; ${second.subjectDN}",
			)
	}

	test("a fresh store over a readable index deletes the certificate files no entry names") {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val stray = dir.resolve("sha256-" + "0".repeat(64) + ".der")
		stray.writeBytes(der("Stray"))

		FileTrustStore(dir).list(TrustScope.Global).shouldBeRight() shouldHaveSize 1

		stray.exists() shouldBe false
	}

	test("an index that cannot be decoded fails every operation, leaves the directory as it was, and is read again by the next one") {
		val dir = newDir()
		val fp = FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA, source = "certs/root.pem")
			.shouldBeRight().fingerprint
		val index = dir.resolve("contents.cbor")
		val intact = index.readBytes()
		index.writeBytes(intact.copyOf(intact.size / 2))
		val before = contentsOf(dir)
		val store = FileTrustStore(dir)

		listOf(
			store.list(TrustScope.Global),
			store.resolve(TrustScope.Global),
			store.add(TrustScope.Global, der("Other"), TrustedCertificateType.ANY),
			store.remove(TrustScope.Global, fp),
			store.setType(TrustScope.Global, fp, TrustedCertificateType.TSA),
			store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.CA),
			store.clearProfileScope("p"),
			store.findBySource("certs/root.pem"),
			store.scopes(),
		).forEach { result ->
			val error = result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>()
			error.text shouldBe indexUnreadable(dir)
			error.cause.shouldBeInstanceOf<SerializationException>()
		}
		contentsOf(dir) shouldBe before

		index.writeBytes(intact)
		store.list(TrustScope.Global).shouldBeRight().map { it.fingerprint } shouldBe listOf(fp)
	}

	test("an index naming a certificate type this build does not know, as a newer build may write, is left as it is") {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.TSA).shouldBeRight()
		val index = dir.resolve("contents.cbor")
		index.writeBytes(index.readBytes().replacingOnce(cborText("TSA"), cborText("XYZ")))
		val before = contentsOf(dir)

		val error = FileTrustStore(dir).resolve(TrustScope.Global).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.StorageFailed>()

		error.text shouldBe indexUnreadable(dir)
		contentsOf(dir) shouldBe before
	}

	test("an index in a format version this build does not read is left as it is") {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val index = dir.resolve("contents.cbor")
		val cbor = Cbor { ignoreUnknownKeys = true }
		val written = cbor.decodeFromByteArray(TrustStoreIndex.serializer(), index.readBytes())
		written.version shouldBe TrustStoreIndex.CURRENT_VERSION
		index.writeBytes(cbor.encodeToByteArray(TrustStoreIndex.serializer(), written.copy(version = 2)))
		val before = contentsOf(dir)

		val error = FileTrustStore(dir).list(TrustScope.Global).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.StorageFailed>()

		error.text shouldBe indexUnreadable(dir)
		error.details shouldBe "Format version 2; this build reads version 1"
		contentsOf(dir) shouldBe before
	}

	test("every index written carries its format version") {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()

		val versionEntry = cborText("version") + byteArrayOf(TrustStoreIndex.CURRENT_VERSION.toByte())
		dir.resolve("contents.cbor").readBytes().indicesOf(versionEntry) shouldHaveSize 1
	}

	test("an index this user may not read fails with the denied access as its details").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val before = contentsOf(dir)
		val restore = denyReading(dir.resolve("contents.cbor"))

		val error = try {
			FileTrustStore(dir).list(TrustScope.Global).shouldBeLeft()
		} finally {
			restore()
		}

		error.shouldBeInstanceOf<TrustStoreError.StorageFailed>()
		error.text shouldBe indexUnreadable(dir)
		error.details shouldBe "AccessDeniedException"
		contentsOf(dir) shouldBe before
	}

	test("an index whose existence cannot be told is one that cannot be read, not a missing one").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val before = contentsOf(dir)
		val store = FileTrustStore(dir)
		val other = der("Other")
		val restore = denyLookingUp(dir.resolve("contents.cbor"))

		val results = try {
			listOf(
				store.list(TrustScope.Global),
				store.add(TrustScope.Global, other, TrustedCertificateType.CA),
			)
		} finally {
			restore()
		}

		results.forEach { result ->
			val error = result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>()
			error.text shouldBe indexUnreadable(dir)
			error.details shouldBe "AccessDeniedException"
		}
		contentsOf(dir) shouldBe before
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 1
	}

	test("a store that found no index reads one put in place before its next operation rather than writing over it") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 0
		val restored = der("Restored")
		FileTrustStore(dir).add(TrustScope.Global, restored, TrustedCertificateType.CA).shouldBeRight()

		val added = der("Added")
		store.add(TrustScope.Global, added, TrustedCertificateType.CA).shouldBeRight()

		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight().map { it.der.toList() } shouldBe
			listOf(restored.toList(), added.toList())
	}

	test("resolve fails while a certificate file cannot be read, and resolveReadable gives the others").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val unreadable = store.add(TrustScope.Global, der("Unreadable"), TrustedCertificateType.CA).shouldBeRight()
		val readable = der("Readable")
		store.add(TrustScope.Global, readable, TrustedCertificateType.CA).shouldBeRight()
		val restore = denyReading(dir.resolve("${unreadable.fingerprint}.der"))

		val (resolved, given) = try {
			store.resolve(TrustScope.Global) to store.resolveReadable(TrustScope.Global).shouldBeRight()
		} finally {
			restore()
		}

		resolved.shouldBeLeft().shouldNameUnreadable(dir, unreadable, "AccessDeniedException")
		given.anchors.map { it.der.toList() } shouldBe listOf(readable.toList())
		given.unreadable.map { it.subjectDN } shouldBe listOf(unreadable.subjectDN)
		store.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 2
	}

	test("adding a certificate again replaces a file that cannot be read, for every scope that trusts it").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		val bytes = der("Root")
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		store.add(TrustScope.Profile("work"), bytes, TrustedCertificateType.CA).shouldBeRight()
		denyReading(dir.resolve("$fp.der"))
		store.resolve(TrustScope.Profile("work")).shouldBeLeft()

		store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()

		listOf(TrustScope.Global, TrustScope.Profile("work")).forEach { scope ->
			store.resolve(scope).shouldBeRight().single().der.toList() shouldBe bytes.toList()
		}
	}

	test("adding a certificate again says so when its unusable file cannot be replaced") {
		val dir = newDir()
		val bytes = der("Root")
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val file = dir.resolve("$fp.der")
		file.deleteExisting()
		file.createDirectory().resolve("in-the-way").createDirectory()

		val error = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeLeft()

		error.shouldBeInstanceOf<TrustStoreError.StorageFailed>().text shouldBe
			LocalizableText.of(MessageKey.TRUSTSTORE_COPY_NOT_REPLACED, file.toAbsolutePath().toString())
		error.details shouldBe error.cause.shouldBeInstanceOf<IOException>()::class.simpleName
	}

	test("an add or a change the file system refuses gives the class of the I/O failure as its details") {
		val dir = newDir()
		val fp = FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val before = contentsOf(dir)
		val store = FileTrustStore(dir, move = { _, target -> throw AccessDeniedException(target.toString()) })

		listOf(
			store.add(TrustScope.Global, der("Other"), TrustedCertificateType.CA) to MessageKey.TRUSTSTORE_STORE_FAILED,
			store.setType(TrustScope.Global, fp, TrustedCertificateType.TSA) to MessageKey.TRUSTSTORE_OPERATION_FAILED,
		).forEach { (result, key) ->
			val error = result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>()
			error.text shouldBe LocalizableText.of(key)
			error.details shouldBe "AccessDeniedException"
		}
		contentsOf(dir) shouldBe before
	}

	test("a change succeeds once a program that had the index open lets it go") {
		val dir = newDir()
		var refusals = 0
		val store = FileTrustStore(dir, move = { replacement, target ->
			if (target.name == "contents.cbor" && refusals++ < 3) throw AccessDeniedException(target.toString())
			moveOver(replacement, target)
		})

		store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()

		refusals shouldBe 4
		store.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 1
	}

	/** The operations that drop the only reference to the certificate of a fingerprint, in the scope of profile `p`. */
	val droppings = mapOf<String, suspend FileTrustStore.(String) -> OperationResult<Unit>>(
		"a removal" to { remove(TrustScope.Profile("p"), it) },
		"the clearing of a profile" to { clearProfileScope("p") },
	)
	droppings.forEach { (name, drop) ->
		test("$name that cannot write the index leaves the certificate and its file, and the scope resolves") {
			val dir = newDir()
			val profile = TrustScope.Profile("p")
			val bytes = der("Root")
			val fp = FileTrustStore(dir).add(profile, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
			val refused = FileTrustStore(dir, move = { _, target -> throw AccessDeniedException(target.toString()) })

			refused.drop(fp).shouldBeLeft()

			FileTrustStore(dir).resolve(profile).shouldBeRight().single().der.toList() shouldBe bytes.toList()
		}
	}

	test("a running store works on what another one changed meanwhile") {
		val dir = newDir()
		val app = FileTrustStore(dir)
		val terminal = FileTrustStore(dir)
		val old = app.add(TrustScope.Global, der("Old"), TrustedCertificateType.CA).shouldBeRight()
		app.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 1

		terminal.remove(TrustScope.Global, old.fingerprint).shouldBeRight()
		val new = terminal.add(TrustScope.Profile("p"), der("New"), TrustedCertificateType.TSA, source = "new.pem")
			.shouldBeRight()

		app.resolve(TrustScope.Global).shouldBeRight().shouldBeEmpty()
		app.list(TrustScope.Profile("p")).shouldBeRight() shouldBe listOf(new)
		app.resolve(TrustScope.Profile("p")).shouldBeRight().map { it.fingerprint } shouldBe listOf(new.fingerprint)
		app.findBySource("new.pem").shouldBeRight() shouldBe listOf(new.fingerprint)
		app.scopes().shouldBeRight() shouldBe setOf(TrustScope.Profile("p"))
		app.setType(TrustScope.Global, old.fingerprint, TrustedCertificateType.TSA).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.NotFound>()
	}

	test("a change keeps what another store changed since this one last read the index") {
		val dir = newDir()
		val app = FileTrustStore(dir)
		val terminal = FileTrustStore(dir)
		val removed = app.add(TrustScope.Global, der("Removed"), TrustedCertificateType.CA).shouldBeRight()
		val kept = app.add(TrustScope.Global, der("Kept"), TrustedCertificateType.CA).shouldBeRight()

		terminal.remove(TrustScope.Global, removed.fingerprint).shouldBeRight()
		val added = terminal.add(TrustScope.Global, der("Added"), TrustedCertificateType.CA).shouldBeRight()
		app.setType(TrustScope.Global, kept.fingerprint, TrustedCertificateType.TSA).shouldBeRight()

		listOf(app, terminal, FileTrustStore(dir)).forEach { store ->
			store.resolve(TrustScope.Global).shouldBeRight().associate { it.fingerprint to it.type } shouldBe mapOf(
				kept.fingerprint to TrustedCertificateType.TSA, added.fingerprint to TrustedCertificateType.CA,
			)
		}
	}

	test("changes that two stores make at the same time are all kept") {
		val dir = newDir()
		val certificates = (1..6).map { der("Root $it") }

		withContext(Dispatchers.IO) {
			certificates.chunked(3).map { half ->
				val store = FileTrustStore(dir)
				async { half.forEach { store.add(TrustScope.Global, it, TrustedCertificateType.CA).shouldBeRight() } }
			}.awaitAll()
		}

		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight().map { it.der.toList() }
			.shouldContainExactlyInAnyOrder(certificates.map { it.toList() })
	}

	test("a store can read the index at any moment while another one replaces it") {
		val dir = newDir()
		val writer = FileTrustStore(dir)
		val reader = FileTrustStore(dir)
		val fp = writer.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint

		withContext(Dispatchers.IO) {
			val writing = async {
				repeat(50) {
					val type = if (it % 2 == 0) TrustedCertificateType.TSA else TrustedCertificateType.CA
					writer.setType(TrustScope.Global, fp, type).shouldBeRight()
				}
			}
			while (writing.isActive) reader.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 1
			writing.await()
		}
	}

	test("a certificate another store removes while its scope is resolved is left out, not called unreadable") {
		val dir = newDir()
		val terminal = FileTrustStore(dir)
		val removed = terminal.add(TrustScope.Global, der("Removed"), TrustedCertificateType.CA).shouldBeRight()
		val kept = terminal.add(TrustScope.Global, der("Kept"), TrustedCertificateType.CA).shouldBeRight()
		var opened = 0
		val removingMeanwhile = InterProcessLock(dir.resolve("contents.lock"), "trust store", openLockFile = { file ->
			if (opened++ == 0) runBlocking { terminal.remove(TrustScope.Global, removed.fingerprint) }.shouldBeRight()
			FileChannel.open(file, StandardOpenOption.WRITE)
		})

		val resolved = FileTrustStore(dir, removingMeanwhile).resolve(TrustScope.Global).shouldBeRight()

		resolved.map { it.fingerprint } shouldBe listOf(kept.fingerprint)
		opened shouldBe 1
	}

	test("a certificate whose file is back at the second look is resolved, though the index did not change") {
		val dir = newDir()
		val bytes = der("Root")
		val fp = FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val file = dir.resolve("$fp.der")
		var opened = 0
		val replacingMeanwhile = InterProcessLock(dir.resolve("contents.lock"), "trust store", openLockFile = {
			if (opened++ == 0) file.deleteExisting() else file.writeBytes(bytes)
			FileChannel.open(it, StandardOpenOption.WRITE)
		})

		val resolved = lockOf(dir).tryAcquire().shouldNotBeNull().use {
			FileTrustStore(dir, replacingMeanwhile).resolve(TrustScope.Global)
		}

		resolved.shouldBeRight().single().der.toList() shouldBe bytes.toList()
	}

	test("a change waits for the one another process is making, and gives up after a while, changing nothing") {
		val dir = newDir()
		val fp = FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA)
			.shouldBeRight().fingerprint
		val lockFile = dir.resolve("contents.lock")
		val store = FileTrustStore(dir, InterProcessLock(lockFile, "trust store", attempts = 2))

		lockOf(dir).tryAcquire().shouldNotBeNull().use {
			val index = dir.resolve("contents.cbor").readBytes().toList()
			listOf(
				store.add(TrustScope.Global, der("Other"), TrustedCertificateType.CA),
				store.remove(TrustScope.Global, fp),
				store.setType(TrustScope.Global, fp, TrustedCertificateType.TSA),
				store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.CA),
				store.clearProfileScope("p"),
			).forEach { result ->
				val error = result.shouldBeLeft().shouldBeInstanceOf<TrustStoreError.StorageFailed>()
				error.text shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_BUSY)
				error.details shouldBe lockFile.toAbsolutePath().toString()
			}
			dir.resolve("contents.cbor").readBytes().toList() shouldBe index
			store.resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 1

			val waiting = async { FileTrustStore(dir).setType(TrustScope.Global, fp, TrustedCertificateType.TSA) }
			delay(150.milliseconds)
			waiting.isCompleted shouldBe false
			it.close()
			waiting.await().shouldBeRight()
		}

		store.list(TrustScope.Global).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
	}

	test("a directory that cannot be locked still takes changes, and keeps the files no entry names") {
		val dir = newDir()
		dir.resolve("contents.lock").createDirectory()
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint
		val stray = dir.resolve("sha256-" + "0".repeat(64) + ".der")
		stray.writeBytes(der("Being Added By Another Process"))

		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight() shouldHaveSize 1
		FileTrustStore(dir).setType(TrustScope.Global, fp, TrustedCertificateType.TSA).shouldBeRight()

		stray.exists() shouldBe true
	}

	test("the files no entry names are kept while another process changes the store, and deleted afterwards") {
		val dir = newDir()
		FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val stray = dir.resolve("sha256-" + "0".repeat(64) + ".der")
		stray.writeBytes(der("Being Added By Another Process"))
		val store = FileTrustStore(dir)

		lockOf(dir).tryAcquire().shouldNotBeNull().use {
			store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 1
			stray.exists() shouldBe true
		}
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 1

		stray.exists() shouldBe false
	}

	test("a certificate file that cannot be read when the store loads is kept, not dropped as damaged").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		val bytes = der("Root")
		val fp = FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val restore = denyReading(dir.resolve("$fp.der"))

		val listed = try {
			FileTrustStore(dir).list(TrustScope.Global).shouldBeRight()
		} finally {
			restore()
		}

		listed.map { it.fingerprint } shouldBe listOf(fp)
		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight().single().der shouldBe bytes
	}

	test("a certificate file whose existence cannot be told when the store loads is kept, not dropped as missing").config(
		enabledIf = {
			System.getProperty("user.name") != "root" && root.fileAttributesViewOrNull<AclFileAttributeView>() != null
		},
	) {
		val dir = newDir()
		val bytes = der("Root")
		val fp = FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val restore = denyLookingUp(dir.resolve("$fp.der"))

		val listed = try {
			FileTrustStore(dir).list(TrustScope.Global).shouldBeRight()
		} finally {
			restore()
		}

		listed.map { it.fingerprint } shouldBe listOf(fp)
		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight().single().der.toList() shouldBe bytes.toList()
	}

	test("without an index the store starts empty and keeps the certificate files it finds") {
		val dir = newDir()
		val bytes = der("Root")
		val fp = FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		dir.resolve("contents.cbor").deleteExisting()

		val store = FileTrustStore(dir)
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 0
		dir.resolve("$fp.der").exists() shouldBe true

		store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()
		FileTrustStore(dir).resolve(TrustScope.Global).shouldBeRight().single().der shouldBe bytes
	}

	test("adding a certificate again replaces a damaged file left behind by an index that was moved away") {
		val dir = newDir()
		val bytes = der("Root")
		val fp = FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		dir.resolve("contents.cbor").deleteExisting()
		dir.resolve("$fp.der").writeBytes(byteArrayOf(1, 2, 3))

		FileTrustStore(dir).add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight()

		dir.resolve("$fp.der").readBytes() shouldBe bytes
	}

	test("a change replaces the index file instead of rewriting it in place, and leaves no temporary file") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		val index = dir.resolve("contents.cbor")
		val before = index.readBytes()
		val previous = newDir().resolve("previous.cbor").createLinkPointingTo(index)

		store.add(TrustScope.Global, der("Other"), TrustedCertificateType.CA).shouldBeRight()

		previous.readBytes() shouldBe before
		FileTrustStore(dir).list(TrustScope.Global).shouldBeRight() shouldHaveSize 2
		dir.listDirectoryEntries("*.tmp").shouldBeEmpty()
	}

	test("where the file system moves no file atomically, a change replaces the index all the same") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()

		withoutAtomicMoves { store.add(TrustScope.Global, der("Other"), TrustedCertificateType.CA) }.shouldBeRight()

		FileTrustStore(dir).list(TrustScope.Global).shouldBeRight() shouldHaveSize 2
		dir.listDirectoryEntries("*.tmp").shouldBeEmpty()
	}

	test("the directory and its files are the owner's alone where the file system keeps POSIX permissions") {
		posixZipFileSystem(newDir().resolve("posix.zip")).use { fs ->
			val dir = fs.getPath("/omnisign/trusted-certs")

			val fingerprint = FileTrustStore(dir).add(TrustScope.Global, der("Root"), TrustedCertificateType.CA)
				.shouldBeRight().fingerprint

			dir.getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rwx------")
			listOf("contents.cbor", "$fingerprint.der").forEach { name ->
				dir.resolve(name).getPosixFilePermissions() shouldBe PosixFilePermissions.fromString("rw-------")
			}
		}
	}

	test("removing an unknown fingerprint returns NotFound") {
		val store = newStore()
		store.remove(TrustScope.Global, "sha256-deadbeef").shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.NotFound>()
	}

	test("reference adds an already-stored cert to another scope without its bytes") {
		val store = newStore()
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint
		store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.TSA).shouldBeRight()
		val referenced = store.list(TrustScope.Profile("p")).shouldBeRight().single()
		referenced.fingerprint shouldBe fp
		referenced.type shouldBe TrustedCertificateType.TSA
	}

	test("reference of an unknown fingerprint returns NotFound") {
		val store = newStore()
		store.reference(TrustScope.Global, "sha256-unknown", TrustedCertificateType.ANY).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.NotFound>()
	}

	test("reference of a stored copy deleted since the store loaded returns NotFound") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint
		dir.resolve("$fp.der").deleteExisting()

		store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.CA).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.NotFound>()
		store.list(TrustScope.Profile("p")).shouldBeRight() shouldHaveSize 0
	}

	test("reference of a stored copy damaged since the store loaded returns NotFound") {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint
		dir.resolve("$fp.der").writeBytes(byteArrayOf(1, 2, 3))

		store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.CA).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.NotFound>()
		store.list(TrustScope.Profile("p")).shouldBeRight() shouldHaveSize 0
	}

	test("reference takes a stored copy that cannot be read for one that is there").config(
		enabledIf = { System.getProperty("user.name") != "root" },
	) {
		val dir = newDir()
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight().fingerprint
		val restore = denyReading(dir.resolve("$fp.der"))

		val referenced = try {
			store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.TSA)
		} finally {
			restore()
		}

		referenced.shouldBeRight()
		store.list(TrustScope.Profile("p")).shouldBeRight().single().type shouldBe TrustedCertificateType.TSA
	}

	test("reference takes a stored copy whose existence cannot be told for one that is there, not a missing one").config(
		enabledIf = {
			System.getProperty("user.name") != "root" && root.fileAttributesViewOrNull<AclFileAttributeView>() != null
		},
	) {
		val dir = newDir()
		val bytes = der("Root")
		val store = FileTrustStore(dir)
		val fp = store.add(TrustScope.Global, bytes, TrustedCertificateType.CA).shouldBeRight().fingerprint
		val restore = denyLookingUp(dir.resolve("$fp.der"))

		val referenced = try {
			store.reference(TrustScope.Profile("p"), fp, TrustedCertificateType.TSA)
		} finally {
			restore()
		}

		referenced.shouldBeRight()
		val listed = store.list(TrustScope.Profile("p")).shouldBeRight().single()
		listed.fingerprint shouldBe fp
		listed.type shouldBe TrustedCertificateType.TSA
		FileTrustStore(dir).resolve(TrustScope.Profile("p")).shouldBeRight().single().der.toList() shouldBe
			bytes.toList()
	}

	test("findBySource lists every certificate recorded for a source, and none for a source it does not know") {
		val store = newStore()
		val before = store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA, source = "certs/root.pem")
			.shouldBeRight().fingerprint
		val after = store.add(TrustScope.Profile("p"), der("Next"), TrustedCertificateType.CA, source = "certs/root.pem")
			.shouldBeRight().fingerprint
		store.add(TrustScope.Global, der("Other"), TrustedCertificateType.CA, source = "certs/other.pem").shouldBeRight()

		store.findBySource("certs/root.pem").shouldBeRight() shouldContainExactlyInAnyOrder listOf(before, after)
		store.findBySource("certs/absent.pem").shouldBeRight().shouldBeEmpty()
	}

	test("scopes lists every non-empty scope") {
		val store = newStore()
		store.add(TrustScope.Global, der("Root"), TrustedCertificateType.CA).shouldBeRight()
		store.add(TrustScope.Profile("p1"), der("P1"), TrustedCertificateType.ANY).shouldBeRight()
		store.scopes().shouldBeRight() shouldBe setOf(TrustScope.Global, TrustScope.Profile("p1"))
	}

	test("inspect parses a certificate without storing it") {
		val store = newStore()
		val parsed = store.inspect(der("Inspector")).shouldBeRight()
		parsed.fingerprint shouldStartWith "sha256-"
		store.list(TrustScope.Global).shouldBeRight() shouldHaveSize 0
	}

	test("inspect returns ParseFailed on non-certificate bytes") {
		val store = newStore()
		store.inspect(byteArrayOf(1, 2, 3)).shouldBeLeft()
			.shouldBeInstanceOf<TrustStoreError.ParseFailed>()
	}
})
