package app.poisq.android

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
import app.poisq.core.Song
import app.poisq.playback.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.Collator

/** Порядок списка песен на главной. */
enum class SongsOrder(@StringRes val title: Int) { Random(R.string.random), Az(R.string.a_to_z), Za(R.string.z_to_a) }

/** Список песен и его подгрузка. Отдельный объект, чтобы очередь плеера могла просить у него продолжение. */
class SongsFeedModel {
    var songs by mutableStateOf<List<Song>>(emptyList())
    var finished by mutableStateOf(false)
    var failed by mutableStateOf(false)
    private var seen = HashSet<String>()
    private var loading = false
    /** Номер загрузки: ответ для прежнего порядка или медиатеки в новый список не попадает. */
    private var generation = 0
    /** Сколько песен списка уже отдано в очередь плеера. */
    private var queuedUpTo = 0

    fun reset() { songs = emptyList(); seen = HashSet(); finished = false; failed = false; queuedUpTo = 0; loading = false; generation += 1 }

    /** Случайная партия без повторов. Когда сервер несколько раз подряд не отдаёт ничего нового — песни кончились. */
    suspend fun loadMore(app: AppModel, order: SongsOrder) {
        if (loading || finished) return
        loading = true
        val current = generation
        try {
            when {
                app.offline -> {                                  // без сети — загруженное, один раз
                    songs = sorted(app.downloadedSongs, order)
                    finished = true
                }
                order == SongsOrder.Random -> loadRandom(app, current)
                else -> loadAll(app, order, current)
            }
        } finally {
            if (current == generation) loading = false
        }
    }

    /** По алфавиту: нужна вся медиатека, порядок сервера не гарантирован. */
    private suspend fun loadAll(app: AppModel, order: SongsOrder, current: Int) {
        val client = app.client ?: return
        val all = ArrayList<Song>()
        val ok = try {
            while (all.size < 30_000) {
                val page = client.allSongs(all.size, 500, app.selectedLibraryId)
                all += page
                if (page.size < 500) break
            }
            true
        } catch (e: CancellationException) {
            throw e                                               // прерванная загрузка — не полный список: продолжим, когда экран откроют снова
        } catch (_: Exception) {
            false
        }
        if (current != generation) return
        failed = !ok
        songs = sorted(all, order)
        finished = true
    }

    private suspend fun loadRandom(app: AppModel, current: Int) {
        val fresh = ArrayList<Song>()
        var misses = 0
        try {
            while (fresh.size < 20 && misses < 3) {
                val client = app.client ?: return
                val got = client.randomSongs(count = BATCH, musicFolderId = app.selectedLibraryId)
                if (current != generation) return
                val new = got.filter { seen.add(it.id) }
                fresh += new
                misses = if (new.isEmpty()) misses + 1 else 0
                failed = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (current != generation) return
            failed = true
            if (songs.isEmpty() && fresh.isEmpty()) finished = true
        } finally {
            // Уход с экрана прерывает подгрузку, но уже полученное не теряем: повторно сервер эти песни не покажет (они в seen).
            if (current == generation) songs = songs + fresh
        }
        if (misses >= 3) finished = true
    }

    /** Запуск с песни [index]: в очередь уходит порция списка, дальше плеер просит продолжение у [next]. */
    fun start(index: Int, player: Player, app: AppModel, order: SongsOrder) {
        val first = songs.drop(index).take(100)
        queuedUpTo = index + first.size
        val current = generation
        player.play(first) { if (current == generation) next(app, order) else emptyList() }
    }

    /** Следующая порция списка для очереди: при необходимости подгружаем ещё. Пусто — список кончился. */
    private suspend fun next(app: AppModel, order: SongsOrder): List<Song> {
        if (queuedUpTo >= songs.size && !finished) loadMore(app, order)
        val part = songs.drop(queuedUpTo).take(100)
        queuedUpTo += part.size
        return part
    }

    companion object {
        private const val BATCH = 60

        fun sorted(list: List<Song>, order: SongsOrder): List<Song> {
            val collator = Collator.getInstance()
            val byTitle = Comparator<Song> { a, b -> collator.compare(a.title, b.title) }
            return when (order) {
                SongsOrder.Random -> list.shuffled()
                SongsOrder.Az -> list.sortedWith(byTitle)
                SongsOrder.Za -> list.sortedWith(byTitle.reversed())
            }
        }
    }
}

/** Режим «Песни» на главной: только список песен. Прокручиваем вниз — подгружаются новые, пока не кончатся. */
@Composable
fun rememberSongsFeed(list: LazyListState, enabled: Boolean): SongsFeedModel {
    val model = AppModel.shared
    val order = AppStorage.choice("homeSongsSort", SongsOrder.entries, SongsOrder.Random).value
    val feed = screenState { SongsFeedModel() }
    if (enabled) {
        LoadOnce("${model.contentKey}|${model.offline}|$order") { feed.reset(); feed.loadMore(model, order) }
        LaunchedEffect(list, order) {
            snapshotFlow { list.layoutInfo.let { (it.visibleItemsInfo.lastOrNull()?.index ?: 0) >= it.totalItemsCount - 12 } to feed.songs.size }
                .collect { (near, size) -> if (near && size > 0) feed.loadMore(model, order) }
        }
    }
    return feed
}

fun LazyListScope.songsFeed(feed: SongsFeedModel) {
    val model = AppModel.shared
    itemsIndexed(feed.songs) { index, song ->
        PlayableSongRow(song, highlighted = model.player?.current?.id == song.id) {
            val order = AppStorage.choice("homeSongsSort", SongsOrder.entries, SongsOrder.Random).value
            model.player?.let { feed.start(index, it, model, order) }
        }
    }
    item {
        val scope = rememberCoroutineScope()
        when {
            feed.failed && feed.songs.isEmpty() -> LoadFailedView {
                val order = AppStorage.choice("homeSongsSort", SongsOrder.entries, SongsOrder.Random).value
                feed.reset(); scope.launch { feed.loadMore(model, order) }
            }
            feed.finished && feed.songs.isEmpty() -> ContentUnavailableView(stringResource(R.string.no_songs), R.drawable.ic_music_note)
            feed.finished -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.thats_everything), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LoadingView(Modifier.fillMaxWidth().height(96.dp))
        }
    }
}
