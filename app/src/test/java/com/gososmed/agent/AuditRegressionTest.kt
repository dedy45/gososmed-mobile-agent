package com.gososmed.agent

import com.gososmed.agent.capture.LocalWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditRegressionTest {

    @Test
    fun `foreground service notification skips duplicate payloads`() {
        assertTrue(AgentForegroundService.shouldPostNotification(null, "A11y: AKTIF|WS: ONLINE"))
        assertFalse(AgentForegroundService.shouldPostNotification("A11y: AKTIF|WS: ONLINE", "A11y: AKTIF|WS: ONLINE"))
        assertTrue(AgentForegroundService.shouldPostNotification("A11y: AKTIF|WS: ONLINE", "A11y: AKTIF|WS: closed"))
    }

    @Test
    fun `LocalWebServer shellQuote safely quotes POSIX single quotes and metacharacters`() {
        assertEquals("'don'\\''t'", LocalWebServer.shellQuote("don't"))
        assertEquals("'/sdcard/a'\\'';id;'\\'''", LocalWebServer.shellQuote("/sdcard/a';id;'"))
    }

    @Test
    fun `ProtocolV2 protocolMismatch emits supported_versions as JSONArray`() {
        val json = ProtocolV2.Response.protocolMismatch("req-1", 99).toJson()
        val result = json.getJSONObject("result")
        val supported = result.get("supported_versions")
        assertTrue("supported_versions must be JSONArray, got ${supported.javaClass}", supported is JSONArray)
        val arr = supported as JSONArray
        assertEquals(2, arr.length())
        assertEquals(1, arr.getInt(0))
        assertEquals(2, arr.getInt(1))
    }

    @Test
    fun `ProtocolV2 Response fromJson handles explicit JSON null reason_code`() {
        val raw = JSONObject("""{"protocol_version":2,"request_id":"r1","ok":true,"reason_code":null,"result":{}}""")
        val parsed = ProtocolV2.Response.fromJson(raw)
        assertTrue(parsed.ok)
        assertEquals(null, parsed.reasonCode)
    }

    @Test
    fun `AgentUpdateState strips build metadata and compares alphanumeric prereleases`() {
        assertTrue(AgentUpdateState.compareVersions("1.2.22+64", "1.2.1") > 0)
        assertEquals(0, AgentUpdateState.compareVersions("1.2.22+64", "1.2.22"))
        assertTrue(AgentUpdateState.compareVersions("1.0.0-beta1", "1.0.0-alpha2") > 0)
        assertTrue(AgentUpdateState.compareVersions("1.2.23-dev.2", "1.2.23-dev.1") > 0)
    }

    @Test
    fun `ActionableNodeRegistry does not treat RecyclerView or TextView containers as media tiles`() {
        val recycler = ActionableNodeRegistry.RawNodeInput(
            windowId = 1,
            packageName = "com.example.app",
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = SnapshotBounds(0, 100, 500, 600),
            enabled = true,
            clickable = false,
        )
        assertFalse(ActionableNodeRegistry.isMediaTileCandidate(recycler))

        val imageTile = ActionableNodeRegistry.RawNodeInput(
            windowId = 1,
            packageName = "com.example.app",
            className = "android.widget.ImageView",
            bounds = SnapshotBounds(0, 100, 300, 400),
            enabled = true,
            clickable = false,
        )
        assertTrue(ActionableNodeRegistry.isMediaTileCandidate(imageTile))
    }

    @Test
    fun `all 7 declared ProtocolV2 commands plus setDisplayPower are routed in executeV2`() {
        val v2Commands = listOf(
            ProtocolV2.Commands.SET_CLIPBOARD,
            ProtocolV2.Commands.COPY_TEXT,
            ProtocolV2.Commands.PASTE_TEXT,
            ProtocolV2.Commands.ERASE_TEXT,
            ProtocolV2.Commands.SCAN_MEDIA,
            ProtocolV2.Commands.ADD_MEDIA,
            ProtocolV2.Commands.WAIT_FOR_SETTLE,
            ProtocolV2.Commands.SET_DISPLAY_POWER,
        )
        for (cmd in v2Commands) {
            assertTrue("$cmd must be in ProtocolV2.Commands.ALL", cmd in ProtocolV2.Commands.ALL)
            val req = JSONObject()
                .put("protocol_version", 2)
                .put("request_id", "req-$cmd")
                .put("cmd", cmd)
                .put("args", JSONObject().put("text", "hello").put("path", "/sdcard/a.mp4"))
            val resp = AgentCommand.execute(req)
            val reason = resp.optString("reason_code", "")
            assertFalse(
                "Command $cmd must be routed (not action_not_supported), got $resp",
                reason == ProtocolV2.ReasonCodes.ACTION_NOT_SUPPORTED
            )
        }
    }

    @Test
    fun `SettleResult toJson reflects settled boolean in ok field`() {
        val settledJson = ScreenTransitionVerifier.SettleResult(true, 150L, "hash1", null).toJson()
        assertTrue(settledJson.getBoolean("ok"))
        assertTrue(settledJson.getBoolean("settled"))

        val timeoutJson = ScreenTransitionVerifier.SettleResult(false, 5000L, "hash2", "timeout_unsettled").toJson()
        assertFalse(timeoutJson.getBoolean("ok"))
        assertFalse(timeoutJson.getBoolean("settled"))
    }

    @Test
    fun `LocalWebServer parseHttpRange handles valid, suffix, open-ended, and invalid ranges`() {
        assertEquals(0L..99L, LocalWebServer.parseHttpRange("bytes=0-99", 1000L))
        assertEquals(500L..999L, LocalWebServer.parseHttpRange("bytes=500-", 1000L))
        assertEquals(980L..999L, LocalWebServer.parseHttpRange("bytes=-20", 1000L))
        assertEquals(0L..999L, LocalWebServer.parseHttpRange("bytes=0-5000", 1000L))
        assertTrue(LocalWebServer.parseHttpRange("bytes=1000-1100", 1000L)!!.isEmpty())
        assertTrue(LocalWebServer.parseHttpRange("bytes=500-200", 1000L)!!.isEmpty())
        assertEquals(null, LocalWebServer.parseHttpRange(null, 1000L))
        assertEquals("safe.mp4", LocalWebServer.sanitizeDownloadFilename("sa\"fe\r\n.mp4"))
    }
}
