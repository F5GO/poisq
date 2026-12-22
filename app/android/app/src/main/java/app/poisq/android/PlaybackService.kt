package app.poisq.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaMetadata
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import app.poisq.android.auto.AutoLibrary
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Воспроизведение в фоне: шторка, экран блокировки, гарнитура, часы, Android Auto. Играет плеер приложения,
 * сервис лишь показывает его системе и держит процесс, пока звучит музыка (на iOS это режим audio в фоне).
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private var library: AutoLibrary? = null
    private var tracking: Job? = null

    override fun onCreate() {
        super.onCreate()
        val model = AppModel.shared
        model.onBridgeChanged = { bridge ->
            session?.player = bridge ?: SignedOutPlayer()
            bridge?.onPlayRequest = library?.let { it::play }
        }
        openSession()
    }

    /**
     * Сеанс один на всю жизнь сервиса, даже без входа и при смене сервера — меняется только плеер в нём.
     * Закрытый сеанс Android Auto заново не открывает и показывает ошибку до переподключения телефона.
     */
    private fun openSession() {
        val bridge = AppModel.shared.bridge
        val open = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_PLAYER)
        val library = AutoLibrary(AppModel.shared, packageManager).also { this.library = it }
        bridge?.onPlayRequest = library::play
        session = MediaLibrarySession.Builder(this, bridge ?: SignedOutPlayer(), library)
            .setSessionActivity(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setBitmapLoader(LinkOnlyArtwork(DataSourceBitmapLoader.Builder(this).build()))
            .build()
            .also {
                addSession(it)
                tracking = AppModel.shared.scope.launch {
                    launch { library.trackPlayer(it) }
                    launch { library.trackCatalog(it) }
                }
            }
    }

    private fun stopSession() {
        tracking?.cancel()
        session?.let { removeSession(it); it.release() }
        session = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        AppModel.shared.onBridgeChanged = null
        stopSession()
        super.onDestroy()
    }

    /** Плеер без музыки и команд: пока нет входа на сервер, система и машина видят пустой сеанс. */
    private class SignedOutPlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = State.Builder().build()
    }

    /**
     * Обложку отдаём только ссылкой ([CoverProvider]). Рядом со ссылкой Media3 кладёт ужатую картинку, и Android Auto
     * берёт её — на карточке плеера она размыта. По ссылке обложка чёткая, шторка загружает её так же.
     */
    private class LinkOnlyArtwork(loader: BitmapLoader) : BitmapLoader by loader {
        override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? = null
    }

    companion object {
        private var controller: ListenableFuture<MediaController>? = null

        /**
         * Поднимает сервис перед началом музыки. Подключение контроллера — штатный способ: дальше Media3 сам
         * переводит сервис на передний план, показывает плеер в шторке и убирает его.
         */
        fun start(context: Context) {
            if (controller?.let { !it.isCancelled && (!it.isDone || runCatching { it.get().isConnected }.getOrDefault(false)) } == true) return
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            controller = MediaController.Builder(context, token).buildAsync()
        }
    }
}
