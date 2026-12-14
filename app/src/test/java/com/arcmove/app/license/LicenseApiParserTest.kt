package com.arcmove.app.license

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseApiParserTest {

    @Test
    fun `parses activate 200 response cleanly without any AI fields`() {
        val rawJson = """
            {
              "status": "ok",
              "data": {
                "session_token": "tok_abc123",
                "plan": "LIFETIME",
                "expires_at": null,
                "server_time_ms": 1797157826928,
                "signed_offline_payload": {
                  "payload": "eyJ0ZXN0IjoxfQ==",
                  "signature": "c2lnbmF0dXJl",
                  "algorithm": "Ed25519",
                  "valid_until": "2026-12-16T10:30:26Z"
                }
              }
            }
        """.trimIndent()

        val result = LicenseApiParser.parseActivateResponse(200, rawJson)
        assertTrue(result is LicenseApiResult.Success)
        val data = (result as LicenseApiResult.Success).data
        assertEquals("tok_abc123", data.sessionToken)
        assertEquals("LIFETIME", data.plan)
        assertNull(data.expiresAt)
        assertEquals(1797157826928L, data.serverTimeMs)
        assertEquals("eyJ0ZXN0IjoxfQ==", data.signedOfflinePayload.payload)
        assertEquals("c2lnbmF0dXJl", data.signedOfflinePayload.signature)
        assertEquals("Ed25519", data.signedOfflinePayload.algorithm)
        assertEquals("2026-12-16T10:30:26Z", data.signedOfflinePayload.validUntil)
    }

    @Test
    fun `parses verify 200 response including full app_config`() {
        val rawJson = """
            {
              "status": "ok",
              "data": {
                "plan": "MONTHLY",
                "expires_at": "2027-01-14T10:30:26Z",
                "server_time_ms": 1797157826928,
                "signed_offline_payload": {
                  "payload": "eyJ0ZXN0IjoyfQ==",
                  "signature": "c2lnMg==",
                  "algorithm": "Ed25519",
                  "valid_until": "2026-12-16T10:30:26Z"
                },
                "app_config": {
                  "min_app_version_code": 2,
                  "latest_version_name": "2.0.0",
                  "download_url": "https://arcmove.web.id/download",
                  "maintenance_mode": false,
                  "announcement_text": "Selamat datang di ArcMove v2.0!"
                }
              }
            }
        """.trimIndent()

        val result = LicenseApiParser.parseVerifyResponse(200, rawJson)
        assertTrue(result is LicenseApiResult.Success)
        val data = (result as LicenseApiResult.Success).data
        assertEquals("2027-01-14T10:30:26Z", data.expiresAt)
        assertEquals(2, data.appConfig.minAppVersionCode)
        assertEquals("2.0.0", data.appConfig.latestVersionName)
        assertEquals("https://arcmove.web.id/download", data.appConfig.downloadUrl)
        assertFalse(data.appConfig.maintenanceMode)
        assertEquals("Selamat datang di ArcMove v2.0!", data.appConfig.announcementText)
    }

    @Test
    fun `maps HTTP and backend error codes deterministically`() {
        val revoked = LicenseApiParser.parseErrorResponse(
            403,
            """{"status":"error","error_code":"LICENSE_REVOKED","message":"Key revoked"}"""
        )
        assertEquals(ApiErrorCode.LICENSE_REVOKED, revoked.errorCode)

        val mismatch = LicenseApiParser.parseErrorResponse(
            403,
            """{"status":"error","error_code":"DEVICE_MISMATCH","message":"Bound to another phone"}"""
        )
        assertEquals(ApiErrorCode.DEVICE_MISMATCH, mismatch.errorCode)

        val expired = LicenseApiParser.parseErrorResponse(
            403,
            """{"status":"error","error_code":"LICENSE_EXPIRED","message":"Expired"}"""
        )
        assertEquals(ApiErrorCode.LICENSE_EXPIRED, expired.errorCode)

        val invalidKey = LicenseApiParser.parseErrorResponse(
            404,
            """{"status":"error","error_code":"INVALID_KEY","message":"Not found"}"""
        )
        assertEquals(ApiErrorCode.INVALID_KEY, invalidKey.errorCode)

        val unauth = LicenseApiParser.parseErrorResponse(
            401,
            """{"status":"error","message":"Unauthenticated."}"""
        )
        assertEquals(ApiErrorCode.INVALID_TOKEN, unauth.errorCode)

        val validation = LicenseApiParser.parseErrorResponse(
            422,
            """{"errors":{"license_key":["Format license key wajib ARCM-XXXX-XXXX-XXXX."]}}"""
        )
        assertEquals(ApiErrorCode.VALIDATION_ERROR, validation.errorCode)
        assertTrue(validation.message.contains("ARCM-XXXX-XXXX-XXXX"))

        val rateLimit = LicenseApiParser.parseErrorResponse(429, """{"message":"Too many requests"}""")
        assertEquals(ApiErrorCode.RATE_LIMITED, rateLimit.errorCode)

        val maint = LicenseApiParser.parseErrorResponse(
            503,
            """{"status":"error","error_code":"MAINTENANCE_MODE","message":"Sedang maintenance rutin"}"""
        )
        assertEquals(ApiErrorCode.MAINTENANCE_MODE, maint.errorCode)
        assertEquals("Sedang maintenance rutin", maint.message)
    }

    @Test
    fun `sanitizes and formats license keys and generates 64-char SHA-256 device hash`() {
        // Contains zero-width space \u200B, NBSP \u00A0, lowercase, trailing spaces
        val dirty16 = " \u200Barcm-12ab-\u00A034cd-56ef \n"
        assertEquals("ARCM-12AB-34CD-56EF", LicenseFormatters.sanitizeLicenseKey(dirty16))
        assertEquals("ARCM-12AB-34CD-56EF", LicenseFormatters.formatLicenseKeyForDisplay(dirty16))
        assertTrue(LicenseFormatters.isPlausibleLicenseKey("ARCM-12AB-34CD-56EF"))

        // Supports 20-char 5-group format too
        val key20 = "arcm1111222233334444"
        assertEquals("ARCM-1111-2222-3333-4444", LicenseFormatters.formatLicenseKeyForDisplay(key20))
        assertTrue(LicenseFormatters.isPlausibleLicenseKey("ARCM-1111-2222-3333-4444"))

        // Deterministic 64-char lowercase hex SHA-256
        val h1 = DeviceIdProvider.computeDeviceHash("abc123456789")
        val h2 = DeviceIdProvider.computeDeviceHash("abc123456789")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
        assertTrue(h1.matches(Regex("^[0-9a-f]{64}$")))
    }
}
