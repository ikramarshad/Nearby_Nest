package io.github.ikramarshad.nearbynest.app.platform

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.ikramarshad.nearbynest.core.crypto.SelfSigned
import io.github.ikramarshad.nearbynest.core.net.DeviceIdentity
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/**
 * This phone's identity: a random ID, a display name and an ECDSA P-256 key with a self-signed certificate.
 * The key and certificate are kept as PKCS#12 in app-private storage, encrypted with an AES key that never
 * leaves the Android Keystore. Backups are disabled, so the identity can't be copied to another device.
 */
class AndroidIdentity private constructor(
    override val id: String,
    @Volatile override var name: String,
    override val deviceType: String,
    override val appVersion: String,
    private val keyStore: KeyStore,
) : DeviceIdentity {
    override val certificateDer: ByteArray = keyStore.getCertificate(ALIAS).encoded
    override val keyManagers: Array<KeyManager> =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, PASS) }.keyManagers

    companion object {
        private const val ALIAS = "nearbynest"
        private const val WRAP_ALIAS = "nearbynest-identity-wrap"
        private val PASS = "nearbynest".toCharArray()

        fun defaultName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
                ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

        fun deviceType(context: Context): String =
            if (context.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"

        fun loadOrCreate(context: Context, appVersion: String): AndroidIdentity {
            val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
            val file = File(context.filesDir, "identity.p12.enc")
            val type = deviceType(context)
            val id = prefs.getString("id", null)
            if (id != null && file.exists()) {
                runCatching {
                    val ks = KeyStore.getInstance("PKCS12").apply { load(decrypt(file.readBytes()).inputStream(), PASS) }
                    return AndroidIdentity(id, prefs.getString("name", null) ?: defaultName(context), type, appVersion, ks)
                }
                // The wrapping key is gone (for example after a restore to new hardware): start over with a new identity.
            }
            val newId = UUID.randomUUID().toString()
            val keys = SelfSigned.newKeyPair()
            val cert = SelfSigned.certificate(keys, "NearbyNest $newId")
            val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            ks.setKeyEntry(ALIAS, keys.private, PASS, arrayOf(cert))
            val bytes = ByteArrayOutputStream().also { ks.store(it, PASS) }.toByteArray()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(encrypt(bytes))
            tmp.renameTo(file)
            val name = prefs.getString("name", null) ?: defaultName(context)
            prefs.edit().putString("id", newId).putString("name", name).apply()
            return AndroidIdentity(newId, name, type, appVersion, ks)
        }

        fun saveName(context: Context, identity: AndroidIdentity, name: String) {
            identity.name = name
            context.getSharedPreferences("identity", Context.MODE_PRIVATE).edit().putString("name", name).apply()
        }

        private fun wrapKey(): SecretKey {
            val aks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (aks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
            }.generateKey()
        }

        private fun encrypt(data: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, wrapKey()) }
            return byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(data)
        }

        private fun decrypt(data: ByteArray): ByteArray {
            val ivLen = data[0].toInt()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, data, 1, ivLen))
            return c.doFinal(data, 1 + ivLen, data.size - 1 - ivLen)
        }
    }
}
