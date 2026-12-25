package com.gososmed.agent

/**
 * v0.7.0 — info update APK yang diketahui agent.
 *
 * Sumber kebenaran ganda (resilien):
 *  1. Pasif: server menyertakan latest_agent_version + apk_url di
 *     register_ack setiap koneksi WS (satu sumber dengan dasbor BYOD).
 *  2. Aktif: tombol "Cek Update" di tab Setup menanyakan GitHub Releases
 *     langsung — tetap jalan walau env server belum diperbarui.
 *
 * Ditulis dari thread reader OkHttp, dibaca di UI thread → semua @Volatile.
 */
object AgentUpdateState {
    const val AUTO_CHECK_TTL_MS = 15 * 60_000L
    const val FAILURE_BACKOFF_BASE_MS = 5 * 60_000L
    const val FAILURE_BACKOFF_MAX_MS = 60 * 60_000L
    const val GITHUB_RELEASES_API_URL =
        "https://api.github.com/repos/dedy45/gososmed-mobile-agent/releases?per_page=20"
    const val GITHUB_RELEASES_ATOM_URL =
        "https://github.com/dedy45/gososmed-mobile-agent/releases.atom"

    private const val PREF_CHECKED_AT = "update_checked_at_ms"
    private const val PREF_NEXT_CHECK_AT = "update_next_check_at_ms"
    private const val PREF_CONSECUTIVE_FAILURES = "update_consecutive_failures"
    private const val PREF_LATEST_VERSION = "update_latest_version"
    private const val PREF_APK_URL = "update_apk_url"
    private const val PREF_LAST_ERROR = "update_last_error"

    data class ReleaseCandidate(
        val version: String,
        val apkUrl: String,
        val isPrerelease: Boolean
    )

    @Volatile var latestVersion: String = ""
    @Volatile var apkUrl: String = ""
    @Volatile var latestIsPrerelease: Boolean = false
    @Volatile var lastError: String = ""
    @Volatile var checkedAt: Long = 0L
    @Volatile var nextAllowedCheckAtMs: Long = 0L
    @Volatile var consecutiveFailures: Int = 0

    private val atomTagRegex = Regex("""releases/tag/v?([0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.]+)?)""")

    fun shouldIncludePrereleases(
        currentVersion: String,
        isDebugBuild: Boolean,
        wsUrl: String,
        wsEnv: String = ""
    ): Boolean = isDebugBuild ||
        currentVersion.contains("-dev", ignoreCase = true) ||
        wsEnv.equals("dev", ignoreCase = true) ||
        wsUrl.contains("dev-api", ignoreCase = true)

    fun failureBackoffMs(failures: Int): Long {
        if (failures <= 0) return 0L
        val shift = (failures - 1).coerceAtMost(4)
        return (FAILURE_BACKOFF_BASE_MS shl shift).coerceAtMost(FAILURE_BACKOFF_MAX_MS)
    }

    fun shouldSkipAutoCheck(nowMs: Long = System.currentTimeMillis()): Boolean =
        nextAllowedCheckAtMs > nowMs

    fun isCheckStale(
        checkedAtMs: Long = checkedAt,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = AUTO_CHECK_TTL_MS
    ): Boolean {
        if (nextAllowedCheckAtMs > nowMs) return false
        return checkedAtMs <= 0L || (nowMs - checkedAtMs) >= ttlMs
    }

    fun recordCheckSuccess(nowMs: Long = System.currentTimeMillis()) {
        checkedAt = nowMs
        consecutiveFailures = 0
        nextAllowedCheckAtMs = nowMs + AUTO_CHECK_TTL_MS
        lastError = ""
    }

    fun recordCheckFailure(error: String, nowMs: Long = System.currentTimeMillis()) {
        consecutiveFailures += 1
        lastError = error
        nextAllowedCheckAtMs = nowMs + failureBackoffMs(consecutiveFailures)
    }

    fun restoreFromPrefs(prefs: android.content.SharedPreferences) {
        if (checkedAt == 0L) checkedAt = prefs.getLong(PREF_CHECKED_AT, 0L)
        if (nextAllowedCheckAtMs == 0L) nextAllowedCheckAtMs = prefs.getLong(PREF_NEXT_CHECK_AT, 0L)
        if (consecutiveFailures == 0) consecutiveFailures = prefs.getInt(PREF_CONSECUTIVE_FAILURES, 0)
        if (latestVersion.isEmpty()) latestVersion = prefs.getString(PREF_LATEST_VERSION, "").orEmpty()
        if (apkUrl.isEmpty()) apkUrl = prefs.getString(PREF_APK_URL, "").orEmpty()
        if (lastError.isEmpty()) lastError = prefs.getString(PREF_LAST_ERROR, "").orEmpty()
    }

    fun persistToPrefs(prefs: android.content.SharedPreferences) {
        prefs.edit()
            .putLong(PREF_CHECKED_AT, checkedAt)
            .putLong(PREF_NEXT_CHECK_AT, nextAllowedCheckAtMs)
            .putInt(PREF_CONSECUTIVE_FAILURES, consecutiveFailures)
            .putString(PREF_LATEST_VERSION, latestVersion)
            .putString(PREF_APK_URL, apkUrl)
            .putString(PREF_LAST_ERROR, lastError)
            .apply()
    }

    internal fun resetForTest() {
        latestVersion = ""
        apkUrl = ""
        latestIsPrerelease = false
        lastError = ""
        checkedAt = 0L
        nextAllowedCheckAtMs = 0L
        consecutiveFailures = 0
    }

    fun selectBestRelease(releasesJson: String, includePrereleases: Boolean): ReleaseCandidate? {
        val array = org.json.JSONArray(releasesJson)
        var best: ReleaseCandidate? = null
        for (i in 0 until array.length()) {
            val rel = array.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false)) continue
            val isPre = rel.optBoolean("prerelease", false)
            if (!includePrereleases && isPre) continue
            val tag = rel.optString("tag_name", "").trim().removePrefix("v")
            if (tag.isEmpty()) continue

            var resolvedApkUrl = ""
            val assets = rel.optJSONArray("assets")
            if (assets != null) {
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "").trim()
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                        resolvedApkUrl = url
                        break
                    }
                }
            }
            if (resolvedApkUrl.isEmpty()) continue

            if (best == null || compareVersions(tag, best.version) > 0) {
                best = ReleaseCandidate(
                    version = tag,
                    apkUrl = resolvedApkUrl,
                    isPrerelease = isPre
                )
            }
        }
        return best
    }

    fun selectBestReleaseFromAtom(atomXml: String, includePrereleases: Boolean): ReleaseCandidate? {
        val seen = LinkedHashSet<String>()
        var best: ReleaseCandidate? = null
        for (match in atomTagRegex.findAll(atomXml)) {
            val tag = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (tag.isEmpty() || !seen.add(tag)) continue
            val isPre = tag.contains("-")
            if (!includePrereleases && isPre) continue
            if (best == null || compareVersions(tag, best.version) > 0) {
                best = ReleaseCandidate(
                    version = tag,
                    apkUrl = "https://github.com/dedy45/gososmed-mobile-agent/releases/download/v$tag/app-release.apk",
                    isPrerelease = isPre
                )
            }
        }
        return best
    }

    /** true bila versi terbaru yang diketahui lebih baru dari [current]. */
    fun isNewer(current: String): Boolean {
        if (latestVersion.isEmpty()) return false
        return compareVersions(latestVersion, current) > 0
    }

    /**
     * Perbandingan SemVer x.y.z[-prerelease]:
     *  1. Bagian numerik (major.minor.patch) dibandingkan terlebih dahulu.
     *  2. Bila numerik sama: versi tanpa prerelease (stabil) lebih baru dari prerelease.
     *  3. Bila keduanya prerelease: bandingkan token suffix (dev.2 > dev.1).
     */
    fun compareVersions(a: String, b: String): Int {
        fun clean(v: String) = v.trim().removePrefix("v").substringBefore("+")
        val ca = clean(a)
        val cb = clean(b)

        val coreA = ca.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val coreB = cb.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }

        for (i in 0 until maxOf(coreA.size, coreB.size)) {
            val x = coreA.getOrElse(i) { 0 }
            val y = coreB.getOrElse(i) { 0 }
            if (x != y) return x - y
        }

        val hasPreA = ca.contains("-")
        val hasPreB = cb.contains("-")

        if (!hasPreA && hasPreB) return 1   // a stabil > b dev
        if (hasPreA && !hasPreB) return -1  // a dev < b stabil
        if (!hasPreA && !hasPreB) return 0

        val preA = ca.substringAfter("-")
        val preB = cb.substringAfter("-")
        if (preA == preB) return 0

        // Bandingkan segmen prerelease numerik (mis. dev.2 vs dev.1)
        val toksA = preA.split(".")
        val toksB = preB.split(".")
        for (i in 0 until maxOf(toksA.size, toksB.size)) {
            val tA = toksA.getOrElse(i) { "" }
            val tB = toksB.getOrElse(i) { "" }
            val numA = if (tA.isNotEmpty() && tA.all { it.isDigit() }) tA.toIntOrNull() else null
            val numB = if (tB.isNotEmpty() && tB.all { it.isDigit() }) tB.toIntOrNull() else null
            if (numA != null && numB != null && numA != numB) {
                return numA - numB
            }
            val cmp = tA.compareTo(tB)
            if (cmp != 0) return cmp
        }
        return 0
    }
}
