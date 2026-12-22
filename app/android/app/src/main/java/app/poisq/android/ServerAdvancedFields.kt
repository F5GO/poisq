package app.poisq.android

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType

/** Строка своего HTTP-заголовка в форме. */
class HeaderRow(name: String = "", value: String = "") {
    var name by mutableStateOf(name)
    var value by mutableStateOf(value)
}

/** Заполненные строки как словарь заголовков. */
val List<HeaderRow>.dictionary: Map<String, String>
    get() = filter { it.name.isNotBlank() }.associate { it.name.trim() to it.value.trim() }

fun headerRows(headers: Map<String, String>): List<HeaderRow> = headers.toSortedMap().map { HeaderRow(it.key, it.value) }

/** Запасные адреса сервера и свои HTTP-заголовки. Общие поля для входа и для редактирования сервера. */
@Composable
fun ServerAdvancedFields(alternates: MutableList<String>, headers: MutableList<HeaderRow>) {
    Column {
        SectionHeader(stringResource(R.string.alternate_addresses))
        alternates.forEachIndexed { i, address ->
            FormField(
                stringResource(R.string.alternate_address), address, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), placeholder = "192.168.1.10:4533",
                options = KeyboardOptions(keyboardType = KeyboardType.Uri),
                trailing = { IconButton({ alternates.removeAt(i) }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove)) } },
            ) { alternates[i] = it }
        }
        SettingRow(stringResource(R.string.add_address), icon = R.drawable.ic_add) { alternates += "" }
        SectionFooter(stringResource(R.string.the_same_server_on_another_address_for))
        SectionHeader(stringResource(R.string.http_headers))
        for (row in headers) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FormField(
                    stringResource(R.string.header_name), row.name, placeholder = "CF-Access-Client-Id",
                    trailing = { IconButton({ headers.remove(row) }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove)) } },
                ) { row.name = it }
                FormField(stringResource(R.string.value), row.value, secret = true) { row.value = it }
            }
        }
        SettingRow(stringResource(R.string.add_header), icon = R.drawable.ic_add) { headers += HeaderRow() }
        SectionFooter(stringResource(R.string.sent_with_every_request_to_this_server_2))
    }
}
