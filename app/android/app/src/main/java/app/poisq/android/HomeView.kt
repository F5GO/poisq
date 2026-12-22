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
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Playlist
import app.poisq.core.SearchResults
import app.poisq.core.Song
import app.poisq.core.SubsonicClient
import app.poisq.playback.HomeMix
import app.poisq.playback.Player
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.days

/**
 * Последнее содержимое главной на устройстве: при запуске (в том числе на медленной сети) экран сразу
 * заполнен прежними полками, а ответы сервера заменяют их по мере прихода. Файл свой для сервера и медиатеки.
 */
@Serializable
data class HomeSnapshot(
    val albums: Map<String, List<Album>> = emptyMap(),
    val playlists: List<Playlist> = emptyList(),
    val favoriteSongs: List<Song> = emptyList(),
    val favoriteArtists: List<Artist> = emptyList(),
    val quickPicks: List<Song> = emptyList(),
    val newSongs: List<Song> = emptyList(),
    val stationLists: Map<String, List<Song>> = emptyMap(),
    val builtAt: Long = 0,
) {
    suspend fun save(key: String) = withContext(Dispatchers.IO) { AppFiles.write(file(key), this@HomeSnapshot) }

    companion object {
        private val dir get() = File(AppFiles.cacheDir, "home").apply { mkdirs() }

        /** Ключ содержимого — «сервер|медиатека»; в имени файла остаются только безопасные символы. */
        private fun file(key: String) = File(dir, Uri.encode(key).replace("*", "%2A") + ".json")

        suspend fun load(key: String): HomeSnapshot? = withContext(Dispatchers.IO) { AppFiles.read<HomeSnapshot>(file(key)) }

        /** Все медиатеки удалённого сервера. */
        fun delete(serverId: UUID) { dir.listFiles { _, name -> name.startsWith(serverId.toString()) }?.forEach { it.delete() } }
    }
}

private class HomeModel {
    var albums by mutableStateOf<Map<HomeItem, List<Album>>>(emptyMap())
    var playlists by mutableStateOf<List<Playlist>>(emptyList())
    var favoriteSongs by mutableStateOf<List<Song>>(emptyList())
    var favoriteArtists by mutableStateOf<List<Artist>>(emptyList())
    /** «Быстрый выбор»: похожие на недавнее, любимые и случайные треки. */
    var quickPicks by mutableStateOf<List<Song>>(emptyList())
    /** Заранее собранные первые порции станций: обложка карточки — первый трек, запуск — без ожидания сети. */
    var stationLists by mutableStateOf<Map<String, List<Song>>>(emptyMap())
    /** «Новое в медиатеке»: треки недавно добавленных альбомов вперемешку. Тот же список играет станция «Новое». */
    var newSongs by mutableStateOf<List<Song>>(emptyList())
    var isLoading by mutableStateOf(false)
    var failed by mutableStateOf(false)
    /** Первая загрузка завершилась: до неё на месте «Быстрого выбора» заглушка, чтобы главная не прыгала. */
    var loadedOnce by mutableStateOf(false)
    /** «Быстрый выбор» и станции не пересобираются при каждом появлении главной, иначе список меняется под пальцем. */
    private var builtKey = ""
    private var builtAt = 0L
    /** Когда и с каким ключом главная последний раз обновлялась с сервера: возврат на вкладку её не перезапрашивает. */
    var refreshedKey = ""
    var refreshedAt = 0L
    private val preparing = HashSet<String>()
    /** Станции, чей список пора обновить. Старый список (и обложка) остаётся на карточке, пока не придёт новый. */
    private val refreshNeeded = HashSet<String>()
    /** Меняется при смене сервера или медиатеки: ответы для прежней медиатеки отбрасываются. */
    private var generation = 0
    /** Медиатека, чьё содержимое сейчас на экране (из снимка или с сервера). */
    private var shownKey = ""

    /** Показывает сохранённую главную медиатеки [key]; без снимка — пустой экран с заглушками, а не чужая медиатека. */
    private suspend fun restore(key: String) {
        if (key == shownKey) return
        shownKey = key
        generation += 1
        val current = generation
        val snap = HomeSnapshot.load(key)
        if (current != generation) return
        albums = snap?.albums.orEmpty().mapNotNull { (k, v) -> HomeItem.entries.firstOrNull { it.name == k }?.let { it to v } }.toMap()
        playlists = snap?.playlists.orEmpty()
        favoriteSongs = snap?.favoriteSongs.orEmpty()
        favoriteArtists = snap?.favoriteArtists.orEmpty()
        quickPicks = snap?.quickPicks.orEmpty()
        newSongs = snap?.newSongs.orEmpty()
        stationLists = snap?.stationLists.orEmpty()
        refreshNeeded.clear()
        failed = false
        loadedOnce = snap != null
        // Быстрый выбор и станции снимка живут по тем же правилам, что и собранные в этом запуске.
        builtKey = if (snap == null) "" else key
        builtAt = snap?.builtAt ?: 0
    }

    private fun persist() {
        if (shownKey.isEmpty()) return
        val key = shownKey
        val snapshot = HomeSnapshot(albums.mapKeys { it.key.name }, playlists, favoriteSongs, favoriteArtists, quickPicks, newSongs, stationLists, builtAt)
        AppModel.shared.scope.launch { snapshot.save(key) }
    }

    /** Базовая загрузка стандартным API: только видимые блоки, параллельно. (Расширение poisq позже заменит это одним запросом.) */
    suspend fun load(client: SubsonicClient?, library: String?, items: List<HomeItem>, seed: Song?, key: String, force: Boolean) {
        restore(key)
        if (client == null) return
        val gen = generation
        isLoading = true
        try {
            fetch(client, library, items, seed, key, force, gen)
        } finally {
            if (gen == generation) {
                isLoading = false
                loadedOnce = true
                if (!failed) persist()
            }
        }
    }

    private suspend fun fetch(client: SubsonicClient, library: String?, items: List<HomeItem>, seed: Song?, key: String, force: Boolean, gen: Int) = coroutineScope {
        // Недавние и случайные альбомы нужны быстрым действиям, даже если их полки скрыты.
        val requested = items.filter { it.albumListType != null }.toSet() + HomeItem.Recent + HomeItem.Random
        // Остальные блоки (плейлисты, избранные песни и артисты) — своими запросами, ошибка одного не ломает главную.
        val pl = async { if (HomeItem.Playlists in items) quietly { client.playlists() } else null }
        // Любимые треки всегда доступны как быстрое действие.
        val st = async { quietly { client.starred(library) } }
        // Пересобираем по запросу (потянули вниз), при смене сервера или медиатеки и раз в несколько часов.
        val fresh = force || key != builtKey || System.currentTimeMillis() - builtAt > REBUILD_INTERVAL
        val wantsPicks = fresh && HomeItem.QuickPicks in items
        val rnd = async { if (wantsPicks) quietly { client.randomSongs(count = 20, musicFolderId = library) } else null }
        val wantsNew = fresh && HomeItem.NewSongs in items
        val fetchedNew = async { if (wantsNew) HomeStarter.prepare(HomeStation.Newest, client, library, emptyList()) else emptyList() }
        // Похожие — на то, что играет, иначе на случайный любимый; полки альбомов их не ждут.
        val pickSeed = CompletableDeferred<Song?>()
        val sim = async { pickSeed.await()?.let { quietly { client.similarSongs(it.id, count = 12) } }.orEmpty() }
        val shelves = requested.map { item -> async { item to quietly { client.albumList(item.albumListType!!, size = 20, musicFolderId = library) } } }

        val gotPlaylists = pl.await()
        val gotStarred: SearchResults? = st.await()
        if (gen != generation) { pickSeed.complete(null); return@coroutineScope }     // пока ждали, сменилась медиатека
        // Нет ответа — остаётся то, что уже на экране (в том числе из снимка).
        if (gotPlaylists != null) playlists = gotPlaylists else if (HomeItem.Playlists !in items) playlists = emptyList()
        if (gotStarred != null) {
            favoriteSongs = gotStarred.songs
            favoriteArtists = gotStarred.artists.take(20)
        }
        pickSeed.complete(if (wantsPicks) seed ?: favoriteSongs.randomOrNull() else null)

        val loaded = shelves.awaitAll()
        if (gen != generation) return@coroutineScope
        failed = loaded.all { it.second == null }
        // Полка без ответа остаётся прежней, а не исчезает.
        if (!failed) albums = loaded.mapNotNull { (item, list) -> (list ?: albums[item])?.let { item to it } }.toMap()
        if (wantsPicks) {
            val picks = HomeMix.quickPicks(sim.await(), favoriteSongs.shuffled(), rnd.await().orEmpty())
            if (gen != generation) return@coroutineScope
            if (picks.isNotEmpty()) quickPicks = picks            // сервер не ответил — оставляем прежний список
        }
        if (fresh && gotStarred != null) {
            refreshNeeded += stationLists.keys                    // вместе с быстрым выбором обновляются и станции
            if (wantsNew) {
                val songs = fetchedNew.await()
                if (gen != generation) return@coroutineScope
                if (songs.isNotEmpty() || key != builtKey) newSongs = songs
                if (newSongs.isNotEmpty()) {
                    stationLists = stationLists + (HomeStation.Newest.id to newSongs)
                    refreshNeeded -= HomeStation.Newest.id
                }
            }
            builtKey = key
            builtAt = System.currentTimeMillis()
        }
    }

    /**
     * Готовит недостающие и устаревшие станции параллельно; каждая появляется, как только готова.
     * Работает вне экрана: уход с главной не обрывает подготовку на полпути.
     */
    fun prepareStations(stations: List<HomeStation>, app: AppModel, favorites: List<Song>) {
        val client = app.client ?: return
        val folder = app.selectedLibraryId
        val ids = stations.mapTo(HashSet()) { it.id }
        stationLists = stationLists.filterKeys { it in ids }      // сменился текущий трек — «Похоже на…» другая
        refreshNeeded.retainAll(ids)
        val todo = stations.filter { (it.id !in stationLists || it.id in refreshNeeded) && it.id !in preparing }
        if (todo.isEmpty()) return
        preparing += todo.map { it.id }
        val gen = generation
        app.scope.launch {
            coroutineScope {
                for (station in todo) launch {
                    val songs = try { HomeStarter.prepare(station, client, folder, favorites) } finally { preparing -= station.id }
                    // Не вышло — остаётся прежний список, попробуем при следующем показе главной.
                    if (gen != generation || songs.isEmpty()) return@launch
                    stationLists = stationLists + (station.id to songs)
                    refreshNeeded -= station.id
                    // Обложку грузим сразу, не дожидаясь, пока карточка появится на экране.
                    songs.first().coverArt?.let { app.coverImage(it, 500) }
                }
            }
            if (gen == generation) persist()
        }
    }

    /** Станция запущена — её список израсходован, в следующий раз будет новый. */
    fun consume(station: HomeStation) { refreshNeeded += station.id }

    private companion object { const val REBUILD_INTERVAL = 3 * 3_600_000L }
}

/** Очередь на отдельном экране и трековый блок главной целиком. */
data object QueueRoute
data class TracksRoute(val item: HomeItem, val songs: List<Song>)

/** Заголовок — имя сервера: по нажатию на него выбор сервера и медиатеки. Справа — кнопка-аватар с меню. */
@Composable
fun HomeView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val home = screenState { HomeModel() }
    val active = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val songsMode = AppStorage.flag("homeSongsMode", false).value
    var chipBusy by remember { mutableStateOf<HomeQuickAction?>(null) }
    val player = model.player
    val visible = model.homeLayout.visible

    // Меняется при смене сервера, медиатеки или набора видимых блоков.
    val loadKey = "${model.contentKey}|${model.offline}|${model.playlistsVersion}|" + visible.joinToString(",") { it.name }
    val favorites = if (player == null) home.favoriteSongs else home.favoriteSongs.filter(player::isFavorite)
    // Мой поток, похожее на текущий трек, любимые жанры и новое в медиатеке.
    val stations = buildList {
        add(HomeStation.MyFlow)
        player?.current?.takeIf { !player.isRadio }?.let { add(HomeStation.Similar(it)) }
        addAll(HomeMix.topGenres(home.favoriteSongs + home.quickPicks).map(HomeStation::Genre))
        add(HomeStation.Newest)
    }

    fun prepareStations() {
        // Свёрнутое приложение станции не готовит: «Похоже на…» меняется с каждым треком, и в фоне это были бы
        // запросы и обложки на каждую смену трека, которых никто не увидит.
        if (!active || model.offline || visible.none { it == HomeItem.Stations || it == HomeItem.QuickActions }) return
        home.prepareStations(stations, model, favorites)
    }

    suspend fun reload(force: Boolean = false) {
        if (model.offline) return
        if (!force && home.refreshedKey == loadKey && System.currentTimeMillis() - home.refreshedAt < FRESH_FOR) return
        home.load(model.client, model.selectedLibraryId, visible, player?.current?.takeIf { !player.isRadio }, model.contentKey, force)
        if (!home.failed) { home.refreshedKey = loadKey; home.refreshedAt = System.currentTimeMillis() }
        model.player?.synchronizeFavorites(home.favoriteSongs)
    }
    LaunchedEffect(loadKey) { reload() }
    // Новый текущий трек или жанры после загрузки — дособираем станции.
    LaunchedEffect(stations.joinToString("|") { it.id }, active, home.refreshedAt, home.isLoading) { if (!home.isLoading) prepareStations() }

    fun startStation(station: HomeStation, chip: HomeQuickAction) {
        chipBusy = chip
        model.scope.launch {
            val started = try { HomeStarter.start(station, model, favorites, home.stationLists[station.id]) } finally { chipBusy = null }
            if (started) { home.consume(station); prepareStations() }
        }
    }
    fun run(action: HomeQuickAction) {
        when (action) {
            HomeQuickAction.Flow -> startStation(HomeStation.MyFlow, action)
            HomeQuickAction.Newest -> startStation(HomeStation.Newest, action)
            HomeQuickAction.ShuffleAll -> model.scope.launch {
                val songs = if (model.offline) model.downloadedSongs.shuffled().take(50) else quietly { model.client?.randomSongs(count = 50, musicFolderId = model.selectedLibraryId) }.orEmpty()
                if (songs.isNotEmpty()) model.player?.play(songs, shuffled = true)
            }
            // Загруженное вперемешку; пока ничего не загружено — открываем экран загрузок.
            HomeQuickAction.Downloads -> model.downloadedSongs.let { if (it.isEmpty()) navigator.push(LibraryRoute.Downloaded) else player?.play(it.shuffled().take(200)) }
            HomeQuickAction.FavoriteSongs -> if (favorites.isNotEmpty()) player?.play(favorites, startAt = favorites.indices.random(), shuffled = true)
            HomeQuickAction.RandomAlbum -> (if (model.offline) model.downloadedAlbums else home.albums[HomeItem.Random].orEmpty()).randomOrNull()?.let(navigator::push)
        }
    }
    // Пустые источники не показываем; как только появится содержимое — чип встанет на своё место.
    fun isAvailable(action: HomeQuickAction) = when (action) {
        HomeQuickAction.FavoriteSongs -> favorites.isNotEmpty()
        HomeQuickAction.Downloads -> model.downloadedSongs.isNotEmpty()
        HomeQuickAction.RandomAlbum -> (if (model.offline) model.downloadedAlbums else home.albums[HomeItem.Random].orEmpty()).isNotEmpty()
        else -> true
    }
    fun songs(item: HomeItem): List<Song> = when (item) {
        HomeItem.QuickPicks -> home.quickPicks
        HomeItem.RecentSongs -> model.history.log.recent(50)
        HomeItem.NewSongs -> home.newSongs
        HomeItem.Rediscover -> model.history.log.notRecently(favorites, 30.days, Instant.now(), 50)
        else -> emptyList()
    }

    @Composable
    fun Block(item: HomeItem) {
        val title = stringResource(item.title)
        when (item) {
            HomeItem.QuickActions -> {
                val actions = model.homeLayout.visibleQuickActions.filter(::isAvailable)
                if (actions.isNotEmpty()) SourceChips(
                    actions, emphasizeFirst = player?.current == null && actions.first() == HomeQuickAction.Flow, busy = chipBusy,
                    isEnabled = { !model.offline || (it != HomeQuickAction.Flow && it != HomeQuickAction.Newest) }, run = ::run,
                )
            }
            HomeItem.Pinned -> QuickAccessGrid(home.albums[HomeItem.Recent].orEmpty())
            HomeItem.UpNext -> if (player?.current != null) ResumeQueueCard(player) { navigator.push(QueueRoute) }
            HomeItem.QuickPicks ->
                if (home.quickPicks.isNotEmpty()) TrackPagesSection(title, home.quickPicks, stringResource(R.string.similar_to_what_you_play)) { navigator.push(TracksRoute(item, home.quickPicks)) }
                // Держим место под блок, пока он грузится: остальное не сдвигается, когда треки приходят.
                else if (!home.loadedOnce) Column {
                    HomeSectionHeader(title, stringResource(R.string.similar_to_what_you_play))
                    LoadingView(Modifier.fillMaxWidth().height(216.dp))
                }
            HomeItem.RecentSongs, HomeItem.NewSongs, HomeItem.Rediscover -> {
                val songs = songs(item)
                val subtitle = when (item) {
                    HomeItem.NewSongs -> stringResource(R.string.from_recently_added_albums)
                    HomeItem.Rediscover -> stringResource(R.string.favorites_you_havent_played_in_a_month)
                    else -> null
                }
                if (songs.isNotEmpty()) TrackPagesSection(title, songs.take(12), subtitle) { navigator.push(TracksRoute(item, songs)) }
            }
            HomeItem.Stations -> StationShelf(stations, favorites, home.stationLists) { home.consume(it); prepareStations() }
            HomeItem.Playlists -> if (home.playlists.isNotEmpty()) Shelf(title, home.playlists) { p -> PlaylistCard(p) { navigator.push(p) } }
            HomeItem.FavoriteSongs -> if (favorites.isNotEmpty()) Column {
                HomeSectionHeader(title)
                val list = favorites.take(6)
                list.forEachIndexed { i, song -> PlayableSongRow(song) { player?.play(list, startAt = i) } }
            }
            HomeItem.FavoriteArtists -> if (home.favoriteArtists.isNotEmpty()) Shelf(title, home.favoriteArtists) { a -> ArtistCard(a) { navigator.push(a) } }
            HomeItem.Recent -> home.albums[item].orEmpty().take(model.homeLayout.recentlyPlayedLimit).let { if (it.isNotEmpty()) AlbumPagesSection(title, it) }
            else -> home.albums[item].orEmpty().let { if (it.isNotEmpty()) AlbumShelf(title, it) }
        }
    }

    val list = rememberLazyListState()
    val feed = rememberSongsFeed(list, songsMode)
    val modeControls = visible.filter { it == HomeItem.QuickActions || it == HomeItem.Pinned || it == HomeItem.UpNext }
    HomeScaffold { padding ->
        RefreshBox({ if (songsMode) { feed.reset(); feed.loadMore(model, AppStorage.choice("homeSongsSort", SongsOrder.entries, SongsOrder.Random).value) } else reload(force = true) }, padding) {
            LazyColumn(Modifier.fillMaxSize(), list, padding + PaddingValues(bottom = 16.dp)) {
                item(key = "status") { StatusBanner() }
                if (songsMode) {
                    items(modeControls, key = { it }) { Box(Modifier.padding(bottom = 16.dp)) { Block(it) } }
                    songsFeed(feed)
                } else {
                    items(if (model.offline) modeControls else visible, key = { it }) { Box(Modifier.padding(bottom = 16.dp)) { Block(it) } }
                    item(key = "end") {
                        when {
                            model.offline -> model.downloadedAlbums.let { albums ->
                                // Режим «только загруженные»: то, что лежит на устройстве, без обращений к серверу.
                                if (albums.isEmpty()) ContentUnavailableView(stringResource(R.string.no_downloads), R.drawable.ic_download_for_offline, description = stringResource(R.string.songs_you_download_will_appear_here))
                                else AlbumShelf(stringResource(R.string.downloaded), albums)
                            }
                            visible.isEmpty() -> ContentUnavailableView(stringResource(R.string.nothing_to_show), R.drawable.ic_visibility_off, description = stringResource(R.string.all_sections_on_home_are_hidden)) {
                                FilledTonalButton({ navigator.push(SettingsRoute.Home) }) { Text(stringResource(R.string.customize_home)) }
                            }
                            home.failed && home.albums.isEmpty() -> LoadFailedView { model.scope.launch { reload(force = true) } }
                        }
                    }
                }
            }
        }
    }
}

/** Сколько главная считается свежей: возврат на вкладку и назад из альбома в эти минуты сервер не трогает. */
private const val FRESH_FOR = 10 * 60_000L

/** Название сервера слева, кнопка меню справа. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScaffold(content: @Composable (PaddingValues) -> Unit) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    var switching by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    Scaffold(topBar = {
        TopAppBar(
            title = {
                Box {
                    Row(
                        (if (model.hasSwitcher) Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = stringResource(R.string.server)) { switching = true } else Modifier).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(libraryName(), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // Горит только после реальной проверки: ответ через канал расшифрован ключами сессии.
                        if (model.secureVerified) Icon(painterResource(R.drawable.ic_lock), stringResource(R.string.connection_is_secure), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        if (model.hasSwitcher) Icon(painterResource(R.drawable.ic_expand_more), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DropdownMenu(switching, { switching = false }) { SwitcherMenu { switching = false } }
                }
            },
            actions = {
                Box {
                    IconButton({ open = true }) { ServerAvatar(model.serverName, stringResource(R.string.home_options)) }
                    DropdownMenu(open, { open = false }) {
                        MenuItem(stringResource(R.string.customize_home), R.drawable.ic_tune) { open = false; navigator.push(SettingsRoute.Home) }
                        MenuItem(stringResource(R.string.customize_tab_bar), R.drawable.ic_swap_vert) { open = false; navigator.push(SettingsRoute.Tabs) }
                    }
                }
            },
        )
    }, content = content)
}

@Composable
private fun libraryName(): String {
    val model = AppModel.shared
    fun normalized(name: String) = if (name.equals("Music library", ignoreCase = true)) model.serverName else name
    val selected = model.selectedLibraryId?.let { id -> model.libraries.firstOrNull { it.id == id } }
    return when {
        selected != null -> normalized(model.name(selected))
        model.libraries.size == 1 -> normalized(model.name(model.libraries.first()))
        model.libraries.size > 1 -> stringResource(R.string.all_libraries)
        else -> model.serverName
    }
}

/** Подсказка о состоянии связи: офлайн включился сам / связь вернулась. */
@Composable
private fun StatusBanner() {
    val model = AppModel.shared
    AnimatedVisibility(model.isAutoOffline || model.showBackOnline) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(painterResource(if (model.isAutoOffline) R.drawable.ic_wifi_off else R.drawable.ic_check), contentDescription = null, Modifier.size(18.dp))
            Text(
                stringResource(if (!model.isAutoOffline) R.string.back_online else if (model.network.isConnected) R.string.server_unavailable_showing_downloads else R.string.no_connection_showing_downloads),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** Буква сервера в круге, как профиль в приложениях Google. */
@Composable
fun ServerAvatar(name: String, label: String?) = Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
    Box(Modifier.size(32.dp).semanticsLabel(label), contentAlignment = Alignment.Center) {
        Text((name.firstOrNull() ?: 'P').uppercase(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** Горизонтальная полка карточек. */
@Composable
fun <T> Shelf(title: String, items: List<T>, card: @Composable (T) -> Unit) = Column {
    val row = rememberLazyListState()
    HomeSectionHeader(title)
    LazyRow(state = row, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), flingBehavior = rememberSnapFlingBehavior(row)) { items(items) { card(it) } }
}

@Composable
private fun AlbumShelf(title: String, albums: List<Album>) {
    val navigator = LocalNavigator.current
    Shelf(title, albums) { a -> AlbumCard(a, Modifier.width(160.dp)) { navigator.push(a) } }
}

@Composable
fun AlbumCard(album: Album, modifier: Modifier = Modifier, onClick: () -> Unit) =
    CoverCard(album.coverArt, album.name, album.artist, modifier, onClick) { open, close -> AlbumMenu(album, open, close) }

@Composable
private fun PlaylistCard(playlist: Playlist, onClick: () -> Unit) =
    CoverCard(playlist.coverArt, playlist.name, playlist.songCount?.let(AppModel.shared::songCount), Modifier.width(160.dp), onClick) { open, close -> PlaylistPinMenu(playlist, open, onDismiss = close) }

@Composable
private fun CoverCard(coverId: String?, title: String, subtitle: String?, modifier: Modifier, onClick: () -> Unit, menu: @Composable (Boolean, () -> Unit) -> Unit) =
    MenuOnLongPress(onClick, modifier.clip(MaterialTheme.shapes.large), menu) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CoverArtView(coverId, 160.dp, radius = 16.dp, fills = true)
            // Отступ, чтобы скруглённые углы нажатия не срезали буквы.
            Text(title, Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle.orEmpty(), Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

/** Закреплённое дополняется недавно открытыми альбомами до нужного числа карточек. */
@Composable
private fun QuickAccessGrid(recent: List<Album>) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val layout = model.homeLayout
    val pins = if (layout.quickAccessShowsPins) model.pins.pins.take(layout.quickAccessLimit) else emptyList()
    val pinned = pins.mapNotNullTo(HashSet()) { it.album?.id }
    val fill = if (layout.quickAccessShowsRecent) recent.filter { it.id !in pinned }.take(layout.quickAccessLimit - pins.size) else emptyList()
    val cards = pins + fill.map { Pin(album = it) }
    if (cards.isEmpty()) return
    Column {
        HomeSectionHeader(stringResource(R.string.quick_access))
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in cards.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (pin in row) {
                    val album = pin.album
                    val playlist = pin.playlist
                    if (album != null) QuickAccessCard(album.coverArt, album.name, album.artist, Modifier.weight(1f), { navigator.push(album) }) { open, close -> AlbumMenu(album, open, close) }
                    else if (playlist != null) QuickAccessCard(playlist.coverArt, playlist.name, stringResource(R.string.playlist), Modifier.weight(1f), { navigator.push(playlist) }) { open, close -> PlaylistPinMenu(playlist, open, onDismiss = close) }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun QuickAccessCard(coverId: String?, title: String, subtitle: String?, modifier: Modifier, onClick: () -> Unit, menu: @Composable (Boolean, () -> Unit) -> Unit) =
    MenuOnLongPress(onClick, modifier.clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surfaceContainerHigh), menu) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CoverArtView(coverId, 48.dp, radius = 8.dp)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

/** Доля сыгранного: время плеера не наблюдаемое, поэтому опрашиваем сами — чаще, пока играет. */
@Composable
fun playedFraction(player: Player, everyMs: Long): State<Float> = produceState(0f, player, player.current, player.isPlaying) {
    while (true) {
        val duration = player.duration
        value = if (duration > 0) (player.progress / duration).toFloat().coerceIn(0f, 1f) else 0f
        delay(if (player.isPlaying) everyMs else maxOf(everyMs, 1000))
    }
}

/** Текущая сессия: нажатие на карточку открывает очередь, круглая кнопка — пауза и продолжение, полоса под названием — сколько прошло. */
@Composable
private fun ResumeQueueCard(player: Player, openQueue: () -> Unit) {
    val model = AppModel.shared
    val song = player.current ?: return
    Card(openQueue, Modifier.padding(horizontal = 16.dp), shape = MaterialTheme.shapes.extraLarge, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            CoverArtView(song.coverArt, 88.dp, radius = 16.dp)
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (player.isPlaying) R.string.now_playing else R.string.continue_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(song.displayArtist.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (player.upcoming.isNotEmpty()) Text(model.songCount(player.upcoming.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                if (player.duration > 0) {
                    val played by playedFraction(player, 1000)
                    Box(Modifier.padding(top = 8.dp)) {
                        BufferedTrack(model.bufferedFraction(song), 4.dp, Modifier.matchParentSize())
                        LinearProgressIndicator({ played }, Modifier.fillMaxWidth(), trackColor = androidx.compose.ui.graphics.Color.Transparent, drawStopIndicator = {})
                    }
                }
            }
            PlayPauseButton(player, Modifier.size(56.dp))
        }
    }
}

/** Содержимое меню заголовка: серверы, затем медиатеки текущего сервера. */
@Composable
private fun SwitcherMenu(close: () -> Unit) {
    val model = AppModel.shared
    if (model.servers.size > 1) {
        MenuTitle(stringResource(R.string.servers))
        for (s in model.servers) MenuChoice(s.name, s.id == model.activeId) { close(); model.switchServer(s.id) }
    }
    if (model.libraries.size > 1) {
        if (model.servers.size > 1) HorizontalDivider()
        MenuTitle(stringResource(R.string.tab_library))
        MenuChoice(stringResource(R.string.all_libraries), model.selectedLibraryId == null) { close(); model.select(null) }
        for (f in model.libraries) MenuChoice(model.name(f), f.id == model.selectedLibraryId) { close(); model.select(f.id) }
    }
}

/** Выбор медиатеки в настройках. */
@Composable
fun LibraryPicker() {
    val model = AppModel.shared
    ChoiceRow(stringResource(R.string.tab_library), listOf<String?>(null) + model.libraries.map { it.id }, model.selectedLibraryId, label = { id ->
        model.libraries.firstOrNull { it.id == id }?.let(model::name) ?: stringResource(R.string.all_libraries)
    }) { model.select(it) }
}
