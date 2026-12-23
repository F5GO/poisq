package app.poisq.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import app.poisq.android.intents.PoisqShortcuts
import app.poisq.android.intents.SystemIntegration
import app.poisq.android.theme.PoisqTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) AppModel.shared.downloads.notifyCompleted() }
    private var localNetworkAnswer: CompletableDeferred<Boolean>? = null
    private val askLocalNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) { localNetworkAnswer?.complete(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // После поворота Intent тот же самый: второй раз его не выполняем.
        if (savedInstanceState == null) handle(intent)
        setContent { PoisqTheme { RootView(); Overlays() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        when {
            intent.action == ACTION_OPEN_PLAYER -> AppModel.shared.openPlayerRequest += 1
            PoisqShortcuts.handle(intent) -> {}
            else -> intent.data?.let(SystemIntegration::open)
        }
    }

    override fun onStart() {
        super.onStart()
        LocalNetwork.ask = {
            val answer = localNetworkAnswer?.takeIf { it.isActive } ?: CompletableDeferred<Boolean>().also {
                localNetworkAnswer = it
                askLocalNetwork.launch(LocalNetwork.PERMISSION)
            }
            answer.await()
        }
        val model = AppModel.shared
        model.setForeground(true)
        model.scope.launch { model.checkServer() }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Экран закрыли, не ответив: вход не должен ждать вечно.
        localNetworkAnswer?.complete(false)
    }

    override fun onStop() {
        super.onStop()
        // Поворот — не уход с экрана.
        if (isChangingConfigurations) return
        AppModel.shared.setForeground(false)
        AppModel.shared.saveSession()
    }

    /** Окна поверх любого экрана. */
    @Composable
    private fun Overlays() {
        val model = AppModel.shared
        SystemAlertHost()
        LaunchedEffect(model.activeId) { model.prepareLocalNetwork() }
        model.playlistTarget?.let { target -> AddToPlaylistSheet(target) { model.playlistTarget = null } }
        LaunchedEffect(model.shareText) { model.shareText?.let { model.shareText = null; shareSystem(this@MainActivity, it) } }
        if (model.downloadLimitReached) MessageDialog(
            stringResource(R.string.download_limit_reached), stringResource(R.string.some_songs_were_not_downloaded_raise_the),
        ) { model.downloadLimitReached = false }
        // Ход загрузок виден в шторке. Спрашиваем при первой загрузке, а не при запуске; отказ ничего не ломает.
        val downloading = model.activeId?.let { model.downloads.activeDownloads(it).isNotEmpty() } == true
        LaunchedEffect(downloading) {
            if (downloading && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !model.settings.getBoolean("notificationsAsked", false)) {
                model.settings.edit().putBoolean("notificationsAsked", true).apply()
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object { const val ACTION_OPEN_PLAYER = "app.poisq.android.OPEN_PLAYER" }
}
