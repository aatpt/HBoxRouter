package com.hbox.router

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object CryptoHbox {
    private const val HEADER = "HBOX1:"
    private const val SECRET_SEED = "HBoxRouter_TV_2026_SecureKey_#67"
    private val IV_BYTES = ByteArray(16) { (it * 7 + 13).toByte() }

    private fun getKey(): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
        val keyBytes = digest.digest(SECRET_SEED.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, "AES")
    }

    fun encryptToHbox(rawVless: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, getKey(), IvParameterSpec(IV_BYTES))
        val encrypted = cipher.doFinal(rawVless.trim().toByteArray(Charsets.UTF_8))
        val b64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return HEADER + b64
    }

    fun decryptFromHbox(content: String): String {
        val trimmed = content.trim()
        if (trimmed.startsWith("vless://", ignoreCase = true)) {
            return trimmed
        }
        if (!trimmed.startsWith(HEADER)) {
            throw IllegalArgumentException("صيغة ملف .hbox غير صالحة")
        }
        val b64 = trimmed.removePrefix(HEADER).trim()
        val encrypted = Base64.decode(b64, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, getKey(), IvParameterSpec(IV_BYTES))
        val decrypted = cipher.doFinal(encrypted)
        return String(decrypted, Charsets.UTF_8).trim()
    }
}
