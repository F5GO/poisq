package app.poisq.android.widgets

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.components.CircleIconButton
import androidx.glance.appwidget.components.SquareIconButton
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
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import app.poisq.android.R
import app.poisq.android.intents.SystemIntegration

/** «Сейчас играет»: приложение само обновляет виджет при смене трека и паузе. */
class NowPlayingWidget : GlanceAppWidget() {
    // Сетка у лаунчеров разная, поэтому не точные размеры, а раскладки на выбор: полоса, квадрат и широкая с обложкой (в высокой ячейке обложка крупнее).
    override val sizeMode = SizeMode.Responsive(setOf(BAR, SMALL, MEDIUM, LARGE))

    override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent {
        val track by SharedStore.track.collectAsState()
        GlanceTheme { NowPlayingView(track) }
    }

    override val previewSizeMode = SizeMode.Responsive(setOf(LARGE))

    override suspend fun providePreview(context: Context, widgetCategory: Int) = provideContent {
        GlanceTheme { NowPlayingView(SharedTrack(context.getString(R.string.song), context.getString(R.string.artist), isPlaying = true)) }
    }

    companion object {
        internal val BAR = DpSize(180.dp, 48.dp)
        internal val SMALL = DpSize(110.dp, 110.dp)
        internal val MEDIUM = DpSize(250.dp, 110.dp)
        internal val LARGE = DpSize(300.dp, 170.dp)
    }
}

/** Команда плееру из виджета. */
class PlaybackAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        parameters[COMMAND]?.let { name -> PlaybackCommand.entries.firstOrNull { it.name == name } }?.let { SystemIntegration.perform(it) }
    }

    companion object {
        private val COMMAND = ActionParameters.Key<String>("command")
        fun of(command: PlaybackCommand) = actionRunCallback<PlaybackAction>(actionParametersOf(COMMAND to command.name))
    }
}

@Composable
private fun NowPlayingView(track: SharedTrack?) {
    val context = LocalContext.current
    val size = LocalSize.current
    val root = GlanceModifier.fillMaxSize().appWidgetBackground().background(GlanceTheme.colors.widgetBackground)
        .cornerRadius(android.R.dimen.system_app_widget_background_radius)
        .clickable(actionStartActivity(openIntent(context, DeepLink.player)))        // нажатие вне кнопок открывает плеер
    when {
        size.height < NowPlayingWidget.SMALL.height -> Row(root.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            SharedCover(track?.coverFile, GlanceModifier.size(36.dp), 8.dp)
            Titles(track, GlanceModifier.defaultWeight().padding(horizontal = 10.dp), lines = 1)
            if (track != null) PlayPauseButton(track.isPlaying)
        }
        size.width < NowPlayingWidget.MEDIUM.width -> Column(root.padding(14.dp)) {
            Row(GlanceModifier.fillMaxWidth()) {
                SharedCover(track?.coverFile, GlanceModifier.size(52.dp), 12.dp)
                Spacer(GlanceModifier.defaultWeight())
                if (track != null) PlayPauseButton(track.isPlaying)
            }
            Spacer(GlanceModifier.defaultWeight())
            Titles(track, GlanceModifier.fillMaxWidth(), lines = 2)
        }
        else -> Row(root.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            SharedCover(track?.coverFile, GlanceModifier.size(if (size.height < NowPlayingWidget.LARGE.height) 84.dp else 140.dp), 16.dp)
            Column(GlanceModifier.defaultWeight().padding(start = 14.dp)) {
                Titles(track, GlanceModifier.fillMaxWidth(), lines = 1)
                if (track != null) {
                    Spacer(GlanceModifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CommandButton(PlaybackCommand.Previous)
                        PlayPauseButton(track.isPlaying)
                        CommandButton(PlaybackCommand.Next)
                    }
                }
            }
        }
    }
}

@Composable
private fun Titles(track: SharedTrack?, modifier: GlanceModifier, lines: Int) = Column(modifier) {
    Text(
        track?.title ?: LocalContext.current.getString(R.string.nothing_playing),
        style = TextStyle(GlanceTheme.colors.onSurface, 14.sp, FontWeight.Medium), maxLines = lines,
    )
    if (!track?.artist.isNullOrEmpty()) Text(track!!.artist, style = TextStyle(GlanceTheme.colors.onSurfaceVariant, 12.sp), maxLines = 1)
}

/** Как в системном плеере: круг на паузе, скруглённый квадрат во время игры. */
@Composable
private fun PlayPauseButton(isPlaying: Boolean) {
    val label = LocalContext.current.getString(if (isPlaying) R.string.pause else R.string.play)
    val action = PlaybackAction.of(PlaybackCommand.Toggle)
    if (isPlaying) SquareIconButton(ImageProvider(R.drawable.ic_pause_filled), label, action, GlanceModifier.size(48.dp))
    else CircleIconButton(ImageProvider(PlaybackCommand.Toggle.icon), label, action, GlanceModifier.size(48.dp), backgroundColor = GlanceTheme.colors.primary, contentColor = GlanceTheme.colors.onPrimary)
}

@Composable
private fun CommandButton(command: PlaybackCommand) = CircleIconButton(
    ImageProvider(command.icon), LocalContext.current.getString(command.title), PlaybackAction.of(command),
    GlanceModifier.size(44.dp), backgroundColor = null, contentColor = GlanceTheme.colors.onSurface,
)
