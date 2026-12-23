package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.Composable
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Why a renewal glob the form accepted may match no files, for which its chip is shown in amber.
 *
 * The form keeps it as locale-agnostic data; the UI turns it into a localized reason via [resolve].
 */
enum class GlobWarning {
	/** The directory the glob looks in does not exist. */
	MISSING_DIRECTORY,

	/** The glob names an extension other than `.pdf`, so it can only match files that are no PDFs. */
	NON_PDF_EXTENSION,
}

/**
 * Resolve this warning to its localized reason, worded to stand in a list of them.
 */
@Composable
fun GlobWarning.resolve(): String = when (this) {
	GlobWarning.MISSING_DIRECTORY -> stringResource(Res.string.renewaljobs_glob_missing_directory)
	GlobWarning.NON_PDF_EXTENSION -> stringResource(Res.string.renewaljobs_glob_non_pdf_extension)
}
