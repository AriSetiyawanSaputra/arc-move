package com.arcmove.app.license

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.time.Instant
import java.util.Base64

class OfflineLicenseVerifierTest {

    private class FakeClock(var wallMs: Long, var elapsedMs: Long) : ClockProvider {
        override fun nowWallMs(): Long = wallMs
        override fun nowElapsedMs(): Long = elapsedMs
    }

    private data class TestKeyPair(val publicKeyBase64: String, val privateKey: PrivateKey)

    private fun generateKeyPair(): TestKeyPair {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val x509 = kp.public.encoded
        val rawPk = x509.copyOfRange(x509.size - 32, x509.size)
        return TestKeyPair(Base64.getEncoder().encodeToString(rawPk), kp.private)
    }

    private fun signPayload(
        privateKey: PrivateKey,
        licenseKey: String,
        deviceHash: String,
        validUntilMs: Long,
        expiresAtMs: Long?,
        signBase64Literal: Boolean = false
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
        val bytesToSign = if (signBase64Literal) {
            payloadB64.toByteArray(StandardCharsets.UTF_8)
        } else {
            json.toByteArray(StandardCharsets.UTF_8)
        }
        val sig = Signature.getInstance("Ed25519").apply {
            initSign(privateKey)
            update(bytesToSign)
        }.sign()

        return SignedOfflinePayload(
            payload = payloadB64,
            signature = Base64.getEncoder().encodeToString(sig),
            algorithm = "Ed25519",
            validUntil = validUntilIso
        )
    }

    private val baseTimeMs = 1_797_157_800_000L // 2026-12-14
    private val oneHourMs = 3_600_000L
    private val grace48hMs = 48L * oneHourMs
    private val sampleHash = DeviceIdProvider.computeDeviceHash("pixel-test-id")
    private val sampleKey = "ARCM-9A2B-3C4D-5E6F"

    @Test
    fun `accepts valid offline payload within 48h grace period (raw JSON and Base64-literal signatures)`() {
        val keys = generateKeyPair()
        val clock = FakeClock(wallMs = baseTimeMs + 12 * oneHourMs, elapsedMs = 100_000L + 12 * oneHourMs)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        // Mode A: backend signs decoded JSON bytes
        val payloadA = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = baseTimeMs + 30L * 24 * oneHourMs,
            signBase64Literal = false
        )
        val resA = verifier.verify(payloadA, sampleHash, sampleKey, baseTimeMs, 100_000L)
        assertTrue("Expected Valid for raw JSON signature, got $resA", resA is OfflineVerificationResult.Valid)

        // Mode B: backend signs Base64 payload string directly
        val payloadB = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = baseTimeMs + 30L * 24 * oneHourMs,
            signBase64Literal = true
        )
        val resB = verifier.verify(payloadB, sampleHash, sampleKey, baseTimeMs, 100_000L)
        assertTrue("Expected Valid for Base64-literal signature, got $resB", resB is OfflineVerificationResult.Valid)
    }

    @Test
    fun `accepts Lifetime license where expires_at is null`() {
        val keys = generateKeyPair()
        val clock = FakeClock(wallMs = baseTimeMs + 5 * oneHourMs, elapsedMs = 50_000L + 5 * oneHourMs)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 50_000L)
        assertTrue(result is OfflineVerificationResult.Valid)
        val valid = result as OfflineVerificationResult.Valid
        assertTrue(valid.info.isLifetime)
        assertNull(valid.expiresAtMs)
    }

    @Test
    fun `rejects offline grace period expired past 48 hours`() {
        val keys = generateKeyPair()
        val elapsed50h = 50L * oneHourMs
        val clock = FakeClock(wallMs = baseTimeMs + elapsed50h, elapsedMs = 10_000L + elapsed50h)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = baseTimeMs + 365L * 24 * oneHourMs
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 10_000L)
        assertTrue("Expected GracePeriodExpired, got $result", result is OfflineVerificationResult.GracePeriodExpired)
    }

    @Test
    fun `rejects expired license even when within 48h valid_until`() {
        val keys = generateKeyPair()
        val clock = FakeClock(wallMs = baseTimeMs + 6 * oneHourMs, elapsedMs = 10_000L + 6 * oneHourMs)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = baseTimeMs + 2 * oneHourMs
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 10_000L)
        assertTrue("Expected Expired, got $result", result is OfflineVerificationResult.Expired)
    }

    @Test
    fun `rejects mismatched device_hash`() {
        val keys = generateKeyPair()
        val clock = FakeClock(wallMs = baseTimeMs + oneHourMs, elapsedMs = 20_000L + oneHourMs)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        val otherDeviceHash = DeviceIdProvider.computeDeviceHash("another-phone-id")
        val result = verifier.verify(payload, otherDeviceHash, sampleKey, baseTimeMs, 20_000L)
        assertTrue("Expected DeviceMismatch, got $result", result is OfflineVerificationResult.DeviceMismatch)
    }

    @Test
    fun `rejects tampered payload or modified signature`() {
        val keys = generateKeyPair()
        val clock = FakeClock(wallMs = baseTimeMs + oneHourMs, elapsedMs = 20_000L + oneHourMs)
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        // Tamper 1 byte in decoded JSON payload
        val decoded = Base64.getDecoder().decode(payload.payload)
        decoded[2] = (decoded[2].toInt() xor 0x01).toByte()
        val tampered = payload.copy(payload = Base64.getEncoder().encodeToString(decoded))

        val result = verifier.verify(tampered, sampleHash, sampleKey, baseTimeMs, 20_000L)
        assertTrue("Expected InvalidSignature, got $result", result is OfflineVerificationResult.InvalidSignature)
    }

    @Test
    fun `detects normal clock rollback exceeding 5 minute tolerance`() {
        val keys = generateKeyPair()
        // Monotonic elapsed time advanced by 2 hours, but user rolled wall clock back 10 minutes
        val clock = FakeClock(
            wallMs = baseTimeMs + 2 * oneHourMs - (10 * 60 * 1_000L),
            elapsedMs = 50_000L + 2 * oneHourMs
        )
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 50_000L)
        assertTrue("Expected ClockRollback, got $result", result is OfflineVerificationResult.ClockRollback)
    }

    @Test
    fun `detects clock rollback after device reboot when wall time precedes last server time`() {
        val keys = generateKeyPair()
        // Reboot occurred: elapsedRealtime reset from 900_000ms down to 15_000ms,
        // and user set clock 20 minutes earlier than lastServerTimeMs.
        val clock = FakeClock(
            wallMs = baseTimeMs - (20 * 60 * 1_000L),
            elapsedMs = 15_000L
        )
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 900_000L)
        assertTrue("Expected ClockRollback after reboot, got $result", result is OfflineVerificationResult.ClockRollback)
    }

    @Test
    fun `tolerates minor NTP clock drift within 5 minutes`() {
        val keys = generateKeyPair()
        val clock = FakeClock(
            wallMs = baseTimeMs + oneHourMs - (2 * 60 * 1_000L), // 2 min behind expected
            elapsedMs = 50_000L + oneHourMs
        )
        val verifier = OfflineLicenseVerifier(keys.publicKeyBase64, clock)

        val payload = signPayload(
            privateKey = keys.privateKey,
            licenseKey = sampleKey,
            deviceHash = sampleHash,
            validUntilMs = baseTimeMs + grace48hMs,
            expiresAtMs = null
        )

        val result = verifier.verify(payload, sampleHash, sampleKey, baseTimeMs, 50_000L)
        assertTrue("Expected Valid within 5m tolerance, got $result", result is OfflineVerificationResult.Valid)
        assertEquals(sampleKey, (result as OfflineVerificationResult.Valid).info.licenseKey)
    }
}
