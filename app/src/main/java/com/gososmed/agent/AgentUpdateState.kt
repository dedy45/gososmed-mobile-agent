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
    const val AUTO_CHECK_TTL_MS = 5 * 60_000L
    const val GITHUB_RELEASES_API_URL =
        "https://api.github.com/repos/dedy45/gososmed-mobile-agent/releases?per_page=20"
    const val GITHUB_RELEASES_ATOM_URL =
        "https://github.com/dedy45/gososmed-mobile-agent/releases.atom"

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

    fun isCheckStale(
        checkedAtMs: Long = checkedAt,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = AUTO_CHECK_TTL_MS
    ): Boolean = checkedAtMs <= 0L || (nowMs - checkedAtMs) >= ttlMs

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
