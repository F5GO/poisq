package app.poisq.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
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
            if (bridge == null) stopSession()
            else {
                session?.let { it.player = bridge } ?: openSession()
                bridge.onPlayRequest = library?.let { it::play }
            }
        }
        openSession()
    }

    private fun openSession() {
        val bridge = AppModel.shared.bridge ?: return
        if (session != null) return
        val open = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_PLAYER)
        val library = AutoLibrary(AppModel.shared, packageManager).also { this.library = it }
        bridge.onPlayRequest = library::play
        session = MediaLibrarySession.Builder(this, bridge, library)
            .setSessionActivity(PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
            .also {
                addSession(it)
                tracking = AppModel.shared.scope.launch { library.trackPlayer(it) }
            }
    }

    private fun stopSession() {
        tracking?.cancel()
        session?.let { removeSession(it); it.release() }
        session = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        openSession()
        return session
    }

    override fun onDestroy() {
        AppModel.shared.onBridgeChanged = null
        stopSession()
        super.onDestroy()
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
