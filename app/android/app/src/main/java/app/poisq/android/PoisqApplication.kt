package app.poisq.android

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import app.poisq.android.intents.SystemIntegration
import java.util.concurrent.atomic.AtomicBoolean

/** Корневое состояние живёт столько же, сколько процесс: им пользуются экран, сервис воспроизведения, загрузки и виджеты. */
class PoisqApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        deliverStateWithoutScreen()
        AppModel.create(this)
        SystemIntegration.start(this)
    }

    /**
     * Об изменениях состояния Compose сообщает подписчикам, только когда открыт экран. Процесс же могут поднять Android Auto,
     * гарнитура или виджет, и без этого кнопки в шторке и виджеты перестали бы обновляться.
     */
    private fun deliverStateWithoutScreen() {
        val scheduled = AtomicBoolean()
        val main = Handler(Looper.getMainLooper())
        Snapshot.registerGlobalWriteObserver {
            if (scheduled.compareAndSet(false, true)) main.post { scheduled.set(false); Snapshot.sendApplyNotifications() }
        }
    }
}
