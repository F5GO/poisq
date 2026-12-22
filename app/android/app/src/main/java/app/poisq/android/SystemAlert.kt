package app.poisq.android

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Системный вопрос поверх любого открытого экрана: запустить музыку можно из плеера, очереди и окна колонок.
 * Показывает [SystemAlertHost] в корне приложения; окно диалога система ставит выше листов и других окон.
 */
object SystemAlert {
    enum class Style { Default, Cancel, Destructive }
    class Action(val title: String, val style: Style = Style.Default, val run: () -> Unit = {})
    class Question(val title: String, val message: String, val actions: List<Action>)

    var shown by mutableStateOf<Question?>(null)
        private set
    /** Приложение на экране. */
    var isForeground = false

    /** Вопрос виден, только пока приложение на экране: команда с экрана блокировки, из виджета или Android Auto просто не выполняется. */
    fun show(title: String, message: String, actions: List<Action>) {
        if (shown != null || !isForeground) return
        shown = Question(title, message, actions)
    }

    fun close(action: Action?) {
        shown = null
        action?.run?.invoke()
    }
}

@Composable
fun SystemAlertHost() {
    val question = SystemAlert.shown ?: return
    val cancel = question.actions.firstOrNull { it.style == SystemAlert.Style.Cancel }
    AlertDialog(
        onDismissRequest = { SystemAlert.close(cancel) },
        title = { Text(question.title) },
        text = { Text(question.message) },
        confirmButton = {
            for (a in question.actions.filter { it !== cancel }.ifEmpty { question.actions }) {
                TextButton({ SystemAlert.close(a) }) {
                    Text(a.title, color = if (a.style == SystemAlert.Style.Destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
        },
        dismissButton = if (cancel != null && question.actions.size > 1) ({ TextButton({ SystemAlert.close(cancel) }) { Text(cancel.title) } }) else null,
    )
}
