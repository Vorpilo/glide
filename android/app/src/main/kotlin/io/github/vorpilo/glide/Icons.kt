package io.github.vorpilo.glide

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Line icons on a 24 by 24 grid, the same as web/shared/icons.js. */
object Icons {
    val Send = icon("M4 11.5 20 4l-6 16-3-6.5zm7 2L20 4")
    val Retry = icon("M20 4v5h-5M19.5 9A8 8 0 1 0 20 13")
    val Plus = icon("M12 5v14M5 12h14")
    val Photo = icon("M4 5h16v14H4zM4 16l5-5 4 4 2-2 5 5M15.5 9v.01")
    val Music = icon("M9.5 18V5l11-2v13M9.5 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0zM20.5 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0z")
    val Paper = icon("M5.5 3h8l5 5v13h-13zM13.5 3v5h5M8.5 13h7M8.5 17h5")
    val Pause = icon("M9 5v14M15 5v14")
    val Play = icon("M8 5v14l10-7z")
    val Cross = icon("m6 6 12 12M18 6 6 18")
    val Undo = icon("M9 5 4 10l5 5M4 10h10a5 5 0 0 1 0 10h-3")
    val Bin = icon("M5 7h14M10 4h4M7 7l1 13h8l1-13")
    val Download = icon("M12 4v11m-5-4.5 5 5 5-5M5 20h14")
    val Open = icon("M14 4h6v6m0-6-9 9M10 5H4v15h15v-6")
    val Info = icon("M12 11v6M12 7.5v.01M12 3a9 9 0 1 0 0 18a9 9 0 0 0 0-18z")
    val Power = icon("M12 3v9M7 6.5a8 8 0 1 0 10 0")
    val Scan = icon("M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5M8 12h8")

    private fun icon(shape: String) = ImageVector.Builder(
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = addPathNodes(shape),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}
