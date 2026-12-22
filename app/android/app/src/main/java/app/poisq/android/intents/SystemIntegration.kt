package app.poisq.android.intents

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import app.poisq.android.AppModel
import app.poisq.android.widgets.DeepLink
import app.poisq.android.widgets.NowPlayingWidget
import app.poisq.android.widgets.NowPlayingWidgetReceiver
import app.poisq.android.widgets.PlaybackCommand
import app.poisq.android.widgets.PoisqShared
import app.poisq.android.widgets.RecentAlbumsWidget
import app.poisq.android.widgets.RecentAlbumsWidgetReceiver
import app.poisq.android.widgets.SharedAlbum
import app.poisq.android.widgets.SharedStore
import app.poisq.android.widgets.SharedTrack
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Playlist
import app.poisq.core.SubsonicClient
import app.poisq.playback.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Системная интеграция: виджеты, поиск системы, ярлыки, переход по ссылкам.
 * Следит за [AppModel] и ничего не знает о прослушиваниях: в поиск попадает только каталог.
 */
object SystemIntegration {
    private val model get() = AppModel.shared
    private lateinit var context: Context
    private val index by lazy { CatalogIndex(context) }
    private var catalogTask: Job? = null
    private var catalogKey: String? = null          // для какого сервера/медиатеки каталог уже обновлён
    private var lastCatalogAt = 0L
    private var lastTrack: SharedTrack? = null
    private var wasSignedIn = false
    private var lastSpotlightSignature: String? = null

    @OptIn(FlowPreview::class)
    fun start(context: Context) {
        this.context = context
        lastTrack = SharedStore.track.value
        wasSignedIn = SharedStore.recentAlbums.value.isNotEmpty()
        model.scope.launch { publishPreviews() }
        model.scope.launch {
            snapshotFlow {
                val p = model.player
                listOf(model.contentKey, model.playlistsVersion, model.offline, p, p?.current, p?.isPlaying, p?.isActive, p?.isLoading)
            }.debounce(250).collect { refresh() }      // смена трека и состояния приходит пачкой
        }
    }

    /** Вид виджетов в списке лаунчера (Android 15+). Система разрешает менять его редко, поэтому один раз на версию приложения и язык. */
    private suspend fun publishPreviews() {
        if (Build.VERSION.SDK_INT < 35) return
        val key = "${context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode}|${context.resources.configuration.locales[0].toLanguageTag()}"
        if (model.settings.getString("widgetPreviews", null) == key) return
        quietly {
            val manager = GlanceAppWidgetManager(context)
            val done = listOf(NowPlayingWidgetReceiver::class, RecentAlbumsWidgetReceiver::class).all { manager.setWidgetPreviews(it) == GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS }
            if (done) model.settings.edit().putString("widgetPreviews", key).apply()
        }
    }

    // Команды (виджеты, ярлыки, ассистент)

    /** Процесс могли поднять только ради команды: ждём, пока восстановятся вход и очередь. */
    private suspend fun player(ready: (Player) -> Boolean = { true }): Player? =
        withTimeoutOrNull(8000) { snapshotFlow { model.player?.takeIf(ready) }.filterNotNull().first() }

    suspend fun perform(command: PlaybackCommand) = withContext(Dispatchers.Main.immediate) {
        val player = player { it.isActive } ?: return@withContext
        when (command) {
            PlaybackCommand.Toggle -> player.togglePlayPause()
            PlaybackCommand.Next -> player.next()
            PlaybackCommand.Previous -> player.previous()
        }
    }

    fun playRandomSongs() { model.scope.launch { player()?.shuffleLibrary() } }

    fun playPlaylist(id: String) {
        model.scope.launch {
            val player = player() ?: return@launch
            quietly { model.client?.playlist(id)?.second }?.takeIf { it.isNotEmpty() }?.let { player.play(it) }
        }
    }

    fun playSearch(query: String) {
        model.scope.launch {
            val player = player() ?: return@launch
            if (query.isBlank()) return@launch player.shuffleLibrary()
            quietly { model.client?.search(query)?.songs }?.takeIf { it.isNotEmpty() }?.let { player.play(it) }
        }
    }

    // Наблюдение

    private suspend fun refresh() {
        if (!model.isSignedIn) return signedOut()
        wasSignedIn = true
        publishNowPlaying()
        refreshCatalogIfNeeded()
    }

    // Сейчас играет: виджет

    private suspend fun publishNowPlaying() {
        val player = model.player
        val song = player?.current
        val track = if (player == null || song == null || !(player.isActive || player.isLoading)) null
        else SharedTrack(song.title, song.artist.orEmpty(), song.albumId, song.album, player.isPlaying, saveCover(song.coverArt))
        if (track == lastTrack) return
        lastTrack = track
        withContext(Dispatchers.IO) { SharedStore.write(track) }
        NowPlayingWidget().updateAll(context)
    }

    // Обложки для виджетов

    private fun coverFileName(id: String) = "c_" + id.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("").take(120) + ".jpg"

    private suspend fun saveCover(id: String?): String? {
        val name = coverFileName(id ?: return null)
        val file = PoisqShared.coverFile(name) ?: return null
        if (withContext(Dispatchers.IO) { file.exists() }) return name
        val image = model.coverImage(id, 300) ?: return null
        return withContext(Dispatchers.IO) {
            val partial = File(file.parentFile, "$name.part")
            val saved = runCatching { partial.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 80, it) } }.getOrDefault(false) && partial.renameTo(file)
            if (!saved) partial.delete()
            name.takeIf { saved }
        }
    }

    private suspend fun pruneCovers(keeping: Set<String>) = withContext(Dispatchers.IO) {
        PoisqShared.coversDirectory.listFiles()?.forEach { if (it.name !in keeping) it.delete() }
    }

    // Каталог: недавние альбомы, ярлыки и поиск системы

    private fun refreshCatalogIfNeeded() {
        val client = model.client
        if (model.offline || client == null) return
        val key = "${model.contentKey}|${model.playlistsVersion}"
        val now = SystemClock.elapsedRealtime()
        if (key == catalogKey && now - lastCatalogAt <= TimeUnit.HOURS.toMillis(6)) return
        catalogKey = key
        lastCatalogAt = now
        val library = model.selectedLibraryId
        catalogTask?.cancel()
        catalogTask = model.scope.launch {
            val (albums, lists) = coroutineScope {
                val recent = async { quietly { client.albumList("newest", size = 12, musicFolderId = library) } }
                val playlists = async { quietly { client.playlists() } }
                recent.await() to playlists.await()
            }
            // Сервер не ответил: прежние альбомы виджета и индекс остаются, попробуем при следующем обновлении.
            if (albums == null || lists == null) { if (catalogKey == key) catalogKey = null; return@launch }
            publishRecent(albums)
            PoisqShortcuts.publish(context, lists)
            indexSpotlight(client, library, lists)
        }
    }

    private suspend fun publishRecent(albums: List<Album>) {
        val out = albums.map { SharedAlbum(it.id, it.name, it.artist, saveCover(it.coverArt)) }
        withContext(Dispatchers.IO) { SharedStore.write(out) }
        pruneCovers((out.map { it.coverFile } + lastTrack?.coverFile).filterNotNull().toSet())
        RecentAlbumsWidget().updateAll(context)
    }

    private suspend fun indexSpotlight(client: SubsonicClient, library: String?, playlists: List<Playlist>) {
        // Неполный ответ не индексируем: иначе уже найденное пропало бы из поиска до следующего обновления каталога.
        val artists = quietly { client.artists(library) } ?: return
        // По алфавиту, а не по частоте прослушивания: в индекс не попадает ничего о том, что слушает человек.
        val albums = ArrayList<Album>()
        for (page in 0 until 4) {
            val chunk = quietly { client.albumList("alphabeticalByName", size = 500, offset = page * 500, musicFolderId = library) } ?: return
            albums += chunk
            if (chunk.size < 500) break
        }
        val signature = "${model.activeId ?: ""}|${artists.size}|${albums.size}|${playlists.size}|" +
            (albums.take(20).map { it.id } + artists.take(20).map { it.id } + playlists.map { it.id }).joinToString(",")
        if (signature == lastSpotlightSignature) return
        // Содержимое сменилось (сервер, медиатека, правка) — пересобираем.
        if (quietly { withContext(Dispatchers.IO) { index.replace(artists, albums, playlists) } } != null) lastSpotlightSignature = signature
    }

    // Выход из аккаунта

    private suspend fun signedOut() {
        if (!wasSignedIn && lastTrack == null && lastSpotlightSignature == null) return
        wasSignedIn = false
        catalogKey = null; lastTrack = null; lastSpotlightSignature = null
        catalogTask?.cancel()
        withContext(Dispatchers.IO) { SharedStore.write(null); SharedStore.write(emptyList()) }
        pruneCovers(emptySet())
        NowPlayingWidget().updateAll(context)
        RecentAlbumsWidget().updateAll(context)
        PoisqShortcuts.clear(context)
        quietly { withContext(Dispatchers.IO) { index.clear() } }
    }

    // Переход по ссылке

    fun open(target: DeepLink.Target) {
        when (target) {
            is DeepLink.Target.Album -> model.scope.launch {
                // В ссылке только id и имя — полный альбом (обложка, год) берём у сервера; без сети откроем по тому, что есть.
                player() ?: return@launch
                model.pendingAlbum = quietly { model.client?.album(target.id)?.first } ?: Album(id = target.id, name = target.name)
            }
            // Ссылку может прислать кто угодно: имя показываем с сервера, а не из неё.
            is DeepLink.Target.Artist -> model.scope.launch {
                player() ?: return@launch
                model.pendingArtist = quietly { model.client?.artist(target.id)?.first } ?: Artist(id = target.id, name = target.name)
            }
            is DeepLink.Target.Playlist -> model.scope.launch {
                player() ?: return@launch
                model.pendingPlaylist = quietly { model.client?.playlist(target.id)?.first } ?: Playlist(id = target.id, name = target.name)
            }
            DeepLink.Target.Player -> model.openPlayerRequest += 1
        }
    }

    fun open(url: Uri) { DeepLink.parse(url)?.let(::open) }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
