package me.shadow.antimatter.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** Antimatter's own monochrome icon set, drawn with simple strokes. */
enum class AppIconKind {
    BACK,
    MENU,
    MORE,
    PLUS,
    SETTINGS,
    TERMINAL,
    CHAT,
    FOLDER,
    FILE,
    CHEVRON_RIGHT,
    SHARE,
    EDIT,
    DELETE,
    CLOSE,
    RENAME,
    CHECK,
    SEND,
    INFO,
}

@Composable
fun AppIcon(
    kind: AppIconKind,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    iconSize: androidx.compose.ui.unit.Dp = 22.dp,
) {
    Canvas(modifier = modifier.size(iconSize)) {
        val w = size.width
        val h = size.height
        val strokeWidth = 2.dp.toPx()
        val stroke = Stroke(
            width = strokeWidth,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(
                color = tint,
                start = Offset(w * x1, h * y1),
                end = Offset(w * x2, h * y2),
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
        }
        when (kind) {
            AppIconKind.BACK -> {
                line(0.82f, 0.5f, 0.18f, 0.5f)
                line(0.18f, 0.5f, 0.46f, 0.22f)
                line(0.18f, 0.5f, 0.46f, 0.78f)
            }

            AppIconKind.MENU -> {
                line(0.16f, 0.28f, 0.84f, 0.28f)
                line(0.16f, 0.5f, 0.84f, 0.5f)
                line(0.16f, 0.72f, 0.84f, 0.72f)
            }

            AppIconKind.MORE -> {
                drawCircle(tint, radius = w * 0.085f, center = Offset(w * 0.5f, h * 0.2f))
                drawCircle(tint, radius = w * 0.085f, center = Offset(w * 0.5f, h * 0.5f))
                drawCircle(tint, radius = w * 0.085f, center = Offset(w * 0.5f, h * 0.8f))
            }

            AppIconKind.PLUS -> {
                line(0.5f, 0.18f, 0.5f, 0.82f)
                line(0.18f, 0.5f, 0.82f, 0.5f)
            }

            AppIconKind.SETTINGS -> {
                drawCircle(tint, radius = w * 0.26f, center = center, style = stroke)
                drawCircle(tint, radius = w * 0.09f, center = center)
                for (i in 0 until 8) {
                    val angle = Math.PI * i / 4.0
                    val cx = center.x
                    val cy = center.y
                    val inner = w * 0.31f
                    val outer = w * 0.42f
                    line(
                        ((cx + inner * kotlin.math.cos(angle)) / w).toFloat(),
                        ((cy + inner * kotlin.math.sin(angle)) / h).toFloat(),
                        ((cx + outer * kotlin.math.cos(angle)) / w).toFloat(),
                        ((cy + outer * kotlin.math.sin(angle)) / h).toFloat(),
                    )
                }
            }

            AppIconKind.TERMINAL -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.1f, h * 0.16f),
                    size = Size(w * 0.8f, h * 0.68f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                line(0.28f, 0.36f, 0.45f, 0.5f)
                line(0.45f, 0.5f, 0.28f, 0.64f)
                line(0.55f, 0.64f, 0.72f, 0.64f)
            }

            AppIconKind.CHAT -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.1f, h * 0.14f),
                    size = Size(w * 0.8f, h * 0.58f),
                    cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
                    style = stroke,
                )
                line(0.3f, 0.72f, 0.22f, 0.88f)
                line(0.22f, 0.88f, 0.5f, 0.72f)
            }

            AppIconKind.FOLDER -> {
                val path = Path().apply {
                    moveTo(w * 0.1f, h * 0.26f)
                    lineTo(w * 0.4f, h * 0.26f)
                    lineTo(w * 0.48f, h * 0.36f)
                    lineTo(w * 0.9f, h * 0.36f)
                    lineTo(w * 0.9f, h * 0.78f)
                    lineTo(w * 0.1f, h * 0.78f)
                    close()
                }
                drawPath(path, tint, style = stroke)
            }

            AppIconKind.FILE -> {
                val path = Path().apply {
                    moveTo(w * 0.22f, h * 0.12f)
                    lineTo(w * 0.6f, h * 0.12f)
                    lineTo(w * 0.8f, h * 0.32f)
                    lineTo(w * 0.8f, h * 0.88f)
                    lineTo(w * 0.22f, h * 0.88f)
                    close()
                }
                drawPath(path, tint, style = stroke)
                line(0.6f, 0.12f, 0.6f, 0.32f)
                line(0.6f, 0.32f, 0.8f, 0.32f)
            }

            AppIconKind.CHEVRON_RIGHT -> {
                line(0.38f, 0.22f, 0.66f, 0.5f)
                line(0.66f, 0.5f, 0.38f, 0.78f)
            }

            AppIconKind.SHARE -> {
                drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.24f, h * 0.5f))
                drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.76f, h * 0.22f))
                drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.76f, h * 0.78f))
                line(0.32f, 0.44f, 0.67f, 0.27f)
                line(0.32f, 0.56f, 0.67f, 0.73f)
            }

            AppIconKind.EDIT -> {
                line(0.2f, 0.8f, 0.3f, 0.56f)
                line(0.3f, 0.56f, 0.68f, 0.18f)
                line(0.68f, 0.18f, 0.82f, 0.32f)
                line(0.82f, 0.32f, 0.44f, 0.7f)
                line(0.44f, 0.7f, 0.2f, 0.8f)
            }

            AppIconKind.DELETE -> {
                line(0.18f, 0.28f, 0.82f, 0.28f)
                line(0.38f, 0.28f, 0.42f, 0.16f)
                line(0.42f, 0.16f, 0.58f, 0.16f)
                line(0.58f, 0.16f, 0.62f, 0.28f)
                line(0.28f, 0.28f, 0.34f, 0.86f)
                line(0.34f, 0.86f, 0.66f, 0.86f)
                line(0.66f, 0.86f, 0.72f, 0.28f)
                line(0.44f, 0.42f, 0.46f, 0.72f)
                line(0.56f, 0.42f, 0.54f, 0.72f)
            }

            AppIconKind.CLOSE -> {
                line(0.22f, 0.22f, 0.78f, 0.78f)
                line(0.78f, 0.22f, 0.22f, 0.78f)
            }

            AppIconKind.RENAME -> {
                line(0.16f, 0.82f, 0.84f, 0.82f)
                line(0.24f, 0.62f, 0.34f, 0.38f)
                line(0.34f, 0.38f, 0.68f, 0.18f)
                line(0.68f, 0.18f, 0.78f, 0.3f)
                line(0.78f, 0.3f, 0.46f, 0.56f)
                line(0.46f, 0.56f, 0.24f, 0.62f)
            }

            AppIconKind.CHECK -> {
                line(0.18f, 0.52f, 0.4f, 0.74f)
                line(0.4f, 0.74f, 0.82f, 0.28f)
            }

            AppIconKind.SEND -> {
                val path = Path().apply {
                    moveTo(w * 0.12f, h * 0.5f)
                    lineTo(w * 0.88f, h * 0.16f)
                    lineTo(w * 0.62f, h * 0.84f)
                    lineTo(w * 0.48f, h * 0.56f)
                    close()
                }
                drawPath(path, tint, style = stroke)
                line(0.48f, 0.56f, 0.88f, 0.16f)
            }

            AppIconKind.INFO -> {
                drawCircle(tint, radius = w * 0.4f, center = center, style = stroke)
                drawCircle(tint, radius = w * 0.055f, center = Offset(w * 0.5f, h * 0.32f))
                line(0.5f, 0.46f, 0.5f, 0.7f)
            }
        }
    }
}
