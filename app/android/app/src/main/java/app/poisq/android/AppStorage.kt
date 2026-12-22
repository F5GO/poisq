package app.poisq.android

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.edit
import kotlin.enums.EnumEntries

/** Настройка экрана, общая для всех, кто её читает (на iOS — `@AppStorage`). */
object AppStorage {
    private val states = HashMap<String, MutableState<String>>()

    private fun string(key: String, default: String): MutableState<String> =
        states.getOrPut(key) { mutableStateOf(AppModel.shared.settings.getString(key, null) ?: default) }

    private fun save(key: String, value: String) {
        states[key]?.value = value
        AppModel.shared.settings.edit { putString(key, value) }
    }

    class Value<T>(private val get: () -> T, private val set: (T) -> Unit) : MutableState<T> {
        override var value: T
            get() = get()
            set(new) = set(new)
        override fun component1(): T = value
        override fun component2(): (T) -> Unit = { value = it }
    }

    fun flag(key: String, default: Boolean): Value<Boolean> {
        val state = string(key, default.toString())
        return Value({ state.value.toBoolean() }, { save(key, it.toString()) })
    }

    /** Значение перечисления по имени; незнакомое имя из другой версии — [default]. */
    fun <T : Enum<T>> choice(key: String, entries: EnumEntries<T>, default: T): Value<T> {
        val state = string(key, default.name)
        return Value({ entries.firstOrNull { it.name == state.value } ?: default }, { save(key, it.name) })
    }
}
