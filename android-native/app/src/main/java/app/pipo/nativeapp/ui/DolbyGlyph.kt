package app.pipo.nativeapp.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 经典杜比双 D 标记。外框填色，两个相向的 D 镂空。
 * 颜色由 Icon 的 tint 决定。该标记是 Dolby 的注册商标，对外发布前需要品牌授权。
 */
internal val DolbyGlyph: ImageVector by lazy {
    val viewportSize = 128f
    ImageVector.Builder(
        name = "DolbyGlyph",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = viewportSize,
        viewportHeight = viewportSize,
    ).apply {
        // 双 D 图形取自 https://commons.wikimedia.org/wiki/File:Logo_Dolby_Atmos.svg
        val glyphWidth = 108.95f
        val glyphHeight = 76.599f
        group(
            translationX = (viewportSize - glyphWidth) / 2f,
            translationY = (viewportSize - glyphHeight) / 2f,
        ) {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
                moveTo(0f, 0f)
                verticalLineTo(glyphHeight)
                horizontalLineTo(glyphWidth)
                verticalLineTo(0f)
                close()

                moveTo(12.882f, 9.987f)
                horizontalLineTo(25.264f)
                curveTo(38.156f, 9.987f, 48.932f, 22.857f, 48.932f, 38.151f)
                curveTo(48.935f, 53.883f, 38.156f, 66.612f, 25.264f, 66.612f)
                horizontalLineTo(12.882f)
                close()

                moveTo(83.688f, 9.987f)
                horizontalLineTo(96.17f)
                verticalLineTo(66.612f)
                horizontalLineTo(83.688f)
                curveTo(70.79f, 66.612f, 60.017f, 53.883f, 60.017f, 38.151f)
                curveTo(60.017f, 22.857f, 70.79f, 9.987f, 83.688f, 9.987f)
                close()
            }
        }
    }.build()
}
