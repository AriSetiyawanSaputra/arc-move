package com.arcmove.app.license

import android.content.Context
import android.os.SystemClock
import com.arcmove.app.BuildConfig
import com.arcmove.app.util.SecurePrefsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single entry point for ArcMove commercial license activation, online verification,
 * 48-hour Ed25519 offline grace period fallback, `app_config` enforcement, and synchronous
 * Service Guard authorization checks.
 */
class LicenseManager(
    private val apiGateway: LicenseApiGateway,
    private val store: LicenseStore,
    private val deviceIdentity: DeviceIdentity,
    private val offlineVerifier: OfflineLicenseVerifier,
    private val clockProvider: ClockProvider,
    private val appVersionCode: Int
) {

    private val syncMutex = Mutex()
    private val _licenseState = MutableStateFlow<LicenseState>(LicenseState.Unactivated())
    val licenseState: StateFlow<LicenseState> = _licenseState.asStateFlow()

    fun hasStoredSession(): Boolean {
        return store.loadSession() != null
    }

    fun getCurrentSession(): StoredLicenseSession? {
        return store.loadSession()
    }

    /**
     * Fast synchronous guard invoked by `FloatingBubbleService.onStartCommand()`,
     * `ScreenCaptureService.onStartCommand()`, and `MainActivity.startArcMoveService()`.
     *
     * Verifies:
     * 1. Stored encrypted session exists
     * 2. Cached `app_config` does not enforce `maintenance_mode` or `ForceUpdate`
     * 3. Ed25519 signature, `device_hash`, clock rollback, 48h `valid_until`, and `expires_at` pass
     */
    fun isLicenseCurrentlyAuthorized(): Boolean {
        val session = store.loadSession() ?: return false
        val cachedConfig = session.lastAppConfig
        if (cachedConfig != null) {
            if (cachedConfig.maintenanceMode) return false
            if (appVersionCode < cachedConfig.minAppVersionCode) return false
        }

        val offlineResult = offlineVerifier.verify(
            signedPayload = session.signedOfflinePayload,
            expectedDeviceHash = deviceIdentity.getDeviceHash(),
            expectedLicenseKey = session.licenseKey,
            lastServerTimeMs = session.lastServerTimeMs,
            lastElapsedRealtimeMs = session.lastElapsedRealtimeMs
        )
        return offlineResult is OfflineVerificationResult.Valid
    }

    /**
     * Activates a new License Key bound to this device (`POST /api/v1/license/activate`).
     */
    suspend fun activate(rawLicenseKey: String): LicenseState = syncMutex.withLock {
        val sanitizedKey = LicenseFormatters.sanitizeLicenseKey(rawLicenseKey)
        if (!LicenseFormatters.isPlausibleLicenseKey(sanitizedKey)) {
            val state = LicenseState.Unactivated(
                "Format kode lisensi tidak valid. Contoh: ARCM-XXXX-XXXX-XXXX."
            )
            _licenseState.value = state
            return state
        }

        val deviceHash = deviceIdentity.getDeviceHash()
        val deviceModel = deviceIdentity.getDeviceModel()

        when (val result = apiGateway.activate(sanitizedKey, deviceHash, deviceModel, appVersionCode)) {
            is LicenseApiResult.Success -> {
                val data = result.data
                val nowElapsedMs = clockProvider.nowElapsedMs()

                // Verify cryptographic integrity of the returned offline payload immediately.
                val payloadCheck = offlineVerifier.verify(
                    signedPayload = data.signedOfflinePayload,
                    expectedDeviceHash = deviceHash,
                    expectedLicenseKey = sanitizedKey,
                    lastServerTimeMs = data.serverTimeMs,
                    lastElapsedRealtimeMs = nowElapsedMs
                )
                if (payloadCheck is OfflineVerificationResult.InvalidSignature ||
                    payloadCheck is OfflineVerificationResult.MalformedPayload ||
                    payloadCheck is OfflineVerificationResult.DeviceMismatch
                ) {
                    val reason = when (payloadCheck) {
                        is OfflineVerificationResult.InvalidSignature -> payloadCheck.reason
                        is OfflineVerificationResult.MalformedPayload -> payloadCheck.reason
                        is OfflineVerificationResult.DeviceMismatch -> payloadCheck.reason
                        else -> "Verifikasi tanda tangan lisensi gagal."
                    }
                    val state = LicenseState.Unactivated(reason)
                    _licenseState.value = state
                    return state
                }

                val appConfig = data.appConfig ?: AppConfig()
                val session = StoredLicenseSession(
                    licenseKey = sanitizedKey,
                    sessionToken = data.sessionToken,
                    plan = data.plan,
                    expiresAt = data.expiresAt,
                    signedOfflinePayload = data.signedOfflinePayload,
                    lastServerTimeMs = data.serverTimeMs,
                    lastElapsedRealtimeMs = nowElapsedMs,
                    lastAppConfig = appConfig
                )
                store.saveSession(session)

                val finalState = evaluateOnlineConfigOrValid(
                    info = LicenseInfo(
                        licenseKey = sanitizedKey,
                        plan = data.plan,
                        expiresAt = data.expiresAt,
                        validUntil = data.signedOfflinePayload.validUntil
                    ),
                    appConfig = appConfig
                )
                _licenseState.value = finalState
                finalState
            }

            is LicenseApiResult.ApiError -> {
                val state = mapActivationErrorToState(result)
                _licenseState.value = state
                state
            }

            is LicenseApiResult.NetworkFailure -> {
                val state = LicenseState.NetworkError(result.message)
                _licenseState.value = state
                state
            }
        }
    }

    /**
     * Startup & resume verification flow:
     * 1. No stored key/token -> [LicenseState.Unactivated]
     * 2. Attempt online `POST /api/v1/license/verify`:
     *    - Success -> save refreshed offline payload & `app_config`, check maintenance / force update
     *    - Hard rejection (`REVOKED`, `EXPIRED`, `DEVICE_MISMATCH`, `401`/`403`) -> wipe local session & lock
     *    - Maintenance (`503`) -> persist maintenance flag & block access
     *    - Network failure / transient 5xx / 429 -> fall back to Ed25519 [OfflineLicenseVerifier] (48h grace)
     */
    suspend fun verifyAccessOnStartup(): LicenseState = syncMutex.withLock {
        val session = store.loadSession()
        if (session == null || session.licenseKey.isBlank() || session.sessionToken.isBlank()) {
            val state = LicenseState.Unactivated()
            _licenseState.value = state
            return state
        }

        val deviceHash = deviceIdentity.getDeviceHash()
        val apiResult = apiGateway.verify(
            licenseKey = session.licenseKey,
            sessionToken = session.sessionToken,
            deviceHash = deviceHash,
            appVersionCode = appVersionCode
        )

        val resolvedState = when (apiResult) {
            is LicenseApiResult.Success -> {
                val data = apiResult.data
                val nowElapsedMs = clockProvider.nowElapsedMs()
                val updatedToken = data.sessionToken?.takeIf { it.isNotBlank() } ?: session.sessionToken
                val updatedPlan = data.plan?.takeIf { it.isNotBlank() } ?: session.plan

                val updatedSession = StoredLicenseSession(
                    licenseKey = session.licenseKey,
                    sessionToken = updatedToken,
                    plan = updatedPlan,
                    expiresAt = data.expiresAt,
                    signedOfflinePayload = data.signedOfflinePayload,
                    lastServerTimeMs = data.serverTimeMs,
                    lastElapsedRealtimeMs = nowElapsedMs,
                    lastAppConfig = data.appConfig
                )
                store.saveSession(updatedSession)

                evaluateOnlineConfigOrValid(
                    info = LicenseInfo(
                        licenseKey = session.licenseKey,
                        plan = updatedPlan,
                        expiresAt = data.expiresAt,
                        validUntil = data.signedOfflinePayload.validUntil
                    ),
                    appConfig = data.appConfig
                )
            }

            is LicenseApiResult.ApiError -> {
                handleVerifyApiError(session, apiResult)
            }

            is LicenseApiResult.NetworkFailure -> {
                verifyOfflineInternal(session, networkMessage = apiResult.message)
            }
        }

        _licenseState.value = resolvedState
        resolvedState
    }

    /**
     * Explicit local offline evaluation (useful for direct testing and instant fallback).
     */
    fun verifyOfflineOnly(): LicenseState {
        val session = store.loadSession() ?: return LicenseState.Unactivated()
        val state = verifyOfflineInternal(session, networkMessage = null)
        _licenseState.value = state
        return state
    }

    fun logout() {
        store.clearSession()
        _licenseState.value = LicenseState.Unactivated()
    }

    private fun evaluateOnlineConfigOrValid(
        info: LicenseInfo,
        appConfig: AppConfig
    ): LicenseState {
        if (appConfig.maintenanceMode) {
            return LicenseState.Maintenance(
                appConfig.announcementText?.takeIf { it.isNotBlank() }
                    ?: "Server ArcMove sedang dalam pemeliharaan. Silakan coba beberapa saat lagi."
            )
        }
        if (appVersionCode < appConfig.minAppVersionCode) {
            return LicenseState.ForceUpdate(appConfig)
        }
        return LicenseState.ValidOnline(info = info, appConfig = appConfig)
    }

    private fun handleVerifyApiError(
        session: StoredLicenseSession,
        error: LicenseApiResult.ApiError
    ): LicenseState {
        return when (error.errorCode) {
            ApiErrorCode.MAINTENANCE_MODE -> {
                val maintConfig = (session.lastAppConfig ?: AppConfig()).copy(maintenanceMode = true)
                store.updateAppConfig(maintConfig)
                LicenseState.Maintenance(error.message)
            }

            ApiErrorCode.LICENSE_REVOKED -> {
                store.clearSession()
                LicenseState.Revoked(error.message)
            }

            ApiErrorCode.LICENSE_EXPIRED -> {
                store.clearSession()
                LicenseState.Expired(error.message)
            }

            ApiErrorCode.DEVICE_MISMATCH -> {
                store.clearSession()
                LicenseState.DeviceMismatch(error.message)
            }

            ApiErrorCode.INVALID_TOKEN,
            ApiErrorCode.INVALID_KEY,
            ApiErrorCode.FORBIDDEN -> {
                store.clearSession()
                LicenseState.Unactivated(error.message)
            }

            ApiErrorCode.RATE_LIMITED,
            ApiErrorCode.SERVER_ERROR,
            ApiErrorCode.VALIDATION_ERROR,
            ApiErrorCode.UNKNOWN -> {
                // Transient server error -> allow 48h offline grace period if locally valid.
                verifyOfflineInternal(session, networkMessage = error.message)
            }
        }
    }

    private fun verifyOfflineInternal(
        session: StoredLicenseSession,
        networkMessage: String?
    ): LicenseState {
        val cachedConfig = session.lastAppConfig
        if (cachedConfig != null) {
            if (cachedConfig.maintenanceMode) {
                return LicenseState.Maintenance(
                    cachedConfig.announcementText?.takeIf { it.isNotBlank() }
                        ?: "Server ArcMove sedang dalam pemeliharaan. Silakan coba beberapa saat lagi."
                )
            }
            if (appVersionCode < cachedConfig.minAppVersionCode) {
                return LicenseState.ForceUpdate(cachedConfig)
            }
        }

        val check = offlineVerifier.verify(
            signedPayload = session.signedOfflinePayload,
            expectedDeviceHash = deviceIdentity.getDeviceHash(),
            expectedLicenseKey = session.licenseKey,
            lastServerTimeMs = session.lastServerTimeMs,
            lastElapsedRealtimeMs = session.lastElapsedRealtimeMs
        )

        return when (check) {
            is OfflineVerificationResult.Valid -> {
                LicenseState.ValidOffline(
                    info = check.info,
                    validUntilMs = check.validUntilMs,
                    appConfig = cachedConfig
                )
            }

            is OfflineVerificationResult.ClockRollback -> {
                LicenseState.ClockRollback(check.reason)
            }

            is OfflineVerificationResult.Expired -> {
                store.clearSession()
                LicenseState.Expired(check.reason)
            }

            is OfflineVerificationResult.GracePeriodExpired -> {
                val suffix = networkMessage?.let { " ($it)" }.orEmpty()
                LicenseState.NetworkError("${check.reason}$suffix")
            }

            is OfflineVerificationResult.DeviceMismatch -> {
                store.clearSession()
                LicenseState.DeviceMismatch(check.reason)
            }

            is OfflineVerificationResult.InvalidSignature -> {
                store.clearSession()
                LicenseState.Unactivated(check.reason)
            }

            is OfflineVerificationResult.MalformedPayload -> {
                store.clearSession()
                LicenseState.Unactivated(check.reason)
            }
        }
    }

    private fun mapActivationErrorToState(error: LicenseApiResult.ApiError): LicenseState {
        return when (error.errorCode) {
            ApiErrorCode.LICENSE_EXPIRED -> LicenseState.Expired(error.message)
            ApiErrorCode.LICENSE_REVOKED -> LicenseState.Revoked(error.message)
            ApiErrorCode.DEVICE_MISMATCH -> LicenseState.DeviceMismatch(error.message)
            ApiErrorCode.MAINTENANCE_MODE -> LicenseState.Maintenance(error.message)
            else -> LicenseState.Unactivated(error.message)
        }
    }

    companion object {
        @Volatile
        private var instance: LicenseManager? = null

        private val androidClock = object : ClockProvider {
            override fun nowWallMs(): Long = System.currentTimeMillis()
            override fun nowElapsedMs(): Long = SystemClock.elapsedRealtime()
        }

        fun getInstance(context: Context): LicenseManager {
            return instance ?: synchronized(this) {
                instance ?: buildDefault(context.applicationContext).also { instance = it }
            }
        }

        private fun buildDefault(appContext: Context): LicenseManager {
            val securePrefs = SecurePrefsManager(appContext)
            val storage = LicenseStorage(securePrefs)
            val deviceIdentity = DeviceIdProvider(appContext)
            val apiClient = LicenseApiClient(baseUrl = BuildConfig.ARCMOVE_API_BASE_URL)
            val offlineVerifier = OfflineLicenseVerifier(
                publicKeyBase64 = BuildConfig.ARCMOVE_ED25519_PUBLIC_KEY,
                clockProvider = androidClock
            )
            return LicenseManager(
                apiGateway = apiClient,
                store = storage,
                deviceIdentity = deviceIdentity,
                offlineVerifier = offlineVerifier,
                clockProvider = androidClock,
                appVersionCode = BuildConfig.VERSION_CODE
            )
        }
    }
}
