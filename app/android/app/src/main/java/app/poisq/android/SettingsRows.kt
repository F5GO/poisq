// Строки настроек в стиле системных «Настроек»: на iOS их рисуют Form, Toggle, Picker и LabeledContent.
package app.poisq.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable

private val clear @Composable get() = ListItemDefaults.colors(containerColor = Color.Transparent)

@Composable
private fun leading(@DrawableRes icon: Int?): (@Composable () -> Unit)? = icon?.let { { Icon(painterResource(it), contentDescription = null) } }

@Composable
fun SettingRow(
    title: String, value: String? = null, @DrawableRes icon: Int? = null, destructive: Boolean = false, enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) = ListItem(
    headlineContent = { Text(title, color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified) },
    supportingContent = value?.let { { Text(it) } },
    leadingContent = leading(icon), trailingContent = trailing, colors = clear,
    modifier = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick),
)

@Composable
fun SwitchRow(title: String, checked: Boolean, @DrawableRes icon: Int? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) = ListItem(
    headlineContent = { Text(title) }, leadingContent = leading(icon), colors = clear,
    trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
    modifier = Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
)

/** Выбор одного из нескольких: текущее значение под названием, список — в меню. */
@Composable
fun <T> ChoiceRow(title: String, options: List<T>, selected: T, @DrawableRes icon: Int? = null, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        SettingRow(title, label(selected), icon) { open = true }
        DropdownMenu(open, { open = false }) { for (o in options) MenuChoice(label(o), o == selected) { open = false; onSelect(o) } }
    }
}

/** Пояснение под группой настроек. */
@Composable
fun SectionFooter(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Поле формы: одна строка, без автозамены. */
@Composable
fun FormField(
    label: String, value: String, modifier: Modifier = Modifier, placeholder: String? = null, @DrawableRes icon: Int? = null, secret: Boolean = false,
    options: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
    actions: androidx.compose.foundation.text.KeyboardActions = androidx.compose.foundation.text.KeyboardActions.Default,
    trailing: (@Composable () -> Unit)? = null, onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(), singleLine = true, label = { Text(label) }, placeholder = placeholder?.let { { Text(it) } },
    leadingIcon = leading(icon), trailingIcon = trailing,
    visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    keyboardOptions = options.copy(
        autoCorrectEnabled = false, capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
        keyboardType = if (secret) androidx.compose.ui.text.input.KeyboardType.Password else options.keyboardType,
    ),
    keyboardActions = actions,
)
