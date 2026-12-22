package app.poisq.android.widgets

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import app.poisq.android.R

/** Недавно добавленные альбомы; нажатие открывает альбом. */
class RecentAlbumsWidget : GlanceAppWidget() {
    // Точный размер: обложки должны быть квадратными и заполнять ширину, а ширина ячейки у лаунчеров разная.
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent {
        val albums by SharedStore.recentAlbums.collectAsState()
        GlanceTheme { RecentAlbumsView(albums) }
    }

    override val previewSizeMode = SizeMode.Responsive(setOf(DpSize(330.dp, 170.dp)))

    override suspend fun providePreview(context: Context, widgetCategory: Int) = provideContent {
        GlanceTheme { RecentAlbumsView(List(6) { SharedAlbum("$it", context.getString(R.string.album), context.getString(R.string.artist)) }) }
    }
}

private val PADDING = 12.dp
private val SPACING = 10.dp

@Composable
private fun RecentAlbumsView(albums: List<SharedAlbum>) {
    val context = LocalContext.current
    val size = LocalSize.current
    val root = GlanceModifier.fillMaxSize().appWidgetBackground().background(GlanceTheme.colors.widgetBackground)
        .cornerRadius(android.R.dimen.system_app_widget_background_radius).padding(PADDING)
    if (albums.isEmpty()) {
        Column(root.clickable(actionStartActivity(android.content.Intent(context, app.poisq.android.MainActivity::class.java))), Alignment.CenterVertically, Alignment.CenterHorizontally) {
            Text(context.getString(R.string.no_albums), style = TextStyle(GlanceTheme.colors.onSurface, 14.sp, FontWeight.Medium))
            Text(context.getString(R.string.open_poisq_to_load_your_albums), style = TextStyle(GlanceTheme.colors.onSurfaceVariant, 12.sp, textAlign = TextAlign.Center))
        }
        return
    }
    // Низкая полоса — четыре альбома, ячейка повыше — три крупнее, большой виджет — два ряда.
    val large = size.height >= 160.dp
    val columns = if (large) 3 else 4
    val rows = if (size.height >= 240.dp) 2 else 1
    val label = if (large) 38.dp else 22.dp                 // подписи под обложкой: имя, в высоком виджете ещё исполнитель
    val cover = min((size.width - PADDING * 2 - SPACING * (columns - 1)) / columns, (size.height - PADDING * 2 - SPACING * (rows - 1)) / rows - label)
    Column(root, Alignment.CenterVertically, Alignment.CenterHorizontally) {
        albums.take(columns * rows).chunked(columns).forEachIndexed { index, line ->
            if (index > 0) Spacer(GlanceModifier.height(SPACING))
            Row(GlanceModifier.fillMaxWidth()) {
                for (album in line) Column(
                    GlanceModifier.defaultWeight().clickable(actionStartActivity(openIntent(context, DeepLink.album(album.id, album.name)))),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SharedCover(album.coverFile, GlanceModifier.size(cover), 12.dp)
                    Text(album.name, GlanceModifier.padding(top = 3.dp, start = 4.dp, end = 4.dp), TextStyle(GlanceTheme.colors.onSurface, 12.sp, FontWeight.Medium), maxLines = 1)
                    if (large && album.artist != null) Text(album.artist, GlanceModifier.padding(horizontal = 4.dp), TextStyle(GlanceTheme.colors.onSurfaceVariant, 11.sp), maxLines = 1)
                }
                repeat(columns - line.size) { Spacer(GlanceModifier.defaultWeight()) }
            }
        }
    }
}
