package com.arcmove.app.license

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Injectable time source for pure-Kotlin testability of offline grace period and clock rollback.
 */
interface ClockProvider {
    fun nowWallMs(): Long
    fun nowElapsedMs(): Long
}

data class SignedOfflinePayload(
    val payload: String,
    val signature: String,
    val algorithm: String = "Ed25519",
    val validUntil: String? = null
)

data class AppConfig(
    val minAppVersionCode: Int = 1,
    val latestVersionName: String = "",
    val downloadUrl: String? = null,
    val maintenanceMode: Boolean = false,
    val announcementText: String? = null
)

data class LicenseInfo(
    val licenseKey: String,
    val plan: String,
    val expiresAt: String?,
    val validUntil: String? = null
) {
    val isLifetime: Boolean
        get() = expiresAt.isNullOrBlank()
}

data class StoredLicenseSession(
    val licenseKey: String,
    val sessionToken: String,
    val plan: String,
    val expiresAt: String?,
    val signedOfflinePayload: SignedOfflinePayload,
    val lastServerTimeMs: Long,
    val lastElapsedRealtimeMs: Long,
    val lastAppConfig: AppConfig? = null
)

data class ActivateLicenseResponse(
    val sessionToken: String,
    val plan: String,
    val expiresAt: String?,
    val serverTimeMs: Long,
    val signedOfflinePayload: SignedOfflinePayload,
    val appConfig: AppConfig? = null
)

data class VerifyLicenseResponse(
    val sessionToken: String?,
    val plan: String?,
    val expiresAt: String?,
    val serverTimeMs: Long,
    val signedOfflinePayload: SignedOfflinePayload,
    val appConfig: AppConfig
)

enum class ApiErrorCode {
    INVALID_KEY,
    LICENSE_EXPIRED,
    LICENSE_REVOKED,
    DEVICE_MISMATCH,
    INVALID_TOKEN,
    MAINTENANCE_MODE,
    VALIDATION_ERROR,
    RATE_LIMITED,
    FORBIDDEN,
    SERVER_ERROR,
    UNKNOWN
}

sealed class LicenseApiResult<out T> {
    data class Success<T>(val data: T) : LicenseApiResult<T>()
    data class ApiError(
        val httpCode: Int,
        val errorCode: ApiErrorCode,
        val message: String
    ) : LicenseApiResult<Nothing>()
    data class NetworkFailure(val message: String) : LicenseApiResult<Nothing>()
}

sealed class OfflineVerificationResult {
    data class Valid(
        val info: LicenseInfo,
        val validUntilMs: Long,
        val expiresAtMs: Long?
    ) : OfflineVerificationResult()

    data class InvalidSignature(val reason: String) : OfflineVerificationResult()
    data class MalformedPayload(val reason: String) : OfflineVerificationResult()
    data class DeviceMismatch(val reason: String) : OfflineVerificationResult()
    data class ClockRollback(val reason: String) : OfflineVerificationResult()
    data class GracePeriodExpired(val reason: String) : OfflineVerificationResult()
    data class Expired(val reason: String) : OfflineVerificationResult()
}

sealed class LicenseState {
    data class ValidOnline(
        val info: LicenseInfo,
        val appConfig: AppConfig
    ) : LicenseState()

    data class ValidOffline(
        val info: LicenseInfo,
        val validUntilMs: Long,
        val appConfig: AppConfig?
    ) : LicenseState()

    data class Unactivated(val message: String? = null) : LicenseState()
    data class Expired(val message: String) : LicenseState()
    data class Revoked(val message: String) : LicenseState()
    data class DeviceMismatch(val message: String) : LicenseState()
    data class Maintenance(val message: String) : LicenseState()
    data class ForceUpdate(val appConfig: AppConfig) : LicenseState()
    data class NetworkError(val message: String) : LicenseState()
    data class ClockRollback(val message: String) : LicenseState()
}

/**
 * Pure-Kotlin utilities for license key sanitization and ISO-8601 timestamp parsing/formatting.
 */
object LicenseFormatters {

    private val HIDDEN_WHITESPACE_REGEX = Regex("[\\s\\u00A0\\u200B-\\u200D\\uFEFF]+")
    private val ALPHANUMERIC_DASH_REGEX = Regex("[^A-Z0-9-]")

    /**
     * Strips normal & hidden Unicode whitespace, uppercases, and retains only `A-Z`, `0-9`, and `-`.
     * Supports both `ARCM-XXXX-XXXX-XXXX` and `ARCM-XXXX-XXXX-XXXX-XXXX`.
     */
    fun sanitizeLicenseKey(raw: String): String {
        val noSpace = raw.replace(HIDDEN_WHITESPACE_REGEX, "").uppercase(Locale.US)
        return noSpace.replace(ALPHANUMERIC_DASH_REGEX, "")
    }

    /**
     * Auto-formats cleaned alphanumeric characters into dash-separated 4-char groups (max 5 groups
     * to support both 16-char `ARCM-XXXX-XXXX-XXXX` and 20-char `ARCM-XXXX-XXXX-XXXX-XXXX`).
     */
    fun formatLicenseKeyForDisplay(raw: String): String {
        val alnum = sanitizeLicenseKey(raw).replace("-", "").take(20)
        if (alnum.isEmpty()) return ""
        val sb = StringBuilder(alnum.length + 4)
        for (i in alnum.indices) {
            if (i > 0 && i % 4 == 0) {
                sb.append('-')
            }
            sb.append(alnum[i])
        }
        return sb.toString()
    }

    /**
     * Validates basic license key structure (e.g., `ARCM-XXXX-XXXX-XXXX` or `ARCM-XXXX-XXXX-XXXX-XXXX`).
     */
    fun isPlausibleLicenseKey(sanitized: String): Boolean {
        val compact = sanitized.replace("-", "")
        return compact.length in 12..24 && sanitized.contains('-')
    }

    /**
     * Parses ISO-8601 timestamp (e.g. `2027-01-12T10:30:26Z`, `2027-01-12T10:30:26+00:00`,
     * `2027-01-12T10:30:26.000000Z`) or numeric epoch milliseconds/seconds into epoch milliseconds.
     */
    fun parseTimestampToEpochMs(raw: String?): Long? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null

        trimmed.toLongOrNull()?.let { numeric ->
            // Heuristic: values < 10^11 are Unix seconds; otherwise milliseconds.
            return if (numeric in 1L..99_999_999_999L) numeric * 1_000L else numeric
        }

        return try {
            Instant.parse(trimmed).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    fun formatExpiryForDisplay(expiresAt: String?): String {
        if (expiresAt.isNullOrBlank()) return "Lifetime"
        val epochMs = parseTimestampToEpochMs(expiresAt) ?: return expiresAt
        return try {
            val formatter = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.forLanguageTag("id-ID"))
            Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(formatter)
        } catch (_: Exception) {
            expiresAt.substringBefore('T')
        }
    }
}
