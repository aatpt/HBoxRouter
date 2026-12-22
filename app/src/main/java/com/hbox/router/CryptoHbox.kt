package com.hbox.router

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object CryptoHbox {
    private const val PREFIX = "HBOX1:"
    private const val SEED = "HBoxRouter_TV_2026_SecureKey_#67"

    private fun secretKey(): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256").digest(SEED.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    private fun ivSpec(): IvParameterSpec {
        val iv = ByteArray(16) { (it * 7 + 13).toByte() }
        return IvParameterSpec(iv)
    }

    fun encrypt(plainUri: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(), ivSpec())
        val encrypted = cipher.doFinal(plainUri.trim().toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    fun decrypt(content: String): String {
        val trimmed = content.trim()
        if (trimmed.startsWith("vless://", ignoreCase = true) ||
            trimmed.startsWith("vmess://", ignoreCase = true) ||
            trimmed.startsWith("trojan://", ignoreCase = true)
        ) {
            return trimmed
        }
        require(trimmed.startsWith(PREFIX)) { "صيغة ملف .hbox أو الرابط غير صالحة" }
        val b64 = trimmed.removePrefix(PREFIX).trim()
        val raw = Base64.decode(b64, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), ivSpec())
        return String(cipher.doFinal(raw), Charsets.UTF_8).trim()
    }
}
