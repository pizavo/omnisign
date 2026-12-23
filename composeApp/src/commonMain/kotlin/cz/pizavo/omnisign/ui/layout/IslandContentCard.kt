package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cz.pizavo.omnisign.lumo.components.card.Card
import cz.pizavo.omnisign.lumo.components.card.CardDefaults
import omnisign.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Central content area of the island layout.
 *
 * Rendered as a flat Lumo [Card] with rounded corners that fills the remaining
 * horizontal space between the two sidebars. No elevation or shadow is applied
 * so the card sits flush with the background. The shell shows the document viewer,
 * [PdfViewerContent], in it.
 *
 * @param modifier Optional [Modifier] — typically includes `Modifier.weight(1f)` from
 *   the parent [Row][androidx.compose.foundation.layout.Row].
 * @param content Slot for the card body.
 */
@Composable
fun IslandContentCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val contentDescriptionText = stringResource(Res.string.islandcard_content_description)
    Card(
        modifier = modifier.semantics { contentDescription = contentDescriptionText },
        elevation = CardDefaults.cardElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
            draggedElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        content = content,
    )
}
