package app.poisq.android.intents

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import app.poisq.android.MainActivity
import app.poisq.android.R
import app.poisq.android.widgets.DeepLink
import app.poisq.core.Playlist

/**
 * Быстрые команды: ярлыки на иконке приложения (на iOS — команды Siri). Пауза, следующий и предыдущий трек и избранное
 * на Android уже есть у ассистента и в шторке через MediaSession.
 */
object PoisqShortcuts {
    const val ACTION_SHUFFLE = "app.poisq.android.SHUFFLE"
    const val ACTION_PLAY = "app.poisq.android.PLAY"

    /** Лаунчер показывает около четырёх ярлыков: случайные песни и первые плейлисты. */
    private const val MAX_PLAYLISTS = 3

    fun publish(context: Context, playlists: List<Playlist>) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val random = shortcut(context, "shuffle", context.getString(R.string.random_songs), R.drawable.ic_shortcut_shuffle, Intent(ACTION_SHUFFLE, null, context, MainActivity::class.java))
        val lists = playlists.filter { it.name.isNotBlank() }.take(MAX_PLAYLISTS).map {
            shortcut(context, "playlist-${it.id}", it.name, R.drawable.ic_shortcut_playlist, Intent(ACTION_PLAY, DeepLink.url("playlist", it.id, it.name), context, MainActivity::class.java))
        }
        // Система ограничивает частоту обновлений из фона: не вышло — останутся прежние до следующего раза.
        runCatching { manager.dynamicShortcuts = (listOf(random) + lists).take(manager.maxShortcutCountPerActivity) }
    }

    fun clear(context: Context) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        manager.removeAllDynamicShortcuts()
        // Закреплённые на экране ярлыки удалить нельзя, только выключить.
        runCatching { manager.disableShortcuts(manager.pinnedShortcuts.map { it.id }.filter { it.startsWith("playlist-") }) }
    }

    private fun shortcut(context: Context, id: String, label: String, @DrawableRes icon: Int, intent: Intent) =
        ShortcutInfo.Builder(context, id).setShortLabel(label.take(40)).setIcon(Icon.createWithResource(context, icon)).setIntent(intent).build()

    /** Команда из ярлыка или от ассистента. false — это не команда. */
    fun handle(intent: Intent): Boolean {
        when (intent.action) {
            ACTION_SHUFFLE -> SystemIntegration.playRandomSongs()
            ACTION_PLAY -> (intent.data?.let(DeepLink::parse) as? DeepLink.Target.Playlist)?.let { SystemIntegration.playPlaylist(it.id) }
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> SystemIntegration.playSearch(intent.getStringExtra(SearchManager.QUERY).orEmpty().take(200))
            else -> return false
        }
        return true
    }
}
