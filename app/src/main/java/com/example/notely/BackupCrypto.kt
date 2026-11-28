package com.example.notely

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object BackupCrypto {
    private val MAGIC_V2 = byteArrayOf('N'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(), 'Y'.code.toByte(), 0x02)
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val KEY_SIZE = 256
    private const val GCM_TAG_BITS = 128
    private const val LEGACY_V1_ITERATIONS = 65_536
    private const val V2_ITERATIONS = 600_000
    internal const val MAX_BACKUP_BYTES = 50 * 1024 * 1024 // 50 MB DoS guard

    private val gson = Gson()

    fun encryptNotes(notes: List<Note>, password: String, output: OutputStream) {
        val jsonString = gson.toJson(notes)
        val plainBytes = jsonString.toByteArray(Charsets.UTF_8)
        val salt = ByteArray(SALT_SIZE)
        SecureRandom().nextBytes(salt)

        val keyBytes = deriveKeyBytes(password, salt, V2_ITERATIONS)
        try {
            val secretKey: SecretKey = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val encryptedBytes = cipher.doFinal(plainBytes)

            output.write(MAGIC_V2)
            output.write(salt)
            output.write(iv)
            output.write(encryptedBytes)
        } finally {
            plainBytes.fill(0)
            keyBytes.fill(0)
        }
    }

    fun decryptNotes(input: InputStream, password: String): List<Note> {
        val allBytes = readBounded(input, MAX_BACKUP_BYTES)
        val isV2 = allBytes.size > MAGIC_V2.size + SALT_SIZE + IV_SIZE &&
            MAGIC_V2.indices.all { allBytes[it] == MAGIC_V2[it] }

        val offset = if (isV2) MAGIC_V2.size else 0
        val iterations = if (isV2) V2_ITERATIONS else LEGACY_V1_ITERATIONS

        if (allBytes.size <= offset + SALT_SIZE + IV_SIZE) {
            throw IllegalArgumentException("Invalid backup format")
        }

        val salt = allBytes.copyOfRange(offset, offset + SALT_SIZE)
        val iv = allBytes.copyOfRange(offset + SALT_SIZE, offset + SALT_SIZE + IV_SIZE)
        val encryptedBytes = allBytes.copyOfRange(offset + SALT_SIZE + IV_SIZE, allBytes.size)

        val keyBytes = deriveKeyBytes(password, salt, iterations)
        var plainBytes: ByteArray? = null
        try {
            val secretKey: SecretKey = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            plainBytes = cipher.doFinal(encryptedBytes)
            val jsonString = String(plainBytes, Charsets.UTF_8)
            return parseAndSanitizeNotes(jsonString)
        } finally {
            keyBytes.fill(0)
            plainBytes?.fill(0)
        }
    }

    internal fun parseAndSanitizeNotes(jsonString: String): List<Note> {
        val root = JsonParser.parseString(jsonString)
        if (!root.isJsonArray) {
            throw IllegalArgumentException("Invalid backup payload")
        }

        val result = mutableListOf<Note>()
        for (element in root.asJsonArray) {
            if (!element.isJsonObject) continue
            val obj = element.asJsonObject
            val title = obj.get("title")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val content = obj.get("content")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val fontName = obj.get("fontName")?.takeIf { !it.isJsonNull }?.asString ?: "Default"
            val tags = obj.get("tags")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val styleMetadata = obj.get("styleMetadata")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val timestamp = obj.get("timestamp")?.takeIf { !it.isJsonNull }?.asLong ?: System.currentTimeMillis()
            val isFavorite = obj.get("isFavorite")?.takeIf { !it.isJsonNull }?.asBoolean ?: false

            result.add(
                Note(
                    id = 0,
                    title = title,
                    content = content,
                    fontName = fontName,
                    tags = tags,
                    styleMetadata = styleMetadata,
                    timestamp = timestamp,
                    isFavorite = isFavorite
                )
            )
        }
        return result
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Backup file exceeds maximum allowed size")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun deriveKeyBytes(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val passwordChars = password.toCharArray()
        val spec = PBEKeySpec(passwordChars, salt, iterations, KEY_SIZE)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            passwordChars.fill('\u0000')
        }
    }
}
