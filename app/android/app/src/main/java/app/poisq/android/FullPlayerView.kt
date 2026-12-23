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
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.interaction.DragInteraction
import app.poisq.core.Song
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import app.poisq.android.podcasts.LiveIndicator
import app.poisq.android.podcasts.RadioControls
import app.poisq.android.podcasts.SpokenControls
import app.poisq.playback.Player
import app.poisq.playback.RepeatMode
import app.poisq.playback.TrackSource
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

/**
 * Полноэкранный плеер: обложка, прогресс, управление; ниже по прокрутке — очередь. Открывается из мини-плеера.
 * [cover] — общий переход обложки с мини-плеером; [onPull] и [onPullEnd] — палец тянет плеер вниз, чтобы свернуть.
 */
@Composable
fun FullPlayerView(player: Player, cover: Modifier, onClose: () -> Unit, onPull: (Float) -> Unit, onPullEnd: (velocity: Float) -> Unit) {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val sections = rememberQueueSections(player, list)
    val lyrics = remember { LyricsModel() }
    var lyricsOnCover by remember { mutableStateOf(false) }
    var lyricsFullScreen by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var showEqualizer by remember { mutableStateOf(false) }
    var showCast by remember { mutableStateOf(false) }

    LaunchedEffect(player.current?.id, lyricsOnCover || lyricsFullScreen) { if (lyricsOnCover || lyricsFullScreen) lyrics.load(player.current, model.client) }
    // Соседние обложки грузим заранее, чтобы при пролистывании они уже были на месте.
    LaunchedEffect(player.previousSong?.coverArt, player.upcoming.firstOrNull()?.coverArt) {
        for (id in listOfNotNull(player.previousSong?.coverArt, player.upcoming.firstOrNull()?.coverArt)) model.coverImage(id, 900)
    }

    // Список стоит в начале, а палец тянет вниз — двигаем весь плеер.
    val pull by rememberUpdatedState(onPull)
    val pullEnd by rememberUpdatedState(onPullEnd)
    val connection = remember {
        object : NestedScrollConnection {
            var pulled = 0f
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (pulled <= 0 || available.y >= 0) return Offset.Zero
                val used = maxOf(available.y, -pulled)
                pulled += used
                pull(pulled)
                return Offset(0f, used)
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0) return Offset.Zero
                pulled += available.y
                pull(pulled)
                return Offset(0f, available.y)
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (pulled <= 0) return Velocity.Zero
                pulled = 0f
                pullEnd(available.y)
                return available
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        PlayerBackdrop(player.current?.coverArt)
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).nestedScroll(connection)) {
            val insets = WindowInsets.safeDrawing.asPaddingValues()
            val inner = maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding()
            // Первый «экран» плеера — до самого низа, вместе с местом под системной полосой: очередь начинается за краем экрана.
            // Это наименьшая высота: не поместилось (крупный шрифт, маленький экран) — страница растёт, а не наезжает сама на себя.
            val room = inner - BAR_HEIGHT
            val pageHeight = room + insets.calculateBottomPadding()
            // Экран лежит на боку: обложка слева, управление справа — всё видно без прокрутки.
            val wide = maxWidth > maxHeight * 1.2f
            val side = (if (wide) minOf(room - 16.dp, maxWidth / 2 - 48.dp, 520.dp) else minOf(maxWidth - 48.dp, inner - 430.dp, 520.dp)).coerceAtLeast(180.dp).coerceAtMost(if (wide) maxWidth / 2 else maxWidth)
            val pagePx = with(androidx.compose.ui.platform.LocalDensity.current) { pageHeight.toPx() }
            val showsMini by remember(pagePx) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > pagePx * 0.55f } }

            Column(Modifier.fillMaxSize().padding(top = insets.calculateTopPadding())) {
                PlayerTopBar(player, onClose, onCast = { showCast = true }, onEqualizer = { showEqualizer = true })
                LazyColumn(Modifier.weight(1f), list, PaddingValues(bottom = insets.calculateBottomPadding() + 80.dp)) {
                    item(key = "page") {
                        val page = Modifier.fillMaxWidth().heightIn(min = pageHeight).padding(bottom = insets.calculateBottomPadding())
                        val bar = @Composable { vertical: Dp ->
                            BottomBar(
                                lyricsOnCover, vertical, onLyrics = { lyricsOnCover = !lyricsOnCover }, onInfo = { showInfo = true },
                                onQueue = { scope.launch { list.animateScrollToItem(1) } },
                            )
                        }
                        if (wide) Row(page, verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { CoverPager(player, side, cover, lyricsOnCover, lyrics) { lyricsFullScreen = true } }
                            Column(Modifier.weight(1f).heightIn(min = minOf(room, 440.dp)), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
                                // На низком экране строка качества не помещается: она есть в сведениях о треке.
                                PlayerPanel(player, showsQuality = room >= 280.dp)
                                bar(0.dp)
                            }
                        } else Column(page, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
                            // Свободное место делится между промежутками поровну, чтобы композиция «дышала».
                            CoverPager(player, side, cover, lyricsOnCover, lyrics) { lyricsFullScreen = true }
                            PlayerPanel(player)
                            bar(8.dp)
                        }
                    }
                    queueSections(sections)
                }
            }
            AnimatedVisibility(showsMini, Modifier.align(Alignment.BottomCenter), enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
                MiniBar(player, Modifier.padding(bottom = insets.calculateBottomPadding() + 8.dp)) { scope.launch { list.animateScrollToItem(0) } }
            }
        }
    }

    if (showInfo) player.current?.let { TrackInfoView(it, player.source(it)) { showInfo = false } }
    if (showCast) CastPickerView { showCast = false }
    if (showEqualizer) FullScreenDialog({ showEqualizer = false }) { EqualizerView { showEqualizer = false } }
    if (lyricsFullScreen) FullScreenDialog({ lyricsFullScreen = false }) {
        LyricsFullScreen(player, lyrics, { model.scope.launch { lyrics.load(player.current, model.client, force = true) } }) { lyricsFullScreen = false }
    }
}

private val BAR_HEIGHT = 64.dp

/** Название, прогресс и кнопки — три отдельные части: промежутки между ними задаёт раскладка. */
@Composable
private fun PlayerPanel(player: Player, showsQuality: Boolean = true) {
    val width = Modifier.widthIn(max = 560.dp).padding(horizontal = 24.dp)
    Column(width) { TitleBlock(player) }
    Column(width) {
        if (player.isRadio) LiveIndicator() else {
            PlayerScrubber(player)
            if (showsQuality) player.current?.let { QualityLine(it, player.source(it)) }
        }
    }
    Box(width) {
        if (player.isRadio) RadioControls(player) else if (player.isSpoken) SpokenControls(player) else PlayerControls(player)
    }
}

/** Экран поверх плеера: системный полноэкранный диалог со своим «назад». */
@Composable
private fun FullScreenDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) = androidx.compose.ui.window.Dialog(
    onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
) {
    // У диалога своё окно: цвет значков строки состояния ему нужно задать отдельно.
    val view = androidx.compose.ui.platform.LocalView.current
    val light = !androidx.compose.foundation.isSystemInDarkTheme()
    androidx.compose.runtime.SideEffect {
        (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
        }
    }
    Surface(Modifier.fillMaxSize()) { content() }
}

/** Шапка: стрелка вниз слева, альбом по центру, вывод звука и меню справа. */
@Composable
private fun PlayerTopBar(player: Player, onClose: () -> Unit, onCast: () -> Unit, onEqualizer: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current
    val song = player.current
    Row(Modifier.fillMaxWidth().height(BAR_HEIGHT).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClose) { Icon(painterResource(R.drawable.ic_expand_more), stringResource(R.string.close), Modifier.size(32.dp)) }
        Spacer(Modifier.width(48.dp))                         // симметрично двум кнопкам справа: альбом ровно по центру
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            // Альбом — переход на его страницу.
            val opens = song?.albumId != null && !player.isRadio && !player.isSpoken
            Text(
                song?.album.orEmpty(), if (opens) Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = stringResource(R.string.show_album)) { model.scope.launch { model.showAlbum(song!!) } }.padding(4.dp) else Modifier,
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            model.castZone?.let { Text(it.name, Modifier.semanticsLabel(stringResource(R.string.playing_on_x, it.name)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1) }
            player.sleepEndsAt?.let { end ->
                val left by produceState(0L, end) { while (true) { value = Duration.between(Instant.now(), end).seconds.coerceAtLeast(0); delay(1000) } }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_bedtime), stringResource(R.string.sleep_timer), Modifier.size(12.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(" " + formatTime(left.toInt()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        val casts = model.capabilities.hasCast || model.castZone != null
        IconButton({ if (casts) onCast() else showOutputSwitcher(context) }) {
            Icon(painterResource(if (casts) R.drawable.ic_speaker else R.drawable.ic_cast), stringResource(R.string.speakers), tint = if (model.castZone != null) MaterialTheme.colorScheme.primary else LocalContentColor.current)
        }
        MoreMenu(player, onEqualizer)
    }
}

private enum class MorePage { Main, Rating, Artists, Sleep }

@Composable
private fun MoreMenu(player: Player, onEqualizer: () -> Unit) {
    val model = AppModel.shared
    var open by remember { mutableStateOf(false) }
    var page by remember(open) { mutableStateOf(MorePage.Main) }
    val song = player.current
    fun run(action: () -> Unit) { open = false; action() }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
        DropdownMenu(open, { open = false }) {
            when (page) {
                MorePage.Rating -> song?.let { RatingItems(it) { open = false } }
                MorePage.Artists -> {
                    MenuTitle(stringResource(R.string.show_artist))
                    for (a in song?.linkedArtists.orEmpty()) MenuItem(a.name) { run { model.pendingArtist = a } }
                }
                // Таймер сна: через N минут или до конца трека; музыка плавно затихает.
                MorePage.Sleep -> {
                    MenuTitle(stringResource(R.string.sleep_timer))
                    if (player.sleepEndsAt != null || player.sleepEndOfTrack) MenuItem(stringResource(R.string.turn_off), R.drawable.ic_close, destructive = true) { run { player.setSleepTimer(null) } }
                    for (m in listOf(5, 10, 15, 30, 45, 60, 90)) MenuItem(stringResource(R.string.x_min, m)) { run { player.setSleepTimer(m) } }
                    MenuItem(stringResource(R.string.end_of_track), R.drawable.ic_music_note) { run { player.setSleepAtEndOfTrack() } }
                }
                MorePage.Main -> {
                    if (song != null && !player.isRadio) {
                        if (!player.isSpoken) {
                            val rating = player.rating(song)
                            MenuItem(if (rating == 0) stringResource(R.string.rate) else "★".repeat(rating), if (rating == 0) R.drawable.ic_star else R.drawable.ic_star_filled) { page = MorePage.Rating }
                            MenuItem(stringResource(R.string.add_to_playlist_2), R.drawable.ic_playlist_add) { run { model.playlistTarget = PlaylistTarget(listOf(song)) } }
                        }
                        MenuItem(stringResource(R.string.share), R.drawable.ic_share) { run { model.scope.launch { model.share(song) } } }
                        if (model.isDownloaded(song)) MenuItem(stringResource(R.string.remove_download), R.drawable.ic_delete) { run { model.removeDownloads(listOf(song)) } }
                        else if (!model.offline) MenuItem(stringResource(R.string.download), R.drawable.ic_download) { run { model.download(listOf(song)) } }
                        if (song.albumId != null) MenuItem(stringResource(R.string.show_album), R.drawable.ic_album) { run { model.scope.launch { model.showAlbum(song) } } }
                        if (song.linkedArtists.isNotEmpty()) MenuItem(stringResource(R.string.show_artist), R.drawable.ic_artist) {
                            if (song.linkedArtists.size > 1) page = MorePage.Artists else run { model.pendingArtist = song.linkedArtists[0] }
                        }
                        HorizontalDivider()
                    }
                    MenuItem(stringResource(R.string.equalizer), R.drawable.ic_equalizer) { run(onEqualizer) }
                    MenuItem(stringResource(R.string.sleep_timer), R.drawable.ic_bedtime) { page = MorePage.Sleep }
                }
            }
        }
    }
}

/** Предыдущий, текущий и следующий трек для листания пальцем: [current] — место текущего в [pages]. */
class TrackPages(val pages: List<Song>, val current: Int, val state: PagerState) {
    /** Страница привязана к треку, а не к месту: при сдвиге ленты обложка остаётся той же, без перерисовки. Один трек может стоять с двух сторон. */
    fun key(page: Int): Any {
        val id = pages.getOrNull(page)?.id ?: return page
        return if (pages.take(page).any { it.id == id }) "$id#$page" else id
    }
}

/**
 * Листание треков системным HorizontalPager: физика, инерция и отскок — штатные. Общее для обложек большого плеера и мини-плеера.
 * Трек меняем, когда прокрутка, начатая пальцем, остановилась на соседе; после смены лента без анимации встаёт на текущий —
 * содержимое то же, шва не видно. Остановилась не на текущем сама (трек сменился кнопкой или доиграл) — тоже возвращаем.
 */
@Composable
fun rememberTrackPages(player: Player, onSwitch: () -> Unit = {}): TrackPages {
    val previous = player.previousSong
    val pages = listOfNotNull(previous, player.current, player.upcoming.firstOrNull())
    val current = if (previous != null) 1 else 0
    val count by rememberUpdatedState(pages.size)
    val state = rememberPagerState(current) { count }
    val switched by rememberUpdatedState(onSwitch)
    LaunchedEffect(state, player) {
        // Трек, который играл, когда палец лёг на ленту: если за время жеста он сменился сам, второй раз не переключаем.
        var draggedFrom: String? = null
        launch { state.interactionSource.interactions.collect { if (it is DragInteraction.Start) draggedFrom = player.current?.id } }
        fun index() = if (player.previousSong != null) 1 else 0
        snapshotFlow { listOf(state.isScrollInProgress, state.settledPage, player.current?.id, player.previousSong?.id, count) }.collect {
            // Состояние берём свежее: пока значение шло сюда, палец мог снова лечь на экран.
            if (state.isScrollInProgress) return@collect
            val page = state.settledPage
            if (page != index()) {
                if (draggedFrom != null && draggedFrom == player.current?.id) { switched(); if (page > index()) player.next() else player.playPrevious() }
                state.requestScrollToPage(index())
            }
            draggedFrom = null
        }
    }
    return TrackPages(pages, current, state)
}

/** Обложки: предыдущая, текущая, следующая. */
@Composable
private fun CoverPager(player: Player, side: Dp, shared: Modifier, lyricsOnCover: Boolean, lyrics: LyricsModel, onExpand: () -> Unit) {
    val model = AppModel.shared
    val track = rememberTrackPages(player)
    val pages = track.pages
    val current = track.current
    val pager = track.state
    // На паузе обложка отступает. Значение одно на все страницы: иначе новая появлялась бы сразу большой, а прежняя догоняла.
    val rest by animateFloatAsState(if (player.isPlaying || lyricsOnCover) 1f else 0.88f, MaterialTheme.motionScheme.slowSpatialSpec(), label = "pause")
    BoxWithConstraints(Modifier.fillMaxWidth().height(side)) {
        // При повороте и складывании [side] на один проход старше ширины: поле не должно стать отрицательным.
        val margin = ((maxWidth - side) / 2).coerceAtLeast(0.dp)
        HorizontalPager(
            pager, Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = margin), pageSize = PageSize.Fixed(side), pageSpacing = maxOf(margin, 24.dp), /* соседняя обложка видна только при листании */ beyondViewportPageCount = 1,
            // С текстом на обложке жесты отдаём тексту, трек не листается случайно.
            userScrollEnabled = !lyricsOnCover, key = track::key,
        ) { page ->
            val song = pages.getOrNull(page) ?: return@HorizontalPager
            val isCurrent = page == current
            val blur by animateDpAsState(if (isCurrent && lyricsOnCover) 24.dp else 0.dp, MaterialTheme.motionScheme.slowEffectsSpec(), label = "blur")
            val shape = RoundedCornerShape(28.dp)
            // Уходящая уменьшается, приходящая растёт — по ходу пальца. Масштаб — внутри общего элемента: во время перехода
            // он рисуется поверх экрана без слоёв родителя, и снаружи масштаб терялся бы на кадр, а при открытии на паузе — скачком в конце.
            val scaled = Modifier.graphicsLayer {
                val away = abs(pager.currentPage - page + pager.currentPageOffsetFraction).coerceAtMost(1f)
                scaleX = rest * (1 - 0.12f * away)
                scaleY = scaleX
            }
            Box(Modifier.size(side)) {
                Box((if (isCurrent) shared else Modifier).fillMaxSize().then(scaled).shadow(12.dp, shape).clip(shape)) {
                    CoverArtView(song.coverArt, side, Modifier.then(if (blur > 0.dp) Modifier.blur(blur) else Modifier), radius = 28.dp)
                }
                if (isCurrent) androidx.compose.animation.AnimatedVisibility(lyricsOnCover, scaled, enter = fadeIn(), exit = fadeOut()) {
                    Box(Modifier.fillMaxSize().clip(shape).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f))) {
                        LyricsPane(player, lyrics, MaterialTheme.typography.headlineSmall, AppStorage.flag("lyricsBlur", true).value)
                        FilledTonalIconButton(onExpand, Modifier.align(Alignment.TopEnd).padding(8.dp)) { Icon(painterResource(R.drawable.ic_open_in_full), stringResource(R.string.expand_lyrics), Modifier.size(20.dp)) }
                    }
                }
            }
        }
        // Громкость колонки — поверх обложки у правого края. С текстом на обложке не показываем: жесты отданы тексту.
        val zone = model.castZone
        if (zone != null && zone.volume >= 0 && !lyricsOnCover) CastVolumePill(zone.volume, minOf(side * 0.6f, 200.dp), Modifier.align(Alignment.CenterEnd).padding(end = margin + 12.dp), model::setCastVolume)
    }
}

@Composable
private fun TitleBlock(player: Player) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    val song = player.current
    Column(Modifier.weight(1f)) {
        Text(song?.title.orEmpty(), Modifier.basicMarquee(), style = MaterialTheme.typography.headlineSmall, maxLines = 1)
        // Артист — переход на его страницу (для радио и подкастов это просто текст).
        if (song != null && !player.isRadio && !player.isSpoken && song.linkedArtists.isNotEmpty()) SongArtistLinks(song, style = MaterialTheme.typography.titleMedium)
        else Text((if (player.isRadio) player.streamTitle else song?.displayArtist).orEmpty(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (!player.isRadio && !player.isSpoken) FavoriteButton(player)
}

@Composable
fun FavoriteButton(player: Player) {
    val song = player.current ?: return
    val haptic = rememberHaptic()
    val favorite = player.isFavorite(song)
    IconToggleButton(favorite, { haptic(Haptic.Confirm); AppModel.shared.scope.launch { player.toggleFavorite(song) } }) {
        AnimatedContent(favorite, transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) }, label = "favorite") { on ->
            Icon(painterResource(if (on) R.drawable.ic_favorite_filled else R.drawable.ic_favorite), stringResource(if (on) R.string.remove_from_favorites else R.string.add_to_favorites), Modifier.size(28.dp))
        }
    }
}

/** Главная кнопка плеера: форма меняется вместе с состоянием, как в системном плеере Android. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PlayPauseButton(player: Player, modifier: Modifier = Modifier, iconSize: Dp = 28.dp, playingShape: Shape = MaterialTheme.shapes.large) {
    val playing = player.isPlaying
    FilledIconToggleButton(
        playing, { player.togglePlayPause() }, IconButtonDefaults.toggleableShapes(checkedShape = playingShape), modifier,
        colors = IconButtonDefaults.filledIconToggleButtonColors(
            containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
            checkedContainerColor = MaterialTheme.colorScheme.primary, checkedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        AnimatedContent(playing, transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) }, label = "play") { on ->
            Icon(painterResource(if (on) R.drawable.ic_pause_filled else R.drawable.ic_play_arrow_filled), stringResource(if (on) R.string.pause else R.string.play), Modifier.size(iconSize))
        }
    }
}

/** Shuffle и повтор по краям, переключение треков в центре. */
@Composable
private fun PlayerControls(player: Player) {
    val haptic = rememberHaptic()
    // Включённый режим — на цветной подложке, выключенный — без неё.
    val colors = IconButtonDefaults.iconToggleButtonColors(checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer, checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconToggleButton(player.shuffleOn, { haptic(Haptic.Selection); player.toggleShuffle() }, colors = colors) { Icon(painterResource(R.drawable.ic_shuffle), stringResource(R.string.shuffle)) }
        IconButton({ player.previous() }, Modifier.size(56.dp)) { Icon(painterResource(R.drawable.ic_skip_previous_filled), stringResource(R.string.previous_track), Modifier.size(40.dp)) }
        PlayPauseButton(player, Modifier.size(72.dp), iconSize = 36.dp, playingShape = MaterialTheme.shapes.extraLarge)
        IconButton({ player.next() }, Modifier.size(56.dp), enabled = player.hasNext) { Icon(painterResource(R.drawable.ic_skip_next_filled), stringResource(R.string.next_track), Modifier.size(40.dp)) }
        IconToggleButton(player.repeatMode != RepeatMode.Off, { haptic(Haptic.Selection); player.cycleRepeat() }, colors = colors) {
            Icon(painterResource(if (player.repeatMode == RepeatMode.One) R.drawable.ic_repeat_one else R.drawable.ic_repeat), stringResource(R.string.repeat))
        }
    }
}

/** Нижний ряд: очередь (прокрутка к списку), текст по центру, информация. */
@Composable
private fun BottomBar(lyricsOn: Boolean, vertical: Dp, onLyrics: () -> Unit, onInfo: () -> Unit, onQueue: () -> Unit) = Row(
    Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 32.dp, vertical = vertical), horizontalArrangement = Arrangement.SpaceBetween,
) {
    IconButton(onQueue) { Icon(painterResource(R.drawable.ic_queue_music), stringResource(R.string.queue)) }
    IconToggleButton(lyricsOn, { onLyrics() }) { Icon(painterResource(R.drawable.ic_lyrics), stringResource(R.string.lyrics)) }
    IconButton(onInfo) { Icon(painterResource(R.drawable.ic_info), stringResource(R.string.track_info)) }
}

/** Появляется, когда основной экран уехал вверх: обложка, название, сердечко и пауза. Нажатие разворачивает плеер обратно. */
@Composable
private fun MiniBar(player: Player, modifier: Modifier, onClick: () -> Unit) = Surface(
    onClick, modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHighest, shadowElevation = 6.dp,
) {
    Row(Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        CoverArtView(player.current?.coverArt, 44.dp, radius = 10.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(player.current?.title.orEmpty(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(player.current?.displayArtist.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!player.isRadio && !player.isSpoken) FavoriteButton(player)
        PlayPauseButton(player, Modifier.size(44.dp))
    }
}

/** «FLAC · 24-bit/96 kHz · 1411 kbps» и статус: онлайн или загружен. */
@Composable
private fun QualityLine(song: Song, source: TrackSource) {
    val text = TrackFormat.summary(song, AppModel.shared.qualityInUse(song))
    Text(
        listOf(text, source.title).filter { it.isNotEmpty() }.joinToString(" · "), Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** Полоса прогресса с перемоткой перетаскиванием и временем по краям. Перемотка применяется, когда палец отпущен. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerScrubber(player: Player) {
    val model = AppModel.shared
    var dragged by remember(player.current?.id) { mutableStateOf<Float?>(null) }
    // Время показываем с точностью до секунды: при игре обновляем дважды в секунду, на паузе — раз (вдруг перемотали).
    val played by playedFraction(player, 500)
    val duration = maxOf(player.duration, 1.0)
    val fraction = dragged ?: played
    val scope = rememberCoroutineScope()
    Column {
        val slider = remember { SliderState() }
        slider.value = fraction
        Slider(
            slider, { dragged = it }, Modifier.semanticsSlider(stringResource(R.string.duration)),
            onValueChangeFinished = {
                dragged?.let { f ->
                    player.seek(f * duration)
                    // Держим ползунок на новом месте, пока плеер не сообщит его сам.
                    scope.launch { delay(600); dragged = null }
                }
            },
            // Как на iOS — без ручки: только полоса. Невидимая ручка оставляет высоту касания.
            thumb = { Spacer(Modifier.size(0.dp, 44.dp)) },
            track = { state ->
                Box {
                    BufferedTrack(player.current?.let(model::bufferedFraction), 7.dp, Modifier.matchParentSize())
                    SliderDefaults.Track(
                        state, Modifier.height(7.dp), colors = SliderDefaults.colors(inactiveTrackColor = Color.Transparent),
                        thumbTrackGapSize = 0.dp, trackInsideCornerSize = 3.5.dp, drawStopIndicator = null,
                    )
                }
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
            val now = (fraction * duration).toInt()
            Text(formatTime(now), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("-" + formatTime((duration.toInt() - now).coerceAtLeast(0)), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Размытая обложка под полупрозрачным цветом поверхности. */
@Composable
fun PlayerBackdrop(coverId: String?) {
    val model = AppModel.shared
    val image by produceState(coverId?.let { model.cachedCoverImage(it, 200) }, coverId) { value = coverId?.let { model.coverImage(it, 200) } }
    Crossfade(image, Modifier.fillMaxSize(), MaterialTheme.motionScheme.slowEffectsSpec(), label = "backdrop") { bitmap ->
        Box(Modifier.fillMaxSize()) {
            if (bitmap != null) Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null, Modifier.fillMaxSize().blur(80.dp), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)))
        }
    }
}
