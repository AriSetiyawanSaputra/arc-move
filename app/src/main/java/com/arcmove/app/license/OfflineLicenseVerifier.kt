package com.arcmove.app.license

import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin offline license verifier enforcing:
 * 1. Cryptographic Ed25519 signature verification over `signed_offline_payload`
 * 2. Exact `device_hash` & `license_key` binding inside the signed JSON payload
 * 3. System clock rollback protection (both normal monotonic drift & post-reboot)
 * 4. 48-hour offline grace period (`valid_until`) and license expiry (`expires_at`, nullable for Lifetime)
 */
class OfflineLicenseVerifier(
    private val publicKeyBase64: String,
    private val clockProvider: ClockProvider
) {

    @Volatile
    private var lastVerifiedPair: Pair<String, String>? = null

    fun verify(
        signedPayload: SignedOfflinePayload,
        expectedDeviceHash: String,
        expectedLicenseKey: String,
        lastServerTimeMs: Long,
        lastElapsedRealtimeMs: Long
    ): OfflineVerificationResult {
        val key = publicKeyBase64.trim()
        if (key.isEmpty()) {
            return OfflineVerificationResult.InvalidSignature(
                "Kunci publik Ed25519 belum dikonfigurasi pada build aplikasi."
            )
        }

        if (!signedPayload.algorithm.equals("Ed25519", ignoreCase = true)) {
            return OfflineVerificationResult.InvalidSignature(
                "Algoritma tanda tangan tidak didukung: ${signedPayload.algorithm}."
            )
        }

        val payloadStr = signedPayload.payload
        val signatureStr = signedPayload.signature.trim()
        if (payloadStr.isBlank() || signatureStr.isBlank()) {
            return OfflineVerificationResult.MalformedPayload("Payload lisensi offline kosong.")
        }

        val decodedPayloadBytes = Ed25519Verifier.decodeBase64Strict(payloadStr)
        val payloadLiteralBytes = payloadStr.toByteArray(StandardCharsets.UTF_8)

        // Verify signature against either the exact decoded JSON bytes OR the literal payload string
        // (supports both PHP sodium_crypto_sign_detached($json, $sk) and signing the Base64 string).
        // Both are cryptographically unforgeable without the server's Ed25519 private key.
        val pair = payloadStr to signatureStr
        val signatureOk = if (lastVerifiedPair == pair) {
            true
        } else {
            val verified = (decodedPayloadBytes != null &&
                Ed25519Verifier.verifyBase64(key, decodedPayloadBytes, signatureStr)) ||
                Ed25519Verifier.verifyBase64(key, payloadLiteralBytes, signatureStr)
            if (verified) {
                lastVerifiedPair = pair
            }
            verified
        }

        if (!signatureOk) {
            return OfflineVerificationResult.InvalidSignature(
                "Tanda tangan kriptografi lisensi offline tidak valid."
            )
        }

        val jsonText = extractVerifiedJsonText(payloadStr, decodedPayloadBytes)
            ?: return OfflineVerificationResult.MalformedPayload("Payload lisensi offline tidak dapat dibaca.")

        val json = try {
            MinimalJson.parseObject(jsonText)
        } catch (_: Exception) {
            null
        } ?: return OfflineVerificationResult.MalformedPayload("Format JSON payload lisensi rusak.")

        // Verify exact device_hash & license_key inside the cryptographically signed payload.
        val payloadDeviceHash = MinimalJson.optString(json, "device_hash", "").trim()
        if (payloadDeviceHash.isEmpty() || !payloadDeviceHash.equals(expectedDeviceHash.trim(), ignoreCase = true)) {
            return OfflineVerificationResult.DeviceMismatch(
                "Lisensi offline tidak cocok dengan perangkat ini."
            )
        }

        val payloadLicenseKey = (
            MinimalJson.optString(json, "license_key", "")
                .ifBlank { MinimalJson.optString(json, "key", "") }
            ).trim()
        val normalizedExpectedKey = LicenseFormatters.sanitizeLicenseKey(expectedLicenseKey)
        val normalizedPayloadKey = LicenseFormatters.sanitizeLicenseKey(payloadLicenseKey)
        if (normalizedPayloadKey.isEmpty() || normalizedPayloadKey != normalizedExpectedKey) {
            return OfflineVerificationResult.InvalidSignature(
                "Kode lisensi pada payload tidak cocok."
            )
        }

        // Clock rollback protection (tolerance: 5 minutes)
        val nowWallMs = clockProvider.nowWallMs()
        val nowElapsedMs = clockProvider.nowElapsedMs()
        var effectiveNowMs = nowWallMs

        if (lastServerTimeMs > 0L) {
            if (lastElapsedRealtimeMs > 0L && nowElapsedMs >= lastElapsedRealtimeMs) {
                val elapsedDeltaMs = nowElapsedMs - lastElapsedRealtimeMs
                val expectedWallMs = lastServerTimeMs + elapsedDeltaMs
                if (nowWallMs + CLOCK_ROLLBACK_TOLERANCE_MS < expectedWallMs) {
                    return OfflineVerificationResult.ClockRollback(
                        "Jam sistem perangkat terdeteksi mundur. Aktifkan waktu otomatis & hubungkan internet untuk verifikasi."
                    )
                }
                if (expectedWallMs > effectiveNowMs) {
                    effectiveNowMs = expectedWallMs
                }
            } else {
                // Device rebooted (elapsedRealtime reset below lastElapsedRealtimeMs)
                if (nowWallMs + CLOCK_ROLLBACK_TOLERANCE_MS < lastServerTimeMs) {
                    return OfflineVerificationResult.ClockRollback(
                        "Jam sistem perangkat lebih mundur dari waktu server terakhir. Hubungkan internet untuk verifikasi."
                    )
                }
            }
        }

        // Authoritative valid_until MUST come from inside the signed JSON payload.
        val innerValidUntilRaw = readOptionalString(json, "valid_until")
            ?: readOptionalString(json, "offline_valid_until")
            ?: readOptionalString(json, "valid_until_ms")
        val innerValidUntilMs = LicenseFormatters.parseTimestampToEpochMs(innerValidUntilRaw)
            ?: return OfflineVerificationResult.MalformedPayload(
                "Batas masa tenggang offline (valid_until) tidak ditemukan pada payload."
            )

        val outerValidUntilMs = LicenseFormatters.parseTimestampToEpochMs(signedPayload.validUntil)
        val effectiveValidUntilMs = if (outerValidUntilMs != null) {
            minOf(innerValidUntilMs, outerValidUntilMs)
        } else {
            innerValidUntilMs
        }

        if (effectiveNowMs >= effectiveValidUntilMs) {
            return OfflineVerificationResult.GracePeriodExpired(
                "Masa tenggang offline 48 jam telah berakhir. Hubungkan internet untuk verifikasi ulang."
            )
        }

        // Check license expiry (null = Lifetime).
        val expiresAtRaw = readOptionalString(json, "expires_at")
            ?: readOptionalString(json, "expires_at_ms")
        val expiresAtMs = LicenseFormatters.parseTimestampToEpochMs(expiresAtRaw)
        if (expiresAtMs != null && effectiveNowMs >= expiresAtMs) {
            return OfflineVerificationResult.Expired(
                "Masa berlaku lisensi Anda telah berakhir."
            )
        }

        val plan = readOptionalString(json, "plan") ?: "ACTIVE"
        return OfflineVerificationResult.Valid(
            info = LicenseInfo(
                licenseKey = payloadLicenseKey,
                plan = plan,
                expiresAt = expiresAtRaw,
                validUntil = innerValidUntilRaw
            ),
            validUntilMs = effectiveValidUntilMs,
            expiresAtMs = expiresAtMs
        )
    }

    private fun extractVerifiedJsonText(payloadStr: String, decodedBytes: ByteArray?): String? {
        if (decodedBytes != null) {
            val decoded = String(decodedBytes, StandardCharsets.UTF_8).trim()
            if (decoded.startsWith("{") && decoded.endsWith("}")) {
                return decoded
            }
        }
        val trimmed = payloadStr.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return trimmed
        }
        return null
    }

    private fun readOptionalString(json: Map<String, Any?>, key: String): String? {
        return MinimalJson.optNullableString(json, key)
    }

    companion object {
        const val CLOCK_ROLLBACK_TOLERANCE_MS = 5 * 60 * 1000L
    }
}
