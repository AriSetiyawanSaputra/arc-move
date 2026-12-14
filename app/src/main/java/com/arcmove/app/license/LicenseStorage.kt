package com.arcmove.app.license

import com.arcmove.app.util.SecurePrefsManager

/**
 * Storage contract for license sessions (enables pure-JVM unit testing of `LicenseManager`).
 */
interface LicenseStore {
    fun loadSession(): StoredLicenseSession?
    fun saveSession(session: StoredLicenseSession): Boolean
    fun updateAppConfig(appConfig: AppConfig): Boolean
    fun clearSession()
}

/**
 * Encrypted, atomic license storage backed by [SecurePrefsManager] (Android Keystore AES/GCM).
 * Stores the complete session as a single encrypted JSON bundle so writes and clears are atomic.
 * Never logs plaintext keys, tokens, or payloads.
 */
class LicenseStorage(
    private val securePrefs: SecurePrefsManager
) : LicenseStore {

    @Synchronized
    override fun loadSession(): StoredLicenseSession? {
        val jsonStr = securePrefs.getEncryptedString(KEY_LICENSE_SESSION) ?: return null
        return parseSessionJson(jsonStr)
    }

    @Synchronized
    override fun saveSession(session: StoredLicenseSession): Boolean {
        val jsonStr = serializeSessionJson(session)
        return securePrefs.putEncryptedString(KEY_LICENSE_SESSION, jsonStr)
    }

    @Synchronized
    override fun updateAppConfig(appConfig: AppConfig): Boolean {
        val existing = loadSession() ?: return false
        return saveSession(existing.copy(lastAppConfig = appConfig))
    }

    @Synchronized
    override fun clearSession() {
        securePrefs.remove(KEY_LICENSE_SESSION)
    }

    companion object {
        private const val KEY_LICENSE_SESSION = "license_session_bundle_v2"

        internal fun serializeSessionJson(session: StoredLicenseSession): String {
            val signedMap = linkedMapOf<String, Any?>(
                "payload" to session.signedOfflinePayload.payload,
                "signature" to session.signedOfflinePayload.signature,
                "algorithm" to session.signedOfflinePayload.algorithm,
                "valid_until" to session.signedOfflinePayload.validUntil
            )
            val root = linkedMapOf<String, Any?>(
                "license_key" to session.licenseKey,
                "session_token" to session.sessionToken,
                "plan" to session.plan,
                "expires_at" to session.expiresAt,
                "last_server_time_ms" to session.lastServerTimeMs,
                "last_elapsed_realtime_ms" to session.lastElapsedRealtimeMs,
                "signed_offline_payload" to signedMap
            )
            session.lastAppConfig?.let { cfg ->
                root["last_app_config"] = linkedMapOf<String, Any?>(
                    "min_app_version_code" to cfg.minAppVersionCode,
                    "latest_version_name" to cfg.latestVersionName,
                    "download_url" to cfg.downloadUrl,
                    "maintenance_mode" to cfg.maintenanceMode,
                    "announcement_text" to cfg.announcementText
                )
            }
            return MinimalJson.encode(root)
        }

        internal fun parseSessionJson(rawJson: String): StoredLicenseSession? {
            return try {
                val root = MinimalJson.parseObject(rawJson) ?: return null
                val licenseKey = MinimalJson.optString(root, "license_key", "").trim()
                val sessionToken = MinimalJson.optString(root, "session_token", "").trim()
                val signedObj = MinimalJson.optObject(root, "signed_offline_payload") ?: return null
                val payload = MinimalJson.optString(signedObj, "payload", "")
                val signature = MinimalJson.optString(signedObj, "signature", "")
                if (licenseKey.isEmpty() || sessionToken.isEmpty() || payload.isEmpty() || signature.isEmpty()) {
                    return null
                }

                val expiresAt = MinimalJson.optNullableString(root, "expires_at")
                val validUntil = MinimalJson.optNullableString(signedObj, "valid_until")

                val appConfig = MinimalJson.optObject(root, "last_app_config")?.let { cfg ->
                    AppConfig(
                        minAppVersionCode = MinimalJson.optInt(cfg, "min_app_version_code", 1),
                        latestVersionName = MinimalJson.optString(cfg, "latest_version_name", ""),
                        downloadUrl = MinimalJson.optNullableString(cfg, "download_url"),
                        maintenanceMode = MinimalJson.optBoolean(cfg, "maintenance_mode", false),
                        announcementText = MinimalJson.optNullableString(cfg, "announcement_text")
                    )
                }

                StoredLicenseSession(
                    licenseKey = licenseKey,
                    sessionToken = sessionToken,
                    plan = MinimalJson.optString(root, "plan", "ACTIVE"),
                    expiresAt = expiresAt,
                    signedOfflinePayload = SignedOfflinePayload(
                        payload = payload,
                        signature = signature,
                        algorithm = MinimalJson.optString(signedObj, "algorithm", "Ed25519"),
                        validUntil = validUntil
                    ),
                    lastServerTimeMs = MinimalJson.optLong(root, "last_server_time_ms", 0L),
                    lastElapsedRealtimeMs = MinimalJson.optLong(root, "last_elapsed_realtime_ms", 0L),
                    lastAppConfig = appConfig
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
