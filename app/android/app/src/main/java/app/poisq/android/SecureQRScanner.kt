package app.poisq.android

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/** Текст из буфера обмена — код сопряжения, скопированный в poisq Studio. */
fun pastedText(context: Context): String? =
    context.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()?.ifEmpty { null }

/**
 * Сканер QR сопряжения и приглашений poisq — системный Google Code Scanner (без разрешения на камеру).
 * Без сервисов Google или камеры — вставка кода из буфера.
 */
@Composable
fun SecureQRScanner(onCode: (String) -> Unit, pasteHint: String = stringResource(R.string.copy_the_code_from_poisq_studio_and), onClose: () -> Unit) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    val code by rememberUpdatedState(onCode)
    val close by rememberUpdatedState(onClose)

    LaunchedEffect(Unit) {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        runCatching {
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { barcode -> close(); barcode.rawValue?.let { code(it) } }
                .addOnCanceledListener { close() }
                .addOnFailureListener { unavailable = true }
        }.onFailure { unavailable = true }
    }
    if (unavailable) AlertDialog(
        onDismissRequest = onClose,
        icon = { Icon(painterResource(R.drawable.ic_qr_code_scanner), contentDescription = null) },
        title = { Text(stringResource(R.string.camera_unavailable)) },
        text = { Text(pasteHint) },
        confirmButton = { TextButton({ onClose(); onCode(pastedText(context).orEmpty()) }) { Text(stringResource(R.string.paste)) } },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )
}
