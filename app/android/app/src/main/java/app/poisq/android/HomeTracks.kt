package app.poisq.android

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.core.Album
import app.poisq.core.Song
import app.poisq.core.SubsonicClient
import app.poisq.playback.HomeMix
import app.poisq.playback.Player
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Станция на главной: нажатие сразу включает поток треков, который не останавливается. */
sealed interface HomeStation {
    data object MyFlow : HomeStation
    data class Similar(val song: Song) : HomeStation
    data class Genre(val name: String) : HomeStation
    data object Newest : HomeStation

    val id: String
        get() = when (this) {
            MyFlow -> "flow"
            is Similar -> "similar-${song.id}"
            is Genre -> "genre-$name"
            Newest -> "newest"
        }

    val title: String
        @Composable get() = when (this) {
            MyFlow -> stringResource(R.string.my_flow)
            is Similar -> stringResource(R.string.similar_to_x, song.title)
            is Genre -> name
            Newest -> stringResource(R.string.new_in_library)
        }

    @get:DrawableRes
    val icon: Int
        get() = when (this) {
            MyFlow -> R.drawable.ic_all_inclusive
            is Similar -> R.drawable.ic_auto_awesome
            is Genre -> R.drawable.ic_genres
            Newest -> R.drawable.ic_schedule
        }
}

/** «Мой поток»: любимые порциями вперемешку с похожими на них. Когда любимые кончились — дальше автоподборка плеера. */
private class FlowSource(favorites: List<Song>, taken: List<Song>, private val client: SubsonicClient) {
    private var remaining = taken.mapTo(HashSet()) { it.id }.let { ids -> favorites.filter { it.id !in ids }.shuffled() }
    /** Последний отданный трек: следующая порция не начинается с его альбома. */
    private var last: Song? = taken.lastOrNull()

    suspend fun next(): List<Song> {
        val favorites = remaining.take(6)
        remaining = remaining.drop(6)
        val seed = favorites.randomOrNull() ?: return emptyList()
        val similar = quietly { client.similarSongs(seed.id, count = 12) }.orEmpty()
        val part = HomeMix.quickPicks(similar, favorites, emptyList(), limit = 18, after = last)
        part.lastOrNull()?.let { last = it }
        return part
    }
}

object HomeStarter {
    /** Первая порция станции. Готовится заранее, чтобы на карточке была обложка первого трека, а звук начинался сразу. */
    suspend fun prepare(station: HomeStation, client: SubsonicClient, folder: String?, favorites: List<Song>): List<Song> = coroutineScope {
        val mix = HomeMix
        when (station) {
            // Любимые часто лежат целыми альбомами: перемешивания мало, разводим соседей по альбомам и исполнителям.
            HomeStation.MyFlow ->
                if (favorites.isNotEmpty()) mix.station(favorites.shuffled()).take(8)
                else mix.station(quietly { client.randomSongs(count = 40, musicFolderId = folder) }.orEmpty())
            is HomeStation.Similar -> {
                val song = station.song
                var list = quietly { client.similarSongs(song.id, count = 40) }.orEmpty()
                // Похожие сервер находит не всегда (Navidrome без Last.fm отдаёт пусто) — добираем лучшими треками
                // исполнителя и случайными того же жанра, чтобы станция не оставалась пустой.
                if (list.size < 10) {
                    val top = async { song.artist?.let { a -> quietly { client.topSongs(a, count = 20) } }.orEmpty() }
                    val sameGenre = async { song.genre?.let { g -> quietly { client.randomSongs(count = 30, genre = g, musicFolderId = folder) } }.orEmpty() }
                    list = list + top.await() + sameGenre.await()
                }
                mix.station(list.filter { it.id != song.id }.distinctBy { it.id }.shuffled(), after = song)
            }
            is HomeStation.Genre -> mix.station(quietly { client.randomSongs(count = 40, genre = station.name, musicFolderId = folder) }.orEmpty())
            HomeStation.Newest -> {
                val albums = quietly { client.albumList("newest", size = 8, musicFolderId = folder) }.orEmpty()
                val pool = albums.map { a -> async { quietly { client.album(a.id) }?.second.orEmpty() } }.awaitAll().flatten()
                Player.spread(pool.shuffled(), after = null, maxPerAlbum = 3, limit = 60)
            }
        }
    }

    /** Запускает станцию: готовый список, если он есть, иначе собирает сейчас. false — источник пуст, музыка не менялась. */
    suspend fun start(station: HomeStation, app: AppModel, favorites: List<Song>, prepared: List<Song>?): Boolean {
        val player = app.player ?: return false
        val client = app.client ?: return false
        val folder = app.selectedLibraryId
        val songs = prepared.orEmpty().ifEmpty { prepare(station, client, folder, favorites) }
        if (songs.isEmpty() || app.player !== player) return false
        when {
            station == HomeStation.MyFlow && favorites.isNotEmpty() -> {
                val flow = FlowSource(favorites, songs, client)
                player.play(songs) { flow.next() }
            }
            station is HomeStation.Genre -> player.play(songs) {
                HomeMix.station(quietly { client.randomSongs(count = 40, genre = station.name, musicFolderId = folder) }.orEmpty(), after = player.queue.lastOrNull())
            }
            // Пустое продолжение: плеер сам переходит к автоподборке или случайным трекам.
            else -> player.play(songs) { emptyList() }
        }
        return true
    }
}

/** Заголовок блока главной: название, подпись и действие справа; если блок открывается целиком — вся строка нажимается. */
@Composable
fun HomeSectionHeader(title: String, subtitle: String? = null, open: (() -> Unit)? = null, action: (@Composable () -> Unit)? = null) = Row(
    (if (open == null) Modifier else Modifier.clickable(onClick = open)).fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open != null) Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, Modifier.padding(end = 8.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    action?.invoke()
}

/** Горизонтальные страницы по три строки: следующая страница выглядывает справа — видно, что список листается. */
@Composable
fun <T> ThreeRowPages(items: List<T>, row: @Composable (item: T, index: Int) -> Unit) {
    val pages = remember(items) { items.withIndex().chunked(3) }
    val pager = rememberPagerState { pages.size }
    HorizontalPager(
        pager, contentPadding = PaddingValues(end = if (pages.size > 1) 40.dp else 0.dp), pageSize = PageSize.Fill,
        verticalAlignment = Alignment.Top, beyondViewportPageCount = 1,
    ) { page -> Column { for ((index, item) in pages[page]) row(item, index) } }
}

/** Треки страницами по три: «Быстрый выбор», недавние, новые. Нажатие играет с этого трека, дальше — весь список и автоподборка. */
@Composable
fun TrackPagesSection(title: String, songs: List<Song>, subtitle: String? = null, openAll: (() -> Unit)? = null) {
    val model = AppModel.shared
    Column {
        HomeSectionHeader(title, subtitle, openAll)
        ThreeRowPages(songs) { song, index -> QuickPickRow(song) { model.player?.play(songs, startAt = index) { emptyList() } } }
    }
}

/** Строка трека как в «Быстром выборе»; играющий выделен. */
@Composable
fun QuickPickRow(song: Song, play: () -> Unit) = PlayableSongRow(song, highlighted = AppModel.shared.player?.current?.id == song.id, play = play)

/** Блок треков целиком — по нажатию на заголовок. */
@Composable
fun TrackList(title: String, songs: List<Song>) {
    val model = AppModel.shared
    TitledScreen(title) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            itemsIndexed(songs) { index, song -> QuickPickRow(song) { model.player?.play(songs, startAt = index) { emptyList() } } }
        }
    }
}

/** Недавние альбомы в том же виде, что и треки: страницы по три строки. Строка открывает альбом, кнопка справа — играет. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AlbumPagesSection(title: String, albums: List<Album>) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    var loadingId by remember { mutableStateOf<String?>(null) }

    fun play(album: Album) {
        loadingId = album.id
        model.scope.launch {
            val local = model.downloadedSongs.filter { it.albumId == album.id }.sortedBy { it.track ?: 0 }
            val songs = if (model.offline) local else quietly { model.client?.album(album.id) }?.second ?: local
            if (songs.isNotEmpty()) model.player?.play(songs)
            loadingId = null
        }
    }
    Column {
        HomeSectionHeader(title)
        ThreeRowPages(albums) { album, _ ->
            MediaRow(album.coverArt, album.name, album.artist, menu = { open, close -> AlbumMenu(album, open, close) }, trailing = {
                IconButton({ play(album) }, enabled = loadingId == null) {
                    if (loadingId == album.id) LoadingIndicator(Modifier.size(24.dp)) else Icon(painterResource(R.drawable.ic_play_arrow_filled), stringResource(R.string.play))
                }
            }) { navigator.push(album) }
        }
    }
}

/** Станции: карточка — кнопка запуска, а не переход в список. [onStarted] — список станции израсходован, главная готовит новый. */
@Composable
fun StationShelf(stations: List<HomeStation>, favorites: List<Song>, prepared: Map<String, List<Song>>, onStarted: (HomeStation) -> Unit) {
    val model = AppModel.shared
    val haptic = rememberHaptic()
    var loadingId by remember { mutableStateOf<String?>(null) }
    val row = rememberLazyListState()

    fun start(station: HomeStation) {
        if (loadingId != null) return
        loadingId = station.id
        model.scope.launch {
            val started = try { HomeStarter.start(station, model, favorites, prepared[station.id]) } finally { loadingId = null }
            if (started) onStarted(station) else haptic(Haptic.Error)
        }
    }
    Column {
        HomeSectionHeader(stringResource(R.string.stations))
        LazyRow(state = row, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), flingBehavior = rememberSnapFlingBehavior(row)) {
            items(stations, key = { it.id }) { station ->
                StationCard(station, prepared[station.id]?.firstOrNull()?.coverArt, loadingId == station.id, enabled = loadingId == null) { start(station) }
            }
        }
    }
}

/** Карточка станции: фон — обложка первого трека дуотоном в цвет станции; иконка типа, название и запуск лежат поверх. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StationCard(station: HomeStation, coverId: String?, loading: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Цвет говорит, что это за станция: картинка меняется вместе со списком, а цвет — нет.
    val (tint, onTint) = when (station) {
        HomeStation.MyFlow -> colors.primary to colors.onPrimary
        is HomeStation.Similar -> colors.tertiary to colors.onTertiary
        is HomeStation.Genre -> colors.secondary to colors.onSecondary
        HomeStation.Newest -> colors.inverseSurface to colors.inverseOnSurface
    }
    Box(Modifier.size(156.dp).clip(MaterialTheme.shapes.extraLarge).background(tint).clickable(enabled = enabled, onClickLabel = stringResource(R.string.starts_playing), onClick = onClick)) {
        if (coverId != null) Box(Modifier.matchParentSize().drawWithContent {
            // Обложка в оттенках серого, умноженная на цвет станции: светлые места берут его целиком, текст поверх читается.
            val paint = Paint().apply { colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }); alpha = 0.45f }
            drawIntoCanvas { canvas ->
                canvas.saveLayer(androidx.compose.ui.geometry.Rect(androidx.compose.ui.geometry.Offset.Zero, size), paint)
                drawContent()
                canvas.restore()
            }
            drawRect(Brush.verticalGradient(0f to tint.copy(alpha = 0.35f), 1f to tint.copy(alpha = 0.95f)))
        }) { CoverArtView(coverId, 156.dp, radius = 0.dp) }
        Column(Modifier.matchParentSize().padding(16.dp)) {
            Icon(painterResource(station.icon), contentDescription = null, tint = onTint)
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(station.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = onTint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (loading) LoadingIndicator(Modifier.size(24.dp), color = onTint) else Icon(painterResource(R.drawable.ic_play_arrow_filled), contentDescription = null, tint = onTint)
            }
        }
    }
}

/** Чипы источников над карточкой плеера: каждый сразу включает музыку. [emphasizeFirst] — сессии нет, первый чип выделен как главный способ начать слушать. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SourceChips(actions: List<HomeQuickAction>, emphasizeFirst: Boolean, busy: HomeQuickAction?, isEnabled: (HomeQuickAction) -> Boolean, run: (HomeQuickAction) -> Unit) = LazyRow(
    contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    itemsIndexed(actions, key = { _, a -> a }) { index, action ->
        val colors = if (emphasizeFirst && index == 0) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
        Button({ run(action) }, Modifier.animateItem(), enabled = isEnabled(action) && busy == null, colors = colors, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
            if (busy == action) LoadingIndicator(Modifier.size(ButtonDefaults.IconSize)) else Icon(painterResource(action.icon), contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(action.title))
        }
    }
}
