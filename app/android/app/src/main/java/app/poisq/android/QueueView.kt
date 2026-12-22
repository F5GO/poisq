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
import app.poisq.core.Song
import app.poisq.playback.Player
import app.poisq.playback.RepeatMode

/** Отдельный экран очереди, открываемый с карточки «Продолжить» на главной. */
@Composable
fun QueueView(player: Player) {
    val list = rememberLazyListState()
    val sections = rememberQueueSections(player, list)
    TitledScreen(stringResource(R.string.queue)) { padding -> LazyColumn(Modifier.fillMaxSize(), list, padding) { queueSections(sections) } }
}

/**
 * Очередь под основным экраном плеера: «Далее» и автоподборка. Держит снимок очереди на момент открытия:
 * после выбора трека расположение строк сохраняется, чтобы пользователь видел выбранный трек там, где нажал его.
 */
class QueueSections(val player: Player) {
    class Row(val key: String, val song: Song)

    internal lateinit var reorder: ReorderState
    var editing by mutableStateOf(false)
    private var displayed by mutableStateOf(rows(player.queue))
    private var displayedAutoIds by mutableStateOf(player.autoIds - setOfNotNull(player.current?.id))

    val manual by derivedStateOf { displayed.filter { it.song.id !in displayedAutoIds } }
    val auto by derivedStateOf { displayed.filter { it.song.id in displayedAutoIds } }

    private fun rows(songs: List<Song>): List<Row> = songs.uniqueKeys { it.id }.zip(songs) { key, song -> Row(key, song) }

    fun refresh() {
        displayed = rows(player.queue)
        displayedAutoIds = player.autoIds - setOfNotNull(player.current?.id)
    }

    /** Автоподборка может дополнить очередь, пока экран открыт. Добавляем новые строки в конец, но не удаляем старые и не меняем их позиции. */
    fun merge() {
        val shown = displayed.mapTo(HashSet()) { it.song.id }
        displayed = rows(displayed.map { it.song } + player.queue.filter { it.id !in shown })
        displayedAutoIds = displayedAutoIds + (player.autoIds - shown)
    }

    fun currentChanged() { if (displayed.none { it.song.id == player.current?.id }) refresh() }

    fun select(song: Song) {
        if (song == player.current) return
        val wasLast = displayed.lastOrNull()?.song == song
        val index = player.upcoming.indexOf(song)
        if (index >= 0) player.jump(index) else player.play(displayed.map { it.song }, startAt = displayed.indexOfFirst { it.song == song }.coerceAtLeast(0))
        if (wasLast) refresh()
    }

    fun remove(row: Row) {
        if (row.song == player.current) return
        val index = player.upcoming.indexOf(row.song)
        if (index >= 0) player.removeUpcoming(setOf(index))
        displayed = displayed.filter { it.key != row.key }
    }

    /** В режиме правки снимок всегда начинается с текущего трека, дальше строки идут в порядке очереди. */
    fun move(from: Any, to: Any): Boolean {
        val rows = manual
        val a = rows.indexOfFirst { "m:" + it.key == from }
        val b = rows.indexOfFirst { "m:" + it.key == to }
        if (a < 0 || b < 0 || rows[a].song == player.current || rows[b].song == player.current) return false
        val source = player.upcoming.indexOf(rows[a].song)
        val target = player.upcoming.indexOf(rows[b].song)
        if (source < 0 || target < 0) return false
        player.moveUpcoming(setOf(source), if (target > source) target + 1 else target)
        displayed = rows.moved(a, b) + auto
        return true
    }
}

@Composable
fun rememberQueueSections(player: Player, list: LazyListState): QueueSections {
    val sections = remember(player) { QueueSections(player) }
    sections.reorder = rememberReorderState(list, onMove = sections::move)
    LaunchedEffect(sections, sections.editing) { if (sections.editing) sections.refresh() }
    LaunchedEffect(sections, player.current?.id) { sections.currentChanged() }
    LaunchedEffect(sections, player.queue) { sections.merge() }
    return sections
}

fun LazyListScope.queueSections(q: QueueSections) {
    val player = q.player
    item(key = "modes") { QueueModes(q) }
    if (q.manual.isNotEmpty()) {
        item(key = "manual") { HomeSectionHeader(stringResource(R.string.queue)) }
        itemsIndexed(q.manual, key = { _, r -> "m:" + r.key }) { i, row -> QueueRow(q, row, movable = true, position = i) }
    }
    item(key = "auto") {
        HomeSectionHeader(stringResource(R.string.autoplay), stringResource(if (player.autoplay) R.string.similar_tracks else R.string.off)) {
            if (player.autoplay) IconButton({ player.refreshMix() }) { Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh)) }
        }
    }
    if (player.autoplay) {
        itemsIndexed(q.auto, key = { _, r -> "a:" + r.key }) { i, row -> QueueRow(q, row, movable = false, position = i) }
        if (q.auto.isEmpty()) item(key = "empty") {
            if (player.mixLoading) ListItem(headlineContent = { Text(stringResource(R.string.finding_similar_tracks)) }, leadingContent = { CircularProgressIndicator(Modifier.size(24.dp)) }, colors = clear)
            else SectionFooter(stringResource(R.string.nothing_found_tap_refresh_to_try_again))
        }
    }
}

private val clear @Composable get() = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent)

@Composable
private fun LazyItemScope.QueueRow(q: QueueSections, row: QueueSections.Row, movable: Boolean, position: Int) {
    val player = q.player
    val current = row.song == player.current
    val key = (if (movable) "m:" else "a:") + row.key
    Box(reorderable(q.reorder, key)) {
        SwipeToDelete({ q.remove(row) }, enabled = !current && q.reorder.draggedKey == null) {
            PlayableSongRow(
                row.song, highlighted = current, showsMenu = !q.editing,
                trailing = if (current) ({
                    Icon(painterResource(if (player.isPlaying) R.drawable.ic_equalizer else R.drawable.ic_pause_filled), stringResource(R.string.now_playing), tint = MaterialTheme.colorScheme.primary)
                }) else if (q.editing && movable) ({
                    DragHandle(q.reorder, key) { step -> q.manual.getOrNull(position + step)?.let { q.move(key, "m:" + it.key) } }
                }) else null,
            ) { q.select(row.song) }
        }
    }
}

/** Режимы очереди: вперемешку, повтор, автоподборка (∞) и правка списка. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QueueModes(q: QueueSections) {
    val player = q.player
    val haptic = rememberHaptic()
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable
        fun Mode(icon: Int, on: Boolean, label: String, action: () -> Unit) = ToggleButton(on, { haptic(Haptic.Selection); action() }, Modifier.weight(1f)) { Icon(painterResource(icon), label) }
        Mode(R.drawable.ic_shuffle, player.shuffleOn, stringResource(R.string.shuffle)) { player.toggleShuffle(); q.refresh() }
        Mode(if (player.repeatMode == RepeatMode.One) R.drawable.ic_repeat_one else R.drawable.ic_repeat, player.repeatMode != RepeatMode.Off, stringResource(R.string.repeat), player::cycleRepeat)
        Mode(R.drawable.ic_all_inclusive, player.autoplay, stringResource(R.string.autoplay)) { player.autoplay = !player.autoplay }
        Mode(if (q.editing) R.drawable.ic_check else R.drawable.ic_swap_vert, q.editing, stringResource(R.string.edit_queue)) { q.editing = !q.editing }
    }
}
