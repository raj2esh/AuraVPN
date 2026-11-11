package app.auravpn.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.auravpn.data.api.AllocateResponseDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What must survive a process restart to resume or cleanly end a live session. Wiped on disconnect. */
@Serializable data class StoredSession(val privateKey: String, val response: AllocateResponseDto)

/**
 * The WireGuard private key and session token only ever touch disk inside this AES-256-GCM blob, sealed by a
 * non-exportable Android Keystore key. They are generated per connection and deleted on disconnect.
 */
class SessionVault(private val dir: File, private val alias: String = "auravpn_vault_v1") {
    constructor(context: Context) : this(context.noBackupFilesDir)

    private val file get() = File(dir, "session.bin")
    private val json = Json { ignoreUnknownKeys = true }

    private fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).setRandomizedEncryptionRequired(true).build())
        return g.generateKey()
    }

    fun save(s: StoredSession) {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key(true)!!); c.updateAAD(AAD)
        val blob = c.iv + c.doFinal(json.encodeToString(s).toByteArray())
        dir.mkdirs()
        val tmp = File(dir, "session.tmp"); tmp.writeBytes(blob)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** Returns null (and removes the file) if the blob is missing, damaged or the Keystore key is gone. */
    fun load(): StoredSession? {
        if (!file.exists()) return null
        return try {
            val b = file.readBytes(); require(b.size > 12 + 16)
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(false) ?: error("no key"), GCMParameterSpec(128, b, 0, 12)); c.updateAAD(AAD)
            json.decodeFromString<StoredSession>(c.doFinal(b, 12, b.size - 12).decodeToString())
        } catch (e: Exception) { clear(); null }
    }

    fun clear() { runCatching { file.delete() }; runCatching { File(dir, "session.tmp").delete() } }

    companion object { private val AAD = "auravpn-session-v1".toByteArray() }
}
