package com.gososmed.agent

import java.util.Base64

/**
 * Pure JVM policy helpers for AccessibilityService screenshot rate-limiting
 * and headless Redroid `screencap -p | base64` fallback decoding.
 */
object ScreenshotCapturePolicy {

    const val ERROR_INTERVAL_TIME_SHORT = 3
    const val MIN_CAPTURE_INTERVAL_MS = 180L
    const val CACHE_TTL_MS = 1_500L
    const val INTERVAL_RETRY_DELAY_MS = 350L
    const val SCREENCAP_COMMAND = "screencap -p | base64"
    const val SCREENCAP_TIMEOUT_MS = 6_000L

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    fun isCacheFresh(
        cachedAtMs: Long,
        nowMs: Long,
        ttlMs: Long = CACHE_TTL_MS
    ): Boolean = cachedAtMs > 0L && nowMs >= cachedAtMs && (nowMs - cachedAtMs) <= ttlMs

    fun shouldServeCacheBeforeCapture(
        lastCaptureAtMs: Long,
        nowMs: Long,
        minIntervalMs: Long = MIN_CAPTURE_INTERVAL_MS
    ): Boolean = lastCaptureAtMs > 0L && nowMs >= lastCaptureAtMs && (nowMs - lastCaptureAtMs) < minIntervalMs

    fun shouldUseShellFallback(
        errorCode: Int?,
        errorMessage: String?,
        shellAvailable: Boolean
    ): Boolean {
        if (!shellAvailable) return false
        return errorCode != null || !errorMessage.isNullOrBlank()
    }

    fun decodeScreencapBase64(stdout: String): ByteArray? {
        val cleaned = stdout.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return null
        val bytes = try {
            Base64.getDecoder().decode(cleaned)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size < PNG_MAGIC.size) return null
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return null
        }
        return bytes
    }
}
