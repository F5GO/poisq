package app.poisq.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import app.poisq.core.Song
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Связывает Player с системой: шторка, экран блокировки, гарнитура, Android Auto (на iOS — MPNowPlayingInfoCenter).
 * Для MediaSession это обычный плеер Media3, который показывает нашу очередь и передаёт команды в [Player],
 * поэтому работает одинаково и для телефона, и для колонки.
 */
@OptIn(UnstableApi::class)
class NowPlayingBridge(private val player: Player, private val scope: CoroutineScope) : SimpleBasePlayer(Looper.getMainLooper()) {
    /** Обложка для шторки и экрана блокировки — байтами: в ссылке на неё была бы подпись пользователя. */
    var artworkProvider: (suspend (Song) -> ByteArray?)? = null

    /** Музыка сейчас начнётся: приложение поднимает сервис воспроизведения. */
    var onActivate: (() -> Unit)? = null

    /** Громкость колонки 0…100 (null — звук на телефоне): кнопки громкости телефона управляют колонкой. */
    var castVolume: Int? = null
        set(value) { if (field != value) { field = value; update() } }
    var onCastVolume: ((Int) -> Unit)? = null

    /** Android Auto и голос просят включить трек по его метке в каталоге или по запросу. */
    var onPlayRequest: ((List<MediaItem>, Int) -> Unit)? = null

    private var artworkTask: Job? = null
    private var artwork: Pair<String, ByteArray>? = null

    fun activateSession() { onActivate?.invoke() }
    fun update() = invalidateState()

    fun loadArtwork(song: Song) {
        if (artwork?.first == song.id) return
        artworkTask?.cancel()
        val provider = artworkProvider ?: return
        artworkTask = scope.launch {
            val image = provider(song) ?: return@launch
            if (player.current?.id != song.id) return@launch
            artwork = song.id to image
            update()
        }
    }

    override fun getState(): State {
        val commands = androidx.media3.common.Player.Commands.Builder().addAll(
            COMMAND_PLAY_PAUSE, COMMAND_PREPARE, COMMAND_STOP, COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_MEDIA_ITEM, COMMAND_SET_REPEAT_MODE, COMMAND_SET_SHUFFLE_MODE,
            COMMAND_GET_CURRENT_MEDIA_ITEM, COMMAND_GET_TIMELINE, COMMAND_GET_METADATA, COMMAND_GET_DEVICE_VOLUME,
            COMMAND_SET_MEDIA_ITEM, COMMAND_CHANGE_MEDIA_ITEMS)
        if (!player.isRadio) commands.addAll(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, COMMAND_SEEK_BACK, COMMAND_SEEK_FORWARD, COMMAND_SEEK_TO_DEFAULT_POSITION)
        val volume = castVolume?.takeIf { player.isCasting }
        if (volume != null) commands.addAll(COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)

        val builder = State.Builder()
            .setAvailableCommands(commands.build())
            .setPlayWhenReady(player.isPlaying, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setRepeatMode(when (player.repeatMode) {
                RepeatMode.Off -> REPEAT_MODE_OFF
                RepeatMode.All -> REPEAT_MODE_ALL
                RepeatMode.One -> REPEAT_MODE_ONE
            })
            .setShuffleModeEnabled(player.shuffleOn)
        if (player.isCasting) {
            builder.setDeviceInfo(DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMaxVolume(100).build()).setDeviceVolume(volume ?: 0)
        }
        val song = player.current ?: return builder.setPlaybackState(STATE_IDLE).build()
        val queue = player.queue.take(QUEUE_LIMIT).ifEmpty { listOf(song) }
        val seen = HashMap<String, Int>()
        return builder
            .setPlaybackState(STATE_READY)
            .setPlaylist(queue.mapIndexed { i, s ->
                // Трек может стоять в очереди дважды (повтор списка), а метки обязаны различаться.
                val n = seen.merge(s.id, 1, Int::plus)!!
                item(if (i == 0) song else s, if (n == 1) s.id else "${s.id}#$n", current = i == 0)
            })
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs { (player.progress * 1000).toLong().coerceAtLeast(0) }
            .build()
    }

    private fun item(song: Song, uid: String, current: Boolean): MediaItemData {
        val radio = song.id.startsWith(Player.RADIO_PREFIX)
        // В эфире показываем название песни из потока, а станцию — строкой ниже.
        val live = if (current && radio) player.streamTitle else null
        val metadata = MediaMetadata.Builder()
            .setTitle(live ?: song.title)
            .setArtist(if (live != null) song.title else song.artist)
            .setAlbumTitle(song.album)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        if (current) artwork?.takeIf { it.first == song.id }?.let { metadata.setArtworkData(it.second, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        val seconds = if (radio) 0.0 else if (current) player.duration else (song.duration ?: 0).toDouble()
        return MediaItemData.Builder(uid)
            .setMediaItem(MediaItem.Builder().setMediaId(song.id).setMediaMetadata(metadata.build()).build())
            .setDurationUs(if (seconds > 0) (seconds * 1_000_000).toLong() else C.TIME_UNSET)
            .setIsSeekable(!radio)
            .setIsDynamic(radio)
            .build()
    }

    private fun run(action: () -> Unit): ListenableFuture<*> {
        action()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) =
        run { onPlayRequest?.invoke(mediaItems, startIndex.coerceAtLeast(0)) }
    // Очередь правится только в приложении. Без этих ответов команда контроллера роняла бы процесс.
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>) = run {}
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = run {}
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = run {}
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) = run {}
    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = run { if (playWhenReady) player.resume() else player.pause() }
    override fun handlePrepare() = run {}
    override fun handleStop() = run { player.pause() }
    override fun handleSetRepeatMode(repeatMode: Int) = run {
        val wanted = when (repeatMode) { REPEAT_MODE_ONE -> RepeatMode.One; REPEAT_MODE_ALL -> RepeatMode.All; else -> RepeatMode.Off }
        while (player.repeatMode != wanted) player.cycleRepeat()
    }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean) = run { if (player.shuffleOn != shuffleModeEnabled) player.toggleShuffle() }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = run {
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> player.next()
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> player.previous()
            else -> if (mediaItemIndex > 0) player.jump(toUpcoming = mediaItemIndex - 1)
            else player.seek(if (positionMs == C.TIME_UNSET) 0.0 else positionMs / 1000.0)
        }
    }

    private fun changeVolume(volume: Int): ListenableFuture<*> = run {
        castVolume = volume.coerceIn(0, 100)
        castVolume?.let { onCastVolume?.invoke(it) }
    }
    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int) = changeVolume(deviceVolume)
    override fun handleIncreaseDeviceVolume(flags: Int) = changeVolume((castVolume ?: 0) + VOLUME_STEP)
    override fun handleDecreaseDeviceVolume(flags: Int) = changeVolume((castVolume ?: 0) - VOLUME_STEP)

    private companion object {
        /** Очередь уходит в другой процесс при каждом изменении, поэтому её хвост не показываем. */
        const val QUEUE_LIMIT = 50
        const val VOLUME_STEP = 5
    }
}
