package app.poisq.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import java.util.concurrent.atomic.AtomicLong

/**
 * Экран в стеке вкладки. [key] говорит, что показать (альбом, артист, раздел), [store] хранит загруженное экраном,
 * пока он в стеке: возврат назад, смена вкладки и поворот не загружают его заново (на iOS это делает `@State`).
 */
class Screen(val key: Any) {
    val id = next.incrementAndGet()
    val store = HashMap<Any, Any?>()

    private companion object { val next = AtomicLong() }
}

/** Стек одной вкладки (на iOS — `NavigationPath`). */
class ScreenStack(root: Any) {
    val screens: SnapshotStateList<Screen> = mutableStateListOf(Screen(root))

    fun push(key: Any) { screens += Screen(key) }
    fun pop() { if (screens.size > 1) screens.removeAt(screens.lastIndex) }
    fun popToRoot() { while (screens.size > 1) screens.removeAt(screens.lastIndex) }
}

val LocalScreen = staticCompositionLocalOf { Screen(Unit) }

/** Стек, в котором открыт экран: отсюда переходят дальше и назад. */
val LocalNavigator = staticCompositionLocalOf { ScreenStack(Unit) }

/** Состояние экрана, которое живёт столько же, сколько экран в стеке. Различается по типу: на экране — одно состояние каждого типа. */
@Composable
inline fun <reified T : Any> screenState(crossinline create: () -> T): T {
    val screen = LocalScreen.current
    return remember(screen) { screen.store.getOrPut(T::class) { create() } as T }
}

/**
 * Загрузка, которая не запускается снова, когда экран просто появился ещё раз (возврат на вкладку или назад
 * из вложенного экрана). Новый [id] — загрузка заново; прерванная загрузка тоже повторяется.
 * Если загрузок на экране несколько, у каждой своё [name].
 */
@Composable
fun LoadOnce(id: Any?, name: String = "load", action: suspend () -> Unit) {
    val screen = LocalScreen.current
    LaunchedEffect(screen, id) {
        if (name in screen.store && screen.store[name] == id) return@LaunchedEffect
        action()
        screen.store[name] = id
    }
}
