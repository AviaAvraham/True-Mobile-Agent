// Kotlin - ui/AppIcons.kt - small self-contained vectors for glyphs the
// material-icons-core artifact does not carry (zero extra dependencies).
package com.mobileagent.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object AppIcons {
    private fun build(
        name: String,
        stroke: Boolean = true,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector {
        val builder = ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        builder.block()
        return builder.build()
    }

    private fun ImageVector.Builder.line(
        strokeWidth: Float = 1.8f,
        fill: Boolean = false,
        block: PathBuilder.() -> Unit,
    ) {
        path(
            fill = if (fill) SolidColor(Color.Black) else null,
            stroke = if (fill) null else SolidColor(Color.Black),
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        val k = r * 0.5523f
        moveTo(cx + r, cy)
        curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r)
        curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy)
        curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r)
        curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy)
        close()
    }

    private fun PathBuilder.rect(x: Float, y: Float, w: Float, h: Float) {
        moveTo(x, y)
        lineTo(x + w, y)
        lineTo(x + w, y + h)
        lineTo(x, y + h)
        close()
    }

    val Sparkles: ImageVector by lazy {
        build("Sparkles") {
            line(fill = true) {
                moveTo(10f, 2.5f)
                lineTo(11.9f, 8.1f)
                lineTo(17.5f, 10f)
                lineTo(11.9f, 11.9f)
                lineTo(10f, 17.5f)
                lineTo(8.1f, 11.9f)
                lineTo(2.5f, 10f)
                lineTo(8.1f, 8.1f)
                close()
            }
            line(fill = true) {
                moveTo(18.5f, 13.5f)
                lineTo(19.5f, 16.3f)
                lineTo(22.3f, 17.3f)
                lineTo(19.5f, 18.3f)
                lineTo(18.5f, 21.1f)
                lineTo(17.5f, 18.3f)
                lineTo(14.7f, 17.3f)
                lineTo(17.5f, 16.3f)
                close()
            }
        }
    }

    val Copy: ImageVector by lazy {
        build("Copy") {
            line(1.7f) {
                rect(8f, 8f, 12f, 12f)
            }
            line(1.7f) {
                moveTo(16f, 8f)
                lineTo(16f, 4f)
                lineTo(4f, 4f)
                lineTo(4f, 16f)
                lineTo(8f, 16f)
            }
        }
    }

    val Terminal: ImageVector by lazy {
        build("Terminal") {
            line(1.7f) {
                rect(3f, 4.5f, 18f, 15f)
            }
            line(1.9f) {
                moveTo(7f, 9f)
                lineTo(10.5f, 12f)
                lineTo(7f, 15f)
            }
            line(1.9f) {
                moveTo(12.5f, 15f)
                lineTo(17f, 15f)
            }
        }
    }

    val Thought: ImageVector by lazy {
        build("Thought") {
            line(1.7f) {
                moveTo(12f, 3f)
                curveTo(7.9f, 3f, 5f, 6.1f, 5f, 9.8f)
                curveTo(5f, 12.4f, 6.4f, 14.4f, 8.6f, 15.6f)
                lineTo(8.6f, 18f)
                lineTo(15.4f, 18f)
                lineTo(15.4f, 15.6f)
                curveTo(17.6f, 14.4f, 19f, 12.4f, 19f, 9.8f)
                curveTo(19f, 6.1f, 16.1f, 3f, 12f, 3f)
                close()
            }
            line(1.7f) {
                moveTo(9f, 20.6f)
                lineTo(15f, 20.6f)
            }
        }
    }

    val Archive: ImageVector by lazy {
        build("Archive") {
            line(1.7f) {
                rect(3.5f, 4f, 17f, 4.5f)
            }
            line(1.7f) {
                moveTo(5.2f, 8.5f)
                lineTo(5.2f, 20f)
                lineTo(18.8f, 20f)
                lineTo(18.8f, 8.5f)
            }
            line(1.8f) {
                moveTo(12f, 11.5f)
                lineTo(12f, 16.5f)
            }
            line(1.8f) {
                moveTo(9.6f, 14.2f)
                lineTo(12f, 16.6f)
                lineTo(14.4f, 14.2f)
            }
        }
    }

    val BrokenImage: ImageVector by lazy {
        build("BrokenImage") {
            line(1.7f) {
                rect(3.5f, 5f, 17f, 14f)
            }
            line(1.7f) {
                moveTo(5f, 17f)
                lineTo(10f, 11.5f)
                lineTo(13f, 14.5f)
                lineTo(16.5f, 10.5f)
                lineTo(20f, 14f)
            }
            line(1.6f) {
                moveTo(9.5f, 8.5f)
                lineTo(14.5f, 15.5f)
            }
        }
    }

    val ArrowBack: ImageVector by lazy {
        build("ArrowBack") {
            line(2f) { moveTo(19f, 12f); lineTo(5f, 12f) }
            line(2f) { moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f) }
        }
    }

    val ArrowUp: ImageVector by lazy {
        build("ArrowUp") {
            line(2f) {
                moveTo(12f, 20f)
                lineTo(12f, 4.5f)
            }
            line(2f) {
                moveTo(5.5f, 11f)
                lineTo(12f, 4.5f)
                lineTo(18.5f, 11f)
            }
        }
    }

    val ArrowDown: ImageVector by lazy {
        build("ArrowDown") {
            line(2f) {
                moveTo(12f, 4f)
                lineTo(12f, 19.5f)
            }
            line(2f) {
                moveTo(5.5f, 13f)
                lineTo(12f, 19.5f)
                lineTo(18.5f, 13f)
            }
        }
    }

    val Stop: ImageVector by lazy {
        build("Stop") {
            line(fill = true) {
                moveTo(6.5f, 6.5f)
                lineTo(17.5f, 6.5f)
                lineTo(17.5f, 17.5f)
                lineTo(6.5f, 17.5f)
                close()
            }
        }
    }

    val Mic: ImageVector by lazy {
        build("Mic") {
            line(1.7f) {
                moveTo(9f, 6f)
                curveTo(9f, 4.3f, 10.3f, 3f, 12f, 3f)
                curveTo(13.7f, 3f, 15f, 4.3f, 15f, 6f)
                lineTo(15f, 12f)
                curveTo(15f, 13.7f, 13.7f, 15f, 12f, 15f)
                curveTo(10.3f, 15f, 9f, 13.7f, 9f, 12f)
                close()
            }
            line(1.7f) {
                moveTo(5.5f, 11.5f)
                curveTo(5.5f, 15.1f, 8.4f, 18f, 12f, 18f)
                curveTo(15.6f, 18f, 18.5f, 15.1f, 18.5f, 11.5f)
            }
            line(1.7f) {
                moveTo(12f, 18f)
                lineTo(12f, 21f)
            }
        }
    }

    val VolumeUp: ImageVector by lazy {
        build("VolumeUp") {
            line(1.7f) {
                moveTo(4f, 9.5f)
                lineTo(7.5f, 9.5f)
                lineTo(12f, 5.5f)
                lineTo(12f, 18.5f)
                lineTo(7.5f, 14.5f)
                lineTo(4f, 14.5f)
                close()
            }
            line(1.7f) {
                moveTo(15.5f, 9f)
                curveTo(17f, 10.5f, 17f, 13.5f, 15.5f, 15f)
            }
            line(1.7f) {
                moveTo(18.2f, 6.5f)
                curveTo(21f, 9.5f, 21f, 14.5f, 18.2f, 17.5f)
            }
        }
    }

    /** Person speaking (silhouette + voice waves) for conversational Audio Mode. */
    val VoiceChat: ImageVector by lazy {
        build("VoiceChat") {
            line(1.7f) {
                circle(8.5f, 8.5f, 3.2f)
            }
            line(1.7f) {
                moveTo(3.2f, 19f)
                curveTo(3.2f, 15.6f, 5.5f, 14f, 8.5f, 14f)
                curveTo(11.5f, 14f, 13.8f, 15.6f, 13.8f, 19f)
            }
            line(1.7f) {
                moveTo(15.5f, 6.5f)
                curveTo(17.1f, 8f, 17.1f, 10.6f, 15.5f, 12.1f)
            }
            line(1.7f) {
                moveTo(18.1f, 4.5f)
                curveTo(20.6f, 7f, 20.6f, 11.6f, 18.1f, 14.1f)
            }
        }
    }

    val Tune: ImageVector by lazy {
        build("Tune") {
            line(1.7f) { moveTo(4f, 7f); lineTo(20f, 7f) }
            line(1.7f) { moveTo(4f, 12f); lineTo(20f, 12f) }
            line(1.7f) { moveTo(4f, 17f); lineTo(20f, 17f) }
            line(fill = true) { circle(9f, 7f, 2f) }
            line(fill = true) { circle(15f, 12f, 2f) }
            line(fill = true) { circle(8f, 17f, 2f) }
        }
    }

    val Memory: ImageVector by lazy {
        build("Memory") {
            line(1.7f) { rect(6f, 6f, 12f, 12f) }
            line(1.7f) { rect(9.5f, 9.5f, 5f, 5f) }
            line(1.6f) { moveTo(9f, 3f); lineTo(9f, 6f) }
            line(1.6f) { moveTo(15f, 3f); lineTo(15f, 6f) }
            line(1.6f) { moveTo(9f, 18f); lineTo(9f, 21f) }
            line(1.6f) { moveTo(15f, 18f); lineTo(15f, 21f) }
            line(1.6f) { moveTo(3f, 9f); lineTo(6f, 9f) }
            line(1.6f) { moveTo(3f, 15f); lineTo(6f, 15f) }
            line(1.6f) { moveTo(18f, 9f); lineTo(21f, 9f) }
            line(1.6f) { moveTo(18f, 15f); lineTo(21f, 15f) }
        }
    }

    val ChatPlus: ImageVector by lazy {
        build("ChatPlus") {
            line(1.7f) {
                moveTo(4f, 5f)
                lineTo(20f, 5f)
                lineTo(20f, 16f)
                lineTo(10f, 16f)
                lineTo(5f, 20f)
                lineTo(5f, 16f)
                lineTo(4f, 16f)
                close()
            }
            line(1.8f) { moveTo(12f, 8f); lineTo(12f, 13f) }
            line(1.8f) { moveTo(9.5f, 10.5f); lineTo(14.5f, 10.5f) }
        }
    }

    val InputArrow: ImageVector by lazy {
        build("InputArrow") {
            line(1.7f) { moveTo(4f, 5f); lineTo(4f, 19f) }
            line(1.7f) { moveTo(9f, 12f); lineTo(19f, 12f) }
            line(1.7f) { moveTo(15f, 8f); lineTo(19f, 12f); lineTo(15f, 16f) }
        }
    }

    val RadioUnchecked: ImageVector by lazy {
        build("RadioUnchecked") {
            line(1.8f) { circle(12f, 12f, 8f) }
        }
    }

    val ChevronRight: ImageVector by lazy {
        build("ChevronRight") {
            line(2f) { moveTo(9f, 5.5f); lineTo(15.5f, 12f); lineTo(9f, 18.5f) }
        }
    }

    val ExpandMore: ImageVector by lazy {
        build("ExpandMore") {
            line(2f) { moveTo(5.5f, 9f); lineTo(12f, 15.5f); lineTo(18.5f, 9f) }
        }
    }

    val Camera: ImageVector by lazy {
        build("Camera") {
            line(1.7f) { rect(3f, 7f, 18f, 13f) }
            line(1.7f) { moveTo(8f, 7f); lineTo(9.2f, 4.5f); lineTo(14.8f, 4.5f); lineTo(16f, 7f) }
            line(1.8f) { circle(12f, 13.2f, 3.6f) }
        }
    }

    val PhotoLibrary: ImageVector by lazy {
        build("PhotoLibrary") {
            line(1.7f) { rect(4f, 4f, 16f, 16f) }
            line(1.7f) { circle(9f, 9.5f, 1.4f) }
            line(1.7f) {
                moveTo(5.5f, 17.5f)
                lineTo(10f, 13f)
                lineTo(13f, 15.8f)
                lineTo(16f, 12.5f)
                lineTo(18.5f, 15f)
            }
        }
    }

    val Folder: ImageVector by lazy {
        build("Folder") {
            line(1.7f) {
                moveTo(3.5f, 6.5f)
                lineTo(9.5f, 6.5f)
                lineTo(11.5f, 8.8f)
                lineTo(20.5f, 8.8f)
                lineTo(20.5f, 19f)
                lineTo(3.5f, 19f)
                close()
            }
        }
    }

    val NearMe: ImageVector by lazy {
        build("NearMe") {
            line(1.7f) {
                moveTo(20f, 4f)
                lineTo(4f, 11f)
                lineTo(11f, 13.5f)
                lineTo(13.5f, 20f)
                close()
            }
        }
    }

    val Search: ImageVector by lazy {
        build("Search") {
            line(1.8f) { circle(10.5f, 10.5f, 6f) }
            line(1.8f) { moveTo(15.2f, 15.2f); lineTo(20f, 20f) }
        }
    }

    // Core Material icons that already cover these concepts.
    val Edit: ImageVector get() = Icons.Default.Edit
    val Build: ImageVector get() = Icons.Default.Build
    val ArrowDropDown: ImageVector get() = Icons.Default.ArrowDropDown
    val CheckCircle: ImageVector get() = Icons.Default.CheckCircle
    val Note: ImageVector get() = Icons.Default.Notifications
    val Add: ImageVector get() = Icons.Default.Add
    val Close: ImageVector get() = Icons.Default.Close
    val Delete: ImageVector get() = Icons.Default.Delete
    val Settings: ImageVector get() = Icons.Default.Settings
    val Info: ImageVector get() = Icons.Default.Info

    val Shield: ImageVector by lazy {
        build("Shield") {
            line(1.7f) {
                moveTo(12f, 3f)
                lineTo(19f, 5.5f)
                lineTo(19f, 11.5f)
                curveTo(19f, 16.2f, 16f, 19.4f, 12f, 21f)
                curveTo(8f, 19.4f, 5f, 16.2f, 5f, 11.5f)
                lineTo(5f, 5.5f)
                close()
            }
        }
    }

    val Hub: ImageVector by lazy {
        build("Hub") {
            line(1.7f) { circle(12f, 12f, 2.4f) }
            line(1.7f) { moveTo(12f, 9.6f); lineTo(12f, 4f) }
            line(1.7f) { moveTo(12f, 14.4f); lineTo(12f, 20f) }
            line(1.7f) { moveTo(9.8f, 10.8f); lineTo(4.5f, 7.5f) }
            line(1.7f) { moveTo(14.2f, 10.8f); lineTo(19.5f, 7.5f) }
            line(1.7f) { moveTo(9.8f, 13.2f); lineTo(4.5f, 16.5f) }
            line(1.7f) { moveTo(14.2f, 13.2f); lineTo(19.5f, 16.5f) }
        }
    }

    val ListAlt: ImageVector by lazy {
        build("ListAlt") {
            line(1.7f) { moveTo(5f, 7f); lineTo(19f, 7f) }
            line(1.7f) { moveTo(5f, 12f); lineTo(19f, 12f) }
            line(1.7f) { moveTo(5f, 17f); lineTo(15f, 17f) }
        }
    }

    val Visibility: ImageVector by lazy {
        build("Visibility") {
            line(1.7f) {
                moveTo(2.5f, 12f)
                curveTo(5.2f, 7.2f, 8.5f, 5.5f, 12f, 5.5f)
                curveTo(15.5f, 5.5f, 18.8f, 7.2f, 21.5f, 12f)
                curveTo(18.8f, 16.8f, 15.5f, 18.5f, 12f, 18.5f)
                curveTo(8.5f, 18.5f, 5.2f, 16.8f, 2.5f, 12f)
                close()
            }
            line(1.8f) { circle(12f, 12f, 3f) }
        }
    }

    val VisibilityOff: ImageVector by lazy {
        build("VisibilityOff") {
            line(1.7f) {
                moveTo(3f, 12f)
                curveTo(5.6f, 7.5f, 8.7f, 5.5f, 12f, 5.5f)
                curveTo(15.3f, 5.5f, 18.4f, 7.5f, 21f, 12f)
                curveTo(18.4f, 16.5f, 15.3f, 18.5f, 12f, 18.5f)
                curveTo(8.7f, 18.5f, 5.6f, 16.5f, 3f, 12f)
                close()
            }
            line(1.8f) { circle(12f, 12f, 3f) }
            line(1.8f) { moveTo(4f, 4f); lineTo(20f, 20f) }
        }
    }

    val ExpandLess: ImageVector by lazy {
        build("ExpandLess") {
            line(2f) { moveTo(5.5f, 15f); lineTo(12f, 8.5f); lineTo(18.5f, 15f) }
        }
    }

    val Refresh: ImageVector by lazy {
        build("Refresh") {
            line(1.8f) {
                moveTo(20f, 12f)
                curveTo(20f, 7.6f, 16.4f, 4f, 12f, 4f)
                curveTo(8.8f, 4f, 5.9f, 6f, 4.6f, 8.8f)
            }
            line(1.8f) { moveTo(4.5f, 4.2f); lineTo(4.5f, 9.2f); lineTo(9.5f, 9.2f) }
            line(1.8f) {
                moveTo(4f, 12f)
                curveTo(4f, 16.4f, 7.6f, 20f, 12f, 20f)
                curveTo(15.2f, 20f, 18.1f, 18f, 19.4f, 15.2f)
            }
            line(1.8f) { moveTo(19.5f, 19.8f); lineTo(19.5f, 14.8f); lineTo(14.5f, 14.8f) }
        }
    }

    val CloudOff: ImageVector by lazy {
        build("CloudOff") {
            line(1.7f) {
                moveTo(7f, 18f)
                curveTo(4.5f, 18f, 2.8f, 16.2f, 2.8f, 14f)
                curveTo(2.8f, 12f, 4.2f, 10.4f, 6.1f, 10f)
                curveTo(6.4f, 7.2f, 8.8f, 5f, 11.8f, 5f)
                curveTo(13.7f, 5f, 15.3f, 5.9f, 16.3f, 7.3f)
            }
            line(1.7f) {
                moveTo(19f, 10.3f)
                curveTo(20.3f, 10.8f, 21.2f, 12f, 21.2f, 13.6f)
                curveTo(21.2f, 15.8f, 19.5f, 17.5f, 17.4f, 17.5f)
                lineTo(15.5f, 17.5f)
            }
            line(1.7f) { moveTo(15f, 18f); lineTo(7f, 18f) }
            line(1.8f) { moveTo(4f, 4f); lineTo(20f, 20f) }
        }
    }

    val DataUsage: ImageVector by lazy {
        build("DataUsage") {
            line(1.7f) {
                moveTo(12f, 12f)
                lineTo(12f, 3.5f)
                curveTo(7.3f, 3.5f, 3.5f, 7.3f, 3.5f, 12f)
                curveTo(3.5f, 16.7f, 7.3f, 20.5f, 12f, 20.5f)
                curveTo(16.7f, 20.5f, 20.5f, 16.7f, 20.5f, 12f)
                lineTo(12f, 12f)
            }
        }
    }
}
