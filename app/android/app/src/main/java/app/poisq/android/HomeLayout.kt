package app.poisq.android

import android.content.SharedPreferences
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Чип-источник над карточкой плеера: нажатие сразу включает музыку. Состав и порядок настраиваются отдельно от блоков. */
enum class HomeQuickAction(@StringRes val title: Int, @DrawableRes val icon: Int) {
    Flow(R.string.flow, R.drawable.ic_all_inclusive),
    ShuffleAll(R.string.shuffle_library, R.drawable.ic_shuffle),
    Downloads(R.string.downloaded, R.drawable.ic_download_for_offline_filled),
    FavoriteSongs(R.string.loved, R.drawable.ic_favorite_filled),
    Newest(R.string.new_label, R.drawable.ic_auto_awesome),
    RandomAlbum(R.string.random_album, R.drawable.ic_album),
}

/** Блок главной, который можно скрыть или переставить. [albumListType] — тип списка в getAlbumList2; null — блок не из альбомов. */
enum class HomeItem(@StringRes val title: Int, @DrawableRes val icon: Int, val albumListType: String? = null) {
    QuickPicks(R.string.quick_picks, R.drawable.ic_music_note),
    QuickActions(R.string.sources, R.drawable.ic_grid_view),
    UpNext(R.string.continue_label, R.drawable.ic_play_circle),
    Stations(R.string.stations, R.drawable.ic_sensors),
    RecentSongs(R.string.recent_tracks, R.drawable.ic_history),
    NewSongs(R.string.new_in_library, R.drawable.ic_auto_awesome),
    Rediscover(R.string.havent_heard_in_a_while, R.drawable.ic_replay),
    Pinned(R.string.quick_access, R.drawable.ic_keep),
    Recent(R.string.recently_played, R.drawable.ic_album, "recent"),
    Newest(R.string.recently_added, R.drawable.ic_album, "newest"),
    Frequent(R.string.most_played, R.drawable.ic_album, "frequent"),
    Favorites(R.string.favorite_albums, R.drawable.ic_favorite_filled, "starred"),
    Random(R.string.discover, R.drawable.ic_album, "random"),
    Playlists(R.string.tab_playlists, R.drawable.ic_queue_music),
    FavoriteSongs(R.string.favorite_songs, R.drawable.ic_favorite_filled),
    FavoriteArtists(R.string.favorite_artists, R.drawable.ic_favorite_filled);

    /** Включено по умолчанию. «Избранное» по умолчанию скрыто, чтобы главная не была пустой полкой у новых серверов. */
    val defaultVisible: Boolean get() = this !in listOf(Favorites, Playlists, FavoriteSongs, FavoriteArtists)
}

/** Порядок и видимость блоков главной. Хранится на устройстве, общий для всех серверов. */
class HomeLayout(private val defaults: SharedPreferences) {
    @Serializable
    data class Entry(val item: HomeItem, val isVisible: Boolean)

    @Serializable
    data class QuickActionEntry(val item: HomeQuickAction, val isVisible: Boolean)

    var entries by mutableStateOf(loadEntries())
        private set
    var quickActionEntries by mutableStateOf(loadQuickActions())
        private set

    private var pinsState by mutableStateOf(defaults.getBoolean("quickAccessShowsPins", true))
    var quickAccessShowsPins: Boolean
        get() = pinsState
        set(value) { pinsState = value; defaults.edit { putBoolean("quickAccessShowsPins", value) } }

    private var recentState by mutableStateOf(defaults.getBoolean("quickAccessShowsRecent", true))
    var quickAccessShowsRecent: Boolean
        get() = recentState
        set(value) { recentState = value; defaults.edit { putBoolean("quickAccessShowsRecent", value) } }

    private var limitState by mutableStateOf(defaults.getInt("quickAccessLimit", 4).takeIf { it in listOf(2, 4, 6) } ?: 4)
    var quickAccessLimit: Int
        get() = limitState
        set(value) { limitState = value; defaults.edit { putInt("quickAccessLimit", value) } }

    private var recentLimitState by mutableStateOf(defaults.getInt("recentlyPlayedLimit", 6).takeIf { it in 1..6 } ?: 6)
    var recentlyPlayedLimit: Int
        get() = recentLimitState
        set(value) { recentLimitState = value; defaults.edit { putInt("recentlyPlayedLimit", value) } }

    val visible: List<HomeItem> get() = entries.filter { it.isVisible }.map { it.item }
    val visibleQuickActions: List<HomeQuickAction> get() = quickActionEntries.filter { it.isVisible }.map { it.item }

    fun move(from: Int, to: Int) { entries = entries.moved(from, to); save() }
    fun setVisible(item: HomeItem, value: Boolean) {
        entries = entries.map { if (it.item == item) it.copy(isVisible = value) else it }
        save()
    }

    fun moveQuickActions(from: Int, to: Int) { quickActionEntries = quickActionEntries.moved(from, to); saveQuickActions() }
    fun setQuickActionVisible(item: HomeQuickAction, value: Boolean) {
        quickActionEntries = quickActionEntries.map { if (it.item == item) it.copy(isVisible = value) else it }
        saveQuickActions()
    }

    fun reset() {
        entries = defaultEntries
        quickAccessShowsPins = true
        quickAccessShowsRecent = true
        quickAccessLimit = 4
        recentlyPlayedLimit = 6
        quickActionEntries = defaultQuickActions
        save()
        saveQuickActions()
    }

    val isDefault: Boolean
        get() = entries == defaultEntries && quickAccessShowsPins && quickAccessShowsRecent && quickAccessLimit == 4 &&
            recentlyPlayedLimit == 6 && quickActionEntries == defaultQuickActions

    // Новые блоки из будущих версий добавляются в конец, исчезнувшие — отбрасываются.
    private fun loadEntries(): List<Entry> {
        val known = decode<Entry>(KEY)
        return known + defaultEntries.filter { d -> known.none { it.item == d.item } }
    }

    private fun loadQuickActions(): List<QuickActionEntry> {
        val known = decode<QuickActionEntry>(QUICK_ACTIONS_KEY)
        return known + defaultQuickActions.filter { d -> known.none { it.item == d.item } }
    }

    /** По одной записи: неизвестный блок не должен сбрасывать всю настройку. */
    private inline fun <reified T> decode(key: String): List<T> {
        val array = defaults.getString(key, null)
            ?.let { runCatching { AppFiles.json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonArray }.getOrNull() } ?: return emptyList()
        return array.mapNotNull { runCatching { AppFiles.json.decodeFromJsonElement(kotlinx.serialization.serializer<T>(), it) }.getOrNull() }.distinct()
    }

    private fun save() = defaults.edit { putString(KEY, AppFiles.json.encodeToString(entries)) }
    private fun saveQuickActions() = defaults.edit { putString(QUICK_ACTIONS_KEY, AppFiles.json.encodeToString(quickActionEntries)) }

    private companion object {
        const val KEY = "homeLayout"
        const val QUICK_ACTIONS_KEY = "homeQuickActions"
        val defaultEntries = HomeItem.entries.map { Entry(it, it.defaultVisible) }
        val defaultQuickActions = HomeQuickAction.entries.map { QuickActionEntry(it, true) }
    }
}
