package com.gososmed.agent

import android.view.accessibility.AccessibilityWindowInfo
import com.gososmed.agent.headless.DisplayPowerManager
import com.gososmed.agent.hiding.DynamicHidingManager
import com.gososmed.agent.hiding.HidingConfig
import com.gososmed.agent.hiding.MemoryHidingConfigStore
import com.gososmed.agent.hiding.MemoryHidingStore
import com.gososmed.agent.hiding.Signal
import com.gososmed.agent.privileged.AdbLocalShell
import com.gososmed.agent.privileged.AdbPortResolver
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import com.gososmed.agent.privileged.ShellResult
import com.gososmed.agent.privileged.ShellStatus
import com.gososmed.agent.stream.FrameFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class ContractStabilizationTest {

    private class FakeShell(
        private val shellStatus: ShellStatus = ShellStatus(
            available = true,
            paired = true,
            connected = true,
            uid = 2000,
            error = "",
            port = 5555,
        ),
        private val handler: (String, Long) -> ShellResult,
    ) : PrivilegedShell {
        val commands = mutableListOf<String>()

        override fun status(): ShellStatus = shellStatus

        override fun exec(command: String, timeoutMs: Long): ShellResult {
            commands.add(command)
            return handler(command, timeoutMs)
        }
    }

    @After
    fun tearDown() {
        PrivilegedShellHolder.reset()
        AgentUpdateState.resetForTest()
        AgentLog.clear()
        AgentAccessibilityService.hidingPausedByStealth = false
        AgentAccessibilityService.userDisabled = false
        DynamicHidingManager.installForTest(null)
        AgentForegroundService.sharedPowerLease.reset()
    }

    @Test
    fun `release network security config allows cleartext only for loopback hosts`() {
        val candidates = listOf(
            File("src/main/res/xml/network_security_config.xml"),
            File("app/src/main/res/xml/network_security_config.xml"),
        )
        val xmlFile = candidates.firstOrNull { it.exists() }
            ?: error("network_security_config.xml not found")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)

        val baseConfigs = doc.getElementsByTagName("base-config")
        assertEquals(1, baseConfigs.length)
        val baseElem = baseConfigs.item(0) as Element
        assertEquals("false", baseElem.getAttribute("cleartextTrafficPermitted"))

        val allowedCleartextDomains = mutableListOf<Pair<String, String>>()
        val domainConfigs = doc.getElementsByTagName("domain-config")
        for (i in 0 until domainConfigs.length) {
            val dc = domainConfigs.item(i) as Element
            if (dc.getAttribute("cleartextTrafficPermitted") == "true") {
                val domains = dc.getElementsByTagName("domain")
                for (j in 0 until domains.length) {
                    val d = domains.item(j) as Element
                    allowedCleartextDomains.add(d.textContent.trim() to d.getAttribute("includeSubdomains"))
                }
            }
        }
        assertEquals(
            setOf("127.0.0.1" to "false", "localhost" to "false"),
            allowedCleartextDomains.toSet(),
        )
    }

    @Test
    fun `ws client enables cleartext spec only for debug or loopback urls`() {
        assertTrue(AgentWsClient.isLoopbackWsUrl("ws://127.0.0.1:8080/v1/agent/ws"))
        assertTrue(AgentWsClient.isLoopbackWsUrl("ws://localhost:8080/v1/agent/ws"))
        assertFalse(AgentWsClient.isLoopbackWsUrl("ws://127.0.0.1.evil.com/v1/agent/ws"))
        assertFalse(AgentWsClient.isLoopbackWsUrl("ws://localhost@evil.com/v1/agent/ws"))
        assertFalse(AgentWsClient.isLoopbackWsUrl("ws://api.bamsbung.id/v1/agent/ws"))
        assertFalse(AgentWsClient.isLoopbackWsUrl("wss://api.bamsbung.id/v1/agent/ws"))

        val releaseLoopbackSpecs = AgentWsClient.connectionSpecsForUrl("ws://127.0.0.1:8080/v1/agent/ws", isDebugBuild = false)
        assertTrue(releaseLoopbackSpecs.any { !it.isTls })

        val releasePublicSpecs = AgentWsClient.connectionSpecsForUrl("wss://api.bamsbung.id/v1/agent/ws", isDebugBuild = false)
        assertTrue(releasePublicSpecs.all { it.isTls })

        val debugPublicSpecs = AgentWsClient.connectionSpecsForUrl("ws://192.168.1.5:8080/v1/agent/ws", isDebugBuild = true)
        assertTrue(debugPublicSpecs.any { !it.isTls })
    }

    @Test
    fun `replaceText never sends blind back keyevent and reports honest submit state`() {
        val fakeOk = FakeShell { _, _ -> ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "") }
        val noSubmit = AgentCommand.performReplaceText(
            text = "caption",
            submit = false,
            setTextFn = { true },
            shell = fakeOk,
        )
        assertTrue(noSubmit.replaced)
        assertFalse(noSubmit.submitted)
        assertFalse(noSubmit.keyboardDismissed)
        assertTrue("must not issue keyevent 4 when submit=false", fakeOk.commands.isEmpty())

        val unavailableShell = FakeShell(
            shellStatus = ShellStatus(available = false, paired = false, connected = false, uid = -1, error = "adb_not_paired"),
        ) { _, _ -> error("must not exec when shell unavailable") }
        val submitUnavailable = AgentCommand.performReplaceText(
            text = "caption",
            submit = true,
            setTextFn = { true },
            shell = unavailableShell,
        )
        assertTrue(submitUnavailable.replaced)
        assertFalse(submitUnavailable.submitted)
        assertFalse(submitUnavailable.keyboardDismissed)
        assertEquals("adb_not_paired", submitUnavailable.submitError)

        val failExecShell = FakeShell { _, _ ->
            ShellResult(ok = false, exitCode = 1, stdout = "inject denied", stderr = "", failure = null)
        }
        val submitFailed = AgentCommand.performReplaceText(
            text = "caption",
            submit = true,
            setTextFn = { true },
            shell = failExecShell,
        )
        assertTrue(submitFailed.replaced)
        assertFalse(submitFailed.submitted)
        assertEquals(listOf("input keyevent 66"), failExecShell.commands)
        assertEquals("exit_code_1: inject denied", submitFailed.submitError)

        val submitOk = AgentCommand.performReplaceText(
            text = "caption",
            submit = true,
            setTextFn = { true },
            shell = fakeOk,
        )
        assertTrue(submitOk.replaced)
        assertTrue(submitOk.submitted)
        assertFalse(submitOk.keyboardDismissed)
        assertNull(submitOk.submitError)
    }

    @Test
    fun `v1 shell populates structured reason when non-zero exit has null failure`() {
        val fake = FakeShell { _, _ ->
            ShellResult(
                ok = false,
                exitCode = 2,
                stdout = "  Error: unknown subcommand foo  \n",
                stderr = "",
                failure = null,
            )
        }
        PrivilegedShellHolder.install(fake)

        val resp = AgentCommand.execute(JSONObject("""{"id":901,"cmd":"shell","command":"pm foo"}"""))
        assertTrue(resp.getBoolean("ok"))
        val result = resp.getJSONObject("result")
        assertFalse(result.getBoolean("ok"))
        assertEquals(2, result.getInt("exit_code"))
        assertEquals("  Error: unknown subcommand foo  \n", result.getString("stdout"))
        assertEquals("exit_code_2: Error: unknown subcommand foo", result.optString("reason", ""))
    }

    @Test
    fun `v1 shell truncates long stdout detail in structured reason to 240 chars`() {
        val longMsg = "x".repeat(400)
        val fake = FakeShell { _, _ ->
            ShellResult(ok = false, exitCode = 1, stdout = longMsg, stderr = "", failure = null)
        }
        PrivilegedShellHolder.install(fake)

        val resp = AgentCommand.execute(JSONObject("""{"id":902,"cmd":"shell","command":"ls /missing"}"""))
        val result = resp.getJSONObject("result")
        assertEquals("exit_code_1: ${"x".repeat(240)}", result.optString("reason", ""))
    }

    @Test
    fun `parseUidOutput returns -1 on invalid or empty output instead of assuming 2000`() {
        assertEquals(2000, AdbLocalShell.parseUidOutput("2000\n"))
        assertEquals(0, AdbLocalShell.parseUidOutput("0"))
        assertEquals(-1, AdbLocalShell.parseUidOutput(""))
        assertEquals(-1, AdbLocalShell.parseUidOutput("uid=2000"))
        assertEquals(-1, AdbLocalShell.parseUidOutput("error"))
        assertEquals(-1, AdbLocalShell.parseUidOutput("-5"))
    }

    @Test
    fun `readUidFromStream keeps parsed uid when libadb closes stream with IOException`() {
        var step = 0
        val uidAfterClose = AdbLocalShell.readUidFromStream(
            readChunk = { buf ->
                if (step++ == 0) {
                    val bytes = "2000\n".toByteArray(Charsets.UTF_8)
                    bytes.copyInto(buf)
                    bytes.size
                } else {
                    throw java.io.IOException("Stream closed.")
                }
            }
        )
        assertEquals(2000, uidAfterClose)

        val emptyClosed = AdbLocalShell.readUidFromStream(
            readChunk = { throw java.io.IOException("Stream closed.") }
        )
        assertEquals(-1, emptyClosed)
    }

    @Test
    fun `listPackages scope parser and filter support third_party, system, all, and launcher default`() {
        assertEquals(AgentCommand.PackageScope.LAUNCHER, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages"}""")))
        assertEquals(AgentCommand.PackageScope.THIRD_PARTY, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","third_party":true}""")))
        assertEquals(AgentCommand.PackageScope.THIRD_PARTY, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","scope":"third_party"}""")))
        assertEquals(AgentCommand.PackageScope.THIRD_PARTY, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","flags":"-3"}""")))
        assertEquals(AgentCommand.PackageScope.SYSTEM, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","scope":"system"}""")))
        assertEquals(AgentCommand.PackageScope.SYSTEM, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","flags":"-s"}""")))
        assertEquals(AgentCommand.PackageScope.ALL, AgentCommand.parsePackageScope(JSONObject("""{"cmd":"listPackages","scope":"all"}""")))

        val installed = listOf(
            "com.android.settings" to true,
            "com.ss.android.ugc.trill" to false,
            "com.instagram.android" to false,
            "com.instagram.android" to false,
        )
        assertEquals(
            listOf("com.instagram.android", "com.ss.android.ugc.trill"),
            AgentCommand.filterPackages(installed, AgentCommand.PackageScope.THIRD_PARTY),
        )
        assertEquals(
            listOf("com.android.settings"),
            AgentCommand.filterPackages(installed, AgentCommand.PackageScope.SYSTEM),
        )
        assertEquals(
            listOf("com.android.settings", "com.instagram.android", "com.ss.android.ugc.trill"),
            AgentCommand.filterPackages(installed, AgentCommand.PackageScope.ALL),
        )
    }

    @Test
    fun `ack_frame falls back to frame_seq without allowing explicit binary_message_id mismatch`() {
        val flow = FrameFlow(maxInFlight = 1, ackTimeoutMs = 2000L)
        flow.onFrameSent("sess1:3", frameSeq = 3L, nowMs = 1000L)

        // Explicit mismatched binary_message_id must NOT fall back to frame_seq
        val mismatch = AgentWsClient.dispatchFrameAck(
            obj = JSONObject("""{"type":"ack_frame","binary_message_id":"old:3","frame_seq":3}"""),
            onAckId = { id -> flow.onAck(id) },
            onAckSeq = { seq -> flow.onAck(binaryMessageId = null, frameSeq = seq) },
        )
        assertFalse(mismatch)
        assertTrue(flow.stats().inFlight)

        // Generic numeric id + frame_seq falls back cleanly to frame_seq
        val seqAck = AgentWsClient.dispatchFrameAck(
            obj = JSONObject("""{"type":"ack_frame","id":99,"frame_seq":3}"""),
            onAckId = { id -> flow.onAck(id) },
            onAckSeq = { seq -> flow.onAck(binaryMessageId = null, frameSeq = seq) },
        )
        assertTrue(seqAck)
        assertFalse(flow.stats().inFlight)
        assertEquals(1L, flow.stats().framesAcked)

        // DebugFrameEncoder.BoundedFrameQueue also acknowledges by frame_seq
        val q = DebugFrameEncoder.BoundedFrameQueue(maxCapacity = 2)
        q.enqueue(byteArrayOf(1, 2), DebugFrameEncoder.FrameMetadata("dbg-7", 7L, 1000L, "jpeg", 10, 10, 75, 2))
        assertNotNull(q.poll())
        assertTrue(q.acknowledgeBySeq(7L))
        assertEquals(1L, q.stats().ackedCount)
        assertEquals(0, q.inFlightAckCount())
    }

    @Test
    fun `dispatchGesture await helper reports completed, cancelled, and rejected honestly`() {
        val completed = AgentAccessibilityService.awaitGestureOutcome(50L) { onDone, _ ->
            onDone()
            true
        }
        assertEquals(AgentAccessibilityService.Companion.GestureOutcome.COMPLETED, completed)

        val cancelled = AgentAccessibilityService.awaitGestureOutcome(50L) { _, onCancel ->
            onCancel()
            true
        }
        assertEquals(AgentAccessibilityService.Companion.GestureOutcome.CANCELLED, cancelled)

        val rejected = AgentAccessibilityService.awaitGestureOutcome(50L) { _, _ -> false }
        assertEquals(AgentAccessibilityService.Companion.GestureOutcome.REJECTED, rejected)
    }

    @Test
    fun `startAppShell budget stays under 25s across three attempts`() {
        val start = 10_000L
        val deadline = start + AgentAccessibilityService.START_APP_SHELL_TOTAL_BUDGET_MS
        var now = start
        for (idx in 0 until 3) {
            val remaining = 3 - idx
            val budget = AgentAccessibilityService.computeStartAppAttemptBudgets(deadline, now, remaining)
            assertNotNull("attempt $idx should have budget", budget)
            now += budget!!.first + budget.second
        }
        assertTrue("total worst-case budget must stay < 25s, got ${now - start}ms", (now - start) <= 25_000L)
        assertNull(AgentAccessibilityService.computeStartAppAttemptBudgets(deadline, deadline - 100L, 1))
    }

    @Test
    fun `v1 setDisplayPower returns failure honestly when shell is unavailable`() {
        PrivilegedShellHolder.reset()
        val resp = AgentCommand.execute(JSONObject("""{"id":903,"cmd":"setDisplayPower","on":false}"""))
        assertFalse("v1 setDisplayPower must not claim ok=true when shell is unavailable", resp.getBoolean("ok"))
        val result = resp.getJSONObject("result")
        assertFalse(result.getBoolean("shell_available"))
        assertEquals("failed", result.getString("status"))
        assertTrue(result.optString("reason", "").contains("shell_unavailable"))
    }

    @Test
    fun `v2 setDisplayPower returns error envelope honestly when shell is unavailable`() {
        PrivilegedShellHolder.reset()
        val resp = AgentCommand.execute(
            JSONObject("""{"protocol_version":2,"request_id":"dp-1","cmd":"setDisplayPower","args":{"on":true}}""")
        )
        assertFalse("v2 setDisplayPower must return ok=false when shell is unavailable", resp.getBoolean("ok"))
        assertEquals(ProtocolV2.ReasonCodes.ACTION_REJECTED, resp.getString("reason_code"))
        assertTrue(resp.getJSONObject("result").optString("error", "").contains("shell_unavailable"))
    }

    @Test
    fun `DisplayPowerManager reports missing jar and app_process failure honestly`() {
        val shell = FakeShell { cmd, _ ->
            if (cmd.contains("app_process")) {
                ShellResult(ok = false, exitCode = 1, stdout = "ClassNotFoundException", stderr = "")
            } else {
                ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "")
            }
        }
        val missingJar = DisplayPowerManager.executeDisplayPower(
            on = true,
            shell = shell,
            ensureJarPresent = { false },
            sleepMs = {},
        )
        assertFalse(missingJar.ok)
        assertTrue(missingJar.reason!!.contains("display_power_jar_missing"))

        val failedProc = DisplayPowerManager.executeDisplayPower(
            on = true,
            shell = shell,
            ensureJarPresent = { true },
            sleepMs = {},
        )
        assertFalse(failedProc.ok)
        assertTrue(failedProc.reason!!.contains("app_process_failed"))

        val okShell = FakeShell { cmd, _ ->
            if (cmd.contains("app_process") || cmd.startsWith("cat ")) {
                ShellResult(ok = true, exitCode = 0, stdout = "SUCCESS: display off", stderr = "")
            } else {
                ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "")
            }
        }
        val okOff = DisplayPowerManager.executeDisplayPower(
            on = false,
            shell = okShell,
            ensureJarPresent = { true },
            sleepMs = {},
        )
        assertTrue(okOff.ok)
    }

    @Test
    fun `screenshot policy validates cache TTL, fallback, and PNG magic header`() {
        assertTrue(ScreenshotCapturePolicy.shouldServeCacheBeforeCapture(1_000L, 1_100L))
        assertFalse(ScreenshotCapturePolicy.shouldServeCacheBeforeCapture(1_000L, 1_250L))
        assertTrue(ScreenshotCapturePolicy.isCacheFresh(1_000L, 2_400L))
        assertFalse(ScreenshotCapturePolicy.isCacheFresh(1_000L, 2_600L))
        assertTrue(ScreenshotCapturePolicy.shouldUseShellFallback(1, "err", shellAvailable = true))
        assertFalse(ScreenshotCapturePolicy.shouldUseShellFallback(1, "err", shellAvailable = false))

        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
        val encoded = Base64.getEncoder().encodeToString(validPng)
        val decoded = ScreenshotCapturePolicy.decodeScreencapBase64("  $encoded\n")
        assertNotNull(decoded)
        assertEquals(validPng.size, decoded!!.size)
        assertNull(ScreenshotCapturePolicy.decodeScreencapBase64(Base64.getEncoder().encodeToString("not-png".toByteArray())))
        assertNull(ScreenshotCapturePolicy.decodeScreencapBase64("not base64!!!"))
    }

    @Test
    fun `AdbPortResolver falls back to TCP 5555 when mDNS and NSD return null`() {
        val calls = mutableListOf<Int>()
        val fallbackHit = AdbPortResolver.resolvePortWithFallback(
            probe5555 = { timeout ->
                calls.add(timeout)
                calls.size == 2
            },
            discoverUdp = { null },
            discoverNsd = { null },
        )
        assertEquals(5555, fallbackHit)
        assertEquals(listOf(120, 300), calls)

        val failClosed = AdbPortResolver.resolvePortWithFallback(
            probe5555 = { false },
            discoverUdp = { null },
            discoverNsd = { null },
        )
        assertNull(failClosed)
    }

    @Test
    fun `AgentUpdateState enforces success cooldown and exponential failure backoff`() {
        AgentUpdateState.recordCheckSuccess(nowMs = 1_000L)
        assertTrue(AgentUpdateState.shouldSkipAutoCheck(nowMs = 1_000L + 60_000L))
        assertFalse(AgentUpdateState.isCheckStale(nowMs = 1_000L + 60_000L))
        assertFalse(AgentUpdateState.shouldSkipAutoCheck(nowMs = 1_000L + AgentUpdateState.AUTO_CHECK_TTL_MS))

        AgentUpdateState.recordCheckFailure("HTTP 403", nowMs = 10_000L)
        assertEquals(1, AgentUpdateState.consecutiveFailures)
        assertTrue(AgentUpdateState.shouldSkipAutoCheck(nowMs = 10_000L + AgentUpdateState.FAILURE_BACKOFF_BASE_MS - 1L))
        assertFalse(AgentUpdateState.shouldSkipAutoCheck(nowMs = 10_000L + AgentUpdateState.FAILURE_BACKOFF_BASE_MS))

        assertEquals(5 * 60_000L, AgentUpdateState.failureBackoffMs(1))
        assertEquals(10 * 60_000L, AgentUpdateState.failureBackoffMs(2))
        assertEquals(60 * 60_000L, AgentUpdateState.failureBackoffMs(10))
    }

    @Test
    fun `AnnotatedScreenshotHelper includes full metadata, collapses clickable parent label, and detects system_nav_top`() {
        val childText = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.example.app",
            className = "android.widget.TextView",
            resourceId = "com.example.app:id/label",
            text = "Posting",
            contentDesc = "",
            left = 140,
            top = 220,
            right = 360,
            bottom = 280,
            clickable = false,
            editable = false,
            focused = false,
            isPassword = false,
        )
        val clickableContainer = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.example.app",
            className = "android.widget.FrameLayout",
            resourceId = "com.example.app:id/btn_post",
            text = "",
            contentDesc = "",
            left = 100,
            top = 200,
            right = 400,
            bottom = 300,
            clickable = true,
            editable = false,
            focused = false,
            isPassword = false,
            children = listOf(childText),
        )
        val navBar = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.android.systemui",
            className = "android.widget.FrameLayout",
            resourceId = "com.android.systemui:id/navigation_bar_frame",
            text = "",
            contentDesc = "",
            left = 0,
            top = 2466,
            right = 1220,
            bottom = 2712,
            clickable = false,
            editable = false,
            focused = false,
            isPassword = false,
        )
        val statusBar = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.android.systemui",
            className = "android.widget.FrameLayout",
            resourceId = "com.android.systemui:id/status_bar",
            text = "",
            contentDesc = "",
            left = 0,
            top = 0,
            right = 1220,
            bottom = 110,
            clickable = false,
            editable = false,
            focused = false,
            isPassword = false,
        )

        val elements = AnnotatedScreenshotHelper.collectElementsFromInputs(listOf(clickableContainer))
        assertEquals("non-interactive child label must collapse into clickable parent", 1, elements.size)
        val json = elements.first().toJson()
        assertEquals("com.example.app", json.getString("package"))
        assertEquals("com.example.app:id/btn_post", json.getString("resource_id"))
        assertEquals("Posting", json.getString("text"))
        assertTrue(json.getBoolean("clickable"))
        assertFalse(json.getBoolean("editable"))
        assertFalse(json.getBoolean("focused"))

        assertEquals(
            2466,
            AnnotatedScreenshotHelper.detectSystemNavTop(listOf(statusBar, navBar), displayWidth = 1220, displayHeight = 2712),
        )
    }

    @Test
    fun `computeSafeTapPoint clamps app tap above nav bar and rejects invalid bounds`() {
        assertNull(AgentAccessibilityService.computeSafeTapPoint(10, 10, 10, 50, 2466, false))
        val clamped = AgentAccessibilityService.computeSafeTapPoint(100, 2400, 400, 2600, systemNavTop = 2466, isSystemUi = false)
        assertEquals(250 to 2462, clamped)
        val sysUi = AgentAccessibilityService.computeSafeTapPoint(100, 2480, 400, 2680, systemNavTop = 2466, isSystemUi = true)
        assertEquals(250 to 2580, sysUi)
    }

    @Test
    fun `v1 waitForNode is listed in CONCURRENT_READONLY_COMMANDS`() {
        assertTrue(
            "waitForNode must be explicitly listed in CONCURRENT_READONLY_COMMANDS",
            AgentCommand.CMD_WAIT_FOR_NODE in AgentWsClient.CONCURRENT_READONLY_COMMANDS,
        )
        assertFalse(AgentWsClient.requiresMutationMutex(AgentCommand.CMD_WAIT_FOR_NODE))
    }

    @Test
    fun `executeV2WithBinary logs command outcome to AgentLog`() = kotlinx.coroutines.runBlocking {
        AgentLog.clear()
        val resp = AgentCommand.executeV2WithBinary(
            JSONObject("""{"protocol_version":2,"request_id":"log-1","cmd":"cancelAction","args":{"target_request_id":"none"}}""")
        )
        assertTrue(resp.responseJson.getBoolean("ok"))
        val entries = AgentLog.snapshot()
        assertEquals(1, entries.size)
        assertTrue("expected v2:cancelAction in log, got ${entries.first().text}", entries.first().text.contains("v2:cancelAction"))
    }

    @Test
    fun `screenshot falls back to shell screencap instead of returning a11y_disabled when ADB is available`() {
        val prevShell = PrivilegedShellHolder.get()
        try {
            val calls = mutableListOf<String>()
            PrivilegedShellHolder.install(object : PrivilegedShell {
                override fun status() = ShellStatus(available = true, paired = true, connected = true, uid = 2000, error = "", port = 5555)
                override fun exec(command: String, timeoutMs: Long): ShellResult {
                    calls.add(command)
                    return ShellResult(ok = true, exitCode = 0, stdout = "not-a-valid-png", stderr = "")
                }
            })

            val withShell = AgentCommand.execute(JSONObject("""{"id":42,"cmd":"screenshot","format":"jpeg","scale":0.5,"quality":60}"""))
            assertEquals(listOf(ScreenshotCapturePolicy.SCREENCAP_COMMAND), calls)
            assertFalse(withShell.optBoolean("ok", true))
            val err = withShell.optString("error", "")
            assertTrue("expected screencap fallback path, got: $withShell", err.contains("screencap fallback"))
            assertFalse("must not fail early with a11y_disabled when ADB is active: $withShell", withShell.optString("reason", "").contains("a11y_disabled"))

            PrivilegedShellHolder.reset()
            val withoutShell = AgentCommand.execute(JSONObject("""{"id":43,"cmd":"screenshot"}"""))
            assertFalse(withoutShell.optBoolean("ok", true))
            assertTrue(withoutShell.optString("reason", "").contains("a11y_disabled"))
        } finally {
            PrivilegedShellHolder.install(prevShell)
        }
    }

    @Test
    fun `orderInteractiveWindows filters YouTube PiP behind primary app while keeping centered dialogs`() {
        val displayW = 1220
        val displayH = 2712
        val instagramFull = AgentAccessibilityService.Companion.WindowRankInfo(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            layer = 1,
            isFocused = false,
            isActive = false,
            isInPictureInPicture = false,
            packageName = "com.instagram.android",
            left = 0, top = 0, right = 1220, bottom = 2712,
        )
        val youtubePipFlagged = AgentAccessibilityService.Companion.WindowRankInfo(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            layer = 9,
            isFocused = false,
            isActive = false,
            isInPictureInPicture = true,
            packageName = "com.google.android.youtube",
            left = 793, top = 1848, right = 1172, bottom = 2522,
        )
        val youtubePipUnflagged = youtubePipFlagged.copy(isInPictureInPicture = false, layer = 10)
        val systemUi = AgentAccessibilityService.Companion.WindowRankInfo(
            type = AccessibilityWindowInfo.TYPE_SYSTEM,
            layer = 12,
            isFocused = false,
            isActive = false,
            isInPictureInPicture = false,
            packageName = "com.android.systemui",
            left = 0, top = 2466, right = 1220, bottom = 2712,
        )
        val ordered = AgentAccessibilityService.orderInteractiveWindows(
            listOf(youtubePipFlagged, youtubePipUnflagged, instagramFull, systemUi),
            displayW,
            displayH,
        )
        assertEquals(listOf(2, 3), ordered)

        val centeredDialog = AgentAccessibilityService.Companion.WindowRankInfo(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            layer = 5,
            isFocused = true,
            isActive = true,
            isInPictureInPicture = false,
            packageName = "com.instagram.android",
            left = 80, top = 1000, right = 1140, bottom = 1650,
        )
        val withDialog = AgentAccessibilityService.orderInteractiveWindows(
            listOf(instagramFull, centeredDialog, youtubePipUnflagged),
            displayW,
            displayH,
        )
        assertEquals(listOf(1, 0), withDialog)

        val pipOnly = AgentAccessibilityService.orderInteractiveWindows(listOf(youtubePipFlagged), displayW, displayH)
        assertEquals(listOf(0), pipOnly)
    }

    @Test
    fun `hiding pause reports a11y_paused_by_hiding reason and optional telemetry fields`() {
        val store = MemoryHidingStore().apply {
            saveOriginal("secure/enabled_accessibility_services", DynamicHidingManager.SELF_A11Y_COMPONENT)
        }
        val manager = DynamicHidingManager(
            store = store,
            configStore = MemoryHidingConfigStore(HidingConfig(masterEnabled = true, rules = emptyMap())),
            shellProvider = { FakeShell { _, _ -> ShellResult(ok = false, exitCode = 255, stdout = "WRITE_SECURE_SETTINGS", stderr = "") } },
        )
        assertFalse(manager.hideSignal(Signal.DEVELOPER_OPTIONS, targetPackage = "com.bca"))
        DynamicHidingManager.installForTest(manager)
        AgentAccessibilityService.hidingPausedByStealth = true

        val resp = AgentCommand.execute(JSONObject("""{"id":91,"cmd":"package"}"""))
        assertFalse(resp.optBoolean("ok", true))
        assertTrue(resp.optString("reason", "").startsWith("a11y_paused_by_hiding:"))
        val health = resp.getJSONObject("health")
        assertTrue(health.getBoolean("a11y_paused_by_hiding"))
        assertTrue(health.getBoolean("hiding_has_saved_keys"))
        assertTrue(health.getString("hiding_last_error").contains("WRITE_SECURE_SETTINGS"))

        val caps = AgentAccessibilityService.capabilitiesSnapshot(null)
        assertTrue(caps.getBoolean("a11y_paused_by_hiding"))
        assertTrue(caps.getBoolean("hiding_has_saved_keys"))
        assertTrue(caps.getString("hiding_last_error").contains("WRITE_SECURE_SETTINGS"))
    }

    @Test
    fun `detectInstalledPlatforms includes shopee and x alongside existing social platforms`() {
        val installed = setOf(
            "com.instagram.android",
            "com.zhiliaoapp.musically",
            "com.google.android.youtube",
            "com.facebook.katana",
            "com.instagram.barcelona",
            "com.shopee.id",
            "com.twitter.android",
        )
        val detected = DeviceTelemetryHelper.detectInstalledPlatforms { it in installed }
        assertEquals(
            listOf("instagram", "tiktok", "youtube", "facebook", "threads", "shopee", "x"),
            detected,
        )
    }

    @Test
    fun `PowerLeaseController hasActiveCommandLease ignores idle serverModePinned`() {
        val ctrl = PowerLeaseController(idleGraceMs = 1_000L)
        ctrl.setServerModePinned(true)
        assertTrue(ctrl.isActive(nowMs = 0L))
        assertFalse(ctrl.hasActiveCommandLease(nowMs = 0L))

        ctrl.beginOperation(nowMs = 100L)
        assertTrue(ctrl.hasActiveCommandLease(nowMs = 100L))
        ctrl.endOperation(nowMs = 200L)
        assertTrue(ctrl.hasActiveCommandLease(nowMs = 1_199L))
        assertFalse(ctrl.hasActiveCommandLease(nowMs = 1_200L))

        val exp = ctrl.acquireAutomationLease(ttlMs = 180_000L, nowMs = 2_000L)
        assertEquals(182_000L, exp)
        assertTrue(ctrl.hasActiveCommandLease(nowMs = 120_000L))
        assertFalse(ctrl.shouldHoldWifiLock(nowMs = 120_000L))
        assertEquals(62_000L, ctrl.automationLeaseRemainingMs(nowMs = 120_000L))
        ctrl.releaseAutomationLease()
        assertFalse(ctrl.hasActiveCommandLease(nowMs = 120_000L))
    }

    @Test
    fun `orderInteractiveWindows preserves centered, bottom-center, and focused small dialogs over PiP heuristic`() {
        val displayW = 1220
        val displayH = 2712
        val mainApp = AgentAccessibilityService.Companion.WindowRankInfo(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            layer = 1,
            isFocused = false,
            isActive = false,
            isInPictureInPicture = false,
            packageName = "com.instagram.android",
            left = 0, top = 0, right = 1220, bottom = 2712,
        )
        val smallCenteredModal = mainApp.copy(layer = 6, left = 260, top = 1100, right = 960, bottom = 1600)
        val bottomCenterModal = mainApp.copy(layer = 7, left = 250, top = 2100, right = 970, bottom = 2500)
        val focusedCornerDialog = mainApp.copy(layer = 8, isFocused = true, left = 793, top = 1848, right = 1172, bottom = 2522)

        assertFalse(AgentAccessibilityService.isLikelyPipWindow(smallCenteredModal, displayW, displayH))
        assertFalse(AgentAccessibilityService.isLikelyPipWindow(bottomCenterModal, displayW, displayH))
        assertFalse(AgentAccessibilityService.isLikelyPipWindow(focusedCornerDialog, displayW, displayH))

        val ordered = AgentAccessibilityService.orderInteractiveWindows(
            listOf(mainApp, smallCenteredModal, bottomCenterModal, focusedCornerDialog),
            displayW,
            displayH,
        )
        assertEquals(listOf(3, 2, 1, 0), ordered)
    }

    @Test
    fun `automation_lease command acquires, checks status, renews, releases, and rejects invalid actions`() {
        assertTrue(AgentCommand.CMD_AUTOMATION_LEASE in AgentCommand.SERVICE_FREE_COMMANDS)
        assertFalse(AgentWsClient.requiresMutationMutex(AgentCommand.CMD_AUTOMATION_LEASE))

        val acquired = AgentCommand.execute(JSONObject("""{"id":1,"cmd":"automation_lease","action":"acquire","ttl_ms":180000}"""))
        assertTrue(acquired.getBoolean("ok"))
        assertTrue(acquired.getJSONObject("result").getBoolean("active"))
        assertTrue(AgentForegroundService.hasActiveAutomationLeaseGlobal())

        val status = AgentCommand.execute(JSONObject("""{"id":2,"cmd":"automation_lease","action":"status"}"""))
        assertTrue(status.getJSONObject("result").getBoolean("active"))
        assertTrue(status.getJSONObject("result").getLong("remaining_ms") > 60_000L)

        val renewed = AgentCommand.execute(JSONObject("""{"id":3,"cmd":"automation_lease","action":"renew","ttl_ms":240000}"""))
        assertEquals(240_000L, renewed.getJSONObject("result").getLong("ttl_ms"))

        val bad = AgentCommand.execute(JSONObject("""{"id":4,"cmd":"automation_lease","action":"bogus"}"""))
        assertFalse(bad.getBoolean("ok"))

        val released = AgentCommand.execute(JSONObject("""{"id":5,"cmd":"automation_lease","action":"release"}"""))
        assertTrue(released.getBoolean("ok"))
        assertFalse(released.getJSONObject("result").getBoolean("active"))
        assertFalse(AgentForegroundService.hasActiveAutomationLeaseGlobal())
    }

    @Test
    fun `AnnotatedScreenshotHelper emits Threads focusable Profile tab and deep nodes beyond depth 20`() {
        fun tabWithDesc(resId: String, desc: String, left: Int, right: Int) =
            AnnotatedScreenshotHelper.NodeInput(
                packageName = "com.instagram.barcelona",
                className = "android.view.View",
                resourceId = resId,
                text = "",
                contentDesc = "",
                left = left, top = 2402, right = right, bottom = 2570,
                clickable = false, editable = false, focused = false, isPassword = false, focusable = true,
                children = listOf(
                    AnnotatedScreenshotHelper.NodeInput(
                        packageName = "com.instagram.barcelona",
                        className = "android.view.View",
                        resourceId = "",
                        text = "",
                        contentDesc = desc,
                        left = left + 77, top = 2450, right = right - 77, bottom = 2522,
                        clickable = false, editable = false, focused = false, isPassword = false, focusable = false,
                    )
                ),
            )

        val profileTab = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.instagram.barcelona",
            className = "android.view.View",
            resourceId = "barcelona_tab_profile",
            text = "",
            contentDesc = "",
            left = 947, top = 2402, right = 1172, bottom = 2570,
            clickable = false, editable = false, focused = false, isPassword = false, focusable = true,
            children = listOf(
                AnnotatedScreenshotHelper.NodeInput(
                    packageName = "com.instagram.barcelona",
                    className = "android.view.View",
                    resourceId = "",
                    text = "",
                    contentDesc = "",
                    left = 988, top = 2414, right = 1132, bottom = 2558,
                    clickable = false, editable = false, focused = false, isPassword = false, focusable = false,
                )
            ),
        )

        var deepNode = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.instagram.barcelona",
            className = "android.widget.Button",
            resourceId = "",
            text = "",
            contentDesc = "yoomamat",
            left = 180, top = 452, right = 412, bottom = 596,
            clickable = true, editable = false, focused = false, isPassword = false,
        )
        repeat(22) {
            deepNode = AnnotatedScreenshotHelper.NodeInput(
                packageName = "com.instagram.barcelona",
                className = "android.widget.FrameLayout",
                resourceId = "",
                text = "",
                contentDesc = "",
                left = 0, top = 0, right = 1220, bottom = 2712,
                clickable = false, editable = false, focused = false, isPassword = false,
                children = listOf(deepNode),
            )
        }

        val bar = AnnotatedScreenshotHelper.NodeInput(
            packageName = "com.instagram.barcelona",
            className = "android.view.View",
            resourceId = "tabs_bottom_bar",
            text = "",
            contentDesc = "",
            left = 0, top = 2402, right = 1220, bottom = 2570,
            clickable = false, editable = false, focused = false, isPassword = false,
            children = listOf(
                tabWithDesc("barcelona_tab_main_feed", "Feed", 48, 272),
                tabWithDesc("barcelona_tab_messaging", "Messages", 272, 497),
                tabWithDesc("barcelona_tab_create", "Create", 497, 722),
                tabWithDesc("barcelona_tab_activity_feed", "Activity", 722, 947),
                profileTab,
            ),
        )

        val elements = AnnotatedScreenshotHelper.collectElementsFromInputs(listOf(bar, deepNode))
        val labels = elements.map { it.text }
        assertTrue("expected Feed, got $labels", "Feed" in labels)
        assertTrue("expected Messages, got $labels", "Messages" in labels)
        assertTrue("expected Create, got $labels", "Create" in labels)
        assertTrue("expected Activity, got $labels", "Activity" in labels)
        val profile = elements.firstOrNull { it.resourceId == "barcelona_tab_profile" }
        assertNotNull("expected barcelona_tab_profile element, got $elements", profile)
        assertEquals(1059, profile!!.centerX)
        assertEquals(2486, profile.centerY)
        assertTrue("expected deep node at depth 22, got $labels", "yoomamat" in labels)
    }
}
