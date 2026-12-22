package app.poisq.playback

import app.poisq.core.Song
import java.text.Collator

/** Подборки треков для главной: чистые функции, чтобы порядок и ограничения проверялись тестами. */
object HomeMix {
    /**
     * «Быстрый выбор»: похожие на недавнее, любимые и случайные — по очереди, без повторов,
     * не подряд с одного альбома или от одного исполнителя. Перемешивает вызывающий: здесь порядок детерминирован.
     * [after] — трек, который будет играть перед подборкой: на стыке порций тоже не повторяем его альбом.
     */
    fun quickPicks(similar: List<Song>, favorites: List<Song>, random: List<Song>, limit: Int = 20, after: Song? = null): List<Song> {
        if (limit <= 0) return emptyList()
        val sources = listOf(similar, favorites, random)
        val seen = HashSet<String>()
        val pool = ArrayList<Song>()
        for (i in 0 until sources.maxOf { it.size }) {
            for (list in sources) if (i < list.size && seen.add(list[i].id)) pool.add(list[i])
        }
        return Player.spread(pool, after = after, maxPerAlbum = 2, limit = limit)
    }

    /** Готовый список станции без соседей с одного альбома или от одного исполнителя и не больше двух треков с альбома. */
    fun station(songs: List<Song>, after: Song? = null): List<Song> =
        Player.spread(songs, after = after, maxPerAlbum = 2, limit = songs.size)

    /** Самые частые жанры: по убыванию числа треков, при равенстве — по алфавиту. Пустые жанры не считаются. */
    fun topGenres(songs: List<Song>, limit: Int = 3): List<String> {
        if (limit <= 0) return emptyList()
        val counts = songs.mapNotNull { it.genre?.trim()?.ifEmpty { null } }.groupingBy { it }.eachCount()
        val collator = Collator.getInstance()
        return counts.entries
            .sortedWith { a, b -> if (a.value != b.value) b.value.compareTo(a.value) else collator.compare(a.key, b.key) }
            .take(limit)
            .map { it.key }
    }
}
