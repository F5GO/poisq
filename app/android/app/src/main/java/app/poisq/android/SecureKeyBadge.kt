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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import app.poisq.core.SecureServerPairing
import app.poisq.core.emojiFingerprint
import kotlinx.coroutines.launch

/**
 * Состояние шифрования и эмодзи ключа сервера; по нажатию на эмодзи — подсказка и ключ целиком.
 * Общий для добавления сервера и его настроек, чтобы пользователь сверял одно и то же изображение.
 * [verified] — канал только что подтвердил ключ. Иначе показываем, что шифрование включено, но не утверждаем, что проверено сейчас.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecureKeyBadge(pairing: SecureServerPairing, verified: Boolean, modifier: Modifier = Modifier) {
    val tooltip = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val color = if (verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(if (verified) R.drawable.ic_verified_user_filled else R.drawable.ic_lock), contentDescription = null, Modifier.size(20.dp), tint = color)
            Text(stringResource(if (verified) R.string.connection_is_secure else R.string.encryption_is_on), style = MaterialTheme.typography.titleSmall, color = color)
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = {
                RichTooltip {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.compare_the_emoji_with_poisq_studio_if))
                        Text(stringResource(R.string.key_x, pairing.fingerprint))
                    }
                }
            },
            state = tooltip,
        ) {
            val label = stringResource(R.string.key_emoji)
            TextButton({ scope.launch { tooltip.show() } }) {
                Text(pairing.emojiFingerprint.joinToString(" "), Modifier.clearAndSetSemantics { contentDescription = label }, style = MaterialTheme.typography.headlineSmall)
            }
        }
    }
}
