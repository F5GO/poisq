package app.poisq.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.core.Lyrics
import app.poisq.core.Song
import app.poisq.core.SubsonicClient
import app.poisq.playback.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Загрузка и кеш текстов для плеера. Общая для текста на обложке и полноэкранного режима. */
class LyricsModel {
    var lyrics by mutableStateOf<Lyrics?>(null)
        private set
    var isLoading by mutableStateOf(false)
        private set
    private val cache = HashMap<String, Lyrics>()
    private val missing = HashSet<String>()
    private var activeSongId: String? = null

    /** [force] — запросить заново (кнопка «Обновить текст»). */
    suspend fun load(song: Song?, client: SubsonicClient?, force: Boolean = false) {
        activeSongId = song?.id
        isLoading = false
        lyrics = null
        if (song == null || client == null) return
        if (force) { cache -= song.id; missing -= song.id }
        cache[song.id]?.let { lyrics = it; return }
        if (song.id in missing) return
        isLoading = true
        try {
            val result = client.lyrics(song)
            // Оформление строк — только для текста с таймингами; обычный текст показываем как есть.
            val soft = result?.let { if (it.isSynced) Hyphenator.soften(it) else it }
            if (soft != null) cache[song.id] = soft else missing += song.id
            if (activeSongId == song.id) lyrics = soft
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Сбой сети — не «текста нет»: в следующий раз спросим снова.
        } finally {
            if (activeSongId == song.id) isLoading = false
        }
    }
}

/**
 * Прокручиваемый текст. С таймингами подсвечивает текущую строку (остальные приглушены и, если включено, размыты)
 * и прокручивается сам; нажатие на строку перематывает.
 */
@Composable
fun LyricsPane(player: Player, model: LyricsModel, style: TextStyle, blurInactive: Boolean, modifier: Modifier = Modifier) {
    val lyrics = model.lyrics
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            lyrics != null && lyrics.lines.isNotEmpty() -> key(lyrics) { LyricsScroll(player, lyrics, style, blurInactive) }
            model.isLoading -> LoadingView()
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.ic_lyrics), contentDescription = null, Modifier.size(32.dp))
                Text(stringResource(R.string.no_lyrics), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Если текст начинается позже этого момента, до него показываем «ожидание» (три точки); раньше — первая строка сразу по центру. */
private const val INTRO_THRESHOLD_MS = 1500

/** Текущая строка; −1 — ждём начала текста, null — тайминга нет. */
private fun position(lyrics: Lyrics, ms: Int): Int? {
    if (!lyrics.isSynced) return null
    val i = lyrics.lines.indexOfLast { (it.startMs ?: Int.MAX_VALUE) <= ms }
    if (i >= 0) return i
    return if ((lyrics.lines.mapNotNull { it.startMs }.minOrNull() ?: 0) > INTRO_THRESHOLD_MS) -1 else 0
}

@Composable
private fun LyricsScroll(player: Player, lyrics: Lyrics, style: TextStyle, blurInactive: Boolean) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val synced = lyrics.isSynced
    val list = rememberLazyListState()
    // Позицию плеера опрашиваем сами: список перерисовывается, только когда сменилась строка.
    val active by produceState(position(lyrics, (player.progress * 1000).toInt()), lyrics) {
        while (synced) { value = position(lyrics, (player.progress * 1000).toInt()); delay(300) }
    }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var positioned by remember { mutableStateOf(false) }
    LaunchedEffect(active, dragged) {
        val target = (active ?: return@LaunchedEffect) + 1                 // первая строка списка — точки ожидания
        if (dragged) return@LaunchedEffect
        if (positioned) delay(if (list.isScrollInProgress) 1500 else 0)      // пользователь листал сам — даём дочитать
        val size = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }?.size ?: 0
        if (positioned) list.animateScrollToItem(target, size / 2) else { list.scrollToItem(target, size / 2); positioned = true }
    }
    LazyColumn(
        Modifier.fillMaxSize()
            // Строки плавно уходят в прозрачность у верхнего и нижнего края.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.1f to Color.Black, 0.9f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            },
        list,
        // Запас сверху и снизу в половину высоты: иначе первую (и последнюю) строку нельзя прокрутить к центру.
        contentPadding = PaddingValues(vertical = maxHeight / 2, horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { IntroDots(visible = active == -1) }
        itemsIndexed(lyrics.lines) { index, line ->
            val isCurrent = !synced || index == active
            val scale by animateFloatAsState(if (isCurrent) 1f else 0.7f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "scale")
            val alpha by animateFloatAsState(if (isCurrent) 1f else 0.45f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "alpha")
            // Чем дальше строка от текущей, тем сильнее размытие (до 5 dp).
            val radius = if (!blurInactive || !synced || isCurrent) 0 else minOf(abs(index - (active ?: 0)) * 3 / 2, 5)
            Text(
                line.text.ifEmpty { " " },
                Modifier.fillMaxWidth().then(if (radius > 0) Modifier.blur(radius.dp, BlurredEdgeTreatment.Unbounded) else Modifier)
                    .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha }
                    .then(if (line.startMs == null) Modifier else Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { player.seek((line.startMs ?: 0) / 1000.0) }),
                style = style.copy(fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph, localeList = Hyphenator.locale(line.text)),
            )
        }
    }
}

/** Три точки ожидания: пульсируют по очереди; когда текст начался, плавно схлопываются. */
@Composable
private fun IntroDots(visible: Boolean) = AnimatedVisibility(visible, Modifier.fillMaxWidth()) {
    val pulse = rememberInfiniteTransition(label = "intro")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
        repeat(3) { i ->
            // Период пульсации подобран на глаз: готового «ожидания» у системы нет.
            val wave by pulse.animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse, StartOffset(i * 250)), label = "dot")
            Box(Modifier.size(14.dp).graphicsLayer { scaleX = 0.7f + 0.3f * wave; scaleY = scaleX; alpha = 0.4f + 0.6f * wave }.clip(CircleShape).background(LocalContentColor.current))
        }
    }
}

/** Текст на весь экран. В меню: обновить текст и размытие строк. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsFullScreen(player: Player, model: LyricsModel, onRefresh: () -> Unit, onClose: () -> Unit) {
    val blur = AppStorage.flag("lyricsBlur", true)
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        PlayerBackdrop(player.current?.coverArt)
        Scaffold(containerColor = Color.Transparent, topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(player.current?.title.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(player.current?.displayArtist.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = { IconButton(onClose) { Icon(painterResource(R.drawable.ic_close_fullscreen), stringResource(R.string.collapse)) } },
                actions = {
                    Box {
                        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.lyrics_options)) }
                        DropdownMenu(open, { open = false }) {
                            MenuItem(stringResource(R.string.refresh_lyrics), R.drawable.ic_refresh) { open = false; onRefresh() }
                            MenuChoice(stringResource(R.string.blur_other_lines), blur.value) { open = false; blur.value = !blur.value }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        }) { padding -> LyricsPane(player, model, MaterialTheme.typography.displaySmall, blur.value, Modifier.padding(padding)) }
    }
}
