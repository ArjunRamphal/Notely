package com.example.notely

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("notely_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val BIOMETRIC_KEY_NAME = "notely_biometric_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val BYPASS_AUTO_LOCK_MAX_MS = 120_000L
    }

    // THEME
    private val _isDarkTheme = MutableStateFlow(prefs.getBoolean("is_dark_mode", false))
    val isDarkTheme = _isDarkTheme.asStateFlow()

    fun toggleTheme() {
        val newSetting = !_isDarkTheme.value
        _isDarkTheme.value = newSetting
        prefs.edit { putBoolean("is_dark_mode", newSetting) }
    }

    // CLIPBOARD SECURITY
    private val _isClipboardClearEnabled = MutableStateFlow(prefs.getBoolean("clipboard_autoclear", false))
    val isClipboardClearEnabled = _isClipboardClearEnabled.asStateFlow()

    fun toggleClipboardClear() {
        val newSetting = !_isClipboardClearEnabled.value
        _isClipboardClearEnabled.value = newSetting
        prefs.edit { putBoolean("clipboard_autoclear", newSetting) }
    }

    // SCRAMBLE KEYPAD
    private val _isPinScrambleEnabled = MutableStateFlow(prefs.getBoolean("pin_scramble_enabled", false))
    val isPinScrambleEnabled = _isPinScrambleEnabled.asStateFlow()

    fun togglePinScramble() {
        val newSetting = !_isPinScrambleEnabled.value
        _isPinScrambleEnabled.value = newSetting
        prefs.edit { putBoolean("pin_scramble_enabled", newSetting) }
    }

    // AUTO-SAVE NOTES
    private val _isAutoSaveEnabled = MutableStateFlow(prefs.getBoolean("auto_save_enabled", true))
    val isAutoSaveEnabled = _isAutoSaveEnabled.asStateFlow()

    fun toggleAutoSave() {
        val newSetting = !_isAutoSaveEnabled.value
        _isAutoSaveEnabled.value = newSetting
        prefs.edit { putBoolean("auto_save_enabled", newSetting) }
    }

    // AUTO-LOCK
    private val _autoLockTimeout = MutableStateFlow(prefs.getLong("auto_lock_timeout", 0L))
    val autoLockTimeout = _autoLockTimeout.asStateFlow()

    private var lastBackgroundTimestamp: Long = 0
    private var isBypassingAutoLock = false
    private var bypassAutoLockTimestamp: Long = 0L

    fun setAutoLockTimeout(timeoutMs: Long) {
        _autoLockTimeout.value = timeoutMs
        prefs.edit { putLong("auto_lock_timeout", timeoutMs) }
    }

    fun bypassAutoLock() {
        isBypassingAutoLock = true
        bypassAutoLockTimestamp = SystemClock.elapsedRealtime()
    }

    fun cancelBypassAutoLock() {
        isBypassingAutoLock = false
        bypassAutoLockTimestamp = 0L
    }

    private fun clearClipboard() {
        try {
            val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else if (clipboard.hasPrimaryClip()) {
                val clip = android.content.ClipData.newPlainText("Notely", "")
                @Suppress("UsePropertyAccessSyntax")
                clipboard.setPrimaryClip(clip)
            }
        } catch (_: Exception) {
        }
    }

    fun onAppStop() {
        lastBackgroundTimestamp = SystemClock.elapsedRealtime()

        if (isBypassingAutoLock) return

        if (_isClipboardClearEnabled.value) {
            clearClipboard()
        }

        // Lock immediately when timeout is set to "Immediately" so notes don't stay mounted in background
        if (_autoLockTimeout.value == 0L && _isAuthenticated.value) {
            _isAuthenticated.value = false
        }
    }

    fun onAppStart() {
        if (isBypassingAutoLock) {
            val bypassElapsed = SystemClock.elapsedRealtime() - bypassAutoLockTimestamp
            isBypassingAutoLock = false
            bypassAutoLockTimestamp = 0L
            if (bypassElapsed <= BYPASS_AUTO_LOCK_MAX_MS) {
                return
            }
        }

        if (_autoLockTimeout.value == -1L) return
        if (_isAuthenticated.value) {
            val elapsed = SystemClock.elapsedRealtime() - lastBackgroundTimestamp
            if (elapsed > _autoLockTimeout.value) {
                _isAuthenticated.value = false
            }
        }
    }

    // PIN LOGIC
    private val pinManager = PinManager(application)
    private val _isAuthenticated = MutableStateFlow(false)
    val isAuthenticated = _isAuthenticated.asStateFlow()

    private val _isPinSet = MutableStateFlow(pinManager.isPinSet())
    val isPinSet = _isPinSet.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage = _errorMessage.asStateFlow()

    private val _lockoutTimeRemaining = MutableStateFlow(0L)
    val lockoutTimeRemaining = _lockoutTimeRemaining.asStateFlow()

    private val _isPinLockoutEnabled = MutableStateFlow(pinManager.isLockoutEnabled())
    val isPinLockoutEnabled = _isPinLockoutEnabled.asStateFlow()

    private var lockoutTimerJob: Job? = null
    // SELF-DESTRUCT STATE
    private val _isSelfDestructSet = MutableStateFlow(pinManager.isSelfDestructPinSet())
    val isSelfDestructSet = _isSelfDestructSet.asStateFlow()

    init {
        val remaining = pinManager.getRemainingLockoutTime()
        if (remaining > 0) {
            startLockoutTimer()
        }
    }

    fun togglePinLockout() {
        val newState = !_isPinLockoutEnabled.value
        pinManager.setLockoutEnabled(newState)
        _isPinLockoutEnabled.value = newState

        if (!newState) {
            _lockoutTimeRemaining.value = 0L
            if (_errorMessage.value?.contains("attempts left") == true || _errorMessage.value?.contains("Too many attempts") == true) {
                _errorMessage.value = null
            }
        }
    }

    private fun startLockoutTimer() {
        lockoutTimerJob?.cancel()
        lockoutTimerJob = viewModelScope.launch {
            val initialRemaining = pinManager.getRemainingLockoutTime()
            if (initialRemaining <= 0) {
                _lockoutTimeRemaining.value = 0
                _errorMessage.value = null
                return@launch
            }

            val targetEndTimeMs = SystemClock.elapsedRealtime() + (initialRemaining * 1000)

            while (true) {
                val currentRemainingMs = targetEndTimeMs - SystemClock.elapsedRealtime()
                if (currentRemainingMs <= 0) {
                    break
                }
                _lockoutTimeRemaining.value = currentRemainingMs / 1000
                delay(1.seconds)
            }
            _lockoutTimeRemaining.value = 0
            _errorMessage.value = null
        }
    }

    fun setPin(newPin: String) {
        if (newPin.length >= 4) {
            pinManager.savePin(newPin)
            _isPinSet.value = true
            _isAuthenticated.value = true
            _errorMessage.value = null
        } else {
            _errorMessage.value = "PIN must be at least 4 digits"
        }
    }

    fun setSelfDestructPin(newPin: String): Boolean {
        if (pinManager.verifyMainPinSilently(newPin)) {
            _errorMessage.value = "Self-Destruct PIN cannot be the same as your main PIN."
            return false
        }
        if (newPin.length >= 4) {
            pinManager.saveSelfDestructPin(newPin)
            _isSelfDestructSet.value = true
            _errorMessage.value = null
            return true
        }
        return false
    }

    fun removeSelfDestructPin() {
        pinManager.clearSelfDestructPin()
        _isSelfDestructSet.value = false
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    fun checkPin(inputPin: String) {
        if (pinManager.isSelfDestructPinSet() && pinManager.checkSelfDestructPin(inputPin)) {
            executeSelfDestruct()
            return
        }

        val remainingTime = pinManager.getRemainingLockoutTime()
        if (remainingTime > 0) {
            startLockoutTimer()
            return
        }

        if (pinManager.checkPin(inputPin)) {
            _isAuthenticated.value = true
            _errorMessage.value = null
            _lockoutTimeRemaining.value = 0L
        } else {
            _isAuthenticated.value = false
            val newRemainingTime = pinManager.getRemainingLockoutTime()
            if (newRemainingTime > 0) {
                startLockoutTimer()
            } else {
                if (pinManager.isLockoutEnabled()) {
                    val attemptsLeft = 5 - pinManager.getFailedAttempts()
                    _errorMessage.value = "Incorrect PIN. $attemptsLeft attempts left."
                } else {
                    _errorMessage.value = "Incorrect PIN."
                }
            }
        }
    }

    fun verifyOldPin(inputPin: String): Boolean {
        if (pinManager.isSelfDestructPinSet() && pinManager.checkSelfDestructPin(inputPin)) {
            executeSelfDestruct()
            return false
        }
        return pinManager.checkPin(inputPin)
    }

    private fun executeSelfDestruct() {
        viewModelScope.launch(Dispatchers.IO) {
            NoteDatabase.destroyDatabase(getApplication())
            pinManager.wipeAllSecureData()
            deleteBiometricKey()
            clearClipboard()
            prefs.edit(commit = true) { clear() }

            launch(Dispatchers.Main) {
                _isPinSet.value = false
                _isSelfDestructSet.value = false
                _isAuthenticated.value = false
                _isBiometricEnabled.value = false
                _isClipboardClearEnabled.value = false
                _isPinScrambleEnabled.value = false
                _isAutoSaveEnabled.value = true
                _isDarkTheme.value = false
                _autoLockTimeout.value = 0L
                _isPinLockoutEnabled.value = true
                _lockoutTimeRemaining.value = 0L
                _errorMessage.value = "Device data wiped for security."
            }
        }
    }

    // --- BIOMETRIC SECURITY ---
    private val _isBiometricEnabled = MutableStateFlow(prefs.getBoolean("biometric_enabled", false))
    val isBiometricEnabled = _isBiometricEnabled.asStateFlow()

    fun toggleBiometricAuth(enabled: Boolean) {
        _isBiometricEnabled.value = enabled
        prefs.edit { putBoolean("biometric_enabled", enabled) }
    }

    fun canUseBiometrics(context: Context): Boolean {
        val biometricManager = BiometricManager.from(context)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
        return biometricManager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun deleteBiometricKey() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(BIOMETRIC_KEY_NAME)) {
                keyStore.deleteEntry(BIOMETRIC_KEY_NAME)
            }
        } catch (_: Exception) {
            // Sentinel: Prevent information leakage from cryptographic exceptions
        }
    }

    private fun getBiometricCipher(): Cipher? {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)

            if (!keyStore.containsAlias(BIOMETRIC_KEY_NAME)) {
                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE
                )
                keyGenerator.init(
                    KeyGenParameterSpec.Builder(
                        BIOMETRIC_KEY_NAME,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_CBC)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_PKCS7)
                        .setUserAuthenticationRequired(true)
                        .setInvalidatedByBiometricEnrollment(true)
                        .build()
                )
                keyGenerator.generateKey()
            }

            val secretKey = keyStore.getKey(BIOMETRIC_KEY_NAME, null) as SecretKey
            val cipher = Cipher.getInstance(
                "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_CBC}/${KeyProperties.ENCRYPTION_PADDING_PKCS7}"
            )
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            return cipher
        } catch (_: KeyPermanentlyInvalidatedException) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            keyStore.deleteEntry(BIOMETRIC_KEY_NAME)
            return null
        } catch (_: Exception) {
            return null
        }
    }

    fun showBiometricPrompt(activity: FragmentActivity) {
        if (pinManager.getRemainingLockoutTime() > 0) {
            startLockoutTimer()
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)

        val biometricPrompt = BiometricPrompt(activity, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    try {
                        // Safely verify cryptographically inside the try block
                        result.cryptoObject!!.cipher!!.doFinal("notely_auth".toByteArray(Charsets.UTF_8))
                        _isAuthenticated.value = true
                        _errorMessage.value = null
                        _lockoutTimeRemaining.value = 0L
                        pinManager.resetFailures()
                    } catch (_: Exception) {
                        _errorMessage.value = "Biometric authentication failed due to cryptographic error."
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                        _errorMessage.value = "Biometric Error: $errString"
                    }
                }
            })

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Notely")
            .setSubtitle("Confirm your identity")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        val cipher = getBiometricCipher()
        if (cipher != null) {
            biometricPrompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
        } else {
            // Fallback or error if cipher generation fails (e.g. key invalidated and setup needed)
            _errorMessage.value = "Biometric Error: Cryptographic key invalid. Please re-enroll."
        }
    }

    // NOTE LOGIC (Database is only unlocked/opened once authenticated)
    @OptIn(ExperimentalCoroutinesApi::class)
    val allNotes = isAuthenticated.flatMapLatest { authenticated ->
        if (authenticated) {
            flow {
                emitAll(NoteDatabase.getDatabase(getApplication()).noteDao().getAllNotes())
            }.flowOn(Dispatchers.IO)
        } else {
            flowOf(emptyList())
        }
    }

    suspend fun saveNoteSynchronous(
        existingNote: Note?,
        title: String,
        content: String,
        fontName: String,
        tags: String,
        styleMetadata: String
    ): Note {
        if (existingNote != null &&
            existingNote.title == title &&
            existingNote.content == content &&
            existingNote.fontName == fontName &&
            existingNote.tags == tags &&
            existingNote.styleMetadata == styleMetadata
        ) {
            return existingNote
        }

        val note = Note(
            id = existingNote?.id ?: 0,
            title = title,
            content = content,
            fontName = fontName,
            tags = tags,
            styleMetadata = styleMetadata,
            timestamp = System.currentTimeMillis(),
            isFavorite = existingNote?.isFavorite ?: false
        )

        val newId = withContext(Dispatchers.IO) {
            val dao = NoteDatabase.getDatabase(getApplication()).noteDao()
            if (existingNote == null || existingNote.id == 0) {
                dao.insert(note).toInt()
            } else {
                dao.update(note)
                existingNote.id
            }
        }

        return note.copy(id = newId)
    }

    fun deleteNote(note: Note) {
        viewModelScope.launch(Dispatchers.IO) {
            NoteDatabase.getDatabase(getApplication()).noteDao().delete(note)
        }
    }

    fun toggleFavorite(note: Note) {
        viewModelScope.launch(Dispatchers.IO) {
            val updatedNote = note.copy(isFavorite = !note.isFavorite)
            NoteDatabase.getDatabase(getApplication()).noteDao().update(updatedNote)
        }
    }

    // ENCRYPTED IMPORT / EXPORT LOGIC
    fun exportEncryptedNotes(uri: Uri, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val notesList = NoteDatabase.getDatabase(getApplication()).noteDao().getAllNotes().first()
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { output ->
                    BackupCrypto.encryptNotes(notesList, password, output)
                }
            } catch (_: Exception) {
                _errorMessage.value = "Export Failed: An error occurred during encryption."
            }
        }
    }

    fun importEncryptedNotes(uri: Uri, password: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    val notesToInsert = BackupCrypto.decryptNotes(input, password)
                    NoteDatabase.getDatabase(getApplication()).noteDao().insertAll(notesToInsert)
                }
                _errorMessage.value = "Import Successful"
            } catch (_: Exception) {
                _errorMessage.value = "Import Failed: Incorrect Password or Corrupt File"
            }
        }
    }
}