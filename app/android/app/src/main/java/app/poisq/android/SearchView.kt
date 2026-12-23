package app.poisq.android

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold

import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.poisq.core.Artist
import app.poisq.core.KeyboardLayout
import app.poisq.core.SearchResults
import app.poisq.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private enum class LoadState { Idle, Loading, Loaded, Failed }

private class SearchModel(val recents: RecentSearches) {
    var results by mutableStateOf(SearchResults())
    var state by mutableStateOf(LoadState.Idle)

    private fun localSearch(text: String): SearchResults {
        val songs = AppModel.shared.downloadedSongs
        fun find(q: String) = songs.filter { s -> listOfNotNull(s.title, s.artist, s.album).any { it.contains(q, ignoreCase = true) } }
        return SearchResults(songs = find(text).ifEmpty { KeyboardLayout.swapped(text)?.let(::find).orEmpty() })
    }

    suspend fun run(text: String) {
        if (text.isEmpty()) { results = SearchResults(); state = LoadState.Idle; return }
        delay(250)                                                // ждём, пока пользователь допечатает
        val model = AppModel.shared
        val client = model.client ?: return
        state = LoadState.Loading
        if (model.offline) {                                      // офлайн: ищем среди загруженных песен
            results = localSearch(text)
            state = LoadState.Loaded
            return
        }
        try {
            var found = client.search(text, musicFolderId = model.selectedLibraryId)
            // Запасной путь для серверов без умного поиска.
            val fixed = KeyboardLayout.swapped(text)
            if (found.isEmpty && !model.capabilities.hasPoisq && fixed != null) found = client.search(fixed, musicFolderId = model.selectedLibraryId)
            results = found
            state = LoadState.Loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            results = SearchResults()
            state = LoadState.Failed
        }
    }
}

/**
 * Поиск. Работает с любым Subsonic-сервером: если ничего не найдено, пробует исправить раскладку («rbyj» → «кино»).
 * Сервер poisq делает это и сам, поэтому для него повторный запрос не понадобится.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val search = screenState { SearchModel(RecentSearches(model.settings)) }
    val field = rememberTextFieldState()
    val keyboard = LocalSoftwareKeyboardController.current
    val list = rememberLazyListState()
    val text = field.text.toString().trim()

    LoadOnce("$text|${model.contentKey}|${model.offline}") { search.run(text) }
    // Прокрутка результатов убирает клавиатуру.
    LaunchedEffect(list.isScrollInProgress) { if (list.isScrollInProgress) keyboard?.hide() }

    Scaffold(topBar = {
        // Не TopSearchBar: свёрнутая панель Material глушит клавиатуру и ждёт отдельного раскрытого экрана, а у нас результаты на этом же.
        Box(Modifier.fillMaxWidth().windowInsetsPadding(SearchBarDefaults.windowInsets).padding(horizontal = 16.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
            Surface(shape = SearchBarDefaults.inputFieldShape, color = SearchBarDefaults.colors().containerColor) {
                SearchBarDefaults.InputField(
                    query = field.text.toString(),
                    onQueryChange = { field.setTextAndPlaceCursorAtEnd(it) },
                    onSearch = { search.recents.add(text); keyboard?.hide() },
                    expanded = false, onExpandedChange = {},
                    placeholder = { Text(stringResource(R.string.artists_albums_songs)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                    trailingIcon = { if (field.text.isNotEmpty()) IconButton({ field.clearText() }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear)) } },
                )
            }
        }
    }) { padding ->
        val results = search.results
        if (text.isEmpty()) {
            RecentsList(search.recents, Modifier.padding(padding)) { field.setTextAndPlaceCursorAtEnd(it) }
        } else if (results.isEmpty) {
            Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                when (search.state) {
                    LoadState.Loading, LoadState.Idle -> LoadingView()
                    LoadState.Failed -> ContentUnavailableView(stringResource(R.string.couldnt_load), R.drawable.ic_wifi_off, description = stringResource(R.string.check_the_connection_to_the_server))
                    LoadState.Loaded -> ContentUnavailableView(stringResource(R.string.no_results_for_x, text), R.drawable.ic_search)
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = padding) {
                if (results.artists.isNotEmpty()) {
                    item { SectionHeader(stringResource(R.string.artists)) }
                    items(results.artists) { a -> ArtistRow(a) { navigator.push(a) } }
                }
                if (results.albums.isNotEmpty()) {
                    item { SectionHeader(stringResource(R.string.albums)) }
                    items(results.albums) { a -> MediaRow(a.coverArt, a.name, a.artist, menu = { open, close -> AlbumMenu(a, open, close) }) { navigator.push(a) } }
                }
                if (results.songs.isNotEmpty()) {
                    item { SectionHeader(stringResource(R.string.songs)) }
                    itemsIndexed(results.songs) { i, s ->
                        PlayableSongRow(s) {
                            search.recents.add(text)
                            model.player?.play(results.songs, startAt = i)
                        }
                    }
                }
            }
        }
    }
}

/** Строка с обложкой, названием и подписью; [menu] открывается долгим нажатием. */
@Composable
fun MediaRow(
    coverId: String?, title: String, subtitle: String?, modifier: Modifier = Modifier,
    menu: (@Composable (Boolean, () -> Unit) -> Unit)? = null, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        ListItem(
            headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = subtitle?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
            leadingContent = { CoverArtView(coverId, 48.dp, radius = 8.dp) },
            trailingContent = trailing,
            modifier = if (menu == null) Modifier.clickable(onClick = onClick) else Modifier.combinedClickable(onClick = onClick, onLongClick = { open = true }),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
        menu?.invoke(open) { open = false }
    }
}

@Composable
fun ArtistRow(artist: Artist, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(artist.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    leadingContent = { CoverArtView(artist.coverArt, 48.dp, radius = 24.dp) },
    modifier = Modifier.clickable(onClick = onClick),
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
)

/** Исполнители песни с id: все, если сервер их прислал, иначе один основной. */
val Song.linkedArtists: List<Artist>
    get() = artists?.takeIf { it.isNotEmpty() } ?: if (artistId != null && artist != null) listOf(Artist(id = artistId!!, name = artist!!)) else emptyList()

/** Подпись исполнителя песни: нажатие открывает его, а если их несколько — меню выбора, как в полноэкранном плеере. */
@Composable
fun SongArtistLinks(song: Song, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyMedium, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    val model = AppModel.shared
    val artists = song.linkedArtists
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Text(
            song.displayArtist ?: artists.joinToString(" · ") { it.name }, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = if (artists.isEmpty()) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.show_artist)) {
                if (artists.size > 1) open = true else model.pendingArtist = artists[0]
            },
        )
        DropdownMenu(open, { open = false }) { for (a in artists) MenuItem(a.name) { open = false; model.pendingArtist = a } }
    }
}

/** Строка песни: нажатие запускает трек, подпись исполнителя открывает его или меню выбора, «⋮» и долгое нажатие — меню. */
@Composable
fun PlayableSongRow(
    song: Song, modifier: Modifier = Modifier, highlighted: Boolean = false, showsMenu: Boolean = true,
    leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null, play: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        ListItem(
            headlineContent = {
                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (highlighted) MaterialTheme.colorScheme.primary else Color.Unspecified)
            },
            supportingContent = if (song.displayArtist.isNullOrEmpty()) null else ({ SongArtistLinks(song) }),
            leadingContent = leading ?: { CoverArtView(song.coverArt, 48.dp, radius = 8.dp) },
            trailingContent = if (trailing == null && !showsMenu) null else ({
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    trailing?.invoke()
                    if (showsMenu) SongMenuButton(song)
                }
            }),
            modifier = if (showsMenu) Modifier.combinedClickable(onClick = play, onLongClick = { open = true }) else Modifier.clickable(onClick = play),
            colors = ListItemDefaults.colors(containerColor = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent),
        )
        if (showsMenu) SongMenu(song, open) { open = false }
    }
}

/** Последние запросы, пока строка поиска пуста. */
@Composable
private fun RecentsList(recents: RecentSearches, modifier: Modifier, onSelect: (String) -> Unit) {
    if (recents.items.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            ContentUnavailableView(stringResource(R.string.search_your_music), R.drawable.ic_search, description = stringResource(R.string.find_artists_albums_and_songs))
        }
        return
    }
    LazyColumn(modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionHeader(stringResource(R.string.recent_searches), Modifier.weight(1f))
                TextButton(recents::clear) { Text(stringResource(R.string.clear)) }
            }
        }
        items(recents.items, key = { it }) { item ->
            ListItem(
                headlineContent = { Text(item, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingContent = { Icon(painterResource(R.drawable.ic_history), contentDescription = null) },
                trailingContent = { IconButton({ recents.remove(item) }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove)) } },
                modifier = Modifier.animateItem().clickable { onSelect(item) },
            )
        }
    }
}

/** Недавние поисковые запросы (на устройстве, до 10 штук). */
class RecentSearches(private val defaults: SharedPreferences) {
    var items by mutableStateOf(defaults.getString(KEY, null)?.lines().orEmpty().filter { it.isNotEmpty() })
        private set

    fun add(text: String) {
        val t = text.trim()
        if (t.length <= 1) return
        items = (listOf(t) + items.filterNot { it.equals(t, ignoreCase = true) }).take(10)
        save()
    }
    fun remove(item: String) { items = items - item; save() }
    fun clear() { items = emptyList(); save() }
    private fun save() = defaults.edit { putString(KEY, items.joinToString("\n")) }

    private companion object { const val KEY = "recentSearches" }
}
