package cz.pizavo.omnisign.data.file

import java.nio.file.Path
import java.nio.file.attribute.UserDefinedFileAttributeView
import kotlin.io.path.fileAttributesView
import kotlin.io.path.fileStore

/** Name of the attribute [mark] gives a file. */
private const val MARKER = "omnisign-test"

/** Whether files in this directory can be marked, which a few file systems do not allow. */
internal fun Path.canMarkFiles(): Boolean =
	fileStore().supportsFileAttributeView(UserDefinedFileAttributeView::class.java)

/**
 * Give this file an attribute that a new file put in its place does not have, and that a write into it through
 * `java.nio` or `kotlin.io.path` keeps, so that [isMarked] tells the one from the other on every platform. On
 * Windows a write through `java.io.File` drops it as well.
 */
internal fun Path.mark() {
	fileAttributesView<UserDefinedFileAttributeView>().write(MARKER, Charsets.UTF_8.encode("marked"))
}

/** Whether the file at this path is still the one [mark] was called on, whatever it holds by now. */
internal fun Path.isMarked(): Boolean = MARKER in fileAttributesView<UserDefinedFileAttributeView>().list()
