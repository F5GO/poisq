package app.poisq.android

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Перестановка строк за ручку. В Compose, в отличие от List на iOS, готовой перестановки нет, поэтому помощник свой.
 * Ключи строк — ключи LazyColumn. [onMove] меняет строки местами и возвращает false, если сюда нельзя; [onEnd] — палец отпущен.
 */
class ReorderState(private val list: LazyListState, private val scope: CoroutineScope) {
    var draggedKey by mutableStateOf<Any?>(null)
        private set
    /** Смещение поднятой строки от её места в списке. */
    var offset by mutableFloatStateOf(0f)
        private set
    internal var onMove: (from: Any, to: Any) -> Boolean = { _, _ -> false }
    internal var onEnd: () -> Unit = {}
    private var scrolling: Job? = null

    internal fun start(key: Any) {
        draggedKey = key
        offset = 0f
        scrolling = scope.launch {
            // У края списка он сам прокручивается, пока строку держат.
            while (isActive) {
                withFrameNanos { }
                val step = edgeScroll()
                if (step != 0f) { offset += list.scrollBy(step); swapIfNeeded() }
            }
        }
    }

    internal fun drag(dy: Float) { offset += dy; swapIfNeeded() }

    internal fun end() {
        scrolling?.cancel()
        if (draggedKey != null) onEnd()
        draggedKey = null
        offset = 0f
    }

    private fun edgeScroll(): Float {
        val info = list.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.key == draggedKey } ?: return 0f
        val top = item.offset + offset
        val bottom = top + item.size
        val start = (info.viewportStartOffset + info.beforeContentPadding).toFloat()
        val end = (info.viewportEndOffset - info.afterContentPadding).toFloat()
        return if (bottom > end) minOf(bottom - end, 24f) else if (top < start) maxOf(top - start, -24f) else 0f
    }

    private fun swapIfNeeded() {
        val key = draggedKey ?: return
        val items = list.layoutInfo.visibleItemsInfo
        val item = items.firstOrNull { it.key == key } ?: return
        val middle = item.offset + offset + item.size / 2f
        val target = items.firstOrNull { it.key != key && middle > it.offset && middle < it.offset + it.size } ?: return
        // Меняемся, только когда середина прошла середину соседа: иначе строки разной высоты дёргаются туда-обратно.
        val down = target.offset > item.offset
        val center = target.offset + target.size / 2f
        if (if (down) middle < center else middle > center) return
        val first = list.firstVisibleItemIndex
        val firstOffset = list.firstVisibleItemScrollOffset
        if (!onMove(key, target.key)) return
        val moved = if (down) target.offset + target.size - item.size else target.offset
        offset += item.offset - moved
        // Список держится за ключ первой видимой строки и уехал бы вместе с ней.
        if (item.index == first || target.index == first) list.requestScrollToItem(first, firstOffset)
    }
}

@Composable
fun rememberReorderState(list: LazyListState, onEnd: () -> Unit = {}, onMove: (from: Any, to: Any) -> Boolean): ReorderState {
    val scope = rememberCoroutineScope()
    return remember(list) { ReorderState(list, scope) }.also { it.onMove = onMove; it.onEnd = onEnd }
}

/** Строка, которую можно переставить: поднятая следует за пальцем поверх остальных. */
@Composable
fun LazyItemScope.reorderable(state: ReorderState, key: Any): Modifier =
    if (state.draggedKey == key) Modifier.zIndex(1f).graphicsLayer { translationY = state.offset; shadowElevation = 6f * density }
        .background(MaterialTheme.colorScheme.surfaceContainerHigh) else Modifier.animateItem()

/** Ручка для перестановки; [onStep] — те же перемещения для TalkBack (−1 вверх, 1 вниз). */
@Composable
fun DragHandle(state: ReorderState, key: Any, modifier: Modifier = Modifier, onStep: (Int) -> Unit) {
    val haptic = rememberHaptic()
    val up = stringResource(R.string.move_up)
    val down = stringResource(R.string.move_down)
    Icon(
        painterResource(R.drawable.ic_drag_handle), stringResource(R.string.reorder), tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.minimumInteractiveComponentSize()
            .semantics { customActions = listOf(CustomAccessibilityAction(up) { onStep(-1); true }, CustomAccessibilityAction(down) { onStep(1); true }) }
            .pointerInput(state, key) {
                detectDragGestures(
                    onDragStart = { haptic(Haptic.DragStart); state.start(key) },
                    onDragEnd = state::end, onDragCancel = state::end,
                ) { change, amount -> change.consume(); state.drag(amount.y) }
            },
    )
}

/** Ключи строк, которые не повторяются, даже если элемент встречается дважды: LazyColumn на повторе падает. */
fun <T> List<T>.uniqueKeys(id: (T) -> String): List<String> {
    val seen = HashMap<String, Int>()
    return map { item -> id(item).let { k -> "$k#${seen.merge(k, 1, Int::plus)}" } }
}
