package com.arcmove.app.util

import com.arcmove.app.BuildConfig
import com.arcmove.app.license.MinimalJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class AppVersionInfo(
    val versionCode: Int,
    val versionName: String,
    val isMandatory: Boolean,
    val changelog: String,
    val downloadUrl: String
)

/**
 * Standalone, fail-silent In-App Update Checker querying `GET /api/app/version`.
 * Completely decoupled from license validation, offline grace mode, overlay, and engine logic.
 */
class AppUpdateChecker(
    private val baseUrl: String = BuildConfig.ARCMOVE_API_BASE_URL,
    private val httpClient: OkHttpClient = defaultHttpClient()
) {

    /**
     * Checks the production version endpoint asynchronously on [Dispatchers.IO].
     * Returns [AppVersionInfo] ONLY when `remote.versionCode > currentVersionCode`.
     * Fails silently (returns `null`) on offline, timeout, non-200 HTTP, or invalid JSON.
     */
    suspend fun checkForUpdate(
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): AppVersionInfo? = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }
        val request = Request.Builder()
            .url("$cleanBase$VERSION_ENDPOINT_PATH")
            .get()
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string()
                val info = parseResponse(response.code, rawBody) ?: return@withContext null
                if (shouldPromptUpdate(info, currentVersionCode)) info else null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://arcmove.web.id"
        const val VERSION_ENDPOINT_PATH = "/api/app/version"
        const val DEFAULT_DOWNLOAD_URL = "https://arcmove.web.id"
        const val FALLBACK_CHANGELOG =
            "Versi terbaru ArcMove sudah tersedia dengan peningkatan performa dan stabilitas."
        const val INSTALL_OVERWRITE_NOTE =
            "Instal langsung menimpa aplikasi lama (jangan di-uninstall) agar License Key Anda tetap aktif."

        private const val TIMEOUT_SECONDS = 5L
        private const val USER_AGENT = "ArcMoveAndroid/2.0"

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }

        fun parseResponse(httpCode: Int, rawBody: String?): AppVersionInfo? {
            if (httpCode != 200) return null
            val body = rawBody?.trim().orEmpty()
            if (body.isEmpty() || !body.startsWith("{")) return null

            return try {
                val root = MinimalJson.parseObject(body) ?: return null
                val data = MinimalJson.optObject(root, "data") ?: root
                val versionCode = MinimalJson.optInt(data, "version_code", -1)
                if (versionCode <= 0) return null

                val cleanVersionName = MinimalJson.optNullableString(data, "version_name")
                    ?.trim()
                    ?.removePrefix("v")
                    ?.removePrefix("V")
                    ?.takeIf { it.isNotEmpty() }
                    ?: versionCode.toString()

                val isMandatory = MinimalJson.optBoolean(data, "is_mandatory", false)
                val changelog = resolveChangelog(MinimalJson.optNullableString(data, "changelog"))
                val downloadUrl = resolveDownloadUrl(MinimalJson.optNullableString(data, "download_url"))

                AppVersionInfo(
                    versionCode = versionCode,
                    versionName = cleanVersionName,
                    isMandatory = isMandatory,
                    changelog = changelog,
                    downloadUrl = downloadUrl
                )
            } catch (_: Throwable) {
                null
            }
        }

        fun shouldPromptUpdate(remote: AppVersionInfo, currentVersionCode: Int): Boolean {
            return remote.versionCode > currentVersionCode
        }

        fun resolveChangelog(rawChangelog: String?): String {
            return rawChangelog?.trim()?.takeIf { it.isNotEmpty() } ?: FALLBACK_CHANGELOG
        }

        fun resolveDownloadUrl(rawUrl: String?): String {
            val trimmed = rawUrl?.trim().orEmpty()
            return if (trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            ) {
                trimmed
            } else {
                DEFAULT_DOWNLOAD_URL
            }
        }

        fun formatDialogTitle(versionName: String): String {
            val clean = versionName.trim().removePrefix("v").removePrefix("V")
            return "Pembaruan Tersedia (v$clean)"
        }

        fun buildDialogMessage(info: AppVersionInfo): String {
            return "${resolveChangelog(info.changelog)}\n\n$INSTALL_OVERWRITE_NOTE"
        }
    }
}
