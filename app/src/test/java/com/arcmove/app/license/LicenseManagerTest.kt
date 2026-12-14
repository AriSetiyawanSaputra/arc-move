package com.arcmove.app.license

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.time.Instant
import java.util.Base64

class LicenseManagerTest {

    private class InMemoryStore : LicenseStore {
        var session: StoredLicenseSession? = null
        override fun loadSession(): StoredLicenseSession? = session
        override fun saveSession(session: StoredLicenseSession): Boolean {
            this.session = session
            return true
        }
        override fun updateAppConfig(appConfig: AppConfig): Boolean {
            val existing = session ?: return false
            session = existing.copy(lastAppConfig = appConfig)
            return true
        }
        override fun clearSession() {
            session = null
        }
    }

    private class FakeClock(var wallMs: Long, var elapsedMs: Long) : ClockProvider {
        override fun nowWallMs(): Long = wallMs
        override fun nowElapsedMs(): Long = elapsedMs
    }

    private class FakeDeviceIdentity(private val hash: String) : DeviceIdentity {
        override fun getDeviceHash(): String = hash
        override fun getDeviceModel(): String = "Google Pixel 9"
    }

    private class FakeApiGateway : LicenseApiGateway {
        var activateHandler: (String, String, String, Int) -> LicenseApiResult<ActivateLicenseResponse> =
            { _, _, _, _ -> LicenseApiResult.NetworkFailure("Offline") }
        var verifyHandler: (String, String, String, Int) -> LicenseApiResult<VerifyLicenseResponse> =
            { _, _, _, _ -> LicenseApiResult.NetworkFailure("Offline") }

        override suspend fun activate(
            licenseKey: String,
            deviceHash: String,
            deviceModel: String,
            appVersionCode: Int
        ): LicenseApiResult<ActivateLicenseResponse> =
            activateHandler(licenseKey, deviceHash, deviceModel, appVersionCode)

        override suspend fun verify(
            licenseKey: String,
            sessionToken: String,
            deviceHash: String,
            appVersionCode: Int
        ): LicenseApiResult<VerifyLicenseResponse> =
            verifyHandler(licenseKey, sessionToken, deviceHash, appVersionCode)
    }

    private val baseTimeMs = 1_797_157_800_000L
    private val oneHourMs = 3_600_000L
    private val grace48hMs = 48L * oneHourMs
    private val deviceHash = DeviceIdProvider.computeDeviceHash("test-android-id-99")
    private val licenseKey = "ARCM-ABCD-1234-EF56"

    private fun generateKeyPair(): Pair<String, PrivateKey> {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val x509 = kp.public.encoded
        val rawPk = x509.copyOfRange(x509.size - 32, x509.size)
        return Base64.getEncoder().encodeToString(rawPk) to kp.private
    }

    private fun makeSignedPayload(
        privateKey: PrivateKey,
        validUntilMs: Long = baseTimeMs + grace48hMs,
        expiresAtMs: Long? = baseTimeMs + 30L * 24 * oneHourMs
    ): SignedOfflinePayload {
        val validUntilIso = Instant.ofEpochMilli(validUntilMs).toString()
        val expiresAtIso = expiresAtMs?.let { Instant.ofEpochMilli(it).toString() }
        val json = MinimalJson.encode(
            linkedMapOf<String, Any?>(
                "license_key" to licenseKey,
                "device_hash" to deviceHash,
                "plan" to "ACTIVE",
                "valid_until" to validUntilIso,
                "expires_at" to expiresAtIso
            )
        )
        val payloadB64 = Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(privateKey)
            update(json.toByteArray(StandardCharsets.UTF_8))
        }.sign()

        return SignedOfflinePayload(
            payload = payloadB64,
            signature = Base64.getEncoder().encodeToString(sig),
            algorithm = "Ed25519",
            validUntil = validUntilIso
        )
    }

    @Test
    fun `activate stores encrypted session and authorizes service guard`() = runBlocking {
        val (pkB64, sk) = generateKeyPair()
        val store = InMemoryStore()
        val clock = FakeClock(baseTimeMs, 10_000L)
        val api = FakeApiGateway()
        api.activateHandler = { _, _, _, _ ->
            LicenseApiResult.Success(
                ActivateLicenseResponse(
                    sessionToken = "session_tok_1",
                    plan = "ACTIVE",
                    expiresAt = Instant.ofEpochMilli(baseTimeMs + 30L * 24 * oneHourMs).toString(),
                    serverTimeMs = baseTimeMs,
                    signedOfflinePayload = makeSignedPayload(sk)
                )
            )
        }

        val manager = LicenseManager(
            apiGateway = api,
            store = store,
            deviceIdentity = FakeDeviceIdentity(deviceHash),
            offlineVerifier = OfflineLicenseVerifier(pkB64, clock),
            clockProvider = clock,
            appVersionCode = 1
        )

        assertFalse(manager.isLicenseCurrentlyAuthorized())
        val state = manager.activate("  arcm-abcd-1234-ef56 ")
        assertTrue("Expected ValidOnline, got $state", state is LicenseState.ValidOnline)
        assertNotNull(store.session)
        assertTrue(manager.isLicenseCurrentlyAuthorized())
    }

    @Test
    fun `startup verify falls back to Ed25519 offline grace period on network error`() = runBlocking {
        val (pkB64, sk) = generateKeyPair()
        val store = InMemoryStore()
        val clock = FakeClock(baseTimeMs + 10 * oneHourMs, 10_000L + 10 * oneHourMs)
        val api = FakeApiGateway()
        api.verifyHandler = { _, _, _, _ -> LicenseApiResult.NetworkFailure("Tidak ada internet") }

        store.saveSession(
            StoredLicenseSession(
                licenseKey = licenseKey,
                sessionToken = "session_tok_1",
                plan = "ACTIVE",
                expiresAt = null,
                signedOfflinePayload = makeSignedPayload(sk, expiresAtMs = null),
                lastServerTimeMs = baseTimeMs,
                lastElapsedRealtimeMs = 10_000L,
                lastAppConfig = AppConfig(announcementText = "Info offline")
            )
        )

        val manager = LicenseManager(
            apiGateway = api,
            store = store,
            deviceIdentity = FakeDeviceIdentity(deviceHash),
            offlineVerifier = OfflineLicenseVerifier(pkB64, clock),
            clockProvider = clock,
            appVersionCode = 1
        )

        val state = manager.verifyAccessOnStartup()
        assertTrue("Expected ValidOffline, got $state", state is LicenseState.ValidOffline)
        assertTrue(manager.isLicenseCurrentlyAuthorized())
    }

    @Test
    fun `startup verify clears session and locks app when server responds REVOKED or DEVICE_MISMATCH`() = runBlocking {
        val (pkB64, sk) = generateKeyPair()
        val store = InMemoryStore()
        val clock = FakeClock(baseTimeMs + oneHourMs, 10_000L + oneHourMs)
        val api = FakeApiGateway()

        val initialSession = StoredLicenseSession(
            licenseKey = licenseKey,
            sessionToken = "session_tok_1",
            plan = "ACTIVE",
            expiresAt = null,
            signedOfflinePayload = makeSignedPayload(sk, expiresAtMs = null),
            lastServerTimeMs = baseTimeMs,
            lastElapsedRealtimeMs = 10_000L
        )
        store.saveSession(initialSession)

        val manager = LicenseManager(
            apiGateway = api,
            store = store,
            deviceIdentity = FakeDeviceIdentity(deviceHash),
            offlineVerifier = OfflineLicenseVerifier(pkB64, clock),
            clockProvider = clock,
            appVersionCode = 1
        )

        // 1. Server returns LICENSE_REVOKED
        api.verifyHandler = { _, _, _, _ ->
            LicenseApiResult.ApiError(403, ApiErrorCode.LICENSE_REVOKED, "Diblokir admin")
        }
        val revokedState = manager.verifyAccessOnStartup()
        assertTrue(revokedState is LicenseState.Revoked)
        assertNull("Session MUST be cleared on revoke", store.session)
        assertFalse(manager.isLicenseCurrentlyAuthorized())

        // 2. Server returns DEVICE_MISMATCH
        store.saveSession(initialSession)
        api.verifyHandler = { _, _, _, _ ->
            LicenseApiResult.ApiError(403, ApiErrorCode.DEVICE_MISMATCH, "Terikat HP lain")
        }
        val mismatchState = manager.verifyAccessOnStartup()
        assertTrue(mismatchState is LicenseState.DeviceMismatch)
        assertNull("Session MUST be cleared on device mismatch", store.session)
        assertFalse(manager.isLicenseCurrentlyAuthorized())
    }

    @Test
    fun `startup verify enforces maintenance_mode and min_app_version_code from app_config`() = runBlocking {
        val (pkB64, sk) = generateKeyPair()
        val store = InMemoryStore()
        val clock = FakeClock(baseTimeMs + oneHourMs, 10_000L + oneHourMs)
        val api = FakeApiGateway()

        store.saveSession(
            StoredLicenseSession(
                licenseKey = licenseKey,
                sessionToken = "session_tok_1",
                plan = "ACTIVE",
                expiresAt = null,
                signedOfflinePayload = makeSignedPayload(sk, expiresAtMs = null),
                lastServerTimeMs = baseTimeMs,
                lastElapsedRealtimeMs = 10_000L
            )
        )

        val manager = LicenseManager(
            apiGateway = api,
            store = store,
            deviceIdentity = FakeDeviceIdentity(deviceHash),
            offlineVerifier = OfflineLicenseVerifier(pkB64, clock),
            clockProvider = clock,
            appVersionCode = 1
        )

        // 1. Maintenance mode active -> blocks access & Service Guard
        api.verifyHandler = { _, _, _, _ ->
            LicenseApiResult.Success(
                VerifyLicenseResponse(
                    sessionToken = null,
                    plan = "ACTIVE",
                    expiresAt = null,
                    serverTimeMs = baseTimeMs + oneHourMs,
                    signedOfflinePayload = makeSignedPayload(sk, expiresAtMs = null),
                    appConfig = AppConfig(
                        minAppVersionCode = 1,
                        maintenanceMode = true,
                        announcementText = "Pemeliharaan server 15 menit"
                    )
                )
            )
        }
        val maintState = manager.verifyAccessOnStartup()
        assertTrue(maintState is LicenseState.Maintenance)
        assertFalse(manager.isLicenseCurrentlyAuthorized())

        // 2. Force Update required (appVersionCode=1 < minAppVersionCode=2)
        api.verifyHandler = { _, _, _, _ ->
            LicenseApiResult.Success(
                VerifyLicenseResponse(
                    sessionToken = null,
                    plan = "ACTIVE",
                    expiresAt = null,
                    serverTimeMs = baseTimeMs + oneHourMs,
                    signedOfflinePayload = makeSignedPayload(sk, expiresAtMs = null),
                    appConfig = AppConfig(
                        minAppVersionCode = 2,
                        latestVersionName = "2.0.0",
                        downloadUrl = "https://arcmove.web.id/download",
                        maintenanceMode = false
                    )
                )
            )
        }
        val updateState = manager.verifyAccessOnStartup()
        assertTrue(updateState is LicenseState.ForceUpdate)
        assertEquals("2.0.0", (updateState as LicenseState.ForceUpdate).appConfig.latestVersionName)
        assertFalse(manager.isLicenseCurrentlyAuthorized())
    }
}
