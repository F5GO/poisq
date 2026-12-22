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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

/** Экран правки сервера. */
data class ServerEditRoute(val id: UUID)

private class ServerEditForm(server: ServerProfile) {
    var name by mutableStateOf(server.name)
    var address by mutableStateOf(server.url.toString())
    var username by mutableStateOf(server.username)
    var password by mutableStateOf("")
    val alternates = server.alternateUrls.map { it.toString() }.toMutableStateList()
    val headers = headerRows(ServerHeaders.load(server.id)).toMutableStateList()
    var isWorking by mutableStateOf(false)
    var errorText by mutableStateOf<String?>(null)
}

/** Изменение сохранённого сервера: имя, адрес, логин, пароль. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ServerEditView(server: ServerProfile) {
    val model = AppModel.shared
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val form = screenState { ServerEditForm(server) }

    fun save() {
        form.isWorking = true
        model.scope.launch {
            try {
                model.updateServer(server.id, form.name, form.address, form.username, form.password, form.alternates.toList(), form.headers.dictionary)
                navigator.pop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                form.errorText = SignInException.describe(context, e, form.address)
            } finally {
                form.isWorking = false
            }
        }
    }

    TitledScreen(stringResource(R.string.edit_server), actions = {
        if (form.isWorking) LoadingIndicator(Modifier.size(48.dp))
        else TextButton(::save, enabled = form.name.isNotEmpty() && (server.isSecure || (form.address.isNotEmpty() && form.username.isNotEmpty()))) { Text(stringResource(R.string.save)) }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val field = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            form.errorText?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            FormField(stringResource(R.string.name), form.name, field) { form.name = it }
            val pairing = server.secure?.pairing
            if (pairing != null) {
                SecureKeyBadge(pairing, verified = server.id == model.activeId && model.secureVerified, Modifier.padding(vertical = 8.dp))
                SectionFooter(stringResource(R.string.the_address_and_key_come_from_the))
            } else {
                SectionHeader(stringResource(R.string.connection))
                FormField(stringResource(R.string.server_address), form.address, field, options = KeyboardOptions(keyboardType = KeyboardType.Uri)) { form.address = it; form.errorText = null }
                FormField(stringResource(R.string.username), form.username, field) { form.username = it; form.errorText = null }
                FormField(stringResource(R.string.new_password), form.password, field, secret = true) { form.password = it; form.errorText = null }
                SectionFooter(stringResource(R.string.leave_the_password_empty_to_keep_the))
                ServerAdvancedFields(form.alternates, form.headers)
            }
        }
    }
}
