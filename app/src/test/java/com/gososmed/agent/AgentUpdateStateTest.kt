package com.gososmed.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentUpdateStateTest {

    @Test
    fun `compareVersions menangani versi numerik standar`() {
        assertTrue(AgentUpdateState.compareVersions("0.10.0", "0.9.11") > 0)
        assertTrue(AgentUpdateState.compareVersions("0.9.11", "0.9.10") > 0)
        assertTrue(AgentUpdateState.compareVersions("0.9.9", "0.9.11") < 0)
        assertEquals(0, AgentUpdateState.compareVersions("0.9.11", "0.9.11"))
        assertEquals(0, AgentUpdateState.compareVersions("v0.9.11", "0.9.11"))
    }

    @Test
    fun `compareVersions stabil selalu lebih baru daripada dev pada versi basis sama`() {
        // SemVer: 0.9.11 > 0.9.11-dev.1
        assertTrue(AgentUpdateState.compareVersions("0.9.11", "0.9.11-dev.1") > 0)
        assertTrue(AgentUpdateState.compareVersions("0.9.11-dev.1", "0.9.11") < 0)
    }

    @Test
    fun `compareVersions membandingkan nomor dev berurutan`() {
        // dev.2 > dev.1
        assertTrue(AgentUpdateState.compareVersions("0.9.11-dev.2", "0.9.11-dev.1") > 0)
        assertTrue(AgentUpdateState.compareVersions("0.9.11-dev.1", "0.9.11-dev.2") < 0)
        assertEquals(0, AgentUpdateState.compareVersions("0.9.11-dev.2", "0.9.11-dev.2"))
    }

    @Test
    fun `compareVersions dev pada versi baru lebih tinggi dari rilis stabil lama`() {
        // 0.10.0-dev.1 > 0.9.11
        assertTrue(AgentUpdateState.compareVersions("0.10.0-dev.1", "0.9.11") > 0)
        assertTrue(AgentUpdateState.compareVersions("0.9.11", "0.10.0-dev.1") < 0)
    }

    @Test
    fun `isNewer mengembalikan true bila latestVersion lebih baru`() {
        AgentUpdateState.latestVersion = "0.9.12"
        assertTrue(AgentUpdateState.isNewer("0.9.11"))
        assertFalse(AgentUpdateState.isNewer("0.9.12"))
        assertFalse(AgentUpdateState.isNewer("0.10.0"))
    }

    @Test
    fun `selectBestRelease memilih dev terbaru dan tidak tertimpa rilis lama di urutan berikutnya`() {
        val json = """
            [
              {
                "tag_name": "v1.2.23-dev.4",
                "draft": false,
                "prerelease": true,
                "assets": [{"name": "app-release.apk", "browser_download_url": "https://example.com/dev4.apk"}]
              },
              {
                "tag_name": "v1.2.23-dev.3",
                "draft": false,
                "prerelease": true,
                "assets": [{"name": "app-release.apk", "browser_download_url": "https://example.com/dev3.apk"}]
              },
              {
                "tag_name": "v1.2.22",
                "draft": false,
                "prerelease": false,
                "assets": [{"name": "app-release.apk", "browser_download_url": "https://example.com/1222.apk"}]
              }
            ]
        """.trimIndent()

        val devBest = AgentUpdateState.selectBestRelease(json, includePrereleases = true)
        assertEquals("1.2.23-dev.4", devBest?.version)
        assertEquals("https://example.com/dev4.apk", devBest?.apkUrl)

        val stableBest = AgentUpdateState.selectBestRelease(json, includePrereleases = false)
        assertEquals("1.2.22", stableBest?.version)
        assertEquals("https://example.com/1222.apk", stableBest?.apkUrl)
    }

    @Test
    fun `selectBestRelease mengabaikan draft dan rilis tanpa asset apk`() {
        val json = """
            [
              {
                "tag_name": "v9.9.9",
                "draft": true,
                "prerelease": false,
                "assets": [{"name": "app-release.apk", "browser_download_url": "https://example.com/draft.apk"}]
              },
              {
                "tag_name": "v1.3.0",
                "draft": false,
                "prerelease": false,
                "assets": [{"name": "SHA256SUMS.txt", "browser_download_url": "https://example.com/sums.txt"}]
              },
              {
                "tag_name": "v1.2.22",
                "draft": false,
                "prerelease": false,
                "assets": [{"name": "app-release.apk", "browser_download_url": "https://example.com/1222.apk"}]
              }
            ]
        """.trimIndent()

        val best = AgentUpdateState.selectBestRelease(json, includePrereleases = false)
        assertEquals("1.2.22", best?.version)
    }

    @Test
    fun `selectBestReleaseFromAtom mem-parse feed Atom GitHub sesuai kanal`() {
        val atom = """
            <feed>
              <entry><link href="https://github.com/dedy45/gososmed-mobile-agent/releases/tag/v1.2.23-dev.4"/></entry>
              <entry><link href="https://github.com/dedy45/gososmed-mobile-agent/releases/tag/v1.2.23-dev.3"/></entry>
              <entry><link href="https://github.com/dedy45/gososmed-mobile-agent/releases/tag/v1.2.22"/></entry>
            </feed>
        """.trimIndent()

        val devBest = AgentUpdateState.selectBestReleaseFromAtom(atom, includePrereleases = true)
        assertEquals("1.2.23-dev.4", devBest?.version)
        assertTrue(devBest!!.apkUrl.endsWith("/releases/download/v1.2.23-dev.4/app-release.apk"))

        val stableBest = AgentUpdateState.selectBestReleaseFromAtom(atom, includePrereleases = false)
        assertEquals("1.2.22", stableBest?.version)
    }

    @Test
    fun `shouldIncludePrereleases aktif untuk build debug, versi dev, atau mode dev`() {
        assertTrue(AgentUpdateState.shouldIncludePrereleases("1.2.22", true, "wss://api.bamsbung.id/v1/agent/ws", "prod"))
        assertTrue(AgentUpdateState.shouldIncludePrereleases("1.2.23-dev.4", false, "wss://api.bamsbung.id/v1/agent/ws", "prod"))
        assertTrue(AgentUpdateState.shouldIncludePrereleases("1.2.22", false, "wss://dev-api.bamsbung.id/v1/agent/ws", "dev"))
        assertFalse(AgentUpdateState.shouldIncludePrereleases("1.2.22", false, "wss://api.bamsbung.id/v1/agent/ws", "prod"))
    }
}
