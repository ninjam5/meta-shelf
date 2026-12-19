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

    /** A clock face inside a circling arrow (Material "Update"). */
    val Update: ImageVector = icon(
        "Update",
        "M21,10.12h-6.78l2.74,-2.82c-2.73,-2.7 -7.15,-2.8 -9.88,-0.1c-2.73,2.71 -2.73,7.08 0,9.79s7.15,2.71 9.88,0" +
            "C18.32,15.65 19,14.08 19,12.1h2c0,1.98 -0.88,4.55 -2.64,6.29c-3.51,3.48 -9.21,3.48 -12.72,0" +
            "c-3.5,-3.47 -3.53,-9.11 -0.02,-12.58s9.14,-3.47 12.65,0L21,3V10.12z" +
            "M12.5,8v4.25l3.5,2.08l-0.72,1.21L11,13V8H12.5z",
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
