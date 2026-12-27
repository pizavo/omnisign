package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.canMarkFiles
import cz.pizavo.omnisign.data.file.isMarked
import cz.pizavo.omnisign.data.file.mark
import cz.pizavo.omnisign.data.loggedText
import cz.pizavo.omnisign.domain.model.result.LostSignature
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/**
 * Verifies [FileRenewalCheckCache]: what it stores is there for the next run, however many changes were written
 * at once, it writes its file no more often than every ten seconds and at the end of a run, and neither a run that
 * was killed, a damaged file nor a write that fails leaves anything worse than a document to be checked again.
 * The log entry about a damaged file names none of the documents it lists.
 *
 * A new instance on the same file stands for the next run. Time is a [TestTimeSource] that the tests move.
 */
class FileRenewalCheckCacheTest : FunSpec({

	/** An entry for a document of [size] bytes. */
	fun entry(size: Long = 1) = RenewalCheckCacheEntry(size, 2, Instant.parse("2030-01-01T00:00:00Z"))

	/** The path of a new empty document [name] in this folder, as the cache takes it. */
	fun Path.document(name: String): String = (this / name).createFile().toString()

	/** A cache on [file] that adds to [writes] each text it writes there. */
	fun notingCache(file: Path, time: TestTimeSource, writes: MutableList<String>) =
		FileRenewalCheckCache(file, time) { target, text ->
			writes += text
			target.writeText(text)
		}

	test("get returns null when no entry exists") {
		val cache = FileRenewalCheckCache(tempdir().toPath() / "cache.json")
		cache.get("/some/file.pdf").shouldBeNull()
	}

	test("put then get round-trips and persists across instances") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		val entry = RenewalCheckCacheEntry(
			sizeBytes = 1234,
			lastModifiedMillis = 1_700_000_000_000,
			earliestRenewalAt = Instant.parse("2030-01-01T00:00:00Z"),
			terminal = true,
			profile = "corp",
			profileRecorded = true,
			algorithmDates = "ab12",
			untrustedTimestampsPassedOver = true,
			lostSignatures = listOf(
				LostSignature("S-1", "Jane", Instant.parse("2026-05-01T00:00:00Z")),
				LostSignature("S-2", "John", expiredAt = null),
			),
		)
		val cache = FileRenewalCheckCache(cacheFile)

		cache.put(target, entry)
		cache.flush()

		cache.get(target) shouldBe entry
		FileRenewalCheckCache(cacheFile).get(target) shouldBe entry
	}

	test("remove drops the entry, for the next run too") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		FileRenewalCheckCache(cacheFile).apply { put(target, entry()) }.flush()
		val cache = FileRenewalCheckCache(cacheFile)

		cache.remove(target)
		cache.flush()

		cache.get(target).shouldBeNull()
		FileRenewalCheckCache(cacheFile).get(target).shouldBeNull()
	}

	test("a write puts a new file in place of the cache, which a kill cannot leave cut short")
		.config(enabled = tempdir().toPath().canMarkFiles()) {
			val dir = tempdir().toPath()
			val cacheFile = dir / "cache.json"
			val target = dir.document("doc.pdf")
			val cache = FileRenewalCheckCache(cacheFile)
			cache.put(target, entry())
			cache.flush()
			cacheFile.mark()

			cache.put(target, entry(size = 3))
			cache.flush()

			cacheFile.isMarked().shouldBeFalse()
			FileRenewalCheckCache(cacheFile).get(target) shouldBe entry(size = 3)
			dir.listDirectoryEntries() shouldContainExactlyInAnyOrder listOf(cacheFile, dir / "doc.pdf")
		}

	test("an entry put again as it is and the removal of one that is not there write nothing") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		FileRenewalCheckCache(cacheFile).apply { put(target, entry()) }.flush()
		val time = TestTimeSource()
		val writes = mutableListOf<String>()
		val cache = notingCache(cacheFile, time, writes)

		repeat(3) {
			cache.put(target, entry())
			cache.remove("${target}x")
			time += 60.seconds
		}
		cache.flush()

		writes.shouldBeEmpty()
	}

	test("changes made within ten seconds are written once, when the run ends") {
		val dir = tempdir().toPath()
		val time = TestTimeSource()
		val writes = mutableListOf<String>()
		val cache = notingCache(dir / "cache.json", time, writes)
		val documents = (1..100).map { dir.document("doc$it.pdf") }

		documents.forEach { document ->
			cache.put(document, entry())
			time += 100.milliseconds
		}
		writes.shouldBeEmpty()
		cache.flush()
		cache.flush()

		writes shouldHaveSize 1
		val nextRun = FileRenewalCheckCache(dir / "cache.json")
		documents.map { nextRun.get(it) } shouldBe documents.map { entry() }
	}

	test("a change made ten seconds after the oldest that the file lacks writes them all") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val time = TestTimeSource()
		val writes = mutableListOf<String>()
		val cache = notingCache(cacheFile, time, writes)
		val (first, second, third) = listOf("a.pdf", "b.pdf", "c.pdf").map { dir.document(it) }

		cache.put(first, entry())
		time += 9_999.milliseconds
		cache.put(second, entry())
		writes shouldHaveSize 0
		time += 1.milliseconds
		cache.put(third, entry())

		writes shouldHaveSize 1
		FileRenewalCheckCache(cacheFile).let { next -> listOf(first, second, third).map { next.get(it) } } shouldBe
			List(3) { entry() }

		time += 60.seconds
		cache.remove(first)
		writes shouldHaveSize 1
		time += 10.seconds
		cache.remove(second)

		writes shouldHaveSize 2
		FileRenewalCheckCache(cacheFile).let { next -> listOf(first, second, third).map { next.get(it) } } shouldBe
			listOf(null, null, entry())
	}

	test("a run killed before its end leaves the file of the last write, which lacks only the changes made since") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val time = TestTimeSource()
		val cache = FileRenewalCheckCache(cacheFile, time)
		val (kept, changed, removed, added) =
			listOf("kept.pdf", "changed.pdf", "removed.pdf", "added.pdf").map { dir.document(it) }
		listOf(kept, changed).forEach { cache.put(it, entry()) }
		time += 10.seconds
		cache.put(removed, entry())

		cache.put(changed, entry(size = 3))
		cache.remove(removed)
		cache.put(added, entry())

		val nextRun = FileRenewalCheckCache(cacheFile)
		listOf(kept, changed, removed, added).map { nextRun.get(it) } shouldBe
			listOf(entry(), entry(), entry(), null)
	}

	test("a file cut short counts as empty, and the next write puts a whole one in its place") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		FileRenewalCheckCache(cacheFile).apply { put(target, entry()) }.flush()
		cacheFile.writeText(cacheFile.readText().dropLast(5))
		val cache = FileRenewalCheckCache(cacheFile)

		cache.get(target).shouldBeNull()
		cache.put(target, entry(size = 3))
		cache.flush()

		FileRenewalCheckCache(cacheFile).get(target) shouldBe entry(size = 3)
	}

	test("the log says where a damaged file cannot be read, without quoting the documents it lists") {
		val cacheFile = tempdir().toPath() / "cache.json"
		val url = "https://user:secret@tsa.example.org/tsr?key=token"
		listOf(
			""""lastModifiedMillis": "contract.pdf"""" to "The value of [...].lastModifiedMillis at line 1, column ",
			""""lastModifiedMillis": 2, "earliestRenewalAt": "$url"""" to "The value of [...].earliestRenewalAt is not",
			""""lastModifiedMillis": 2, "earliestRenewalAt": contract.pdf@$url""" to
				"The document is not valid JSON at ",
		).forEach { (rest, reason) ->
			cacheFile.writeText("""{"/docs/contract.pdf": {"sizeBytes": 1, $rest}}""")

			val logged = loggedText(FileRenewalCheckCache::class) {
				FileRenewalCheckCache(cacheFile).get("/docs/contract.pdf").shouldBeNull()
			}

			logged shouldContain "Could not read the renewal check cache at $cacheFile"
			logged shouldContain reason
			listOf("contract.pdf", "user:", "secret", "key=", "tsa.example.org").forEach { logged shouldNotContain it }
		}
	}

	test("an entry for a path this system refuses is dropped without a word in the log, and the others are kept") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		FileRenewalCheckCache(cacheFile).apply { put(target, entry()) }.flush()
		val stored = cacheFile.readText().removeSurrounding("{", "}")
		val refused = "https://user:secret@tsa.example.org/\\u0000"
		cacheFile.writeText("""{$stored, "$refused":${stored.substringAfter("\":")}}""")

		val logged = loggedText(FileRenewalCheckCache::class) {
			FileRenewalCheckCache(cacheFile).get(target) shouldBe entry()
		}

		logged shouldBe ""
	}

	test("a write that fails is tried again after ten seconds and at the end of the run, and never thrown") {
		listOf(IOException("disk full"), OutOfMemoryError("Java heap space")).forEach { failure ->
			val dir = tempdir().toPath()
			val time = TestTimeSource()
			val writes = mutableListOf<String>()
			var full = true
			val cache = FileRenewalCheckCache(dir / "cache.json", time) { target, text ->
				writes += text
				if (full) throw failure
				target.writeText(text)
			}
			val documents = (1..6).map { dir.document("doc$it.pdf") }

			cache.put(documents[0], entry())
			time += 10.seconds
			cache.put(documents[1], entry())
			writes shouldHaveSize 1
			cache.put(documents[2], entry())
			writes shouldHaveSize 1
			time += 10.seconds
			cache.put(documents[3], entry())
			writes shouldHaveSize 2
			cache.flush()
			writes shouldHaveSize 3
			documents.take(4).map { cache.get(it) } shouldBe List(4) { entry() }

			full = false
			cache.flush()

			val nextRun = FileRenewalCheckCache(dir / "cache.json")
			documents.map { nextRun.get(it) } shouldBe List(4) { entry() } + listOf(null, null)
		}
	}

	test("the indented file of an earlier version is read, and a write leaves a compact one") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		cacheFile.writeText(
			"""
			{
			    ${JsonPrimitive(target)}: {
			        "sizeBytes": 1234,
			        "lastModifiedMillis": 1700000000000,
			        "earliestRenewalAt": "2030-01-01T00:00:00Z",
			        "terminal": false,
			        "profile": "corp",
			        "profileRecorded": true
			    }
			}
			""".trimIndent(),
		)
		val stored = RenewalCheckCacheEntry(
			sizeBytes = 1234,
			lastModifiedMillis = 1_700_000_000_000,
			earliestRenewalAt = Instant.parse("2030-01-01T00:00:00Z"),
			profile = "corp",
			profileRecorded = true,
		)
		val cache = FileRenewalCheckCache(cacheFile)

		cache.get(target) shouldBe stored
		cache.put(dir.document("other.pdf"), entry())
		cache.flush()

		cacheFile.readLines() shouldHaveSize 1
		FileRenewalCheckCache(cacheFile).get(target) shouldBe stored
	}

	test("an entry written before profiles and algorithm dates were recorded loads as one that records none") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		cacheFile.writeText(
			"{${JsonPrimitive(target)}:{\"sizeBytes\":1,\"lastModifiedMillis\":2," +
				"\"earliestRenewalAt\":\"2030-01-01T00:00:00Z\",\"terminal\":true}}",
		)

		val entry = FileRenewalCheckCache(cacheFile).get(target).shouldNotBeNull()

		entry.terminal shouldBe true
		entry.profileRecorded shouldBe false
		entry.algorithmDates.shouldBeNull()
		entry.untrustedTimestampsPassedOver shouldBe false
		entry.lostSignatures shouldBe emptyList()
	}

	test("prunes entries for files that no longer exist on load") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val (kept, missing) = listOf(dir.document("kept.pdf"), (dir / "deleted.pdf").toString())
		FileRenewalCheckCache(cacheFile).apply { listOf(kept, missing).forEach { put(it, entry()) } }.flush()

		val nextRun = FileRenewalCheckCache(cacheFile)

		nextRun.get(missing).shouldBeNull()
		nextRun.get(kept) shouldBe entry()
	}

	test("the certificates of a timestamp server in doubt are there for the next run, until a renewal works with it") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val (used, other) = listOf("https://user:secret@tsa.example.org/tsr", "https://tsa.example.org/tsr")
		val certificates = listOf(byteArrayOf(48, -1, 0), byteArrayOf(48, 2))

		FileRenewalCheckCache(cacheFile).keepDoubtedServer(used, certificates)

		val nextRun = FileRenewalCheckCache(cacheFile)
		nextRun.doubtedServer(used).map { it.toList() } shouldBe certificates.map { it.toList() }
		nextRun.doubtedServer(other).shouldBeEmpty()
		val stored = (dir / "renewal-timestamp-servers.json").readText()
		listOf("tsa.example.org", "secret").forEach { stored shouldNotContain it }

		nextRun.keepDoubtedServer(used, emptyList())
		nextRun.doubtedServer(used).shouldBeEmpty()
		FileRenewalCheckCache(cacheFile).doubtedServer(used).shouldBeEmpty()
	}

	test("a timestamp server is in doubt for a week, and not at a time before that on a clock that was set back") {
		val dir = tempdir().toPath()
		val noted = Instant.parse("2030-01-01T00:00:00Z")
		var now = noted
		val clock = object : Clock {
			override fun now(): Instant = now
		}

		/** What the next run at [time] knows of the server. */
		fun knownAt(time: Instant): Int {
			now = time
			return FileRenewalCheckCache(dir / "cache.json", clock = clock)
				.doubtedServer("https://tsa.example.org").size
		}
		FileRenewalCheckCache(dir / "cache.json", clock = clock)
			.keepDoubtedServer("https://tsa.example.org", listOf(byteArrayOf(48)))

		listOf(noted, noted + 7.days - 1.milliseconds, noted + 7.days, noted - 1.milliseconds).map(::knownAt) shouldBe
			listOf(1, 1, 0, 0)
	}

	test("neither a damaged file of timestamp servers nor a write that fails stops a run or harms the documents") {
		val dir = tempdir().toPath()
		val cacheFile = dir / "cache.json"
		val target = dir.document("doc.pdf")
		FileRenewalCheckCache(cacheFile).apply { put(target, entry()) }.flush()
		(dir / "renewal-timestamp-servers.json").writeText("""{"ab": {"certificates": ["secret"], """)

		val logged = loggedText(FileRenewalCheckCache::class) {
			val cache = FileRenewalCheckCache(cacheFile) { _, _ -> throw IOException("disk full") }
			cache.doubtedServer("https://tsa.example.org").shouldBeEmpty()
			cache.get(target) shouldBe entry()
			cache.keepDoubtedServer("https://tsa.example.org", listOf(byteArrayOf(48)))
			cache.doubtedServer("https://tsa.example.org") shouldHaveSize 1
		}

		logged shouldContain "Could not read the timestamp servers"
		logged shouldContain "Could not write the timestamp servers"
		logged shouldNotContain "secret"
	}

	test("the certificates of a timestamp server that nobody trusts are kept for good, whatever its doubt comes to") {
		val dir = tempdir().toPath()
		val (used, other) = listOf("https://user:secret@tsa.example.org/tsr", "https://tsa.example.org/tsr")
		val (first, second, doubted) = List(3) { byteArrayOf(48, it.toByte()) }
		var now = Instant.parse("2030-01-01T00:00:00Z")
		val clock = object : Clock {
			override fun now(): Instant = now
		}

		/** The cache of the next run. */
		fun nextRun() = FileRenewalCheckCache(dir / "cache.json", clock = clock)

		/** What the next run knows of [url]: the certificates of a server nobody trusts, and those in doubt. */
		fun known(url: String) =
			nextRun().let { listOf(it.untrustedServer(url), it.doubtedServer(url)) }.map { it.map(ByteArray::toList) }

		nextRun().keepUntrustedServer(used, listOf(first))
		nextRun().keepDoubtedServer(used, listOf(doubted))
		nextRun().keepUntrustedServer(used, listOf(first, second))
		known(used) shouldBe listOf(listOf(first.toList(), second.toList()), listOf(doubted.toList()))
		known(other) shouldBe listOf(emptyList(), emptyList())

		now += 4000.days
		known(used) shouldBe listOf(listOf(first.toList(), second.toList()), emptyList())
		nextRun().keepDoubtedServer(used, listOf(doubted))
		nextRun().keepDoubtedServer(used, emptyList())
		known(used) shouldBe listOf(listOf(first.toList(), second.toList()), emptyList())
		(dir / "renewal-timestamp-servers.json").readText().let { stored ->
			listOf("tsa.example.org", "secret").forEach { stored shouldNotContain it }
		}
	}

	test("two that are open at once, as in the window and in a run, know the timestamp servers of each other") {
		val cacheFile = tempdir().toPath() / "cache.json"
		val (window, run) = List(2) { FileRenewalCheckCache(cacheFile) }
		val (tsa, other) = listOf("https://tsa.example.org", "https://other.example.org")
		listOf(window, run).forEach { it.untrustedServer(tsa).shouldBeEmpty() }

		window.keepUntrustedServer(tsa, listOf(byteArrayOf(48)))
		run.keepDoubtedServer(other, listOf(byteArrayOf(48)))

		listOf(window, run, FileRenewalCheckCache(cacheFile))
			.map { it.untrustedServer(tsa).size to it.doubtedServer(other).size } shouldBe List(3) { 1 to 1 }
	}

	test("timestamp servers that cannot be written are known for as long as the app runs, and written later") {
		val cacheFile = tempdir().toPath() / "cache.json"
		var isFull = true
		val cache = FileRenewalCheckCache(cacheFile) { target, text ->
			if (isFull) throw IOException("disk full")
			target.writeText(text)
		}
		val urls = List(3) { "https://tsa$it.example.org" }

		/** How many certificates [of] knows for each of the servers. */
		fun known(of: FileRenewalCheckCache) = urls.map { of.untrustedServer(it).size }

		urls.take(2).forEach { cache.keepUntrustedServer(it, listOf(byteArrayOf(48))) }
		known(cache) shouldBe listOf(1, 1, 0)
		known(FileRenewalCheckCache(cacheFile)) shouldBe listOf(0, 0, 0)

		isFull = false
		cache.keepUntrustedServer(urls.last(), listOf(byteArrayOf(48)))
		known(cache) shouldBe listOf(1, 1, 1)
		known(FileRenewalCheckCache(cacheFile)) shouldBe listOf(1, 1, 1)
	}

	test("a file of timestamp servers from an earlier version is read, and one from this version by it") {
		val dir = tempdir().toPath()
		val serverFile = dir / "renewal-timestamp-servers.json"
		val url = "https://tsa.example.org"
		FileRenewalCheckCache(dir / "cache.json").keepDoubtedServer(url, listOf(byteArrayOf(48)))
		serverFile.readText().replace(Regex(""","untrusted":\[]"""), "").also { it shouldNotContain "untrusted" }
			.let(serverFile::writeText)

		val cache = FileRenewalCheckCache(dir / "cache.json")
		listOf(cache.doubtedServer(url), cache.untrustedServer(url)).map { it.size } shouldBe listOf(1, 0)

		serverFile.writeText("{}")
		cache.keepUntrustedServer(url, listOf(byteArrayOf(48)))
		Json.parseToJsonElement(serverFile.readText()).jsonObject.values.single().jsonObject.keys shouldBe
			setOf("certificates", "since", "untrusted")
	}

	test("keeping what is known already of a timestamp server writes nothing") {
		val writes = mutableListOf<String>()
		val cache = notingCache(tempdir().toPath() / "cache.json", TestTimeSource(), writes)

		repeat(2) { cache.keepUntrustedServer("https://tsa.example.org", listOf(byteArrayOf(48))) }

		writes shouldHaveSize 1
	}

	test("forgetting a timestamp server that nothing is known of writes nothing") {
		val writes = mutableListOf<String>()

		notingCache(tempdir().toPath() / "cache.json", TestTimeSource(), writes)
			.keepDoubtedServer("https://tsa.example.org", emptyList())

		writes.shouldBeEmpty()
	}
})
