package com.example.notely

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupCryptoTest {

    @Test
    fun encryptAndDecryptV2_roundTripsNotesAndResetsIds() {
        val original = listOf(
            Note(id = 42, title = "Secret", content = "Hello world", fontName = "Modern", tags = "work", styleMetadata = "0:5:B", timestamp = 123456L, isFavorite = true),
            Note(id = 99, title = "Second", content = "Line 1\nLine 2", fontName = "Code", tags = "", styleMetadata = "", timestamp = 654321L, isFavorite = false)
        )

        val out = ByteArrayOutputStream()
        BackupCrypto.encryptNotes(original, "Str0ng!Passphrase", out)
        val encrypted = out.toByteArray()

        // Verify v2 magic header
        assertEquals('N'.code.toByte(), encrypted[0])
        assertEquals('T'.code.toByte(), encrypted[1])
        assertEquals('L'.code.toByte(), encrypted[2])
        assertEquals('Y'.code.toByte(), encrypted[3])
        assertEquals(0x02.toByte(), encrypted[4])

        val restored = BackupCrypto.decryptNotes(ByteArrayInputStream(encrypted), "Str0ng!Passphrase")
        assertEquals(2, restored.size)
        assertEquals(0, restored[0].id)
        assertEquals("Secret", restored[0].title)
        assertEquals("Hello world", restored[0].content)
        assertEquals("Modern", restored[0].fontName)
        assertEquals("work", restored[0].tags)
        assertEquals("0:5:B", restored[0].styleMetadata)
        assertEquals(123456L, restored[0].timestamp)
        assertTrue(restored[0].isFavorite)
    }

    @Test
    fun decryptLegacyV1Backup_isBackwardsCompatible() {
        val legacyNotes = listOf(
            Note(id = 7, title = "Legacy Note", content = "Old backup content", timestamp = 11111L)
        )
        val plainBytes = Gson().toJson(legacyNotes).toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val spec = PBEKeySpec("oldpass".toCharArray(), salt, 65_536, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plainBytes)

        val legacyBlob = ByteArrayOutputStream().apply {
            write(salt)
            write(iv)
            write(ciphertext)
        }.toByteArray()

        val restored = BackupCrypto.decryptNotes(ByteArrayInputStream(legacyBlob), "oldpass")
        assertEquals(1, restored.size)
        assertEquals(0, restored[0].id)
        assertEquals("Legacy Note", restored[0].title)
        assertEquals("Old backup content", restored[0].content)
    }

    @Test(expected = Exception::class)
    fun decryptWithWrongPassword_throws() {
        val out = ByteArrayOutputStream()
        BackupCrypto.encryptNotes(listOf(Note(title = "T", content = "C")), "correct", out)
        BackupCrypto.decryptNotes(ByteArrayInputStream(out.toByteArray()), "wrong")
    }

    @Test
    fun parseAndSanitizeNotes_handlesNullFieldsSafely() {
        val craftedJson = """[{"id":5,"title":null,"content":"Safe","fontName":null,"tags":null,"styleMetadata":null}]"""
        val notes = BackupCrypto.parseAndSanitizeNotes(craftedJson)
        assertEquals(1, notes.size)
        assertEquals(0, notes[0].id)
        assertEquals("", notes[0].title)
        assertEquals("Safe", notes[0].content)
        assertEquals("Default", notes[0].fontName)
        assertEquals("", notes[0].tags)
        assertEquals("", notes[0].styleMetadata)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseAndSanitizeNotes_rejectsNonArrayPayload() {
        BackupCrypto.parseAndSanitizeNotes("null")
    }
}
