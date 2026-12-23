// CoverArtView — обложка с мгновенным показом из памяти и плавным появлением только при сетевой загрузке.
package app.poisq.android

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Обложка с заглушкой. [size] — сторона; запрашиваем один из трёх размеров, чтобы кеш попадал чаще.
 * С [fills] картинка занимает ширину, которую дал родитель, а [size] только выбирает размер запроса.
 */
@Composable
fun CoverArtView(id: String?, size: Dp, modifier: Modifier = Modifier, radius: Dp = 10.dp, fills: Boolean = false) {
    val model = AppModel.shared
    val pixels = if (size <= 64.dp) 200 else if (size <= 220.dp) 500 else 900
    val key = "${model.activeId}|$id|$pixels"
    // У каждой обложки своё состояние: иначе на смене трека Crossfade ещё кадр показывает прежнюю картинку.
    key(key) {
        var loaded by remember { mutableStateOf<Triple<String, Bitmap?, Boolean>?>(null) }
        val memoryHit = id?.let { model.cachedCoverImage(it, pixels) }
        val current = loaded?.takeIf { it.first == key }
        // Пока нужный размер грузится, показываем ту же обложку в другом размере, а не заглушку.
        val preview = memoryHit ?: id?.let(model::anyCachedCoverImage)
        val shown = current?.second ?: preview
        // Запоминаем в начале: после загрузки картинка уже в памяти, и заглушку от замены не отличить.
        val hadPreview = remember { preview != null }

        LaunchedEffect(key) {
            if (id == null) { loaded = null; return@LaunchedEffect }
            model.cachedCoverImage(id, pixels)?.let { loaded = Triple(key, it, true); return@LaunchedEffect }
            val result = model.coverImageResult(id, pixels)
            loaded = Triple(key, result.image, result.fromCache)
        }

        val shape = RoundedCornerShape(radius)
        Box(
            (if (fills) modifier.aspectRatio(1f) else modifier.size(size)).clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), shape),
            contentAlignment = Alignment.Center,
        ) {
            // Плавно — только пришедшее из сети вместо заглушки: картинка из кеша и замена на больший размер — сразу.
            val animate = current != null && !current.third && !hadPreview
            Crossfade(shown, animationSpec = if (animate) MaterialTheme.motionScheme.defaultEffectsSpec() else snap(), label = "cover") { image ->
                if (image != null) {
                    Image(remember(image) { image.asImageBitmap() }, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.ic_music_note), contentDescription = null, Modifier.size(size * 0.35f),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }
    }
}
