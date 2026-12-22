// CoverProvider — обложки для системы и машины по локальной ссылке: в полном качестве и без подписи пользователя.
package app.poisq.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Android Auto принимает обложки только ссылками `content://`; картинку в самих данных система ужимает.
 * Ссылка: `content://<пакет>.covers/<сервер>/<размер>/<id обложки>`. Адреса сервера и подписи в ней нет.
 */
class CoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context ?: throw FileNotFoundException()
        if (mode != "r") throw SecurityException("read only")
        if (!isAllowed(context, Binder.getCallingUid())) throw SecurityException("not allowed")
        val (server, size, id) = uri.pathSegments.takeIf { it.size == 3 } ?: throw FileNotFoundException()
        val pixels = size.toIntOrNull()?.takeIf { it in SIZES } ?: throw FileNotFoundException()
        // Главный поток: модель живёт на нём, и к этому времени она уже создана.
        val data = runBlocking {
            withTimeoutOrNull(15.seconds) {
                withContext(Dispatchers.Main) {
                    val model = AppModel.shared
                    if (model.activeId?.toString() == server) model.coverJpeg(id, pixels) else null
                }
            }
        } ?: throw FileNotFoundException()
        return openPipeHelper(uri, "image/jpeg", null, data) { output, _, _, _, bytes ->
            // Читатель мог закрыть трубу раньше: это не ошибка.
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(output.dup()).use { it.write(bytes) } }
        }
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        /** Строка списка и крупная обложка играющего трека. */
        const val ROW = 500
        const val FULL = 900
        private val SIZES = setOf(ROW, FULL)

        fun uri(context: Context, server: UUID, id: String, pixels: Int): Uri =
            Uri.Builder().scheme("content").authority("${context.packageName}.covers").appendPath(server.toString()).appendPath(pixels.toString()).appendPath(id).build()

        /** Само приложение, система и те, кому человек дал доступ к уведомлениям: шторка, Android Auto, часы. */
        private fun isAllowed(context: Context, uid: Int): Boolean {
            if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return true
            val packages = context.packageManager
            val trusted = NotificationManagerCompat.getEnabledListenerPackages(context)
            return packages.getPackagesForUid(uid).orEmpty().any { name ->
                name in trusted || runCatching { packages.getApplicationInfo(name, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }.getOrDefault(false)
            }
        }
    }
}
