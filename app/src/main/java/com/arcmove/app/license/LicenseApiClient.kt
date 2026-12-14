package com.arcmove.app.license

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

interface LicenseApiGateway {
    suspend fun activate(
        licenseKey: String,
        deviceHash: String,
        deviceModel: String,
        appVersionCode: Int
    ): LicenseApiResult<ActivateLicenseResponse>

    suspend fun verify(
        licenseKey: String,
        sessionToken: String,
        deviceHash: String,
        appVersionCode: Int
    ): LicenseApiResult<VerifyLicenseResponse>
}

/**
 * Pure-Kotlin JSON request builder and response/error parser for `https://arcmove.web.id` API.
 * Clean contract without any `ai_*` or tier-gating fields.
 */
object LicenseApiParser {

    fun buildActivateRequestJson(
        licenseKey: String,
        deviceHash: String,
        deviceModel: String,
        appVersionCode: Int
    ): String {
        return MinimalJson.encode(
            linkedMapOf(
                "license_key" to licenseKey,
                "device_hash" to deviceHash,
                "device_model" to deviceModel,
                "app_version_code" to appVersionCode
            )
        )
    }

    fun buildVerifyRequestJson(
        licenseKey: String,
        deviceHash: String,
        appVersionCode: Int
    ): String {
        return MinimalJson.encode(
            linkedMapOf(
                "license_key" to licenseKey,
                "device_hash" to deviceHash,
                "app_version_code" to appVersionCode
            )
        )
    }

    fun parseActivateResponse(
        httpCode: Int,
        rawBody: String?,
        fallbackNowMs: Long = System.currentTimeMillis()
    ): LicenseApiResult<ActivateLicenseResponse> {
        if (httpCode !in 200..299) {
            return parseErrorResponse(httpCode, rawBody)
        }
        val body = rawBody?.trim().orEmpty()
        if (body.isEmpty()) {
            return LicenseApiResult.ApiError(
                httpCode = httpCode,
                errorCode = ApiErrorCode.SERVER_ERROR,
                message = "Respons server aktivasi kosong."
            )
        }

        return try {
            val root = MinimalJson.parseObject(body)
                ?: return LicenseApiResult.ApiError(
                    httpCode = httpCode,
                    errorCode = ApiErrorCode.SERVER_ERROR,
                    message = "Gagal membaca respons aktivasi dari server."
                )
            if (MinimalJson.optString(root, "status", "").equals("error", ignoreCase = true)) {
                return parseErrorResponse(httpCode, body)
            }
            val data = MinimalJson.optObject(root, "data") ?: root

            val sessionToken = MinimalJson.optString(data, "session_token", "").trim()
            val signedPayload = parseSignedOfflinePayload(MinimalJson.optObject(data, "signed_offline_payload"))
            if (sessionToken.isEmpty() || signedPayload == null) {
                return LicenseApiResult.ApiError(
                    httpCode = httpCode,
                    errorCode = ApiErrorCode.SERVER_ERROR,
                    message = "Respons aktivasi tidak lengkap dari server."
                )
            }

            val plan = MinimalJson.optNullableString(data, "plan") ?: "ACTIVE"
            val expiresAt = MinimalJson.optNullableString(data, "expires_at")
            val serverTimeMs = parseServerTimeMs(data, fallbackNowMs)
            val appConfig = MinimalJson.optObject(data, "app_config")?.let { parseAppConfig(it) }

            LicenseApiResult.Success(
                ActivateLicenseResponse(
                    sessionToken = sessionToken,
                    plan = plan,
                    expiresAt = expiresAt,
                    serverTimeMs = serverTimeMs,
                    signedOfflinePayload = signedPayload,
                    appConfig = appConfig
                )
            )
        } catch (_: Exception) {
            LicenseApiResult.ApiError(
                httpCode = httpCode,
                errorCode = ApiErrorCode.SERVER_ERROR,
                message = "Gagal membaca respons aktivasi dari server."
            )
        }
    }

    fun parseVerifyResponse(
        httpCode: Int,
        rawBody: String?,
        fallbackNowMs: Long = System.currentTimeMillis()
    ): LicenseApiResult<VerifyLicenseResponse> {
        if (httpCode !in 200..299) {
            return parseErrorResponse(httpCode, rawBody)
        }
        val body = rawBody?.trim().orEmpty()
        if (body.isEmpty()) {
            return LicenseApiResult.ApiError(
                httpCode = httpCode,
                errorCode = ApiErrorCode.SERVER_ERROR,
                message = "Respons verifikasi server kosong."
            )
        }

        return try {
            val root = MinimalJson.parseObject(body)
                ?: return LicenseApiResult.ApiError(
                    httpCode = httpCode,
                    errorCode = ApiErrorCode.SERVER_ERROR,
                    message = "Gagal membaca respons verifikasi dari server."
                )
            if (MinimalJson.optString(root, "status", "").equals("error", ignoreCase = true)) {
                return parseErrorResponse(httpCode, body)
            }
            val data = MinimalJson.optObject(root, "data") ?: root

            val signedPayload = parseSignedOfflinePayload(MinimalJson.optObject(data, "signed_offline_payload"))
                ?: return LicenseApiResult.ApiError(
                    httpCode = httpCode,
                    errorCode = ApiErrorCode.SERVER_ERROR,
                    message = "Respons verifikasi tidak menyertakan payload offline."
                )

            val sessionToken = MinimalJson.optNullableString(data, "session_token")
            val plan = MinimalJson.optNullableString(data, "plan")
            val expiresAt = MinimalJson.optNullableString(data, "expires_at")
            val serverTimeMs = parseServerTimeMs(data, fallbackNowMs)
            val appConfig = MinimalJson.optObject(data, "app_config")?.let { parseAppConfig(it) } ?: AppConfig()

            LicenseApiResult.Success(
                VerifyLicenseResponse(
                    sessionToken = sessionToken,
                    plan = plan,
                    expiresAt = expiresAt,
                    serverTimeMs = serverTimeMs,
                    signedOfflinePayload = signedPayload,
                    appConfig = appConfig
                )
            )
        } catch (_: Exception) {
            LicenseApiResult.ApiError(
                httpCode = httpCode,
                errorCode = ApiErrorCode.SERVER_ERROR,
                message = "Gagal membaca respons verifikasi dari server."
            )
        }
    }

    fun parseErrorResponse(httpCode: Int, rawBody: String?): LicenseApiResult.ApiError {
        var rawCode = ""
        var rawMessage = ""

        val body = rawBody?.trim().orEmpty()
        if (body.startsWith("{")) {
            try {
                val json = MinimalJson.parseObject(body)
                if (json != null) {
                    rawCode = MinimalJson.optString(json, "error_code", "")
                        .ifBlank { MinimalJson.optString(json, "code", "") }
                        .trim()
                        .uppercase(Locale.US)
                    rawMessage = MinimalJson.optString(json, "message", "").trim()
                    if (rawMessage.isEmpty()) {
                        val errorsObj = MinimalJson.optObject(json, "errors")
                        if (errorsObj != null) {
                            val firstEntry = errorsObj.values.firstOrNull()
                            if (firstEntry is List<*> && firstEntry.isNotEmpty()) {
                                rawMessage = firstEntry.firstOrNull()?.toString()?.trim().orEmpty()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-JSON error response (e.g., proxy/HTML 503); fall back to HTTP status mapping.
            }
        }

        val mappedCode = mapErrorCode(httpCode, rawCode, rawMessage)
        val friendlyMessage = buildFriendlyIndonesianMessage(mappedCode, rawMessage)

        return LicenseApiResult.ApiError(
            httpCode = httpCode,
            errorCode = mappedCode,
            message = friendlyMessage
        )
    }

    private fun mapErrorCode(httpCode: Int, rawCode: String, rawMessage: String): ApiErrorCode {
        when (rawCode) {
            "MAINTENANCE_MODE", "MAINTENANCE", "SERVICE_MAINTENANCE" -> return ApiErrorCode.MAINTENANCE_MODE
            "DEVICE_MISMATCH", "DEVICE_BOUND", "DEVICE_LIMIT_REACHED" -> return ApiErrorCode.DEVICE_MISMATCH
            "LICENSE_REVOKED", "REVOKED", "KEY_REVOKED", "LICENSE_SUSPENDED", "SUSPENDED" -> return ApiErrorCode.LICENSE_REVOKED
            "LICENSE_EXPIRED", "EXPIRED", "KEY_EXPIRED" -> return ApiErrorCode.LICENSE_EXPIRED
            "INVALID_KEY", "INVALID_LICENSE", "LICENSE_NOT_FOUND", "KEY_NOT_FOUND" -> return ApiErrorCode.INVALID_KEY
            "INVALID_TOKEN", "TOKEN_EXPIRED", "TOKEN_INVALID", "UNAUTHORIZED", "UNAUTHENTICATED" -> return ApiErrorCode.INVALID_TOKEN
            "VALIDATION_ERROR", "INVALID_REQUEST" -> return ApiErrorCode.VALIDATION_ERROR
            "RATE_LIMITED", "TOO_MANY_REQUESTS" -> return ApiErrorCode.RATE_LIMITED
        }

        val lowerMsg = rawMessage.lowercase(Locale.US)
        if (httpCode == 503 || lowerMsg.contains("maintenance") || lowerMsg.contains("pemeliharaan")) {
            return ApiErrorCode.MAINTENANCE_MODE
        }
        if (lowerMsg.contains("device mismatch") || lowerMsg.contains("perangkat lain")) {
            return ApiErrorCode.DEVICE_MISMATCH
        }
        if (lowerMsg.contains("revoked") || lowerMsg.contains("diblokir") || lowerMsg.contains("dicabut")) {
            return ApiErrorCode.LICENSE_REVOKED
        }
        if (lowerMsg.contains("expired") || lowerMsg.contains("kadaluarsa") || lowerMsg.contains("kedaluwarsa")) {
            return ApiErrorCode.LICENSE_EXPIRED
        }

        return when (httpCode) {
            401 -> ApiErrorCode.INVALID_TOKEN
            403 -> ApiErrorCode.FORBIDDEN
            404 -> ApiErrorCode.INVALID_KEY
            422 -> ApiErrorCode.VALIDATION_ERROR
            429 -> ApiErrorCode.RATE_LIMITED
            in 500..599 -> ApiErrorCode.SERVER_ERROR
            else -> ApiErrorCode.UNKNOWN
        }
    }

    private fun buildFriendlyIndonesianMessage(code: ApiErrorCode, serverMessage: String): String {
        return when (code) {
            ApiErrorCode.INVALID_KEY ->
                "Kode lisensi tidak ditemukan atau tidak valid. Periksa kembali kode Anda."
            ApiErrorCode.LICENSE_EXPIRED ->
                "Masa berlaku lisensi Anda telah berakhir."
            ApiErrorCode.LICENSE_REVOKED ->
                "Lisensi ini telah dinonaktifkan atau diblokir oleh administrator."
            ApiErrorCode.DEVICE_MISMATCH ->
                "Lisensi ini sudah terikat pada perangkat lain. Reset perangkat diperlukan sebelum mengaktifkan ulang."
            ApiErrorCode.INVALID_TOKEN ->
                "Sesi lisensi tidak valid atau telah berakhir. Silakan aktivasi ulang kode lisensi Anda."
            ApiErrorCode.MAINTENANCE_MODE ->
                serverMessage.ifBlank { "Server ArcMove sedang dalam pemeliharaan. Silakan coba beberapa saat lagi." }
            ApiErrorCode.VALIDATION_ERROR ->
                serverMessage.ifBlank { "Format kode lisensi tidak valid. Gunakan format ARCM-XXXX-XXXX-XXXX." }
            ApiErrorCode.RATE_LIMITED ->
                "Terlalu banyak percobaan. Tunggu beberapa saat sebelum mencoba lagi."
            ApiErrorCode.FORBIDDEN ->
                "Akses lisensi ditolak oleh server. Silakan periksa status lisensi Anda."
            ApiErrorCode.SERVER_ERROR ->
                "Server sedang mengalami gangguan sementara. Silakan coba lagi sebentar."
            ApiErrorCode.UNKNOWN ->
                serverMessage.ifBlank { "Terjadi kesalahan saat menghubungi server lisensi." }
        }
    }

    private fun parseSignedOfflinePayload(obj: Map<String, Any?>?): SignedOfflinePayload? {
        if (obj == null) return null
        val payload = MinimalJson.optString(obj, "payload", "")
        val signature = MinimalJson.optString(obj, "signature", "").trim()
        if (payload.isBlank() || signature.isBlank()) return null
        val algorithm = MinimalJson.optString(obj, "algorithm", "Ed25519").trim().ifEmpty { "Ed25519" }
        val validUntil = MinimalJson.optNullableString(obj, "valid_until")
        return SignedOfflinePayload(
            payload = payload,
            signature = signature,
            algorithm = algorithm,
            validUntil = validUntil
        )
    }

    private fun parseAppConfig(obj: Map<String, Any?>): AppConfig {
        return AppConfig(
            minAppVersionCode = MinimalJson.optInt(obj, "min_app_version_code", 1).coerceAtLeast(1),
            latestVersionName = MinimalJson.optString(obj, "latest_version_name", "").trim(),
            downloadUrl = MinimalJson.optNullableString(obj, "download_url"),
            maintenanceMode = MinimalJson.optBoolean(obj, "maintenance_mode", false),
            announcementText = MinimalJson.optNullableString(obj, "announcement_text")
        )
    }

    private fun parseServerTimeMs(data: Map<String, Any?>, fallbackNowMs: Long): Long {
        val ms = MinimalJson.optLong(data, "server_time_ms", 0L)
        if (ms > 0L) return ms
        val isoTime = MinimalJson.optNullableString(data, "server_time")
        return LicenseFormatters.parseTimestampToEpochMs(isoTime) ?: fallbackNowMs
    }
}

/**
 * OkHttp-based client for ArcMove commercial license endpoints (`https://arcmove.web.id`).
 * Never logs secrets (`license_key`, `session_token`, `device_hash`, raw payloads).
 */
class LicenseApiClient(
    baseUrl: String,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : LicenseApiGateway {

    private val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }

    override suspend fun activate(
        licenseKey: String,
        deviceHash: String,
        deviceModel: String,
        appVersionCode: Int
    ): LicenseApiResult<ActivateLicenseResponse> = withContext(Dispatchers.IO) {
        val jsonPayload = LicenseApiParser.buildActivateRequestJson(
            licenseKey = licenseKey,
            deviceHash = deviceHash,
            deviceModel = deviceModel,
            appVersionCode = appVersionCode
        )
        val request = Request.Builder()
            .url("$normalizedBaseUrl$PATH_ACTIVATE")
            .header(HEADER_USER_AGENT, USER_AGENT_VALUE)
            .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
            .header(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON)
            .post(jsonPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeSafely(request, endpointLabel = "activate") { code, body ->
            LicenseApiParser.parseActivateResponse(code, body)
        }
    }

    override suspend fun verify(
        licenseKey: String,
        sessionToken: String,
        deviceHash: String,
        appVersionCode: Int
    ): LicenseApiResult<VerifyLicenseResponse> = withContext(Dispatchers.IO) {
        val jsonPayload = LicenseApiParser.buildVerifyRequestJson(
            licenseKey = licenseKey,
            deviceHash = deviceHash,
            appVersionCode = appVersionCode
        )
        val request = Request.Builder()
            .url("$normalizedBaseUrl$PATH_VERIFY")
            .header(HEADER_USER_AGENT, USER_AGENT_VALUE)
            .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
            .header(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON)
            .header(HEADER_AUTHORIZATION, "Bearer $sessionToken")
            .post(jsonPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeSafely(request, endpointLabel = "verify") { code, body ->
            LicenseApiParser.parseVerifyResponse(code, body)
        }
    }

    private inline fun <T> executeSafely(
        request: Request,
        endpointLabel: String,
        parser: (Int, String?) -> LicenseApiResult<T>
    ): LicenseApiResult<T> {
        return try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string()
                parser(response.code, rawBody)
            }
        } catch (_: SocketTimeoutException) {
            Log.w(TAG, "Timeout calling license/$endpointLabel")
            LicenseApiResult.NetworkFailure(
                "Koneksi ke server melebihi batas waktu. Periksa koneksi internet Anda."
            )
        } catch (_: UnknownHostException) {
            Log.w(TAG, "No internet or DNS failure calling license/$endpointLabel")
            LicenseApiResult.NetworkFailure(
                "Tidak ada koneksi internet. Pastikan perangkat terhubung ke jaringan."
            )
        } catch (e: IOException) {
            Log.w(TAG, "Network I/O error calling license/$endpointLabel: ${e.javaClass.simpleName}")
            LicenseApiResult.NetworkFailure(
                "Gagal terhubung ke server lisensi. Periksa koneksi internet Anda."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error calling license/$endpointLabel: ${e.javaClass.simpleName}")
            LicenseApiResult.NetworkFailure(
                "Terjadi kesalahan koneksi tak terduga. Silakan coba lagi."
            )
        }
    }

    companion object {
        private const val TAG = "LicenseApiClient"
        const val DEFAULT_BASE_URL = "https://arcmove.web.id"
        const val PATH_ACTIVATE = "/api/v1/license/activate"
        const val PATH_VERIFY = "/api/v1/license/verify"

        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_ACCEPT = "Accept"
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val HEADER_AUTHORIZATION = "Authorization"

        const val USER_AGENT_VALUE = "ArcMoveAndroid/2.0"
        const val CONTENT_TYPE_JSON = "application/json"
        private const val TIMEOUT_SECONDS = 15L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
