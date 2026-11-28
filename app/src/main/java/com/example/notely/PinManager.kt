package com.example.notely

import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

class PinManager(context: Context) {

    // Standard SharedPreferences (We will only store ENCRYPTED blobs here)
    private val sharedPreferences = context.getSharedPreferences("notely_secure_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ALIAS = "notely_pin_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        // --- SECURITY CONFIGURATION ---
        private const val LEGACY_ITERATIONS = 100_000
        private const val ITERATIONS = 600_000
        private const val FORMAT_V2_PREFIX = "v2"
        private const val KEY_LENGTH = 256
        private const val SALT_LENGTH = 16

        private const val MAX_ATTEMPTS = 5
        // Base lockout is 30 minutes (30 * 60 * 1000)
        private const val BASE_LOCKOUT_DURATION_MS = 1_800_000L
    }

    init {
        createKeyStoreKey()
    }

    /**
     * 1. Generate Salt.
     * 2. Slow Hash the PIN.
     * 3. Concatenate Salt + Hash.
     * 4. Encrypt the combined string using Android Keystore.
     * 5. Save the encrypted blob to SharedPreferences.
     */
    fun savePin(pin: String) {
        val salt = generateSalt()
        val hash = hashPin(pin, salt, ITERATIONS)

        // Combine version, iteration count, salt, and hash in one encrypted package
        val dataToStore = "$FORMAT_V2_PREFIX:$ITERATIONS:$salt:$hash"

        val encryptedData = encryptData(dataToStore)

        sharedPreferences.edit(commit = true) {
            putString("ENCRYPTED_PIN_DATA", encryptedData)
            putInt("FAILED_ATTEMPTS", 0)
            putLong("LOCKOUT_TIMESTAMP", 0)
            putLong("LOCKOUT_TIMESTAMP_WALL", 0)
            putLong("LOCKOUT_DURATION", 0)
            putInt("LOCKOUT_MULTIPLIER", 1) // Reset multiplier
        }
    }

    private fun verifyPinHash(inputPin: String, encryptedData: String?): Boolean {
        if (encryptedData == null) return false
        try {
            val decryptedString = decryptData(encryptedData)
            val parts = decryptedString.split(":")

            val iterations: Int
            val storedSalt: String
            val storedHash: String

            if (parts.size == 4 && parts[0] == FORMAT_V2_PREFIX) {
                iterations = parts[1].toIntOrNull()?.takeIf { it >= LEGACY_ITERATIONS } ?: return false
                storedSalt = parts[2]
                storedHash = parts[3]
            } else if (parts.size == 2) {
                // Legacy v1 format: salt:hash (100,000 iterations)
                iterations = LEGACY_ITERATIONS
                storedSalt = parts[0]
                storedHash = parts[1]
            } else {
                return false
            }

            val inputHash = hashPin(inputPin, storedSalt, iterations)
            return java.security.MessageDigest.isEqual(
                inputHash.toByteArray(Charsets.UTF_8),
                storedHash.toByteArray(Charsets.UTF_8)
            )
        } catch (_: Exception) {
            // Sentinel: Prevent information leakage from cryptographic exceptions
            return false
        }
    }

    /**
     * 1. Retrieve encrypted blob.
     * 2. Decrypt it using Android Keystore.
     * 3. Split into Salt and Hash.
     * 4. Re-hash input and compare.
     */
    fun checkPin(inputPin: String): Boolean {
        if (isLockedOut()) return false

        val encryptedData = sharedPreferences.getString("ENCRYPTED_PIN_DATA", null) ?: return false

        if (verifyPinHash(inputPin, encryptedData)) {
            resetFailures()
            return true
        } else {
            incrementFailures()
            return false
        }
    }

    fun verifyMainPinSilently(inputPin: String): Boolean {
        val encryptedData = sharedPreferences.getString("ENCRYPTED_PIN_DATA", null)
        return verifyPinHash(inputPin, encryptedData)
    }

    fun isPinSet(): Boolean {
        return sharedPreferences.contains("ENCRYPTED_PIN_DATA")
    }

    fun saveSelfDestructPin(pin: String) {
        val salt = generateSalt()
        val hash = hashPin(pin, salt, ITERATIONS)
        val dataToStore = "$FORMAT_V2_PREFIX:$ITERATIONS:$salt:$hash"
        val encryptedData = encryptData(dataToStore)
        sharedPreferences.edit(commit = true) {
            putString("ENCRYPTED_SELF_DESTRUCT_PIN_DATA", encryptedData)
        }
    }

    fun isSelfDestructPinSet(): Boolean {
        return sharedPreferences.contains("ENCRYPTED_SELF_DESTRUCT_PIN_DATA")
    }

    fun checkSelfDestructPin(inputPin: String): Boolean {
        val encryptedData = sharedPreferences.getString("ENCRYPTED_SELF_DESTRUCT_PIN_DATA", null)
        return verifyPinHash(inputPin, encryptedData)
    }

    fun clearSelfDestructPin() {
        sharedPreferences.edit(commit = true) {
            remove("ENCRYPTED_SELF_DESTRUCT_PIN_DATA")
        }
    }

    fun wipeAllSecureData() {
        sharedPreferences.edit(commit = true) { clear() }
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        } catch (_: Exception) {
            // Sentinel: Prevent information leakage from cryptographic exceptions
        }
    }

    // --- SETTINGS LOGIC ---
    fun isLockoutEnabled(): Boolean {
        return sharedPreferences.getBoolean("LOCKOUT_ENABLED", true)
    }

    fun setLockoutEnabled(enabled: Boolean) {
        sharedPreferences.edit { putBoolean("LOCKOUT_ENABLED", enabled) }
        // If the user turns off the lockout timer, completely clear any active penalties
        if (!enabled) {
            resetFailures()
        }
    }

    // --- ENCRYPTION LOGIC (Hardware Backed) ---

    private fun createKeyStoreKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)

        if (!keyStore.containsAlias(KEY_ALIAS)) {
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val keyGenParameterSpec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()

            keyGenerator.init(keyGenParameterSpec)
            keyGenerator.generateKey()
        }
    }

    private fun getSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        return keyStore.getKey(KEY_ALIAS, null) as SecretKey
    }

    private fun encryptData(data: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())

        val iv = cipher.iv
        val encryption = cipher.doFinal(data.toByteArray(Charsets.UTF_8))

        // Combine IV and CipherText
        val combined = ByteArray(iv.size + encryption.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encryption, 0, combined, iv.size, encryption.size)

        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptData(base64Data: String): String {
        val combined = Base64.decode(base64Data, Base64.NO_WRAP)
        if (combined.size <= 12) {
            throw IllegalArgumentException("Corrupted encrypted PIN blob")
        }

        // GCM IV is standard 12 bytes
        val iv = ByteArray(12)
        val encryptedData = ByteArray(combined.size - 12)

        System.arraycopy(combined, 0, iv, 0, 12)
        System.arraycopy(combined, 12, encryptedData, 0, encryptedData.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, iv) // 128 bit authentication tag length
        cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), spec)

        val decoded = cipher.doFinal(encryptedData)
        return try {
            String(decoded, Charsets.UTF_8)
        } finally {
            decoded.fill(0)
        }
    }

    // --- HELPERS (Rate Limiting & Hashing) ---

    private fun isLockedOut(): Boolean {
        if (!isLockoutEnabled()) return false
        val lockoutTime = sharedPreferences.getLong("LOCKOUT_TIMESTAMP", 0)
        if (lockoutTime == 0L) return false

        val duration = sharedPreferences.getLong("LOCKOUT_DURATION", 0)
        val now = SystemClock.elapsedRealtime()

        if (duration > 0L && lockoutTime - now > duration) {
            val lockoutTimeWall = sharedPreferences.getLong("LOCKOUT_TIMESTAMP_WALL", 0)
            return System.currentTimeMillis() < lockoutTimeWall
        }

        return now < lockoutTime
    }

    private fun incrementFailures() {
        if (!isLockoutEnabled()) return

        val failures = sharedPreferences.getInt("FAILED_ATTEMPTS", 0) + 1
        sharedPreferences.edit {
            if (failures >= MAX_ATTEMPTS) {
                val multiplier = sharedPreferences.getInt("LOCKOUT_MULTIPLIER", 1)
                val duration = BASE_LOCKOUT_DURATION_MS * multiplier

                putLong("LOCKOUT_TIMESTAMP", SystemClock.elapsedRealtime() + duration)
                putLong("LOCKOUT_TIMESTAMP_WALL", System.currentTimeMillis() + duration)
                putLong("LOCKOUT_DURATION", duration)
                putInt("LOCKOUT_MULTIPLIER", multiplier * 2) // Double it for the next lockout
                putInt("FAILED_ATTEMPTS", 0) // Reset so they get 5 fresh attempts AFTER the lockout expires
            } else {
                putInt("FAILED_ATTEMPTS", failures)
            }
        }
    }

    fun resetFailures() {
        sharedPreferences.edit {
            putInt("FAILED_ATTEMPTS", 0)
            putLong("LOCKOUT_TIMESTAMP", 0)
            putLong("LOCKOUT_TIMESTAMP_WALL", 0)
            putLong("LOCKOUT_DURATION", 0)
            putInt("LOCKOUT_MULTIPLIER", 1) // Completely resets the punishment bracket
        }
    }

    fun getFailedAttempts(): Int {
        if (!isLockoutEnabled()) return 0
        return sharedPreferences.getInt("FAILED_ATTEMPTS", 0)
    }

    fun getRemainingLockoutTime(): Long {
        if (!isLockoutEnabled()) return 0

        val lockoutTime = sharedPreferences.getLong("LOCKOUT_TIMESTAMP", 0)
        if (lockoutTime == 0L) return 0

        val duration = sharedPreferences.getLong("LOCKOUT_DURATION", 0)
        val now = SystemClock.elapsedRealtime()

        if (duration > 0L && lockoutTime - now > duration) {
            val lockoutTimeWall = sharedPreferences.getLong("LOCKOUT_TIMESTAMP_WALL", 0)
            val nowWall = System.currentTimeMillis()
            return if (nowWall < lockoutTimeWall) (lockoutTimeWall - nowWall) / 1000 else 0
        }

        return if (now < lockoutTime) (lockoutTime - now) / 1000 else 0 // returns seconds remaining
    }

    private fun generateSalt(): String {
        val random = SecureRandom()
        val salt = ByteArray(SALT_LENGTH)
        random.nextBytes(salt)
        return Base64.encodeToString(salt, Base64.NO_WRAP)
    }

    private fun hashPin(pin: String, salt: String, iterations: Int): String {
        val saltBytes = Base64.decode(salt, Base64.NO_WRAP)
        val pinChars = pin.toCharArray()
        val spec = PBEKeySpec(pinChars, saltBytes, iterations, KEY_LENGTH)
        var hashBytes: ByteArray? = null
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            hashBytes = factory.generateSecret(spec).encoded
            return Base64.encodeToString(hashBytes, Base64.NO_WRAP)
        } finally {
            spec.clearPassword()
            pinChars.fill('\u0000')
            hashBytes?.fill(0)
        }
    }
}