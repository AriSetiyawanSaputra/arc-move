package com.arcmove.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun `parses valid version JSON and compares against current versionCode`() {
        val rawJson = """
            {
              "version_code": 4,
              "version_name": "2.0.2",
              "is_mandatory": false,
              "changelog": "Perbaikan stabilitas papan Firefox.",
              "download_url": "https://arcmove.web.id/download/arcmove-2.0.2.apk"
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseResponse(httpCode = 200, rawBody = rawJson)
        assertNotNull(info)
        assertEquals(4, info!!.versionCode)
        assertEquals("2.0.2", info.versionName)
        assertFalse(info.isMandatory)
        assertEquals("Perbaikan stabilitas papan Firefox.", info.changelog)
        assertEquals("https://arcmove.web.id/download/arcmove-2.0.2.apk", info.downloadUrl)

        assertTrue(AppUpdateChecker.shouldPromptUpdate(info, currentVersionCode = 3))
        assertFalse(AppUpdateChecker.shouldPromptUpdate(info, currentVersionCode = 4))
        assertFalse(AppUpdateChecker.shouldPromptUpdate(info, currentVersionCode = 5))
    }

    @Test
    fun `applies fallback changelog, fallback download URL, and formats title and overwrite note`() {
        val rawJson = """
            {
              "version_code": 5,
              "version_name": "v2.1.0",
              "is_mandatory": true,
              "changelog": "   ",
              "download_url": "javascript:alert(1)"
            }
        """.trimIndent()

        val info = AppUpdateChecker.parseResponse(httpCode = 200, rawBody = rawJson)
        assertNotNull(info)
        assertTrue(info!!.isMandatory)
        assertEquals("2.1.0", info.versionName)
        assertEquals(AppUpdateChecker.FALLBACK_CHANGELOG, info.changelog)
        assertEquals(AppUpdateChecker.DEFAULT_DOWNLOAD_URL, info.downloadUrl)

        assertEquals("Pembaruan Tersedia (v2.1.0)", AppUpdateChecker.formatDialogTitle(info.versionName))
        val message = AppUpdateChecker.buildDialogMessage(info)
        assertTrue(message.contains(AppUpdateChecker.FALLBACK_CHANGELOG))
        assertTrue(message.contains(AppUpdateChecker.INSTALL_OVERWRITE_NOTE))
    }

    @Test
    fun `fails silently on non-200 HTTP, malformed JSON, empty body, or missing version_code`() {
        val validJson = """{"version_code":4,"version_name":"2.0.2","is_mandatory":false}"""

        assertNull(AppUpdateChecker.parseResponse(404, validJson))
        assertNull(AppUpdateChecker.parseResponse(429, validJson))
        assertNull(AppUpdateChecker.parseResponse(500, validJson))
        assertNull(AppUpdateChecker.parseResponse(503, "<html>Maintenance</html>"))
        assertNull(AppUpdateChecker.parseResponse(200, null))
        assertNull(AppUpdateChecker.parseResponse(200, ""))
        assertNull(AppUpdateChecker.parseResponse(200, "{bad json"))
        assertNull(AppUpdateChecker.parseResponse(200, """{"version_name":"2.0.2"}"""))
        assertNull(AppUpdateChecker.parseResponse(200, """{"version_code":0,"version_name":"2.0.2"}"""))
    }
}
