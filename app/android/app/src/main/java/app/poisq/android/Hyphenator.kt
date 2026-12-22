package app.poisq.android

import androidx.compose.ui.text.intl.LocaleList
import app.poisq.core.Lyrics

/**
 * Перенос строк в текстах песен:
 * 1. Короткие слова (до 3 букв: «в», «на», «по», «не», «to», «a») склеиваются со следующим неразрывным пробелом,
 *    чтобы они не повисали в конце строки.
 * 2. Два последних слова строки склеиваются, чтобы на последней строке не оставалось одного слова.
 * 3. Слова внутри переносит сама система (`Hyphens.Auto`) по словарю языка строки — его подсказывает [locale].
 */
object Hyphenator {
    fun soften(lyrics: Lyrics): Lyrics = Lyrics(lyrics.lines.map { it.copy(text = soften(it.text)) })

    fun soften(text: String): String {
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.size < 2) return text
        return buildString {
            append(words[0])
            for (i in 1 until words.size) {
                val prevShort = words[i - 1].count { it.isLetter() } <= 3
                append(if (prevShort || i == words.lastIndex) '\u00A0' else ' ')
                append(words[i])
            }
        }
    }

    /** Язык строки по письменности: словари переносов у системы свои для каждого языка. */
    fun locale(text: String): LocaleList = LocaleList(if (text.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.CYRILLIC }) "ru" else "en")
}
