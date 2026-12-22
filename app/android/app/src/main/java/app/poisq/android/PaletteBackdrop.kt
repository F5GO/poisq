package app.poisq.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush

/** Мягкий двухцветный фон экрана входа: акцент обоев уходит в правый верхний угол, дополнительный — в левый нижний, центр чистый. */
@Composable
fun Modifier.paletteBackdrop(): Modifier {
    val colors = MaterialTheme.colorScheme
    return drawBehind {
        drawRect(colors.surface)
        val radius = size.maxDimension * 0.55f
        drawRect(Brush.radialGradient(listOf(colors.primaryContainer, colors.primaryContainer.copy(alpha = 0f)), Offset(size.width, 0f), radius))
        drawRect(Brush.radialGradient(listOf(colors.tertiaryContainer, colors.tertiaryContainer.copy(alpha = 0f)), Offset(0f, size.height), radius))
    }
}
