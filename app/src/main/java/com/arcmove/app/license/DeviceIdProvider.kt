package com.arcmove.app.license

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Abstraction for device identity so `LicenseManager` can be unit-tested without Android framework.
 */
interface DeviceIdentity {
    fun getDeviceHash(): String
    fun getDeviceModel(): String
}

/**
 * Deterministic per-device identity provider.
 * Generates a 64-char lowercase hex SHA-256 hash of `ANDROID_ID + ":arcmove-v2"`.
 * Never logs raw ANDROID_ID or resulting hash.
 */
class DeviceIdProvider(context: Context) : DeviceIdentity {

    private val appContext = context.applicationContext

    @Volatile
    private var cachedHash: String? = null

    @SuppressLint("HardwareIds")
    override fun getDeviceHash(): String {
        cachedHash?.let { return it }
        val androidId = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
                ?.trim()
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
        val seed = if (androidId.isNotEmpty()) {
            androidId
        } else {
            "${Build.BRAND}:${Build.DEVICE}:${Build.MODEL}:${Build.HARDWARE}"
        }
        val computed = computeDeviceHash(seed)
        cachedHash = computed
        return computed
    }

    override fun getDeviceModel(): String {
        return buildDeviceModel(Build.MANUFACTURER, Build.MODEL)
    }

    companion object {
        private const val HASH_SALT = ":arcmove-v2"

        fun computeDeviceHash(androidId: String): String {
            val input = "${androidId.trim()}$HASH_SALT"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                hex.append(HEX_CHARS[v ushr 4])
                hex.append(HEX_CHARS[v and 0x0F])
            }
            return hex.toString()
        }

        fun buildDeviceModel(manufacturer: String?, model: String?): String {
            val mfr = manufacturer?.trim().orEmpty()
            val mdl = model?.trim().orEmpty()
            val combined = when {
                mfr.isEmpty() -> mdl
                mdl.isEmpty() -> mfr
                mdl.startsWith(mfr, ignoreCase = true) -> mdl
                else -> "$mfr $mdl"
            }.trim()
            return combined.ifEmpty { "Android Device" }.take(120)
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
