package app.poisq.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import app.poisq.core.SecureChannelException
import app.poisq.core.SecureCredentialStore
import app.poisq.core.SecureDeviceCredential
import kotlinx.serialization.encodeToString
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Секреты приложения (на iOS — Keychain): пароли, значения заголовков, токены устройств.
 * Ключ AES-GCM лежит в Android Keystore и не покидает устройство; в настройках — только шифротекст.
 * Имя записи входит в проверку подлинности: подменить одну запись другой нельзя.
 */
object Keystore {
    private const val KEY_ALIAS = "app.poisq.secrets"
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12
    private lateinit var store: SharedPreferences

    fun init(context: Context) { store = context.getSharedPreferences("secrets", Context.MODE_PRIVATE) }

    /** false — хранилище ключей недоступно, секрет не сохранён. */
    @Synchronized
    fun save(secret: String, account: String): Boolean = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(account.toByteArray())
        val sealed = cipher.iv + cipher.doFinal(secret.toByteArray())
        store.edit(commit = true) { putString(account, Base64.encodeToString(sealed, Base64.NO_WRAP)) }
        true
    } catch (e: GeneralSecurityException) {
        Log.w("poisq", "keystore: ${e.javaClass.simpleName}")
        false
    }

    @Synchronized
    fun load(account: String): String? {
        val sealed = store.getString(account, null)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() } ?: return null
        if (sealed.size <= IV_SIZE) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV_SIZE))
            cipher.updateAAD(account.toByteArray())
            String(cipher.doFinal(sealed, IV_SIZE, sealed.size - IV_SIZE))
        } catch (e: GeneralSecurityException) {
            Log.w("poisq", "keystore: ${e.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    fun delete(account: String) = store.edit(commit = true) { remove(account) }

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keys.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }
}

/** Токен удаляемого профиля: из Keystore он уже стёрт, в памяти живёт только до отзыва устройства в Studio. */
class SecureCredentialMemory(@Volatile private var credential: SecureDeviceCredential?) : SecureCredentialStore {
    override fun loadCredential() = credential
    override fun saveCredential(credential: SecureDeviceCredential) { this.credential = credential }
    override fun deleteCredential() { credential = null }
}

/** Токен устройства защищённого профиля. Только на этом устройстве: резервные копии у приложения выключены. */
class SecureCredentialKeystore(profileId: UUID) : SecureCredentialStore {
    private val account = "secure-device.$profileId"

    override fun loadCredential(): SecureDeviceCredential? =
        Keystore.load(account)?.let { runCatching { AppFiles.json.decodeFromString<SecureDeviceCredential>(it) }.getOrNull() }

    override fun saveCredential(credential: SecureDeviceCredential) {
        if (!Keystore.save(AppFiles.json.encodeToString(credential), account)) throw SecureChannelException.ServerUnavailable()
    }

    override fun deleteCredential() = Keystore.delete(account)
}
