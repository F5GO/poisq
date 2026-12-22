package app.poisq.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp

/**
 * Дорожка полосы воспроизведения и загруженная часть трека на ней, как в YouTube Music. Кладётся под системную полосу
 * с прозрачной дорожкой: та рисует только сыгранное. [loaded] — 0…1, null — неизвестно, слой не рисуется.
 */
@Composable
fun BufferedTrack(loaded: Double?, thickness: Dp, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.secondaryContainer
    val buffer = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    val shown by animateFloatAsState((loaded ?: 0.0).toFloat().coerceIn(0f, 1f), MaterialTheme.motionScheme.defaultEffectsSpec(), label = "buffer")
    Canvas(modifier) {
        val h = thickness.toPx()
        val top = (size.height - h) / 2
        val width = size.width * shown
        val left = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
        drawRoundRect(track, androidx.compose.ui.geometry.Offset(0f, top), Size(size.width, h), CornerRadius(h / 2))
        if (width > 0) drawRoundRect(buffer, androidx.compose.ui.geometry.Offset(left, top), Size(width, h), CornerRadius(h / 2))
    }
}
