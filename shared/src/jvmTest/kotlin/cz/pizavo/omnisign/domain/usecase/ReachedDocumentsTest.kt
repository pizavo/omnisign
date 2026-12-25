package cz.pizavo.omnisign.domain.usecase

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import java.io.File
import java.io.IOException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Verifies that [ReachedDocuments] takes each document once, by the path without a link, on a file system that gives
 * files keys and on one that does not, and that it never takes two documents for one.
 *
 * The files and links are made up: [ReachedDocuments] only compares what it is told of them, so the specs run alike on
 * every system.
 */
class ReachedDocumentsTest : FunSpec({

	val root = tempdir().canonicalFile

	/** The file at [path] below a folder of its own that holds nothing. */
	fun file(path: String): File = File(root, path)

	/** What a file system says of a file of [size] bytes, last written and made at these times, with this [key]. */
	fun attributes(size: Long = 10, written: Long = 1_000, created: Long = 500, key: Any? = null) =
		object : BasicFileAttributes {
			override fun lastModifiedTime() = FileTime.fromMillis(written)
			override fun lastAccessTime() = FileTime.fromMillis(0)
			override fun creationTime() = FileTime.fromMillis(created)
			override fun isRegularFile() = true
			override fun isDirectory() = false
			override fun isSymbolicLink() = false
			override fun isOther() = false
			override fun size() = size
			override fun fileKey() = key
		}

	/** The files whose real paths were asked for, in this order. */
	val resolved = mutableListOf<File>()

	/** Documents on a file system where the folder `link` leads to the folder `real`, and nothing else is a link. */
	fun documents(): ReachedDocuments {
		resolved.clear()
		return ReachedDocuments { file ->
			resolved += file
			File(file.path.replace("${File.separator}link${File.separator}", "${File.separator}real${File.separator}"))
		}
	}

	listOf(null, "key").forEach { key ->
		val told = if (key == null) "their real paths" else "their keys"

		test("a document reached twice is taken by the path without a link, whichever came first, by $told") {
			val (direct, linked) = file("real/a.pdf") to file("link/a.pdf")
			listOf(listOf(direct, linked), listOf(linked, direct), listOf(linked, direct, linked)).forEach { order ->
				val documents = documents()
				order.forEach { documents.add(it, attributes(key = key)) }

				documents.files shouldContainExactly listOf(direct)
			}
		}

		test("a document only links lead to is taken by the first of them, by $told") {
			val documents = ReachedDocuments { file("real/a.pdf") }
			listOf("x/a.pdf", "y/a.pdf").forEach { documents.add(file(it), attributes(key = key)) }

			documents.files shouldContainExactly listOf(file("x/a.pdf"))
		}
	}

	test("the document stands where the path without a link was found") {
		val documents = documents()
		documents.add(file("link/a.pdf"), attributes())
		documents.add(file("other.pdf"), attributes(size = 11))
		documents.add(file("real/a.pdf"), attributes())
		documents.add(file("real/b.pdf"), attributes(size = 12))

		documents.files shouldContainExactly listOf(file("other.pdf"), file("real/a.pdf"), file("real/b.pdf"))
	}

	test("a folder above them all that is a link itself makes no difference") {
		val outside = tempdir()
		val documents = ReachedDocuments { file ->
			File(outside, file.path.removePrefix(root.path).replace("link", "real"))
		}
		listOf("link/a.pdf", "real/a.pdf").forEach { documents.add(file(it), attributes()) }

		documents.files shouldContainExactly listOf(file("real/a.pdf"))
	}

	test("documents that look the same are all taken, and each is resolved") {
		val documents = documents()
		val copies = listOf("real/a.pdf", "real/b.pdf", "real/c.pdf").map(::file)
		copies.forEach { documents.add(it, attributes()) }

		documents.files shouldContainExactly copies
		resolved.toSet() shouldContainExactly copies.toSet()
	}

	test("names that differ in case alone are two documents") {
		val documents = documents()
		val names = listOf("real/a.pdf", "real/A.pdf").map(::file)
		names.forEach { documents.add(it, attributes()) }

		documents.files.map { it.path } shouldContainExactly names.map { it.path }
	}

	test("no real path is asked for while no two documents look the same, or when one is reached again") {
		val documents = documents()
		val different = listOf(
			attributes(), attributes(size = 11), attributes(written = 2_000), attributes(created = 600),
		)
		repeat(2) {
			different.forEachIndexed { index, attributes -> documents.add(file("real/$index.pdf"), attributes) }
		}

		documents.files shouldContainExactly different.indices.map { file("real/$it.pdf") }
		resolved.shouldBeEmpty()
	}

	test("documents with keys are told apart by them, however alike they look") {
		val documents = documents()
		listOf("real/a.pdf" to 1, "real/b.pdf" to 2).forEach { (path, key) ->
			documents.add(file(path), attributes(key = key))
		}

		documents.files shouldContainExactly listOf(file("real/a.pdf"), file("real/b.pdf"))
		resolved.shouldBeEmpty()
	}

	test("a document whose real path or attributes cannot be read stays listed under each of its paths") {
		val paths = listOf("link/a.pdf", "real/a.pdf").map(::file)
		val unresolvable = ReachedDocuments { throw IOException("The network path was not found") }
		paths.forEach { unresolvable.add(it, attributes()) }
		val unread = documents()
		(paths + paths).forEach { unread.add(it, null) }

		unresolvable.files shouldContainExactly paths
		unread.files shouldContainExactly paths
	}

	test("a path that is spelled with redundant names is the same path") {
		val documents = documents()
		listOf("real/a.pdf", "real/./sub/../a.pdf").forEach { documents.add(file(it), null) }

		documents.files shouldContainExactly listOf(file("real/a.pdf"))
	}
})
