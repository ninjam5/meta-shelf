package dev.questshelf.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Icons that `material-icons-core` does not have. Drawn here from their Material path data
 * instead of adding the large extended icon set as a dependency. Tinted by `Icon` like any
 * other icon.
 */
object QuestIcons {
    /** An arrow down onto a tray (Material "Download"). */
    val Download: ImageVector = icon("Download", "M5,20h14v-2H5V20z M19,9h-4V3H9v6H5l7,7L19,9z")

    /** Three stacked drives (Material "Storage"). */
    val Storage: ImageVector = icon(
        "Storage",
        "M2,20h20v-4H2V20z M4,17h2v2H4V17z M2,4v4h20V4H2z M6,7H4V5h2V7z M2,14h20v-4H2V14z M4,11h2v2H4V11z",
    )

    private fun icon(name: String, pathData: String): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).addPath(pathData = addPathNodes(pathData), fill = SolidColor(Color.Black)).build()
}
