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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.SearchResults
import app.poisq.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.Collator

/** Раздел медиатеки и переход на него. */
enum class LibraryRoute(@StringRes val title: Int, @DrawableRes val icon: Int) {
    Downloaded(R.string.downloaded, R.drawable.ic_download_for_offline),
    Artists(R.string.artists, R.drawable.ic_artist),
    Albums(R.string.albums, R.drawable.ic_album),
    Songs(R.string.songs, R.drawable.ic_music_note),
    Favorites(R.string.favorites, R.drawable.ic_favorite),
    Podcasts(R.string.podcasts, R.drawable.ic_podcasts),
    Radio(R.string.radio, R.drawable.ic_radio),
}

/** Медиатека: артисты, альбомы, песни, избранное. */
@Composable
fun LibraryView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val sections = LibraryRoute.entries.filter {
        if (model.offline) return@filter it == LibraryRoute.Downloaded
        // Подкасты и радио — только если сервер их поддерживает.
        when (it) { LibraryRoute.Podcasts -> model.capabilities.hasPodcasts; LibraryRoute.Radio -> model.capabilities.hasRadio; else -> true }
    }
    TitledScreen(stringResource(R.string.tab_library), large = true) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            items(sections, key = { it }) { section ->
                SettingRow(stringResource(section.title), icon = section.icon) { navigator.push(section) }
            }
        }
    }
}

@Composable
fun LibraryDestination(route: LibraryRoute) = when (route) {
    LibraryRoute.Downloaded -> DownloadedView()
    LibraryRoute.Artists -> ArtistsListView()
    LibraryRoute.Albums -> AlbumsListView()
    LibraryRoute.Songs -> SongsListView()
    LibraryRoute.Favorites -> FavoritesView()
    LibraryRoute.Podcasts -> app.poisq.android.podcasts.PodcastsView()
    LibraryRoute.Radio -> app.poisq.android.radio.RadioView()
}

/** Кнопка сортировки с меню в верхней панели. */
@Composable
private fun SortButton(@DrawableRes icon: Int = R.drawable.ic_sort, menu: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(icon), stringResource(R.string.sort)) }
        DropdownMenu(open, { open = false }) { menu { open = false } }
    }
}

private enum class ArtistSort(@StringRes val title: Int) { Name(R.string.name), Albums(R.string.most_albums) }

private class ArtistsModel {
    var artists by mutableStateOf<List<Artist>>(emptyList())
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        val model = AppModel.shared
        val key = model.contentKey
        val fresh = try {
            model.client?.artists(model.selectedLibraryId).orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (key != model.contentKey) return
        artists = fresh.orEmpty()
        failed = fresh == null
        loaded = true
    }

    val byAlbums by derivedStateOf { artists.sortedWith(compareByDescending<Artist> { it.albumCount ?: 0 }.thenBy { it.name }) }

    /** Группы по первой букве; цифры и знаки — в «#». */
    val grouped by derivedStateOf {
        val collator = Collator.getInstance()
        artists.groupBy { a -> a.name.firstOrNull { it.isLetterOrDigit() }?.takeIf { it.isLetter() }?.uppercase() ?: "#" }
            .toSortedMap { a, b -> if (a == b) 0 else if (a == "#") 1 else if (b == "#") -1 else collator.compare(a, b).let { if (it == 0) a.compareTo(b) else it } }
            .toList()
    }
}

@Composable
private fun ArtistsListView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var sort by remember { AppStorage.choice("artistsSort", ArtistSort.entries, ArtistSort.Name) }
    val state = screenState { ArtistsModel() }
    LoadOnce(model.contentKey) { state.load() }

    TitledScreen(stringResource(R.string.artists), actions = {
        SortButton { close -> for (s in ArtistSort.entries) MenuChoice(stringResource(s.title), s == sort) { close(); sort = s } }
    }) { padding ->
        when {
            !state.loaded -> LoadingView(Modifier.padding(padding))
            state.failed -> LoadFailedView(Modifier.padding(padding)) { state.loaded = false; scope.launch { state.load() } }
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                if (sort == ArtistSort.Albums) items(state.byAlbums) { a -> ArtistRow(a) { navigator.push(a) } }
                else for ((letter, artists) in state.grouped) {
                    stickyHeader(key = "letter-$letter") { Surface { SectionHeader(letter) } }
                    items(artists) { a -> ArtistRow(a) { navigator.push(a) } }
                }
            }
        }
    }
}

/** Порядок альбомов — типы `getAlbumList2` стандартного Subsonic API (сортирует сервер). */
private enum class AlbumSort(val raw: String, @StringRes val title: Int) {
    Name("alphabeticalByName", R.string.title), Artist("alphabeticalByArtist", R.string.artist), Newest("newest", R.string.recently_added), Recent("recent", R.string.recently_played),
    Frequent("frequent", R.string.most_played), Highest("highest", R.string.top_rated), Starred("starred", R.string.favorites), Random("random", R.string.random),
}

private class AlbumsModel {
    var albums by mutableStateOf<List<Album>>(emptyList())
    var finished by mutableStateOf(false)
    var failed by mutableStateOf(false)
    private var loading = false
    /** Номер загрузки: страница прежней сортировки или медиатеки в новый список не попадает. */
    private var generation = 0

    fun reset() { albums = emptyList(); finished = false; failed = false; loading = false; generation += 1 }

    suspend fun loadMore(sort: AlbumSort) {
        val model = AppModel.shared
        val client = model.client
        if (loading || finished || client == null) return
        loading = true
        failed = false
        val current = generation
        try {
            val page = client.albumList(sort.raw, size = PAGE, offset = albums.size, musicFolderId = model.selectedLibraryId)
            if (current != generation) return
            // В случайном порядке страницы повторяются: один альбом дважды не показываем.
            val known = albums.mapTo(HashSet()) { it.id }
            val fresh = page.filter { known.add(it.id) }
            albums = albums + fresh
            finished = page.size < PAGE || fresh.isEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (current == generation) failed = true            // сбой сети — не конец списка
        } finally {
            if (current == generation) loading = false
        }
    }

    private companion object { const val PAGE = 60 }
}

@Composable
private fun AlbumsListView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var sort by remember { AppStorage.choice("albumsSort", AlbumSort.entries, AlbumSort.Name) }
    val state = screenState { AlbumsModel() }
    val grid = rememberLazyGridState()
    LoadOnce("${model.contentKey}|$sort") { state.reset(); state.loadMore(sort) }
    // Следующая страница — заранее, пока до конца списка ещё есть строки.
    LaunchedEffect(grid, sort) {
        snapshotFlow { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to state.albums.size }
            .collect { (last, size) -> if (size > 0 && last >= size - 12) state.loadMore(sort) }
    }

    TitledScreen(stringResource(R.string.albums), actions = {
        SortButton { close -> for (s in AlbumSort.entries) MenuChoice(stringResource(s.title), s == sort) { close(); sort = s } }
    }) { padding ->
        when {
            state.albums.isEmpty() && state.failed -> LoadFailedView(Modifier.padding(padding)) { scope.launch { state.loadMore(sort) } }
            state.albums.isEmpty() && !state.finished -> LoadingView(Modifier.padding(padding))
            else -> LazyVerticalGrid(
                GridCells.Adaptive(152.dp), Modifier.fillMaxSize(), grid, padding + PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.albums, key = { it.id }) { album -> AlbumCard(album, Modifier.fillMaxWidth()) { navigator.push(album) } }
            }
        }
    }
}

/** Порядок песен. Сервер отдаёт их постранично без сортировки, поэтому остальные порядки считаем на устройстве по всей медиатеке. */
private enum class SongSort(@StringRes val title: Int) {
    Server(R.string.as_on_server), Title(R.string.title), Artist(R.string.artist), Album(R.string.album), Year(R.string.year), Rating(R.string.rating), Duration(R.string.duration);

    fun sorted(list: List<Song>, rating: (Song) -> Int): List<Song> {
        fun by(field: (Song) -> String?): Comparator<Song> = Collator.getInstance().let { c -> Comparator { a, b -> c.compare(field(a).orEmpty(), field(b).orEmpty()) } }
        return when (this) {
            Server -> list
            Title -> list.sortedWith(by { it.title })
            Artist -> list.sortedWith(by { it.artist }.then(by { it.title }))
            Album -> list.sortedWith(by { it.album }.thenBy { it.track ?: 0 })
            Year -> list.sortedByDescending { it.year ?: 0 }
            Rating -> list.sortedByDescending(rating)
            Duration -> list.sortedByDescending { it.duration ?: 0 }
        }
    }
}

private enum class SongFilter(@StringRes val title: Int) { All(R.string.all_songs), Favorites(R.string.favorites), Downloaded(R.string.downloaded) }

private class SongsModel(sort: SongSort) {
    var sort by mutableStateOf(sort)
    var filter by mutableStateOf(SongFilter.All)
    var genre by mutableStateOf<String?>(null)
    var songs by mutableStateOf<List<Song>>(emptyList())
    var finished by mutableStateOf(false)
    var failed by mutableStateOf(false)
    private var loading = false
    private var generation = 0

    /** Для сортировки и фильтров нужна вся медиатека — подгружаем её целиком крупными страницами. */
    val needsAll: Boolean get() = sort != SongSort.Server || filter != SongFilter.All || genre != null

    val shown by derivedStateOf {
        val model = AppModel.shared
        val player = model.player
        var list = songs
        genre?.let { g -> list = list.filter { it.genre == g } }
        list = when (filter) {
            SongFilter.All -> list
            SongFilter.Favorites -> list.filter { player?.isFavorite(it) ?: (it.starred != null) }
            SongFilter.Downloaded -> list.filter(model::isDownloaded)
        }
        this.sort.sorted(list) { player?.rating(it) ?: it.userRating ?: 0 }
    }
    val genres by derivedStateOf { songs.mapNotNull { s -> s.genre?.takeIf { it.isNotEmpty() } }.distinct().sortedWith(Collator.getInstance()) }

    fun reset() { songs = emptyList(); finished = false; failed = false; loading = false; generation += 1 }

    /** Догружает всю медиатеку, пока это нужно выбранному порядку или фильтру. Сбой сети останавливает: повтор — по кнопке. */
    suspend fun loadAll() {
        while (needsAll && !finished && !failed) {
            loadMore()
            if (loading || AppModel.shared.client == null) delay(100)
        }
    }

    suspend fun retry() { loadMore(); loadAll() }

    suspend fun loadMore() {
        val model = AppModel.shared
        val client = model.client
        if (loading || finished || client == null) return
        loading = true
        failed = false
        val current = generation
        val count = if (needsAll) 500 else 100
        try {
            val page = client.allSongs(songs.size, count, model.selectedLibraryId)
            if (current != generation) return
            songs = songs + page
            finished = page.size < count
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (current == generation) failed = true
        } finally {
            if (current == generation) loading = false
        }
    }
}

@Composable
private fun SongsListView() {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val stored = remember { AppStorage.choice("songsSort", SongSort.entries, SongSort.Server) }
    val state = screenState { SongsModel(stored.value) }
    val list = rememberLazyListState()
    LoadOnce(model.contentKey) { state.reset(); state.loadMore() }
    LaunchedEffect(state.needsAll, model.contentKey) { state.loadAll() }
    LaunchedEffect(list) {
        snapshotFlow { (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to state.songs.size }
            .collect { (last, size) -> if (!state.needsAll && size > 0 && last >= size - 10) state.loadMore() }
    }

    TitledScreen(stringResource(R.string.songs), actions = {
        SortButton(if (state.needsAll) R.drawable.ic_filter_list else R.drawable.ic_sort) { close ->
            MenuTitle(stringResource(R.string.sort_by))
            for (s in SongSort.entries) MenuChoice(stringResource(s.title), s == state.sort) { close(); state.sort = s; stored.value = s }
            HorizontalDivider()
            MenuTitle(stringResource(R.string.show))
            for (f in SongFilter.entries) MenuChoice(stringResource(f.title), f == state.filter) { close(); state.filter = f }
            if (state.genres.isNotEmpty()) {
                HorizontalDivider()
                MenuTitle(stringResource(R.string.genre))
                MenuChoice(stringResource(R.string.all_genres), state.genre == null) { close(); state.genre = null }
                for (g in state.genres) MenuChoice(g, g == state.genre) { close(); state.genre = g }
            }
        }
    }) { padding ->
        val shown = state.shown
        when {
            state.songs.isEmpty() && state.failed -> LoadFailedView(Modifier.padding(padding)) { scope.launch { state.retry() } }
            state.songs.isEmpty() && !state.finished -> LoadingView(Modifier.padding(padding))
            shown.isEmpty() && state.finished -> ContentUnavailableView(stringResource(R.string.no_songs), R.drawable.ic_music_note, Modifier.padding(padding).fillMaxSize())
            else -> LazyColumn(Modifier.fillMaxSize(), list, padding) {
                itemsIndexed(shown) { i, song -> PlayableSongRow(song, highlighted = song.id == model.player?.current?.id) { model.player?.play(shown, startAt = i) } }
                item {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        if (state.failed) TextButton({ scope.launch { state.retry() } }) { Text(stringResource(R.string.try_again)) }
                        else if (!state.finished) LoadingView(Modifier.height(48.dp))
                    }
                }
            }
        }
    }
}

private class FavoritesModel {
    var results by mutableStateOf(SearchResults())
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        val model = AppModel.shared
        val key = model.contentKey
        val fresh = quietly { model.client?.starred(model.selectedLibraryId) }
        if (key != model.contentKey) return
        if (fresh != null) { results = fresh; model.player?.synchronizeFavorites(fresh.songs) }
        failed = fresh == null
        loaded = true
    }
}

@Composable
private fun FavoritesView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { FavoritesModel() }
    LoadOnce(model.contentKey) { state.results = SearchResults(); state.loaded = false; state.load() }
    val songs = state.results.songs.filter { model.player?.isFavorite(it) ?: true }

    TitledScreen(stringResource(R.string.favorites)) { padding ->
        val results = state.results
        when {
            !state.loaded -> LoadingView(Modifier.padding(padding))
            state.failed && results.isEmpty -> LoadFailedView(Modifier.padding(padding)) { state.loaded = false; scope.launch { state.load() } }
            results.artists.isEmpty() && results.albums.isEmpty() && songs.isEmpty() ->
                ContentUnavailableView(stringResource(R.string.no_favorites), R.drawable.ic_favorite, Modifier.padding(padding).fillMaxSize(), stringResource(R.string.tap_the_heart_in_the_player_to))
            else -> RefreshBox({ state.load() }, padding) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                    if (results.artists.isNotEmpty()) {
                        item { SectionHeader(stringResource(R.string.artists)) }
                        items(results.artists) { a -> ArtistRow(a) { navigator.push(a) } }
                    }
                    if (results.albums.isNotEmpty()) {
                        item { SectionHeader(stringResource(R.string.albums)) }
                        items(results.albums) { a -> MediaRow(a.coverArt, a.name, a.artist, menu = { open, close -> AlbumMenu(a, open, close) }) { navigator.push(a) } }
                    }
                    if (songs.isNotEmpty()) {
                        item { SectionHeader(stringResource(R.string.songs)) }
                        itemsIndexed(songs) { i, s -> PlayableSongRow(s) { model.player?.play(songs, startAt = i) } }
                    }
                }
            }
        }
    }
}

/** Потянуть вниз — обновить. Индикатор — под верхней панелью. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RefreshBox(refresh: suspend () -> Unit, padding: PaddingValues = PaddingValues(), content: @Composable BoxScope.() -> Unit) {
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val state = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    PullToRefreshBox(
        refreshing, { refreshing = true; scope.launch { try { refresh() } finally { refreshing = false } } }, Modifier.fillMaxSize(), state,
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.LoadingIndicator(state, refreshing, Modifier.align(Alignment.TopCenter).padding(top = padding.calculateTopPadding()))
        },
        content = content,
    )
}
