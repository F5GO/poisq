package app.poisq.android.intents

import android.app.appsearch.AppSearchBatchResult
import android.app.appsearch.AppSearchManager
import android.app.appsearch.AppSearchResult
import android.app.appsearch.AppSearchSchema
import android.app.appsearch.AppSearchSchema.StringPropertyConfig
import android.app.appsearch.AppSearchSession
import android.app.appsearch.BatchResultCallback
import android.app.appsearch.GenericDocument
import android.app.appsearch.PutDocumentsRequest
import android.app.appsearch.SetSchemaRequest
import android.content.Context
import app.poisq.android.R
import app.poisq.android.widgets.DeepLink
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Playlist
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Каталог в системном поиске (AppSearch — аналог Spotlight). Только названия и ссылки: ни адреса сервера, ни прослушиваний.
 * Чужие приложения индекс не видят, показать его может лишь сама система.
 */
class CatalogIndex(private val context: Context) {
    private val direct = Executor(Runnable::run)

    /** Полностью заменяет содержимое индекса. */
    suspend fun replace(artists: List<Artist>, albums: List<Album>, playlists: List<Playlist>) {
        val session = open()
        try {
            clear(session)
            session.setSchema(schema())
            val documents = sequence {
                for (a in artists) yield(document("artist", a.id, a.name, context.getString(R.string.artist)))
                for (a in albums) yield(document("album", a.id, a.name, listOfNotNull(context.getString(R.string.album), a.artist).joinToString(" · ")))
                for (p in playlists) yield(document("playlist", p.id, p.name, context.getString(R.string.playlist)))
            }
            for (page in documents.chunked(BATCH)) session.put(page)
        } finally {
            session.close()
        }
    }

    suspend fun clear() {
        val session = open()
        try { clear(session) } finally { session.close() }
    }

    /** Пустая схема с заменой удаляет все записи одним действием. */
    private suspend fun clear(session: AppSearchSession) = session.setSchema(SetSchemaRequest.Builder().setForceOverride(true).build())

    private fun schema(): SetSchemaRequest {
        fun text(name: String, indexed: Boolean) = StringPropertyConfig.Builder(name).setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL).apply {
            if (indexed) setIndexingType(StringPropertyConfig.INDEXING_TYPE_PREFIXES).setTokenizerType(StringPropertyConfig.TOKENIZER_TYPE_PLAIN)
        }.build()
        return SetSchemaRequest.Builder().addSchemas(
            AppSearchSchema.Builder(TYPE).addProperty(text("name", true)).addProperty(text("description", true)).addProperty(text("url", false)).build(),
        ).setForceOverride(true).build()
    }

    private fun document(kind: String, id: String, name: String, description: String) =
        GenericDocument.Builder<GenericDocument.Builder<*>>(kind, id, TYPE)
            .setPropertyString("name", name).setPropertyString("description", description)
            .setPropertyString("url", DeepLink.url(kind, id, name).toString()).build()

    private suspend fun open(): AppSearchSession = suspendCancellableCoroutine { c ->
        val manager = context.getSystemService(AppSearchManager::class.java)
        if (manager == null) c.resumeWithException(IOException("AppSearch is unavailable"))
        else manager.createSearchSession(AppSearchManager.SearchContext.Builder("catalog").build(), direct, c.result())
    }

    private suspend fun AppSearchSession.setSchema(request: SetSchemaRequest) {
        suspendCancellableCoroutine { c -> setSchema(request, direct, direct, c.result()) }
    }

    private suspend fun AppSearchSession.put(documents: List<GenericDocument>): Unit = suspendCancellableCoroutine { c ->
        put(PutDocumentsRequest.Builder().addGenericDocuments(documents).build(), direct, object : BatchResultCallback<String, Void> {
            override fun onResult(result: AppSearchBatchResult<String, Void>) =
                if (result.isSuccess) c.resume(Unit) else c.resumeWithException(IOException("AppSearch: ${result.failures.size} failed"))
            override fun onSystemError(throwable: Throwable?) = c.resumeWithException(throwable ?: IOException("AppSearch"))
        })
    }

    private fun <T : Any> kotlinx.coroutines.CancellableContinuation<T>.result() = Consumer<AppSearchResult<T>> { r ->
        val value = r.resultValue.takeIf { r.isSuccess }
        if (value != null) resume(value) else resumeWithException(IOException("AppSearch: ${r.errorMessage}"))
    }

    private companion object {
        const val TYPE = "CatalogItem"
        const val BATCH = 200
    }
}
