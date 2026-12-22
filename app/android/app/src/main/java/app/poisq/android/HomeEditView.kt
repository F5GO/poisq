package app.poisq.android

import androidx.annotation.DrawableRes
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
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.draw.alpha

/** «Настроить главную»: порядок блоков и их видимость. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeEditView() {
    val layout = AppModel.shared.homeLayout
    val navigator = LocalNavigator.current
    var songsMode by remember { AppStorage.flag("homeSongsMode", false) }
    var songsSort by remember { AppStorage.choice("homeSongsSort", SongsOrder.entries, SongsOrder.Random) }
    val list = rememberLazyListState()
    fun move(from: Any, to: Any): Boolean {
        val a = layout.entries.indexOfFirst { it.item == from }
        val b = layout.entries.indexOfFirst { it.item == to }
        if (a < 0 || b < 0) return false
        layout.move(a, b)
        return true
    }
    val reorder = rememberReorderState(list, onMove = ::move)

    TitledScreen(stringResource(R.string.customize_home)) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding) {
            item(key = "mode") {
                SectionHeader(stringResource(R.string.display_mode))
                SwitchRow(stringResource(R.string.songs_mode), songsMode, R.drawable.ic_queue_music) { songsMode = it }
                if (songsMode) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    SongsOrder.entries.forEachIndexed { i, o ->
                        SegmentedButton(o == songsSort, { songsSort = o }, SegmentedButtonDefaults.itemShape(i, SongsOrder.entries.size)) { Text(stringResource(o.title), maxLines = 1) }
                    }
                }
                SectionFooter(stringResource(R.string.home_shows_only_an_endless_list_of))
                SectionHeader(stringResource(R.string.sections))
            }
            itemsIndexed(layout.entries, key = { _, e -> e.item }) { i, entry ->
                VisibilityRow(reorder, entry.item, entry.item.title, entry.item.icon, entry.isVisible, { layout.setVisible(entry.item, !entry.isVisible) }) { step -> layout.move(i, i + step) }
            }
            item(key = "more") {
                SectionHeader(stringResource(R.string.quick_actions))
                SettingRow(stringResource(R.string.configure_quick_actions), icon = R.drawable.ic_grid_view) { navigator.push(SettingsRoute.QuickActions) }
                SectionHeader(stringResource(R.string.quick_access))
                SettingRow(stringResource(R.string.configure_quick_access), icon = R.drawable.ic_keep) { navigator.push(SettingsRoute.QuickAccess) }
                SectionHeader(stringResource(R.string.recently_played))
                ChoiceRow(stringResource(R.string.number_of_items), (1..6).toList(), layout.recentlyPlayedLimit, label = { "$it" }) { layout.recentlyPlayedLimit = it }
                if (!layout.isDefault) SettingRow(stringResource(R.string.reset_to_default), icon = R.drawable.ic_restart_alt, destructive = true) { layout.reset() }
            }
        }
    }
}

/** Строка с ручкой перестановки и «глазом»: показать или скрыть. */
@Composable
private fun LazyItemScope.VisibilityRow(reorder: ReorderState, key: Any, title: Int, @DrawableRes icon: Int, visible: Boolean, onToggle: () -> Unit, onStep: (Int) -> Unit) {
    val haptic = rememberHaptic()
    val dim = if (visible) 1f else 0.38f                       // прозрачность выключенного содержимого по Material 3
    ListItem(
        modifier = reorderable(reorder, key),
        leadingContent = { Icon(painterResource(icon), contentDescription = null, Modifier.alpha(dim)) },
        headlineContent = { Text(stringResource(title), Modifier.alpha(dim)) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ haptic(Haptic.Selection); onToggle() }) {
                    AnimatedContent(visible, label = "eye") { Icon(painterResource(if (it) R.drawable.ic_visibility else R.drawable.ic_visibility_off), stringResource(if (it) R.string.hide else R.string.show)) }
                }
                DragHandle(reorder, key, onStep = onStep)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickAccessEditView() {
    val model = AppModel.shared
    val layout = model.homeLayout
    val list = rememberLazyListState()
    fun move(from: Any, to: Any): Boolean {
        val a = model.pins.pins.indexOfFirst { it.id == from }
        val b = model.pins.pins.indexOfFirst { it.id == to }
        if (a < 0 || b < 0) return false
        model.pins.move(a, b)
        return true
    }
    val reorder = rememberReorderState(list, onMove = ::move)
    TitledScreen(stringResource(R.string.quick_access)) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding) {
            item(key = "content") {
                SectionHeader(stringResource(R.string.content))
                SwitchRow(stringResource(R.string.pinned_items), layout.quickAccessShowsPins, R.drawable.ic_keep) { layout.quickAccessShowsPins = it }
                SwitchRow(stringResource(R.string.recently_played_albums), layout.quickAccessShowsRecent, R.drawable.ic_history) { layout.quickAccessShowsRecent = it }
                SectionHeader(stringResource(R.string.number_of_cards))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    listOf(2, 4, 6).forEachIndexed { i, n -> SegmentedButton(n == layout.quickAccessLimit, { layout.quickAccessLimit = n }, SegmentedButtonDefaults.itemShape(i, 3)) { Text("$n") } }
                }
                if (layout.quickAccessShowsPins) SectionHeader(stringResource(R.string.pinned_items))
            }
            if (!layout.quickAccessShowsPins) return@LazyColumn
            if (model.pins.pins.isEmpty()) item(key = "empty") { SectionFooter(stringResource(R.string.pin_albums_and_playlists_from_their_menus)) }
            itemsIndexed(model.pins.pins, key = { _, p -> p.id }) { i, pin ->
                Box(reorderable(reorder, pin.id)) {
                    SwipeToDelete({ model.pins.pins.indexOfFirst { it.id == pin.id }.let { if (it >= 0) model.pins.remove(it) } }, enabled = reorder.draggedKey == null) {
                        MediaRow(
                            pin.album?.coverArt ?: pin.playlist?.coverArt, pin.album?.name ?: pin.playlist?.name.orEmpty(), stringResource(if (pin.album != null) R.string.album else R.string.playlist),
                            trailing = { DragHandle(reorder, pin.id) { step -> model.pins.move(i, i + step) } },
                        ) {}
                    }
                }
            }
        }
    }
}

@Composable
fun QuickActionsEditView() {
    val layout = AppModel.shared.homeLayout
    val list = rememberLazyListState()
    fun move(from: Any, to: Any): Boolean {
        val a = layout.quickActionEntries.indexOfFirst { it.item == from }
        val b = layout.quickActionEntries.indexOfFirst { it.item == to }
        if (a < 0 || b < 0) return false
        layout.moveQuickActions(a, b)
        return true
    }
    val reorder = rememberReorderState(list, onMove = ::move)
    TitledScreen(stringResource(R.string.quick_actions)) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding) {
            itemsIndexed(layout.quickActionEntries, key = { _, e -> e.item }) { i, entry ->
                VisibilityRow(reorder, entry.item, entry.item.title, entry.item.icon, entry.isVisible, { layout.setQuickActionVisible(entry.item, !entry.isVisible) }) { step -> layout.moveQuickActions(i, i + step) }
            }
            item(key = "footer") { SectionFooter(stringResource(R.string.choose_which_actions_appear_on_home_and)) }
        }
    }
}
