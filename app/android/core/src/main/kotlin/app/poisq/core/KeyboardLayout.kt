package app.poisq.core

/**
 * Исправление текста, набранного не в той раскладке («Тшкмфтф» → «Nirvana», «rbyj» → «кино»).
 * Нужен клиенту, когда сервер не умеет этого сам; на сервере poisq то же самое делает прокси.
 */
object KeyboardLayout {
    private const val LATIN = "qwertyuiop[]asdfghjkl;'zxcvbnm,."
    private const val CYRILLIC = "йцукенгшщзхъфывапролджэячсмитьбю"
    private val toCyrillic = LATIN.zip(CYRILLIC).toMap()
    private val toLatin = CYRILLIC.zip(LATIN).toMap()

    /** Преобразованная строка или null, если менять нечего (нет букв или строка смешанная). */
    fun swapped(text: String): String? {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return null
        val latinCount = letters.count { it.code < 128 }
        val table = when (latinCount) {
            letters.length -> toCyrillic
            0 -> toLatin
            else -> return null
        }
        val result = buildString(text.length) {
            for (ch in text) {
                val mapped = table[ch.lowercaseChar()]
                append(if (mapped == null) ch else if (ch.isUpperCase()) mapped.uppercaseChar() else mapped)
            }
        }
        return if (result == text) null else result
    }
}
