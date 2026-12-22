// Готовые части экранов, которые на iOS даёт сама система: пустое состояние, меню с выбором, вопрос с полем ввода.
package app.poisq.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Экран с заголовком: у корня вкладки — крупный, со сворачиванием, у вложенного — обычный с кнопкой «Назад». */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TitledScreen(
    title: String,
    large: Boolean = false,
    actions: @Composable () -> Unit = {},
    floating: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val navigator = LocalNavigator.current
    val scroll = if (large) TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState()) else TopAppBarDefaults.pinnedScrollBehavior(rememberTopAppBarState())
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            if (large) LargeFlexibleTopAppBar(title = { Text(title) }, actions = { actions() }, scrollBehavior = scroll)
            else TopAppBar(title = { Text(title, maxLines = 1) }, navigationIcon = { BackButton(navigator::pop) }, actions = { actions() }, scrollBehavior = scroll)
        },
        floatingActionButton = floating,
        content = content,
    )
}

@Composable
fun BackButton(onClick: () -> Unit) {
    IconButton(onClick) { Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back)) }
}

/** Аналог ContentUnavailableView: пустой экран с объяснением и, если нужно, действием. */
@Composable
fun ContentUnavailableView(title: String, @DrawableRes icon: Int, modifier: Modifier = Modifier, description: String? = null, actions: (@Composable () -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(painterResource(icon), contentDescription = null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        if (description != null) Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        actions?.invoke()
    }
}

/** Список не загрузился: повтор по кнопке. */
@Composable
fun LoadFailedView(modifier: Modifier = Modifier, retry: () -> Unit) = ContentUnavailableView(
    stringResource(R.string.couldnt_load), R.drawable.ic_wifi_off, modifier, stringResource(R.string.check_the_connection_to_the_server),
) { FilledTonalButton(retry) { Text(stringResource(R.string.try_again)) } }

/** Загрузка на весь экран — индикатор M3 Expressive. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LoadingView(modifier: Modifier = Modifier) = Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
)

@Composable
fun MenuItem(text: String, @DrawableRes icon: Int? = null, destructive: Boolean = false, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(text) }, onClick = onClick,
    leadingIcon = icon?.let { { Icon(painterResource(it), contentDescription = null) } },
    colors = if (destructive) MaterialTheme.colorScheme.error.let { MenuDefaults.itemColors(textColor = it, leadingIconColor = it) } else MenuDefaults.itemColors(),
)

/** Пункт меню с выбором одного из нескольких (на iOS — Picker внутри Menu). */
@Composable
fun MenuChoice(text: String, selected: Boolean, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(text) }, onClick = onClick,
    trailingIcon = { if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
)

/** Заголовок группы в меню. */
@Composable
fun MenuTitle(text: String) = Text(text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Вопрос с подтверждением (на iOS — confirmationDialog). */
@Composable
fun ConfirmDialog(title: String, action: String, message: String? = null, destructive: Boolean = true, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = message?.let { { Text(it) } },
    confirmButton = {
        TextButton({ onDismiss(); onConfirm() }) { Text(action, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) }
    },
    dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
)

/** Окно с одним сообщением. */
@Composable
fun MessageDialog(title: String, message: String? = null, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss, title = { Text(title) }, text = message?.let { { Text(it) } },
    confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.ok)) } },
)

/** Вопрос с полем ввода (на iOS — alert с TextField). Пустое имя не принимается, если не разрешено [allowsEmpty]. */
@Composable
fun TextFieldDialog(
    title: String, label: String, action: String, initial: String = "", message: String? = null,
    keyboard: KeyboardType = KeyboardType.Text, allowsEmpty: Boolean = false, onDismiss: () -> Unit, onDone: (String) -> Unit,
) {
    var text by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    val ready = allowsEmpty || text.text.isNotBlank()
    fun done() { if (ready) { onDismiss(); onDone(text.text.trim()) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (message != null) Text(message)
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), label = { Text(label) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { done() }))
            }
        },
        confirmButton = { TextButton(::done, enabled = ready) { Text(action) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Отступы экрана плюс поля содержимого. */
operator fun PaddingValues.plus(other: PaddingValues): PaddingValues = object : PaddingValues {
    override fun calculateTopPadding() = this@plus.calculateTopPadding() + other.calculateTopPadding()
    override fun calculateBottomPadding() = this@plus.calculateBottomPadding() + other.calculateBottomPadding()
    override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) =
        this@plus.calculateLeftPadding(layoutDirection) + other.calculateLeftPadding(layoutDirection)
    override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) =
        this@plus.calculateRightPadding(layoutDirection) + other.calculateRightPadding(layoutDirection)
}

/** Системный отклик по смыслу события (на iOS — sensoryFeedback). */
enum class Haptic(val constant: Int) {
    Selection(android.view.HapticFeedbackConstants.CLOCK_TICK),
    Confirm(android.view.HapticFeedbackConstants.CONFIRM),
    Error(android.view.HapticFeedbackConstants.REJECT),
    DragStart(android.view.HapticFeedbackConstants.LONG_PRESS),
}

@Composable
fun rememberHaptic(): (Haptic) -> Unit {
    val view = androidx.compose.ui.platform.LocalView.current
    return remember(view) { { view.performHapticFeedback(it.constant) } }
}

/** Свайп влево удаляет строку (на iOS — swipeActions с ролью destructive). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SwipeToDelete(onDelete: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) {
    val state = androidx.compose.material3.rememberSwipeToDismissBoxState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    androidx.compose.material3.SwipeToDismissBox(
        state, modifier = modifier, enableDismissFromStartToEnd = false,
        gesturesEnabled = enabled,                            // не отдельной веткой: иначе строка создалась бы заново и оборвала перетаскивание за ручку
        backgroundContent = {
            Box(
                Modifier.fillMaxSize().background(if (state.dismissDirection == androidx.compose.material3.SwipeToDismissBoxValue.Settled) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.errorContainer).padding(horizontal = 24.dp),
                contentAlignment = Alignment.CenterEnd,
            ) { if (state.dismissDirection != androidx.compose.material3.SwipeToDismissBoxValue.Settled) Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.delete), tint = MaterialTheme.colorScheme.onErrorContainer) }
        },
        onDismiss = {
            onDelete()
            // Строка осталась (удаление нужно подтвердить или оно не удалось) — возвращаем её на место.
            scope.launch { state.reset() }
        },
    ) {
        // Непрозрачна только сдвинутая строка: в покое сквозь неё виден фон экрана (в плеере — цвета обложки).
        val moving = state.dismissDirection != androidx.compose.material3.SwipeToDismissBoxValue.Settled
        androidx.compose.material3.Surface(color = if (moving) MaterialTheme.colorScheme.surface else androidx.compose.ui.graphics.Color.Transparent) { content() }
    }
}

fun Modifier.semanticsLabel(label: String?): Modifier =
    if (label == null) this else clearAndSetSemantics { contentDescription = label }

/** Подпись ползунка для TalkBack; значение и жесты у него системные. */
fun Modifier.semanticsSlider(label: String): Modifier = semantics { contentDescription = label }
