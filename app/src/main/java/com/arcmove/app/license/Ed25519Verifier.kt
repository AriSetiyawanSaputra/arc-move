package com.arcmove.app.license

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-Kotlin RFC 8032 **Ed25519** signature verifier (`java.math.BigInteger` + `SHA-512`).
 *
 * Designed for 100% compatibility across Android API 26–37 (including Android 8–12 where
 * JCA `Signature.getInstance("Ed25519")` is unavailable) and local JVM JUnit tests, with zero
 * third-party dependencies. Fully interoperable with PHP 8.3 `sodium_crypto_sign_detached`
 * (raw 32-byte Public Key & raw 64-byte Signature).
 */
object Ed25519Verifier {

    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    // Prime field p = 2^255 - 19
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    // Group order L = 2^252 + 27742317777372353535851937790883648493
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))

    // Curve parameter d = -121665 / 121666 (mod p)
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)

    private val TWO_D: BigInteger = D.shiftLeft(1).mod(P)

    // sqrt(-1) mod p = 2^((p - 1) / 4) mod p
    private val SQRT_MINUS_ONE: BigInteger = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    // Exponent (p - 5) / 8 for Tonelli-Shanks / RFC 8032 square root recovery
    private val P_MINUS_5_DIV_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

    // Base point B (RFC 8032 §5.1)
    private val BX: BigInteger = BigInteger(
        "15112221349535400772501151409588531511454012693041857206046113283949847762202"
    )
    private val BY: BigInteger = BigInteger(
        "46316835694926478169428394003475163141307993866256225615783033603165251855960"
    )

    private val NEUTRAL = ExtendedPoint(
        x = BigInteger.ZERO,
        y = BigInteger.ONE,
        z = BigInteger.ONE,
        t = BigInteger.ZERO
    )

    private val BASE_POINT = ExtendedPoint(
        x = BX,
        y = BY,
        z = BigInteger.ONE,
        t = BX.multiply(BY).mod(P)
    )

    private data class ExtendedPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    )

    /**
     * Verifies a Base64-encoded 64-byte Ed25519 signature using a Base64-encoded 32-byte public key.
     */
    fun verifyBase64(
        publicKeyBase64: String,
        message: ByteArray,
        signatureBase64: String
    ): Boolean {
        val publicKeyBytes = decodeBase64Strict(publicKeyBase64) ?: return false
        val signatureBytes = decodeBase64Strict(signatureBase64) ?: return false
        return verify(publicKeyBytes, message, signatureBytes)
    }

    /**
     * Verifies a raw 64-byte Ed25519 signature over [message] against a raw 32-byte [publicKey].
     * Enforces canonical encoding of `R`, `A`, and `S < L` (matching libsodium / RFC 8032).
     */
    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray
    ): Boolean {
        if (publicKey.size != PUBLIC_KEY_BYTES || signature.size != SIGNATURE_BYTES) {
            return false
        }

        return try {
            val rBytes = signature.copyOfRange(0, 32)
            val sBytes = signature.copyOfRange(32, 64)

            val s = decodeLittleEndian(sBytes)
            if (s < BigInteger.ZERO || s >= L) {
                return false
            }

            val pointA = decodePoint(publicKey) ?: return false
            val pointR = decodePoint(rBytes) ?: return false

            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(rBytes)
            digest.update(publicKey)
            digest.update(message)
            val k = decodeLittleEndian(digest.digest()).mod(L)

            val lhs = scalarMultiply(BASE_POINT, s)
            val rhs = add(pointR, scalarMultiply(pointA, k))

            pointsEqual(lhs, rhs)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Decodes a Base64 string (standard or URL-safe, tolerating whitespace/line breaks).
     */
    fun decodeBase64Strict(encoded: String): ByteArray? {
        val cleaned = encoded.replace(Regex("\\s+"), "")
        if (cleaned.isEmpty()) return null
        return try {
            if (cleaned.indexOf('-') >= 0 || cleaned.indexOf('_') >= 0) {
                Base64.getUrlDecoder().decode(cleaned)
            } else {
                Base64.getDecoder().decode(cleaned)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodePoint(encoded: ByteArray): ExtendedPoint? {
        if (encoded.size != 32) return null

        val signBit = (encoded[31].toInt() ushr 7) and 1
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()

        val y = decodeLittleEndian(yBytes)
        if (y >= P) return null

        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)

        val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
        val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
        val uv7 = u.multiply(v7).mod(P)

        var x = u.multiply(v3).mod(P)
            .multiply(uv7.modPow(P_MINUS_5_DIV_8, P))
            .mod(P)

        val vx2 = v.multiply(x).mod(P).multiply(x).mod(P)
        if (vx2 != u) {
            val negU = P.subtract(u).mod(P)
            if (vx2 == negU) {
                x = x.multiply(SQRT_MINUS_ONE).mod(P)
            } else {
                return null
            }
        }

        // RFC 8032 §5.1.3: if x == 0 and sign == 1, decoding fails
        if (x == BigInteger.ZERO && signBit == 1) {
            return null
        }

        if (x.testBit(0) != (signBit == 1)) {
            x = P.subtract(x).mod(P)
        }

        return ExtendedPoint(
            x = x,
            y = y,
            z = BigInteger.ONE,
            t = x.multiply(y).mod(P)
        )
    }

    private fun add(p1: ExtendedPoint, p2: ExtendedPoint): ExtendedPoint {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = p1.t.multiply(TWO_D).mod(P).multiply(p2.t).mod(P)
        val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)

        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)

        val x3 = e.multiply(f).mod(P)
        val y3 = g.multiply(h).mod(P)
        val t3 = e.multiply(h).mod(P)
        val z3 = f.multiply(g).mod(P)
        return ExtendedPoint(x3, y3, z3, t3)
    }

    private fun scalarMultiply(point: ExtendedPoint, scalar: BigInteger): ExtendedPoint {
        var result = NEUTRAL
        var addend = point
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) {
                result = add(result, addend)
            }
            addend = add(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun pointsEqual(p1: ExtendedPoint, p2: ExtendedPoint): Boolean {
        val xEqual = p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P) == BigInteger.ZERO
        val yEqual = p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P) == BigInteger.ZERO
        return xEqual && yEqual
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val bigEndian = ByteArray(bytes.size)
        for (i in bytes.indices) {
            bigEndian[bytes.size - 1 - i] = bytes[i]
        }
        return BigInteger(1, bigEndian)
    }
}
