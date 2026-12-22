package app.poisq.android.widgets

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.ContentScale
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.size
import app.poisq.android.MainActivity
import app.poisq.android.R

class NowPlayingWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget = NowPlayingWidget() }

class RecentAlbumsWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget = RecentAlbumsWidget() }

/** Открывает приложение по ссылке; явно указан свой экран, чтобы ссылку не перехватило другое приложение. */
internal fun openIntent(context: Context, url: Uri) = Intent(Intent.ACTION_VIEW, url, context, MainActivity::class.java)

/** Обложка, сохранённая приложением; без файла — заглушка с нотой. */
@Composable
fun SharedCover(file: String?, modifier: GlanceModifier, radius: Dp) {
    val image = PoisqShared.coverFile(file)?.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
    if (image != null) {
        Image(ImageProvider(image), contentDescription = null, modifier.cornerRadius(radius), contentScale = ContentScale.Crop)
    } else Box(modifier.cornerRadius(radius).background(GlanceTheme.colors.surfaceVariant), contentAlignment = Alignment.Center) {
        Image(ImageProvider(R.drawable.ic_music_note), contentDescription = null, GlanceModifier.size(28.dp), colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurfaceVariant))
    }
}
