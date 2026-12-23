package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.islandlayout_edit_profile
import omnisign.composeapp.generated.resources.islandlayout_view_profile
import org.jetbrains.compose.resources.stringResource

/**
 * The title of the Profiles panel while it shows the form of one profile.
 *
 * @param readOnly Whether the form only shows the profile's settings, as in the web app, whose server keeps the
 *   profiles, rather than letting the user change them.
 * @return A title that says the profile is viewed when [readOnly], and edited otherwise.
 */
@Composable
fun profileFormTitle(readOnly: Boolean): String =
	if (readOnly) stringResource(Res.string.islandlayout_view_profile)
	else stringResource(Res.string.islandlayout_edit_profile)
