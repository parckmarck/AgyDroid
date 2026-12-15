package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class InstalledBinaryMetadata(
    val version: String,
    val sha256: String,
    val trustLevel: AgyBinaryManager.SourceTrustLevel,
    val sourceDescription: String,
    val installedAtEpochMs: Long,
)

/**
 * Abstraction for storing runtime secrets (Gemini API Key, proxy credentials) and binary metadata.
 * Backed on Android by Keystore-encrypted `EncryptedSharedPreferences` (`allowBackup="false"`),
 * and on JVM unit tests by [InMemoryRuntimeSecretStore].
 */
interface RuntimeSecretStore {
    var httpProxyUrl: String?
    var geminiApiKey: String?
    var thirdPartyApiKey: String?
    var thirdPartyApiConfig: ThirdPartyApiConfig?
    var selectedModelId: String?
    var selectedEffortLevel: String?
    var preferredAuthMode: AgyAuthManager.AuthMode
    var activeBinaryMetadata: InstalledBinaryMetadata?
    var backupBinaryMetadata: InstalledBinaryMetadata?
    var onboardingCompleted: Boolean
    var mountSdcardEnabled: Boolean
    var useSdcardWorkspace: Boolean
    var v2DeviceControlMode: String?
    var v2UserBlockedPackages: Set<String>
    var v2EmergencyOverlayEnabled: Boolean

    fun clearAuthSecrets() {
        clearAuthSecretsSynchronously()
    }

    fun clearAuthSecretsSynchronously(): Boolean {
        httpProxyUrl = null
        geminiApiKey = null
        thirdPartyApiKey = null
        v2DeviceControlMode = null
        preferredAuthMode = AgyAuthManager.AuthMode.UNAUTHENTICATED
        return httpProxyUrl == null && geminiApiKey == null &&
            thirdPartyApiKey == null &&
            v2DeviceControlMode == null &&
            preferredAuthMode == AgyAuthManager.AuthMode.UNAUTHENTICATED
    }
}

class InMemoryRuntimeSecretStore(
    @Volatile override var httpProxyUrl: String? = null,
    @Volatile override var geminiApiKey: String? = null,
    @Volatile override var thirdPartyApiKey: String? = null,
    @Volatile override var thirdPartyApiConfig: ThirdPartyApiConfig? = null,
    @Volatile override var selectedModelId: String? = null,
    @Volatile override var selectedEffortLevel: String? = null,
    @Volatile override var preferredAuthMode: AgyAuthManager.AuthMode = AgyAuthManager.AuthMode.UNAUTHENTICATED,
    @Volatile override var activeBinaryMetadata: InstalledBinaryMetadata? = null,
    @Volatile override var backupBinaryMetadata: InstalledBinaryMetadata? = null,
    @Volatile override var onboardingCompleted: Boolean = false,
    @Volatile override var mountSdcardEnabled: Boolean = false,
    @Volatile override var useSdcardWorkspace: Boolean = false,
    @Volatile override var v2DeviceControlMode: String? = null,
    @Volatile override var v2UserBlockedPackages: Set<String> = emptySet(),
    @Volatile override var v2EmergencyOverlayEnabled: Boolean = true,
) : RuntimeSecretStore

@Suppress("DEPRECATION")
class AndroidEncryptedSecretStore(
    context: Context,
) : RuntimeSecretStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prefs: SharedPreferences by lazy {
        val appContext = context.applicationContext
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override var httpProxyUrl: String?
        get() = prefs.getString(KEY_HTTP_PROXY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_HTTP_PROXY) else putString(KEY_HTTP_PROXY, value.trim())
            }.apply()
        }

    override var geminiApiKey: String?
        get() = prefs.getString(KEY_GEMINI_API_KEY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_GEMINI_API_KEY) else putString(KEY_GEMINI_API_KEY, value.trim())
            }.apply()
        }

    override var thirdPartyApiKey: String?
        get() = prefs.getString(KEY_THIRD_PARTY_API_KEY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_THIRD_PARTY_API_KEY)
                } else {
                    putString(KEY_THIRD_PARTY_API_KEY, value.trim())
                }
            }.apply()
        }

    override var thirdPartyApiConfig: ThirdPartyApiConfig?
        get() = prefs.getString(KEY_THIRD_PARTY_CONFIG, null)?.let { raw ->
            runCatching { json.decodeFromString(ThirdPartyApiConfig.serializer(), raw) }.getOrNull()
        }
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove(KEY_THIRD_PARTY_CONFIG)
                } else {
                    putString(
                        KEY_THIRD_PARTY_CONFIG,
                        json.encodeToString(ThirdPartyApiConfig.serializer(), value),
                    )
                }
            }.apply()
        }

    override var selectedModelId: String?
        get() = prefs.getString(KEY_SELECTED_MODEL_ID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_SELECTED_MODEL_ID) else putString(KEY_SELECTED_MODEL_ID, value.trim())
            }.apply()
        }

    override var selectedEffortLevel: String?
        get() = prefs.getString(KEY_SELECTED_EFFORT_LEVEL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_SELECTED_EFFORT_LEVEL)
                } else {
                    putString(KEY_SELECTED_EFFORT_LEVEL, value.trim().lowercase())
                }
            }.apply()
        }

    override var preferredAuthMode: AgyAuthManager.AuthMode
        get() {
            val raw = prefs.getString(KEY_AUTH_MODE, null) ?: return AgyAuthManager.AuthMode.UNAUTHENTICATED
            return runCatching { AgyAuthManager.AuthMode.valueOf(raw) }
                .getOrDefault(AgyAuthManager.AuthMode.UNAUTHENTICATED)
        }
        set(value) {
            prefs.edit().putString(KEY_AUTH_MODE, value.name).apply()
        }

    override var activeBinaryMetadata: InstalledBinaryMetadata?
        get() = prefs.getString(KEY_ACTIVE_BINARY_META, null)?.let { raw ->
            runCatching { json.decodeFromString(InstalledBinaryMetadata.serializer(), raw) }.getOrNull()
        }
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove(KEY_ACTIVE_BINARY_META)
                } else {
                    putString(
                        KEY_ACTIVE_BINARY_META,
                        json.encodeToString(InstalledBinaryMetadata.serializer(), value),
                    )
                }
            }.apply()
        }

    override var backupBinaryMetadata: InstalledBinaryMetadata?
        get() = prefs.getString(KEY_BACKUP_BINARY_META, null)?.let { raw ->
            runCatching { json.decodeFromString(InstalledBinaryMetadata.serializer(), raw) }.getOrNull()
        }
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove(KEY_BACKUP_BINARY_META)
                } else {
                    putString(
                        KEY_BACKUP_BINARY_META,
                        json.encodeToString(InstalledBinaryMetadata.serializer(), value),
                    )
                }
            }.apply()
        }

    override var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()
        }

    override var mountSdcardEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOUNT_SDCARD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MOUNT_SDCARD_ENABLED, value).apply()
        }

    override var useSdcardWorkspace: Boolean
        get() = prefs.getBoolean(KEY_USE_SDCARD_WORKSPACE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_USE_SDCARD_WORKSPACE, value).apply()
        }

    override var v2DeviceControlMode: String?
        get() = prefs.getString(KEY_V2_DEVICE_CONTROL_MODE, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_V2_DEVICE_CONTROL_MODE)
                } else {
                    putString(KEY_V2_DEVICE_CONTROL_MODE, value.trim())
                }
            }.apply()
        }

    override var v2EmergencyOverlayEnabled: Boolean
        get() = prefs.getBoolean("v2_emergency_overlay_enabled", true)
        set(value) { prefs.edit().putBoolean("v2_emergency_overlay_enabled", value).apply() }

    override var v2UserBlockedPackages: Set<String>
        get() = prefs.getStringSet(KEY_V2_USER_BLOCKED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        set(value) {
            val cleaned = value.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            prefs.edit().putStringSet(KEY_V2_USER_BLOCKED_PACKAGES, cleaned).apply()
        }

    override fun clearAuthSecretsSynchronously(): Boolean {
        val committed = prefs.edit()
            .remove(KEY_HTTP_PROXY)
            .remove(KEY_GEMINI_API_KEY)
            .remove(KEY_THIRD_PARTY_API_KEY)
            .remove(KEY_V2_DEVICE_CONTROL_MODE)
            .putString(KEY_AUTH_MODE, AgyAuthManager.AuthMode.UNAUTHENTICATED.name)
            .commit()
        return committed &&
            httpProxyUrl == null &&
            geminiApiKey == null &&
            thirdPartyApiKey == null &&
            v2DeviceControlMode == null &&
            preferredAuthMode == AgyAuthManager.AuthMode.UNAUTHENTICATED
    }

    companion object {
        private const val PREFS_FILE_NAME = "agydroid_secure_runtime_prefs"
        private const val KEY_HTTP_PROXY = "http_proxy_url"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_THIRD_PARTY_API_KEY = "third_party_api_key"
        private const val KEY_THIRD_PARTY_CONFIG = "third_party_api_config"
        private const val KEY_SELECTED_MODEL_ID = "selected_model_id"
        private const val KEY_SELECTED_EFFORT_LEVEL = "selected_effort_level"
        private const val KEY_AUTH_MODE = "preferred_auth_mode"
        private const val KEY_ACTIVE_BINARY_META = "active_binary_metadata"
        private const val KEY_BACKUP_BINARY_META = "backup_binary_metadata"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_MOUNT_SDCARD_ENABLED = "mount_sdcard_enabled"
        private const val KEY_USE_SDCARD_WORKSPACE = "use_sdcard_workspace"
        private const val KEY_V2_DEVICE_CONTROL_MODE = "v2_device_control_mode"
        private const val KEY_V2_USER_BLOCKED_PACKAGES = "v2_user_blocked_packages"
    }
}
