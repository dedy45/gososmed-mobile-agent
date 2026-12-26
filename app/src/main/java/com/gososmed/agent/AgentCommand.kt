package com.gososmed.agent

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.gososmed.agent.privileged.AdbPairingController
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import com.gososmed.agent.privileged.ShellResult
import com.gososmed.agent.stream.ImageConfigException
import com.gososmed.agent.stream.ImageConfigNormalizer
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * Payload for binary messages emitted during OBSERVE execution.
 */
data class ObserveBinaryPayload(
    val metadataJson: JSONObject,
    val binaryBytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ObserveBinaryPayload
        if (metadataJson.toString() != other.metadataJson.toString()) return false
        if (!binaryBytes.contentEquals(other.binaryBytes)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = metadataJson.toString().hashCode()
        result = 31 * result + binaryBytes.contentHashCode()
        return result
    }
}

/**
 * Combined result of V2 execution containing JSON response and optional binary payload.
 */
data class V2ExecutionResult(
    val responseJson: JSONObject,
    val observeBinaryPayload: ObserveBinaryPayload? = null
)

/**
 *
 * We define a small JSON-over-WebSocket protocol so the server-side
 * `AgentHub` can drive the device exactly the way the adb `Device` driver
 * does. Messages are request/response keyed by `id` so the server can map
 * replies to the awaited call.
 *
 * Request  : { "id": 1, "cmd": "dump" | "tap" | "tapByText" | "setText"
 *                    | "back" | "home" | "recents" | "notify" | "package"
 *                    | "startApp" | "killApp" | "hasPackage" | "listPackages"
 *                    | "dumpWindows" | "screenshot" | "ping" | "wake"
 *                    | "capabilities" | "shell" | "adbPair", ...args }
 * Response : { "id": 1, "ok": true,  "result": {...} }
 *          : { "id": 1, "ok": false, "error": "..." }
 */
object AgentCommand {
    private const val TAG = "GoAgent"
    val debugFrameQueue = DebugFrameEncoder.BoundedFrameQueue(maxCapacity = 5)


    const val CMD_DUMP = "dump"
    const val CMD_TAP = "tap"
    const val CMD_TAP_BY_TEXT = "tapByText"
    const val CMD_TAP_FIRST_CLICKABLE = "tapFirstClickable"
    const val CMD_SWIPE = "swipe"
    const val CMD_SET_TEXT = "setText"
    const val CMD_BACK = "back"
    const val CMD_HOME = "home"
    const val CMD_RECENTS = "recents"
    const val CMD_VOLUME_UP = "volume_up"
    const val CMD_VOLUME_DOWN = "volume_down"
    const val CMD_POWER = "power"
    const val CMD_ROTATE = "rotate"
    const val CMD_NOTIFY = "notify"
    const val CMD_PACKAGE = "package"
    const val CMD_PING = "ping"
    const val CMD_START_APP = "startApp"
    const val CMD_KILL_APP = "killApp"
    const val CMD_HAS_PACKAGE = "hasPackage"
    const val CMD_LIST_PACKAGES = "listPackages"
    // FASE 0 V1: enumerate getWindows() windows vs rootInActiveWindow.
    const val CMD_DUMP_WINDOWS = "dumpWindows"
    // FG2: capture current display as PNG (AccessibilityService API 30+).
    const val CMD_SCREENSHOT = "screenshot"
    // v0.7.0: nyalakan layar sebelum job saat layar padam (blueprint P0-4).
    const val CMD_WAKE = "wake"
    // v0.7.1: kapabilitas nyata perangkat (izin overlay/BAL, force-stop,
    // screenshot, baterai) untuk PREFLIGHT backend — menolak job yang pasti
    // gagal, bukan menumpuk platform_error.
    const val CMD_CAPABILITIES = "capabilities"
    // v0.9.0: eksekusi shell sebagai uid 2000 lewat transport ADB LOKAL.
    // Hanya biner di daftar izin PrivilegedShell yang boleh jalan; bila
    // transport tidak siap perintah DITOLAK dengan reason yang bisa ditindak,
    // bukan gagal senyap. Server memakainya untuk am/input/pm/dumpsys.
    const val CMD_SHELL = "shell"
    // v0.9.0: mulai alur pairing transport ADB dari sisi server (kontrak §3.2).
    // Menggantikan `shizukuRequest` v0.8.0 yang sudah DIHAPUS.
    const val CMD_ADB_PAIR = "adbPair"
    // v0.9.11: query kesehatan lengkap semua subsistem (accessibility, ADB, WS).
    // Dipakai server untuk preflight sebelum harvest dan oleh dasbor untuk badge
    // status real-time di kartu device.
    const val CMD_HEALTH = "health"
    // v1.0.0: native HTTP media staging — download, SHA-256 verify, register
    // to MediaStore. Does NOT need AccessibilityService; runs on IO thread.
    const val CMD_STAGE_MEDIA = "stageMedia"
    const val CMD_CLEANUP_MEDIA = "cleanupMedia"
    // v1.0.1: 3 fitur performa tinggi (Native waitForNode, replaceText, annotatedScreenshot).
    const val CMD_WAIT_FOR_NODE = "waitForNode"
    const val CMD_REPLACE_TEXT = "replaceText"
    const val CMD_ANNOTATED_SCREENSHOT = "annotatedScreenshot"
    const val CMD_CLICK_AND_WAIT = "clickAndWait"
    const val CMD_START_LOCAL_SERVER = "startLocalServer"
    const val CMD_STOP_LOCAL_SERVER = "stopLocalServer"
    const val CMD_GLOBAL_DIM = "globalDim"
    const val CMD_EXECUTE_BATCH = "executeBatch"
    const val CMD_SET_DISPLAY_POWER = "setDisplayPower"
    const val CMD_RESTART_SYSTEM_UI = "restartSystemUi"
    const val CMD_DISPLAY_SIZE = "displaySize"
    const val CMD_DISPLAY_DENSITY = "displayDensity"
    // Maestro Parity & Functional Gaps: Clipboard, Erase, Media Scan, Screen Settle
    const val CMD_SET_CLIPBOARD = "setClipboard"
    const val CMD_COPY_TEXT = "copyText"
    const val CMD_PASTE_TEXT = "pasteText"
    const val CMD_ERASE_TEXT = "eraseText"
    const val CMD_SCAN_MEDIA = "scanMedia"
    const val CMD_ADD_MEDIA = "addMedia"
    const val CMD_WAIT_FOR_SETTLE = "waitForSettle"
    // v1.2.21: Presisi Observasi AI & Fail-Closed Security Guard (DMAI)
    const val CMD_CHECK_SECURITY_CHALLENGE = "checkSecurityChallenge"
    const val CMD_NODE_INSPECTOR = "nodeInspector"
    const val CMD_AUTOMATION_LEASE = "automation_lease"
    /**
     * v0.9.0 — command yang TIDAK memerlukan AccessibilityService.
     * Dipakai dua hal:
     *  1. [execute] menjawabnya tanpa memeriksa `AgentAccessibilityService.instance`,
     *     sehingga tetap bekerja walau layanan aksesibilitas mati.
     *  2. `AgentWsClient` menjalankannya di thread IO, bukan main thread —
     *     wajib, karena `adbPair` dan `shell` bisa memakan belasan detik dan
     *     memblokir main thread akan memicu ANR.
     *
     * v0.9.10 (audit ANR 2026-09-22): `hasPackage` dan `listPackages` ditambahkan.
     * Keduanya hanya memanggil PackageManager (API Context standar, bukan
     * Accessibility tree). Saat accessibility service mati/unbound oleh OEM,
     * command ini tetap HARUS berfungsi — backend memeriksa package terpasang
     * di setiap awal harvest (ResolvePackage). Kegagalannya menyebabkan 3 dari
     * 5 akun gagal verifikasi total pada insiden produksi 22-Sep-2026.
     *
     * v0.9.11: `ping` dan `health` ditambahkan. Ping HARUS selalu bisa dijawab
     * (itulah fungsinya) — sebelumnya gagal dengan "accessibility service not
     * connected" jika service mati, membuat server salah mengira HP offline.
     * Health mengembalikan snapshot diagnostik lengkap semua subsistem.
     */
    val SERVICE_FREE_COMMANDS = setOf(
        CMD_ADB_PAIR, CMD_SHELL, CMD_HAS_PACKAGE, CMD_LIST_PACKAGES,
        CMD_PING, CMD_HEALTH, CMD_CAPABILITIES, CMD_STAGE_MEDIA, CMD_CLEANUP_MEDIA,
        CMD_START_LOCAL_SERVER, CMD_STOP_LOCAL_SERVER, CMD_GLOBAL_DIM,
        CMD_SET_DISPLAY_POWER, CMD_RESTART_SYSTEM_UI, CMD_DISPLAY_SIZE, CMD_DISPLAY_DENSITY,
        CMD_SET_CLIPBOARD, CMD_SCAN_MEDIA, CMD_ADD_MEDIA, CMD_AUTOMATION_LEASE
    )
    /**
     * Command yang berpotensi memakan waktu (menunggu launch/kill/wake)
     * tetapi tidak memerlukan main looper UI tree. Dijalankan di coroutine
     * latar belakang agar main thread tidak pernah terblokir (anti-ANR).
     */
    val ASYNC_BACKGROUND_COMMANDS = setOf(
        CMD_START_APP, CMD_KILL_APP, CMD_WAKE, CMD_STAGE_MEDIA, CMD_CLEANUP_MEDIA,
        CMD_WAIT_FOR_NODE, CMD_REPLACE_TEXT, CMD_ANNOTATED_SCREENSHOT, CMD_CLICK_AND_WAIT,
        CMD_EXECUTE_BATCH, CMD_WAIT_FOR_SETTLE, CMD_SCAN_MEDIA, CMD_ADD_MEDIA,
        CMD_SET_CLIPBOARD, CMD_COPY_TEXT, CMD_PASTE_TEXT, CMD_ERASE_TEXT,
        CMD_CHECK_SECURITY_CHALLENGE, CMD_NODE_INSPECTOR
    )

    enum class PackageScope { LAUNCHER, ALL, THIRD_PARTY, SYSTEM }

    internal fun parsePackageScope(req: JSONObject): PackageScope {
        val scope = req.optString("scope", "").trim().lowercase()
        when (scope) {
            "third_party", "3p", "user", "-3" -> return PackageScope.THIRD_PARTY
            "system", "sys", "-s" -> return PackageScope.SYSTEM
            "all" -> return PackageScope.ALL
            "launcher" -> return PackageScope.LAUNCHER
        }
        if (req.has("third_party") && req.optBoolean("third_party", false)) {
            return PackageScope.THIRD_PARTY
        }
        val flags = req.optString("flags", "").trim()
        if (flags.isNotEmpty()) {
            val tokens = flags.split(Regex("\\s+"))
            if ("-3" in tokens) return PackageScope.THIRD_PARTY
            if ("-s" in tokens) return PackageScope.SYSTEM
        }
        return PackageScope.LAUNCHER
    }

    internal fun filterPackages(
        apps: List<Pair<String, Boolean>>,
        scope: PackageScope
    ): List<String> = apps.filter { (_, isSystem) ->
        when (scope) {
            PackageScope.LAUNCHER, PackageScope.ALL -> true
            PackageScope.THIRD_PARTY -> !isSystem
            PackageScope.SYSTEM -> isSystem
        }
    }.map { it.first }.distinct().sorted()

    internal fun listPackagesForContext(ctx: Context, scope: PackageScope): List<String> {
        val pm = ctx.packageManager
        return if (scope == PackageScope.LAUNCHER) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .sorted()
        } else {
            val apps = pm.getInstalledApplications(0).map { app ->
                app.packageName to ((app.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            }
            filterPackages(apps, scope)
        }
    }

    internal fun buildShellResultJson(res: ShellResult): JSONObject = JSONObject().apply {
        put("ok", res.ok)
        put("exit_code", res.exitCode)
        put("stdout", res.stdout)
        put("stderr", res.stderr)
        put("transport", AgentAccessibilityService.TRANSPORT_SHELL)
        val reason = PrivilegedShell.formatFailureReason(res)
        if (reason != null) put("reason", reason)
    }

    internal data class ReplaceTextOutcome(
        val replaced: Boolean,
        val submitted: Boolean,
        val keyboardDismissed: Boolean,
        val submitError: String? = null
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("replaced", replaced)
            put("submitted", submitted)
            put("keyboard_dismissed", keyboardDismissed)
            if (submitError != null) put("submit_error", submitError)
        }
    }

    internal fun performReplaceText(
        text: String,
        submit: Boolean,
        setTextFn: (String) -> Boolean,
        shell: PrivilegedShell
    ): ReplaceTextOutcome {
        val replaced = setTextFn(text)
        if (!replaced) {
            return ReplaceTextOutcome(replaced = false, submitted = false, keyboardDismissed = false)
        }
        if (!submit) {
            // Do not send blind keyevent 4 (BACK): it can dismiss forms or trigger discard dialogs.
            return ReplaceTextOutcome(replaced = true, submitted = false, keyboardDismissed = false)
        }
        val status = shell.status()
        if (!status.available) {
            return ReplaceTextOutcome(
                replaced = true,
                submitted = false,
                keyboardDismissed = false,
                submitError = status.error.ifEmpty { "adb_unavailable" }
            )
        }
        val res = shell.exec("input keyevent 66", 1000L)
        val submitted = res.ok && res.failure == null
        return ReplaceTextOutcome(
            replaced = true,
            submitted = submitted,
            keyboardDismissed = false,
            submitError = if (submitted) null else PrivilegedShell.formatFailureReason(res)
        )
    }

    internal fun buildPasteResult(ok: Boolean): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("action_performed", ok)
    }

    internal fun buildEraseResult(ok: Boolean, characters: Int): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("erased_count", if (ok) characters else 0)
    }

    internal fun resolveA11yUnavailableReason(osEnabled: Boolean, pausedByHiding: Boolean): String = when {
        pausedByHiding -> "a11y_paused_by_hiding: dijeda sementara oleh Anti-Deteksi Per-App"
        osEnabled -> "a11y_dead: service terdaftar aktif di OS tapi prosesnya mati — perlu Off/On manual di Accessibility Settings"
        else -> "a11y_disabled: service belum diaktifkan di Accessibility Settings"
    }

    internal fun buildScreenshotResponse(id: Long, format: String, b64: String?, err: String?): JSONObject {
        val resp = JSONObject().put("id", id)
        if (b64 != null) {
            val fmt = if (format.equals("jpeg", true) || format.equals("jpg", true)) "jpeg" else "png"
            resp.put("ok", true).put("result", JSONObject().apply {
                put("format", "$fmt.base64")
                put("data", b64)
            })
        } else {
            resp.put("ok", false).put("error", "screenshot: $err")
        }
        return resp
    }

    /** Executes one command request and returns the response JSONObject. */
    fun execute(req: JSONObject): JSONObject {
        // Protocol V2 routing
        if (req.has("protocol_version")) {
            val version = req.optInt("protocol_version", ProtocolV2.LEGACY_VERSION)
            val requestId = req.optString("request_id", "")
            if (version > ProtocolV2.CURRENT_VERSION || version < ProtocolV2.LEGACY_VERSION) {
                return ProtocolV2.Response.protocolMismatch(requestId, version).toJson()
            }
            if (version == ProtocolV2.CURRENT_VERSION && requestId.isBlank()) {
                return ProtocolV2.Response.error(
                    requestId = "",
                    reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                    result = JSONObject().apply { put("error", "missing_or_blank_request_id") }
                ).toJson()
            }
            if (version == ProtocolV2.CURRENT_VERSION) {
                return runBlocking { executeV2(req) }
            }
        }
        val id = req.optLong("id", -1L)
        val cmd = req.optString("cmd", "")
        val resp = JSONObject()
        resp.put("id", id)

        // v0.9.0 — command yang TIDAK menyentuh UI perangkat bisa dijawab tanpa
        // AccessibilityService, jadi pemanggil boleh menjalankannya di thread IO.
        // Ini penting untuk dua command yang bisa LAMA:
        //   - `adbPair` : pairing SPAKE2 + TLS handshake, sampai ~20 detik
        //   - `shell`   : round-trip ADB, timeout kontrak sampai 60 detik
        // Menjalankannya di main thread berisiko ANR. Keduanya tidak butuh
        // service, jadi tidak ada alasan menahannya di sana.
        if (cmd in SERVICE_FREE_COMMANDS) {
            val result = executeServiceFree(cmd, req)
            result.put("id", id)
            AgentLog.add(cmd, result.optBoolean("ok", false), 0, dataDetail(cmd, result))
            return result
        }

        // K13 (Plan 07): fail cepat + status jujur — TIDAK ada Thread.sleep
        // di sini lagi (execute berjalan di main looper; tidur ±2 dtk di
        // main thread = risiko ANR dan menumpuk saat burst dasbor). Retry
        // re-bind MIUI sudah ditangani pemanggil di thread IO
        // (AgentWsClient menunggu maks 10×200 ms) atau AgentReceiver
        // (menunggu isServiceReady maks ±3 s) sebelum memanggil execute.
        val svc = AgentAccessibilityService.instance

        if (svc == null) {
            if (cmd == CMD_SCREENSHOT && PrivilegedShellHolder.get().status().available) {
                val t0 = System.currentTimeMillis()
                val scale = req.optDouble("scale", 1.0).toFloat()
                val format = req.optString("format", "png")
                val quality = req.optInt("quality", 85)
                val (b64, err) = AgentAccessibilityService.takeScreenshotBase64ViaShell(scale, format, quality)
                val shellResp = buildScreenshotResponse(id, format, b64, err)
                val ms = System.currentTimeMillis() - t0
                AgentLog.add(
                    cmd,
                    shellResp.optBoolean("ok", false),
                    ms,
                    if (b64 != null) "shell screencap fallback" else "screenshot: $err"
                )
                return shellResp
            }
            // v0.9.11 — READINESS GATE: diagnostik terstruktur, bukan pesan
            // generik. Server (dan dasbor) bisa membedakan tiga keadaan:
            //  1. OS reports enabled tapi proses service mati → user harus
            //     toggle Off/On di Accessibility Settings
            //  2. OS reports disabled → user harus mengaktifkan service
            //  3. Kondisi sementara (OEM restart, layanan sedang bind)
            //
            // Sebelum v0.9.11: semua keadaan menghasilkan pesan yang sama
            // ("accessibility service not connected/ready"), server tidak
            // bisa membedakan, dan user tidak tahu harus berbuat apa.
            val osEnabled = AgentAccessibilityService.getAppContext()?.let {
                AgentAccessibilityService.osEnabled(it)
            } ?: false
            val health = AgentAccessibilityService.healthSnapshot()
            val pausedByHiding = health.optBoolean("a11y_paused_by_hiding", false)

            val reason = resolveA11yUnavailableReason(osEnabled = osEnabled, pausedByHiding = pausedByHiding)

            resp.put("ok", false)
                .put("error", "accessibility service not connected/ready")
                .put("reason", reason)
                .put("health", health)
            AgentLog.add(cmd, false, 0, reason)
            return resp
        }
        // Use the non-null svc instance safely inside the block.
        // v0.4.1: ukur latensi tiap command dan catat ke AgentLog agar pemilik
        // HP melihat langsung apa yang diminta server dan seberapa cepat
        // dikerjakan (transparansi ala tab Logs pada referensi NeuralBridge).
        // v0.5.1: screenshot dipoll dasbor tiap ~1,5 dtk saat viewer aktif —
        // kalau semua dicatat, tab Log penuh spam. Sukses screenshot dicatat
        // paling cepat tiap 30 dtk (ringkas); GAGAL selalu dicatat (itu penting).
        val start = System.currentTimeMillis()
        val result = executeWith(svc, cmd, req)
        val ms = System.currentTimeMillis() - start
        result.put("id", id)
        val ok = result.optBoolean("ok", false)
        if (cmd == CMD_SCREENSHOT && ok) {
            val now = System.currentTimeMillis()
            if (now - lastScreenshotLogAt < SCREENSHOT_LOG_INTERVAL_MS) return result
            lastScreenshotLogAt = now
        }
        AgentLog.add(cmd, ok, ms, dataDetail(cmd, result))
        return result
    }

    /**
     * Dispatches Protocol V2 commands and returns execution result with optional binary payload.
     */
    suspend fun executeV2WithBinary(req: JSONObject): V2ExecutionResult {
        val startMs = System.currentTimeMillis()
        var observePayload: ObserveBinaryPayload? = null
        val respJson = executeV2Internal(req) { payload ->
            observePayload = payload
        }
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val cmd = req.optString("cmd", req.optString("type", "unknown"))
        val ok = respJson.optBoolean("ok", false)
        val detail = if (ok) {
            null
        } else {
            respJson.optString("reason_code", "").ifBlank { null }
        }
        AgentLog.add("v2:$cmd", ok, latencyMs, detail)
        return V2ExecutionResult(respJson, observePayload)
    }

    /**
     * Dispatches Protocol V2 commands (PLAN-DETERMINISTIC-ANDROID-PORTAL.md).
     */
    suspend fun executeV2(req: JSONObject): JSONObject = executeV2WithBinary(req).responseJson

    private suspend fun executeV2Internal(
        req: JSONObject,
        onObservePayload: (ObserveBinaryPayload) -> Unit = {}
    ): JSONObject {
        val startTime = System.currentTimeMillis()
        val rawRequestId = if (req.has("request_id") && !req.isNull("request_id")) req.optString("request_id", "") else ""
        if (rawRequestId.isBlank()) {
            val timing = ProtocolV2.Timing.create(startTime)
            return ProtocolV2.Response.error(
                requestId = "",
                reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                result = JSONObject().apply { put("error", "missing_or_blank_request_id") },
                timing = timing
            ).toJson()
        }
        val v2Req = ProtocolV2.Request.fromJson(req)
        val requestId = v2Req.requestId
        val cmd = v2Req.cmd
        val args = v2Req.args

        val registered = CommandCancellationRegistry.register(requestId, v2Req.deadlineMs, startTime)
        if (!registered) {
            val timing = ProtocolV2.Timing.create(startTime)
            return ProtocolV2.Response.error(
                requestId = requestId,
                reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                result = JSONObject().apply { put("error", "duplicate_request_id_in_flight") },
                timing = timing
            ).toJson()
        }

        try {
            return when (cmd) {
                ProtocolV2.Commands.CANCEL_ACTION -> {
                    val targetId = args.optString("target_request_id", requestId).ifBlank { requestId }
                    val cancelled = CommandCancellationRegistry.cancel(targetId)
                    val timing = ProtocolV2.Timing.create(startTime)
                    ProtocolV2.Response.success(
                        requestId = requestId,
                        result = JSONObject().apply { put("cancelled", cancelled) },
                        timing = timing
                    ).toJson()
                }

                ProtocolV2.Commands.START_DEBUG_FRAMES, ProtocolV2.Commands.STOP_DEBUG_FRAMES -> {
                    val timing = ProtocolV2.Timing.create(startTime)
                    ProtocolV2.Response.success(
                        requestId = requestId,
                        result = JSONObject().apply {
                            put("status", if (cmd == ProtocolV2.Commands.START_DEBUG_FRAMES) "started" else "stopped")
                            put("queue_stats", debugFrameQueue.stats().toJson())
                        },
                        timing = timing
                    ).toJson()
                }

                ProtocolV2.Commands.OBSERVE -> {
                    val imgConfig = try {
                        ImageConfigNormalizer.normalize(args)
                    } catch (e: ImageConfigException) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = e.reasonCode,
                            result = JSONObject().apply { put("error", e.message) },
                            timing = timing
                        ).toJson()
                    }

                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                            result = JSONObject().apply { put("error", "accessibility_not_ready") },
                            timing = timing
                        ).toJson()
                    }

                    var image: SnapshotImage? = null
                    if (imgConfig.includeImage) {
                        val res = svc.takeScreenshotRawBytes(
                            scale = imgConfig.scale ?: 1f,
                            format = imgConfig.format,
                            quality = imgConfig.quality ?: 75,
                            maxWidth = imgConfig.maxWidth
                        )
                        val bytes = res.bytes ?: return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.SCREENSHOT_FAILED,
                            result = JSONObject().apply {
                                put("error", res.error ?: "screenshot_failed")
                            },
                            timing = ProtocolV2.Timing.create(startTime)
                        ).toJson()
                        val binMsgId = "snap-img-$requestId"
                        image = SnapshotImage(
                            format = imgConfig.format,
                            width = res.width,
                            height = res.height,
                            quality = imgConfig.quality,
                            binaryMessageId = binMsgId,
                            sourceWidth = res.sourceWidth,
                            sourceHeight = res.sourceHeight,
                            sourceScale = res.sourceScale
                        )

                        val meta = JSONObject().apply {
                            put("type", "frame_meta")
                            put("session_id", "observe_$requestId")
                            put("binary_message_id", binMsgId)
                            put("frame_seq", 1L)
                            put("format", imgConfig.format)
                            put("width", res.width)
                            put("height", res.height)
                            put("source_width", res.sourceWidth)
                            put("source_height", res.sourceHeight)
                            put("source_scale", res.sourceScale.toDouble())
                            if (imgConfig.quality != null) {
                                put("quality", imgConfig.quality)
                            }
                            put("byte_length", bytes.size)
                            put("timestamp_ms", System.currentTimeMillis())
                        }
                        onObservePayload(ObserveBinaryPayload(meta, bytes))
                    }

                    val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                    val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)
                    val snapshot = SnapshotCollector.capture(
                        displayProvider = displayProvider,
                        treeSource = treeSource,
                        image = image
                    )
                    SnapshotRegistry.register(snapshot)
                    val timing = ProtocolV2.Timing.create(startTime)
                    ProtocolV2.Response.success(
                        requestId = requestId,
                        result = snapshot.toJson(),
                        timing = timing
                    ).toJson()
                }

                ProtocolV2.Commands.RESOLVE -> {
                    val snapshotId = if (args.has("snapshot_id") && !args.isNull("snapshot_id")) args.getString("snapshot_id") else null
                    val registeredSnapshot = if (snapshotId != null) {
                        val snap = SnapshotRegistry.get(snapshotId)
                        if (snap == null) {
                            val timing = ProtocolV2.Timing.create(startTime)
                            return ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.STALE_SNAPSHOT,
                                result = JSONObject().apply {
                                    put("error", "snapshot_not_found_or_expired")
                                    put("snapshot_id", snapshotId)
                                },
                                timing = timing
                            ).toJson()
                        }
                        snap
                    } else null

                    val selectorObj = args.optJSONObject("selector")
                    val query = if (selectorObj != null) SelectorQuery.fromJson(selectorObj) else SelectorQuery.fromJson(args)
                    val nodesList = mutableListOf<SnapshotNode>()
                    var effectiveSnapshot = registeredSnapshot
                    if (args.has("nodes") && !args.isNull("nodes")) {
                        val rawNodesArr = args.optJSONArray("nodes") ?: org.json.JSONArray()
                        for (i in 0 until rawNodesArr.length()) {
                            nodesList.add(SnapshotNode.fromJson(rawNodesArr.getJSONObject(i)))
                        }
                    } else if (registeredSnapshot != null) {
                        nodesList.addAll(registeredSnapshot.nodes)
                    } else {
                        val latest = SnapshotRegistry.getLatest()
                        if (latest != null) {
                            effectiveSnapshot = latest
                            nodesList.addAll(latest.nodes)
                        }
                    }

                    val displayW = effectiveSnapshot?.display?.width ?: 1080
                    val displayH = effectiveSnapshot?.display?.height ?: 2400
                    val resolveResult = DeterministicResolver.resolve(
                        query = query,
                        nodes = nodesList,
                        displayWidth = displayW,
                        displayHeight = displayH
                    )
                    val timing = ProtocolV2.Timing.create(startTime)
                    if (resolveResult.reasonCode != null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = resolveResult.reasonCode,
                            result = JSONObject().apply { put("resolve_result", resolveResult.toJson()) },
                            timing = timing
                        ).toJson()
                    } else {
                        ProtocolV2.Response.success(
                            requestId = requestId,
                            result = JSONObject().apply { put("resolve_result", resolveResult.toJson()) },
                            timing = timing
                        ).toJson()
                    }
                }

                ProtocolV2.Commands.ACT_NODE, ProtocolV2.Commands.ACT_AND_VERIFY -> {
                    val snapshotId = if (args.has("snapshot_id")) args.getString("snapshot_id") else null
                    if (snapshotId.isNullOrEmpty()) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.STALE_SNAPSHOT,
                            retryable = false,
                            result = JSONObject().apply {
                                put("error", "missing_mandatory_snapshot_id")
                                put("retryable", false)
                            },
                            timing = timing
                        ).toJson()
                    }
                    val refSnapshot = SnapshotRegistry.get(snapshotId)
                    if (refSnapshot == null) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.STALE_SNAPSHOT,
                            result = JSONObject().apply {
                                put("error", "snapshot_not_found_or_expired")
                                put("snapshot_id", snapshotId)
                            },
                            timing = timing
                        ).toJson()
                    }

                    val isSubmit = args.optBoolean("is_submit", false)
                    val opId = if (args.has("operation_id")) {
                        args.getString("operation_id")
                    } else if (args.has("idempotency_key")) {
                        args.getString("idempotency_key")
                    } else {
                        null
                    }
                    val acquire = MutationGuard.tryAcquireMutation(
                        requestId = requestId,
                        isSubmitAction = isSubmit,
                        operationId = opId
                    )
                    if (!acquire.acquired) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = acquire.reasonCode ?: ProtocolV2.ReasonCodes.DEVICE_BUSY,
                            timing = timing
                        ).toJson()
                    }
                    try {
                        val svc = AgentAccessibilityService.instance
                        if (svc == null) {
                            val timing = ProtocolV2.Timing.create(startTime)
                            return ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                                result = JSONObject().apply { put("error", "accessibility_not_ready") },
                                timing = timing
                            ).toJson()
                        }

                        val selector = if (args.has("selector")) SelectorQuery.fromJson(args.getJSONObject("selector")) else SelectorQuery()
                        val postQuery = if (args.has("postcondition")) SelectorQuery.fromJson(args.getJSONObject("postcondition")) else null
                        val allowGesture = args.optBoolean("allow_gesture_fallback", true)
                        val requireScreenChange = if (cmd == ProtocolV2.Commands.ACT_AND_VERIFY) true else args.optBoolean("require_screen_change", true)
                        val expectedPackage = if (args.has("expected_package")) args.getString("expected_package") else null

                        val actionReq = NodeActionExecutor.ActionRequest(
                            requestId = requestId,
                            selector = selector,
                            action = args.optInt("action", NodeActionExecutor.ACTION_CLICK),
                            actionArgs = if (args.has("action_args")) {
                                val m = mutableMapOf<String, Any>()
                                val jsonArgs = args.getJSONObject("action_args")
                                val keys = jsonArgs.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    m[k] = jsonArgs.get(k)
                                }
                                m
                            } else null,
                            expectedPackage = expectedPackage,
                            postconditionQuery = postQuery,
                            allowGestureFallback = allowGesture,
                            requireScreenChange = requireScreenChange,
                            timeoutMs = args.optLong("timeout_ms", 3000L),
                            deadlineMs = v2Req.deadlineMs,
                            expectedTreeHash = refSnapshot.treeHash,
                            isSubmitAction = isSubmit
                        )

                        val dispatcher = NodeActionExecutor.AndroidActionDispatcher(svc)
                        val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                        val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)

                        val snapshotProvider: suspend () -> SnapshotResult = {
                            SnapshotCollector.capture(
                                displayProvider = displayProvider,
                                treeSource = treeSource
                            )
                        }

                        val response = NodeActionExecutor.executeAsync(
                            request = actionReq,
                            dispatcher = dispatcher,
                            currentSnapshotProvider = snapshotProvider
                        )
                        response.toJson()
                    } finally {
                        MutationGuard.releaseMutation(requestId)
                    }
                }

                ProtocolV2.Commands.SCROLL_UNTIL_VISIBLE -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                            result = JSONObject().apply { put("error", "accessibility_not_ready") },
                            timing = timing
                        ).toJson()
                    }

                    val selector = if (args.has("selector")) SelectorQuery.fromJson(args.getJSONObject("selector")) else SelectorQuery.fromJson(args)
                    val actionArgs = mutableMapOf<String, Any>()
                    if (args.has("max_scrolls")) actionArgs["max_scrolls"] = args.getInt("max_scrolls")
                    if (args.has("direction")) actionArgs["direction"] = args.getString("direction")

                    val actionReq = NodeActionExecutor.ActionRequest(
                        requestId = requestId,
                        selector = selector,
                        action = NodeActionExecutor.ACTION_SCROLL_UNTIL_VISIBLE,
                        actionArgs = actionArgs,
                        deadlineMs = v2Req.deadlineMs
                    )

                    val dispatcher = NodeActionExecutor.AndroidActionDispatcher(svc)
                    val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                    val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)

                    val snapshotProvider: suspend () -> SnapshotResult = {
                        SnapshotCollector.capture(displayProvider, treeSource)
                    }

                    val response = NodeActionExecutor.executeAsync(
                        request = actionReq,
                        dispatcher = dispatcher,
                        currentSnapshotProvider = snapshotProvider
                    )
                    response.toJson()
                }

                ProtocolV2.Commands.WAIT_FOR_NODE -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                            result = JSONObject().apply { put("error", "accessibility_not_ready") },
                            timing = timing
                        ).toJson()
                    }
                    val selector = if (args.has("selector")) SelectorQuery.fromJson(args.getJSONObject("selector")) else SelectorQuery()
                    val timeoutMs = args.optLong("timeout_ms", 5000L)
                    val pollIntervalMs = ProtocolV2.clampPollInterval(args.optLong("poll_interval_ms", ProtocolV2.DEFAULT_POLL_INTERVAL_MS))
                    val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                    val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)

                    var matchedNode: SnapshotNode? = null
                    val loopDeadline = startTime + timeoutMs.coerceAtMost(v2Req.deadlineMs)

                    while (System.currentTimeMillis() < loopDeadline) {
                        if (CommandCancellationRegistry.isCancelled(requestId)) {
                            val timing = ProtocolV2.Timing.create(startTime)
                            return ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.CANCELLED,
                                timing = timing
                            ).toJson()
                        }
                        val snap = SnapshotCollector.capture(displayProvider, treeSource)
                        val resolveResult = DeterministicResolver.resolve(
                            query = selector,
                            nodes = snap.nodes,
                            displayWidth = snap.display.width,
                            displayHeight = snap.display.height
                        )
                        if (resolveResult.selectedNode != null && !resolveResult.isAmbiguous) {
                            matchedNode = resolveResult.selectedNode
                            break
                        }
                        // Check unexpired toasts if no window node matched (ADR-01)
                        val toasts = ToastTracker.getRecentToasts(targetPackage = selector.packageName)
                        for (t in toasts) {
                            val vNode = ToastTracker.toVirtualNode(t)
                            val res = DeterministicResolver.resolve(query = selector, nodes = listOf(vNode))
                            if (res.selectedNode != null) {
                                matchedNode = res.selectedNode
                                break
                            }
                        }
                        if (matchedNode != null) break
                        if (CommandCancellationRegistry.isCancelled(requestId)) {
                            val timing = ProtocolV2.Timing.create(startTime)
                            return ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.CANCELLED,
                                timing = timing
                            ).toJson()
                        }
                        if (pollIntervalMs > 0) {
                            delay(pollIntervalMs)
                        }
                    }

                    val timing = ProtocolV2.Timing.create(startTime)
                    if (matchedNode != null) {
                        val isNonAuthoritative = matchedNode.ancestorPath == "toast" || matchedNode.className == "android.widget.Toast"
                        ProtocolV2.Response.success(
                            requestId = requestId,
                            result = JSONObject().apply {
                                put("found", true)
                                put("node", matchedNode.toJson())
                                if (isNonAuthoritative) {
                                    put("non_authoritative", true)
                                }
                            },
                            timing = timing
                        ).toJson()
                    } else {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.TIMEOUT,
                            result = JSONObject().apply { put("found", false) },
                            timing = timing
                        ).toJson()
                    }
                }

                ProtocolV2.Commands.WAIT_FOR_SCREEN -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        val timing = ProtocolV2.Timing.create(startTime)
                        return ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.DEVICE_BUSY,
                            result = JSONObject().apply { put("error", "accessibility_not_ready") },
                            timing = timing
                        ).toJson()
                    }
                    val timeoutMs = args.optLong("timeout_ms", 5000L)
                    val pollIntervalMs = ProtocolV2.clampPollInterval(args.optLong("poll_interval_ms", ProtocolV2.DEFAULT_POLL_INTERVAL_MS))
                    val expectedPackage = if (args.has("expected_package") && !args.isNull("expected_package")) args.getString("expected_package") else null
                    val postObj = args.optJSONObject("postcondition")
                    val postQuery = if (postObj != null) SelectorQuery.fromJson(postObj) else null
                    val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                    val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)

                    val beforeSnap = SnapshotCollector.capture(displayProvider, treeSource)
                    val transition = ScreenTransitionVerifier.verifyTransitionAsync(
                        beforeSnapshot = beforeSnap,
                        expectedPackage = expectedPackage,
                        postconditionQuery = postQuery,
                        requireScreenChange = args.optBoolean("require_screen_change", false),
                        timeoutMs = timeoutMs.coerceAtMost(v2Req.deadlineMs),
                        pollIntervalMs = pollIntervalMs,
                        isCancelled = { CommandCancellationRegistry.isCancelled(requestId) },
                        snapshotProvider = {
                            SnapshotCollector.capture(displayProvider, treeSource)
                        }
                    )

                    val timing = ProtocolV2.Timing.create(startTime)
                    if (transition.isSettled) {
                        ProtocolV2.Response.success(
                            requestId = requestId,
                            result = JSONObject().apply {
                                put("settled", true)
                                if (transition.afterSnapshot != null) {
                                    put("snapshot", transition.afterSnapshot.toJson())
                                }
                            },
                            timing = timing
                        ).toJson()
                    } else {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = transition.reasonCode ?: ProtocolV2.ReasonCodes.TIMEOUT,
                            result = JSONObject().apply { put("settled", false) },
                            timing = timing
                        ).toJson()
                    }
                }
                ProtocolV2.Commands.EXECUTE_BATCH -> {
                    val batchReq = com.gososmed.agent.batch.BatchRequest.fromJson(args, req)
                    val executor = com.gososmed.agent.batch.BatchFlowExecutor(
                        telemetryEmitter = { report ->
                            AgentWsClient.sendEvent(report.toJson())
                        }
                    )
                    val batchResult = executor.execute(
                        request = batchReq,
                        requestId = requestId,
                        deadlineMs = v2Req.deadlineMs
                    )
                    val timing = ProtocolV2.Timing.create(startTime)
                    if (batchResult.status == "COMPLETED") {
                        ProtocolV2.Response.success(
                            requestId = requestId,
                            result = batchResult.toJson(),
                            timing = timing
                        ).toJson()
                    } else {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = batchResult.reasonCode ?: ProtocolV2.ReasonCodes.BATCH_STEP_FAILED,
                            result = batchResult.toJson(),
                            timing = timing
                        ).toJson()
                    }
                }
                ProtocolV2.Commands.SET_CLIPBOARD -> {
                    val ctx = appContext()
                    val timing = ProtocolV2.Timing.create(startTime)
                    if (ctx == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "application_context_not_available"),
                            timing = timing
                        ).toJson()
                    } else {
                        val text = args.optString("text", "")
                        val ok = NodeActionExecutor.setClipboard(ctx, text)
                        if (ok) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = JSONObject().put("length", text.length),
                                timing = timing
                            ).toJson()
                        } else {
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                                result = JSONObject().put("error", "set_clipboard_failed"),
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.COPY_TEXT -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "accessibility_not_ready"),
                            timing = ProtocolV2.Timing.create(startTime)
                        ).toJson()
                    } else {
                        val targetNodeId = args.optString("node_id", "").ifBlank { null }
                        val (ok, copiedText) = NodeActionExecutor.copyText(svc, targetNodeId)
                        val timing = ProtocolV2.Timing.create(startTime)
                        if (ok) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = JSONObject().put("text", copiedText),
                                timing = timing
                            ).toJson()
                        } else {
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.NO_NODE,
                                result = JSONObject().put("error", "copy_text_no_target"),
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.PASTE_TEXT -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "accessibility_not_ready"),
                            timing = ProtocolV2.Timing.create(startTime)
                        ).toJson()
                    } else {
                        val targetNodeId = args.optString("node_id", "").ifBlank { null }
                        val ok = NodeActionExecutor.pasteText(svc, targetNodeId)
                        val timing = ProtocolV2.Timing.create(startTime)
                        if (ok) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = JSONObject().put("action_performed", true),
                                timing = timing
                            ).toJson()
                        } else {
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                                result = JSONObject().put("action_performed", false),
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.ERASE_TEXT -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "accessibility_not_ready"),
                            timing = ProtocolV2.Timing.create(startTime)
                        ).toJson()
                    } else {
                        val chars = args.optInt("characters", 1).coerceIn(1, 500)
                        val ok = NodeActionExecutor.eraseText(svc, chars)
                        val timing = ProtocolV2.Timing.create(startTime)
                        if (ok) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = JSONObject().put("erased_count", chars),
                                timing = timing
                            ).toJson()
                        } else {
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                                result = JSONObject().put("erased_count", 0),
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.SCAN_MEDIA, ProtocolV2.Commands.ADD_MEDIA -> {
                    val ctx = appContext()
                    val path = args.optString("path", "")
                    val timingNow = ProtocolV2.Timing.create(startTime)
                    if (ctx == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "application_context_not_available"),
                            timing = timingNow
                        ).toJson()
                    } else if (path.isBlank()) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "scanMedia requires path"),
                            timing = timingNow
                        ).toJson()
                    } else {
                        val timeout = args.optLong("timeout_ms", 5000L).coerceAtMost(v2Req.deadlineMs)
                        val scanRes = MediaStager.scanMedia(ctx, path, timeout)
                        val inner = scanRes.optJSONObject("result") ?: JSONObject()
                        val timing = ProtocolV2.Timing.create(startTime)
                        if (scanRes.optBoolean("ok", false)) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = inner,
                                timing = timing
                            ).toJson()
                        } else {
                            val reasonCode = if (inner.optString("reason") == "scan_timeout") {
                                ProtocolV2.ReasonCodes.TIMEOUT
                            } else {
                                ProtocolV2.ReasonCodes.ACTION_REJECTED
                            }
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = reasonCode,
                                result = inner,
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.WAIT_FOR_SETTLE -> {
                    val svc = AgentAccessibilityService.instance
                    if (svc == null) {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().put("error", "accessibility_not_ready"),
                            timing = ProtocolV2.Timing.create(startTime)
                        ).toJson()
                    } else {
                        val timeoutMs = args.optLong("timeout_ms", 5000L).coerceAtMost(v2Req.deadlineMs)
                        val settleMs = args.optLong("settle_ms", 500L).coerceIn(50L, timeoutMs.coerceAtLeast(50L))
                        val pollIntervalMs = ProtocolV2.clampPollInterval(args.optLong("poll_interval_ms", 100L))
                        val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                        val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)
                        val settleRes = ScreenTransitionVerifier.waitForSettle(
                            timeoutMs = timeoutMs,
                            settleMs = settleMs,
                            pollIntervalMs = pollIntervalMs,
                            isCancelled = { CommandCancellationRegistry.isCancelled(requestId) },
                            snapshotProvider = { SnapshotCollector.capture(displayProvider, treeSource) }
                        )
                        val timing = ProtocolV2.Timing.create(startTime)
                        if (settleRes.settled) {
                            ProtocolV2.Response.success(
                                requestId = requestId,
                                result = settleRes.toJson(),
                                timing = timing
                            ).toJson()
                        } else {
                            val code = if (settleRes.reason == ProtocolV2.ReasonCodes.CANCELLED) {
                                ProtocolV2.ReasonCodes.CANCELLED
                            } else {
                                ProtocolV2.ReasonCodes.TIMEOUT
                            }
                            ProtocolV2.Response.error(
                                requestId = requestId,
                                reasonCode = code,
                                result = settleRes.toJson(),
                                timing = timing
                            ).toJson()
                        }
                    }
                }
                ProtocolV2.Commands.SET_DISPLAY_POWER -> {
                    val on = args.optBoolean("on", false)
                    val timeoutMs = 5_000L.coerceAtMost(v2Req.deadlineMs)
                    val dpRes = com.gososmed.agent.headless.DisplayPowerManager.setDisplayPowerBlocking(on, timeoutMs)
                    val timing = ProtocolV2.Timing.create(startTime)
                    if (dpRes.ok) {
                        ProtocolV2.Response.success(
                            requestId = requestId,
                            result = JSONObject().put("display_power", on),
                            timing = timing
                        ).toJson()
                    } else {
                        ProtocolV2.Response.error(
                            requestId = requestId,
                            reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                            result = JSONObject().apply {
                                put("display_power", on)
                                put("error", dpRes.reason ?: "display_power_failed")
                            },
                            timing = timing
                        ).toJson()
                    }
                }

                else -> {
                    val timing = ProtocolV2.Timing.create(startTime)
                    ProtocolV2.Response.error(
                        requestId = requestId,
                        reasonCode = ProtocolV2.ReasonCodes.ACTION_NOT_SUPPORTED,
                        result = JSONObject().apply { put("unknown_cmd", cmd) },
                        timing = timing
                    ).toJson()
                }
            }
        } finally {
            CommandCancellationRegistry.unregister(requestId)
        }
    }

    @Volatile
    private var lastScreenshotLogAt = 0L
    private const val SCREENSHOT_LOG_INTERVAL_MS = 30_000L

    /**
     * v0.9.10 — applicationContext untuk command SERVICE_FREE yang butuh
     * PackageManager tapi TIDAK butuh AccessibilityService.
     *
     * Sumber: AgentAccessibilityService.appContext (disetel oleh AgentApp.onCreate),
     * atau instance?.applicationContext sebagai fallback. Mengembalikan null hanya
     * pada kasus patologis di mana AgentApp belum pernah dibuat (seharusnya
     * mustahil di runtime normal, tapi JVM unit test bisa).
     */
    private fun appContext(): Context? {
        // Coba instance service dulu (paling cepat, paling murah)
        AgentAccessibilityService.instance?.applicationContext?.let { return it }
        // Fallback ke appContext statis yang disetel AgentApp.onCreate()
        return AgentAccessibilityService.getAppContext()
    }

    /**
     * v0.9.0 — jawab command yang tidak butuh UI perangkat.
     *
     * Aman dijalankan di thread mana pun (tidak menyentuh AccessibilityService).
     * Kegagalan SELALU membawa `reason` berkode `adb_*` yang bisa ditindak,
     * tidak pernah sukses palsu.
     */
    private fun executeServiceFree(cmd: String, req: JSONObject): JSONObject {
        val resp = JSONObject()
        when (cmd) {
            CMD_SHELL -> {
                val command = req.optString("command", "")
                if (command.isBlank()) {
                    // `ok` luar = command tidak bisa diproses sama sekali.
                    resp.put("ok", false).put("error", "shell requires command")
                } else {
                    val timeout = req.optLong("timeoutMs", 15_000L).coerceIn(1_000L, 60_000L)
                    val res = PrivilegedShellHolder.get().exec(command, timeout)
                    resp.put("ok", true).put("result", buildShellResultJson(res))
                }
            }
            CMD_ADB_PAIR -> {
                // Dua bentuk pemanggilan:
                //  a) kirim host+port+code → jalankan pairing (blocking, di IO).
                //  b) tanpa argumen → laporkan status saja.
                val code = req.optString("code", "").trim()
                val port = req.optInt("port", -1)
                if (code.isNotEmpty() || port > 0) {
                    val host = req.optString("host", "127.0.0.1").ifBlank { "127.0.0.1" }
                    val (ok, reason) = AdbPairingController.pair(host, port, code)
                    val status = AdbPairingController.status()
                    resp.put("ok", true).put(
                        "result",
                        JSONObject().apply {
                            put("ok", ok)
                            put("paired", status.paired)
                            put("adb_connected", status.connected)
                            put("adb_port", status.port)
                            if (!ok) put("reason", reason.ifEmpty { status.error })
                        }
                    )
                } else {
                    val status = AdbPairingController.status()
                    resp.put("ok", true).put(
                        "result",
                        JSONObject().apply {
                            put("ok", status.connected)
                            put("paired", status.paired)
                            put("adb_connected", status.connected)
                            put("adb_port", status.port)
                            if (!status.connected) {
                                put("reason", status.error.ifEmpty { "adb_not_paired: belum dihubungkan" })
                            }
                        }
                    )
                }
            }
            CMD_HAS_PACKAGE -> {
                // v0.9.10 (audit ANR): dipindah ke SERVICE_FREE karena hanya
                // memanggil PackageManager.getPackageInfo — tidak butuh
                // AccessibilityService. Memakai appContext dari AgentApp.
                val pkg = req.optString("package", "")
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val installed = try {
                        ctx.packageManager.getPackageInfo(pkg, 0)
                        true
                    } catch (_: Exception) {
                        false
                    }
                    resp.put("ok", true).put("result", JSONObject().put("installed", installed))
                }
            }
            CMD_LIST_PACKAGES -> {
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val scope = parsePackageScope(req)
                    val packages = listPackagesForContext(ctx, scope)
                    resp.put("ok", true).put("result", JSONObject().put("packages", JSONArray(packages)))
                }
            }
            CMD_PING -> {
                // v0.9.11: dipindah ke SERVICE_FREE. Ping HARUS selalu bisa
                // dijawab — sebelumnya gagal saat service mati, membuat server
                // salah mengira HP offline.
                resp.put("ok", true).put("result", JSONObject().put("pong", true))
            }
            CMD_HEALTH -> {
                // v0.9.11: snapshot kesehatan lengkap semua subsistem.
                // Dipakai server untuk preflight job harvest (tolak SEBELUM
                // kirim jika accessibility/ADB mati), dan dasbor untuk badge
                // status real-time di kartu device.
                resp.put("ok", true).put("result", AgentAccessibilityService.healthSnapshot())
            }
            CMD_CAPABILITIES -> {
                resp.put("ok", true).put("result", AgentAccessibilityService.capabilitiesSnapshot(appContext()))
            }
            CMD_AUTOMATION_LEASE -> {
                val action = req.optString("action", "acquire").trim().lowercase()
                val ttlMs = req.optLong("ttl_ms", PowerLeaseController.DEFAULT_AUTOMATION_LEASE_TTL_MS)
                val nowMs = System.currentTimeMillis()
                val ctrl = AgentForegroundService.sharedPowerLease
                when (action) {
                    "acquire", "renew" -> {
                        val exp = ctrl.acquireAutomationLease(ttlMs, nowMs)
                        val clamped = ttlMs.coerceIn(
                            PowerLeaseController.MIN_AUTOMATION_LEASE_TTL_MS,
                            PowerLeaseController.MAX_AUTOMATION_LEASE_TTL_MS
                        )
                        resp.put("ok", true).put("result", JSONObject().apply {
                            put("active", true)
                            put("action", action)
                            put("ttl_ms", clamped)
                            put("remaining_ms", ctrl.automationLeaseRemainingMs(nowMs))
                            put("expires_at_ms", exp)
                        })
                    }
                    "release" -> {
                        ctrl.releaseAutomationLease()
                        resp.put("ok", true).put("result", JSONObject().apply {
                            put("active", false)
                            put("action", "release")
                            put("remaining_ms", 0L)
                            put("expires_at_ms", 0L)
                        })
                    }
                    "status" -> {
                        val rem = ctrl.automationLeaseRemainingMs(nowMs)
                        resp.put("ok", true).put("result", JSONObject().apply {
                            put("active", ctrl.hasActiveCommandLease(nowMs))
                            put("action", "status")
                            put("remaining_ms", rem)
                            put("expires_at_ms", ctrl.automationLeaseExpiresAtMs())
                        })
                    }
                    else -> {
                        resp.put("ok", false).put("error", "invalid automation_lease action: $action")
                    }
                }
            }
            CMD_STAGE_MEDIA -> {
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val stageUrl      = req.optString("url", "")
                    val stageFilename = req.optString("filename", "staged_${System.currentTimeMillis()}.mp4")
                    val stageSha256   = req.optString("sha256", "")
                    val stageBytes    = req.optLong("bytes", 0L)
                    if (stageUrl.isBlank()) {
                        resp.put("ok", false).put("error", "stageMedia requires url")
                    } else {
                        val result = MediaStager.stageMedia(ctx, stageUrl, stageFilename, stageSha256, stageBytes)
                        // MediaStager returns { ok, result/error } — merge into resp.
                        resp.put("ok", result.optBoolean("ok", false))
                        if (result.optBoolean("ok", false)) {
                            resp.put("result", result.optJSONObject("result"))
                        } else {
                            resp.put("error", result.optString("error", "stageMedia failed"))
                        }
                    }
                }
            }
            CMD_CLEANUP_MEDIA -> {
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val result = MediaStager.cleanStagedMedia(ctx)
                    val isOk = result.optBoolean("ok", false)
                    resp.put("ok", isOk)
                    resp.put("result", result)
                    if (!isOk) {
                        resp.put("error", result.optString("error", result.optString("message", "cleanupMedia failed")))
                    }
                }
            }
            CMD_SET_CLIPBOARD -> {
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val text = req.optString("text", "")
                    val ok = NodeActionExecutor.setClipboard(ctx, text)
                    resp.put("ok", ok)
                    if (ok) {
                        resp.put("result", JSONObject().apply {
                            put("ok", true)
                            put("length", text.length)
                        })
                    } else {
                        resp.put("error", "gagal menyalin ke clipboard")
                    }
                }
            }
            CMD_SCAN_MEDIA, CMD_ADD_MEDIA -> {
                val ctx = appContext()
                if (ctx == null) {
                    resp.put("ok", false).put("error", "application context not available")
                } else {
                    val path = req.optString("path", "")
                    if (path.isBlank()) {
                        resp.put("ok", false).put("error", "scanMedia requires path")
                    } else {
                        val timeout = req.optLong("timeout_ms", 5000L)
                        val result = MediaStager.scanMedia(ctx, path, timeout)
                        val ok = result.optBoolean("ok", false)
                        resp.put("ok", ok)
                        if (ok) {
                            resp.put("result", result.optJSONObject("result"))
                        } else {
                            resp.put("error", result.optString("error", "scanMedia failed"))
                            if (result.has("result")) {
                                resp.put("result", result.optJSONObject("result"))
                            }
                        }
                    }
                }
            }
            CMD_START_LOCAL_SERVER -> {
                val ctx = appContext()
                val detectedIp = resolveDeviceIp()
                com.gososmed.agent.capture.LocalWebServer.start(
                    port = com.gososmed.agent.capture.LocalWebServer.DEFAULT_PORT,
                    hostIp = detectedIp,
                    context = ctx,
                    source = com.gososmed.agent.capture.LocalWebServer.StartSource.REMOTE_COMMAND
                )
                resp.put("ok", true).put("result", JSONObject().put("url", com.gososmed.agent.capture.LocalWebServer.getLocalUrl()))
            }
            CMD_STOP_LOCAL_SERVER -> {
                com.gososmed.agent.capture.LocalWebServer.stop()
                resp.put("ok", true)
            }
            CMD_GLOBAL_DIM -> {
                val enabled = req.optBoolean("enabled", true)
                val brightness = if (req.has("brightness")) req.optInt("brightness", 1).coerceIn(1, 255) else if (enabled) 1 else 128
                val shell = PrivilegedShellHolder.get()
                var applied = false
                if (shell.status().available) {
                    val r = shell.exec("settings put system screen_brightness $brightness")
                    applied = r.ok
                }
                val ctx = appContext()
                ctx?.getSharedPreferences("agent", android.content.Context.MODE_PRIVATE)
                    ?.edit()?.putBoolean("global_dim_mode", enabled)?.apply()

                resp.put("ok", true).put("result", JSONObject().apply {
                    put("dimmed", enabled)
                    put("brightness", brightness)
                    put("applied_via_shell", applied)
                })
            }
            CMD_SET_DISPLAY_POWER -> {
                val on = req.optBoolean("on", false)
                val shell = PrivilegedShellHolder.get()
                val st = shell.status()
                val dpRes = com.gososmed.agent.headless.DisplayPowerManager.setDisplayPowerBlocking(on, 5_000L)
                resp.put("ok", dpRes.ok)
                if (!dpRes.ok) {
                    resp.put("error", dpRes.reason ?: "display_power_failed")
                }
                resp.put("result", JSONObject().apply {
                    put("display_power", on)
                    put("status", if (dpRes.ok) (if (on) "powered_on" else "powered_off") else "failed")
                    put("shell_available", st.available)
                    put("shell_connected", st.connected)
                    put("shell_paired", st.paired)
                    put("shell_uid", st.uid)
                    put("shell_error", st.error)
                    if (!dpRes.ok && dpRes.reason != null) put("reason", dpRes.reason)
                })
            }
            CMD_RESTART_SYSTEM_UI -> {
                val ok = com.gososmed.agent.privileged.SystemDisplayController.restartSystemUi()
                resp.put("ok", ok).put("result", JSONObject().put("restarted", ok))
            }
            CMD_DISPLAY_SIZE -> {
                if (req.has("reset") && req.getBoolean("reset")) {
                    val ok = com.gososmed.agent.privileged.SystemDisplayController.resetDisplaySize()
                    resp.put("ok", ok).put("result", JSONObject().put("reset", ok))
                } else if (req.has("width") && req.has("height")) {
                    val w = req.getInt("width")
                    val h = req.getInt("height")
                    val ok = com.gososmed.agent.privileged.SystemDisplayController.setDisplaySize(w, h)
                    resp.put("ok", ok).put("result", JSONObject().put("width", w).put("height", h))
                } else {
                    val cur = com.gososmed.agent.privileged.SystemDisplayController.getDisplaySize()
                    resp.put("ok", true).put("result", JSONObject().apply {
                        put("current", cur.current)
                        put("physical", cur.physical)
                        put("is_overridden", cur.isOverridden)
                    })
                }
            }
            CMD_DISPLAY_DENSITY -> {
                if (req.has("reset") && req.getBoolean("reset")) {
                    val ok = com.gososmed.agent.privileged.SystemDisplayController.resetDensity()
                    resp.put("ok", ok).put("result", JSONObject().put("reset", ok))
                } else if (req.has("density") || req.has("dpi")) {
                    val dpi = req.optInt("density", req.optInt("dpi", 400))
                    val ok = com.gososmed.agent.privileged.SystemDisplayController.setDensity(dpi)
                    resp.put("ok", ok).put("result", JSONObject().put("density", dpi))
                } else {
                    val cur = com.gososmed.agent.privileged.SystemDisplayController.getDensity()
                    resp.put("ok", true).put("result", JSONObject().apply {
                        put("current", cur.current)
                        put("physical", cur.physical)
                        put("is_overridden", cur.isOverridden)
                    })
                }
            }
            else -> resp.put("ok", false).put("error", "unknown cmd: $cmd")
        }
        return resp
    }
    private fun resolveDeviceIp(): String {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val sorted = interfaces.sortedByDescending {
                val n = it.name.lowercase()
                when {
                    n.startsWith("wlan") -> 3
                    n.startsWith("eth") -> 2
                    !it.isLoopback && it.isUp -> 1
                    else -> 0
                }
            }
            for (intf in sorted) {
                if (intf.isLoopback || !intf.isUp) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank() && host != "127.0.0.1") return host
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }


    /**
     * v0.5.0: keterangan jujur ke mana DATA sebuah command pergi, supaya log
     * tidak ambigu. Screenshot TIDAK disimpan di HP — gambarnya dikirim ke
     * server sebagai base64 di respons WS. Dump/hierarchy juga dikirim, bukan
     * disimpan permanen (kecuali mode debug menulis raw XML lokal).
     */
    private fun dataDetail(cmd: String, resp: JSONObject): String? {
        if (!resp.optBoolean("ok", false)) return null
        return when (cmd) {
            CMD_SCREENSHOT -> "miror layar ke server"
            CMD_PING -> "Terkoneksi (ping)"
            CMD_DUMP -> "hierarki layar dikirim ke server"
            CMD_DUMP_WINDOWS -> "daftar window dikirim ke server"
            CMD_LIST_PACKAGES -> "daftar paket dikirim ke server"
            else -> null
        }
    }

    private fun parseRoi(str: String?, arr: JSONArray?): android.graphics.Rect? {
        if (arr != null && arr.length() == 4) {
            val x1 = arr.optInt(0)
            val y1 = arr.optInt(1)
            val x2 = arr.optInt(2)
            val y2 = arr.optInt(3)
            if (x2 > x1 && y2 > y1) return android.graphics.Rect(x1, y1, x2, y2)
        }
        if (!str.isNullOrBlank()) {
            val parts = str.split(",", " ", ";", ":").mapNotNull { it.trim().toIntOrNull() }
            if (parts.size == 4 && parts[2] > parts[0] && parts[3] > parts[1]) {
                return android.graphics.Rect(parts[0], parts[1], parts[2], parts[3])
            }
        }
        return null
    }

    private fun executeWith(svc: AgentAccessibilityService, cmd: String, req: JSONObject): JSONObject {
        val resp = JSONObject()
        when (cmd) {
            CMD_PING -> {
                resp.put("ok", true)
                resp.put("result", JSONObject().put("pong", true))
            }
            CMD_DUMP -> {
                val xml = svc.dumpXml()
                resp.put("ok", true)
                resp.put("result", JSONObject().apply {
                    put("xml", xml)
                    put("package", svc.currentPackage())
                })
            }
            CMD_TAP -> {
                val x = req.optInt("x", -1)
                val y = req.optInt("y", -1)
                if (x < 0 || y < 0) {
                    resp.put("ok", false).put("error", "tap requires x,y")
                } else {
                    resp.put("ok", true).put("result", JSONObject().put("ok", svc.tap(x, y)))
                }
            }
            CMD_SWIPE -> {
                val x1 = req.optInt("x1", req.optInt("fromX", -1))
                val y1 = req.optInt("y1", req.optInt("fromY", -1))
                val x2 = req.optInt("x2", req.optInt("toX", -1))
                val y2 = req.optInt("y2", req.optInt("toY", -1))
                val dur = req.optLong("duration", req.optLong("duration_ms", 200L))
                if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                    resp.put("ok", false).put("error", "swipe requires x1,y1,x2,y2")
                } else {
                    resp.put("ok", true).put("result", JSONObject().put("ok", svc.swipe(x1, y1, x2, y2, dur)))
                }
            }
            CMD_TAP_BY_TEXT -> {
                val text = req.optString("text", "")
                if (text.isEmpty()) {
                    resp.put("ok", false).put("error", "tapByText requires text")
                } else {
                    val b = svc.tapByTextBounds(text)
                    val ok = b != null
                    resp.put("ok", ok)
                    resp.put("result", JSONObject().apply {
                        put("ok", ok)
                        if (b != null) {
                            put("bounds", JSONArray(listOf(b.left, b.top, b.right, b.bottom)))
                            put("center", JSONObject().apply {
                                put("x", b.centerX())
                                put("y", b.centerY())
                            })
                        }
                    })
                    if (!ok) {
                        resp.put("error", "Elemen teks '$text' tidak ditemukan di layar aktif")
                    }
                }
            }
            CMD_TAP_FIRST_CLICKABLE -> {
                val b = svc.tapFirstClickable()
                resp.put("ok", true).put(
                    "result",
                    JSONObject().apply {
                        put("ok", b != null)
                        if (b != null) {
                            put("bounds", "[${b.left},${b.top}][${b.right},${b.bottom}]")
                        }
                    }
                )
            }
            CMD_SET_TEXT -> {
                val text = req.optString("text", "")
                resp.put("ok", true).put("result", JSONObject().put("ok", svc.setText(text)))
            }
            CMD_BACK -> resp.put("ok", true).put("result", JSONObject().put("ok", svc.pressBack()))
            CMD_HOME -> resp.put("ok", true).put("result", JSONObject().put("ok", svc.pressHome()))
            CMD_RECENTS -> resp.put("ok", true).put("result", JSONObject().put("ok", svc.openRecents()))
            CMD_NOTIFY -> resp.put("ok", true).put("result", JSONObject().put("ok", svc.notifyAction()))
            CMD_VOLUME_UP -> resp.put("ok", true).put("result", JSONObject().put("ok", com.gososmed.agent.control.RemoteControlManager.handleCommand("volume_up")))
            CMD_VOLUME_DOWN -> resp.put("ok", true).put("result", JSONObject().put("ok", com.gososmed.agent.control.RemoteControlManager.handleCommand("volume_down")))
            CMD_POWER -> resp.put("ok", true).put("result", JSONObject().put("ok", com.gososmed.agent.control.RemoteControlManager.handleCommand("power")))
            CMD_ROTATE -> resp.put("ok", true).put("result", JSONObject().put("ok", com.gososmed.agent.control.RemoteControlManager.handleCommand("rotate")))
            CMD_PACKAGE -> resp.put("ok", true).put("result", JSONObject().put("package", svc.currentPackage()))
            CMD_START_APP -> {
                val pkg = req.optString("package", "")
                if (pkg.isEmpty()) {
                    resp.put("ok", false).put("error", "startApp requires package")
                } else {
                    val activity = req.optString("activity", "")
                    // v0.7.1: hasil launch TERVERIFIKASI (foreground benar-benar
                    // milik package target), bukan tanda terima pengiriman.
                    // result.ok=false + reason yang bisa ditindak pemilik HP.
                    val (launched, reason) = svc.startAppVerified(pkg, activity.ifEmpty { null })
                    resp.put("ok", true).put(
                        "result",
                        JSONObject().apply {
                            put("ok", launched)
                            put("package", pkg)
                            put("foreground", svc.currentPackage())
                            // v0.9.0: server tahu keandalan launch ini
                            // (shell_adb = deterministik, accessibility =
                            // best-effort dan bisa diblokir BAL/OEM).
                            put("transport", svc.lastLaunchTransport)
                            if (reason != null) put("reason", reason)
                        }
                    )
                }
            }
            CMD_KILL_APP -> {
                val pkg = req.optString("package", "")
                if (pkg.isEmpty()) {
                    resp.put("ok", false).put("error", "killApp requires package")
                } else {
                    // v0.7.1: nyatakan BATAS killApp. killBackgroundProcesses
                    // bukan force-stop; app yang sedang di foreground selamat.
                    // mode dilaporkan agar server tidak mengasumsikan layar
                    // sudah direset ke kondisi deterministik.
                    val mode = svc.killAppMode(pkg)
                    resp.put("ok", true).put(
                        "result",
                        JSONObject().apply {
                            put("ok", mode != "unavailable")
                            put("mode", mode)
                            // v0.9.0: force_stop kini BISA true — hanya bila
                            // jalur shell (ADB lokal) dipakai. Server boleh
                            // menganggap layar benar-benar direset HANYA saat
                            // mode == "force_stop".
                            put("force_stop", mode == "force_stop")
                            put(
                                "transport",
                                if (mode == "force_stop") {
                                    AgentAccessibilityService.TRANSPORT_SHELL
                                } else {
                                    AgentAccessibilityService.TRANSPORT_A11Y
                                }
                            )
                        }
                    )
                }
            }
            CMD_HAS_PACKAGE -> {
                val pkg = req.optString("package", "")
                resp.put("ok", true).put("result", JSONObject().put("installed", svc.hasPackage(pkg)))
            }
            CMD_LIST_PACKAGES -> {
                val scope = parsePackageScope(req)
                resp.put("ok", true).put("result", JSONObject().put("packages", JSONArray(svc.listPackages(scope))))
            }
            CMD_CAPABILITIES -> {
                // v0.7.1: kapabilitas dibaca dari sistem, dipakai backend untuk
                // preflight (tolak job yang pasti gagal, dengan alasan jelas).
                resp.put("ok", true).put("result", svc.capabilitiesJson())
            }
            CMD_WAKE -> {
                // v0.7.0: result.ok=false = PowerManager gagal — sisi Go
                // memperlakukan wake sebagai best-effort dan membaca dump
                // berikutnya sebagai kebenaran (layar terkunci = jujur gagal).
                resp.put("ok", true).put("result", JSONObject().put("ok", svc.wakeScreen()))
            }
            CMD_DUMP_WINDOWS -> {
                try {
                    val windows = svc.dumpWindows()
                    resp.put("ok", true).put("result", JSONObject().apply {
                        put("windows", windows)
                        put("activePackage", svc.currentPackage())
                    })
                } catch (e: Exception) {
                    resp.put("ok", false).put("error", "dumpWindows: ${e.message}")
                }
            }
            CMD_SCREENSHOT -> {
                try {
                    // Parameter efisiensi opsional dari server: scale (0.25–1),
                    // format (png|jpeg), quality (1–100). Default = PNG penuh
                    // (kompatibel dengan perilaku sebelum v0.4.0).
                    val scale = req.optDouble("scale", 1.0).toFloat()
                    val format = req.optString("format", "png")
                    val quality = req.optInt("quality", 85)
                    val (b64, err) = svc.takeScreenshotBase64(scale, format, quality)
                    val built = buildScreenshotResponse(resp.optLong("id", -1L), format, b64, err)
                    resp.put("ok", built.optBoolean("ok", false))
                    if (built.has("result")) resp.put("result", built.get("result"))
                    if (built.has("error")) resp.put("error", built.get("error"))
                } catch (e: Exception) {
                    resp.put("ok", false).put("error", "screenshot: ${e.message}")
                }
            }
            CMD_WAIT_FOR_NODE -> {
                val text = req.optString("text", "").takeIf { it.isNotEmpty() }
                val desc = req.optString("content_desc", "").takeIf { it.isNotEmpty() }
                val resId = req.optString("resource_id", "").takeIf { it.isNotEmpty() }
                val timeout = req.optLong("timeout_ms", 4000L)

                val start = System.currentTimeMillis()
                val match = svc.waitForNodeDetailed(text, desc, resId, timeout)
                val elapsed = System.currentTimeMillis() - start

                resp.put("ok", true)
                resp.put("result", JSONObject().apply {
                    put("found", match != null)
                    put("elapsed_ms", elapsed)
                    put("current_package", svc.currentPackage())
                    if (match != null) {
                        val rect = match.bounds
                        put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                        put("center", JSONObject().apply {
                            put("x", rect.centerX())
                            put("y", rect.centerY())
                        })
                        put("node", JSONObject().apply {
                            put("text", match.text)
                            put("content_desc", match.contentDesc)
                            put("resource_id", match.resourceId)
                            put("class_name", match.className)
                            put("node_id", match.nodeId)
                        })
                    }
                })
            }
            CMD_REPLACE_TEXT -> {
                val text = req.optString("text", "")
                val submit = req.optBoolean("submit", false)
                val outcome = performReplaceText(
                    text = text,
                    submit = submit,
                    setTextFn = { svc.setText(it) },
                    shell = PrivilegedShellHolder.get()
                )
                resp.put("ok", outcome.replaced)
                if (!outcome.replaced) {
                    resp.put("error", "setText failed: no editable node found")
                }
                resp.put("result", outcome.toJson())
            }
            CMD_ANNOTATED_SCREENSHOT -> {
                try {
                    val scale = req.optDouble("scale", 0.6).toFloat().coerceIn(0.2f, 1.0f)
                    val quality = req.optInt("quality", 75).coerceIn(30, 95)
                    val roi = parseRoi(req.optString("roi", ""), req.optJSONArray("roi"))
                    // Ambil bitmap layar pada skala 1.0f agar koordinat bounds 1:1 dengan layar fisik.
                    //
                    // PENTING: maxWidth HARUS 0 (tanpa batas). Default parameter ini
                    // 480 px, dan sejak parameter itu ditambahkan, bitmap hasil
                    // tangkapan menyusut ke 480x1067 sementara AnnotatedScreenshotHelper
                    // tetap menggambar kotak memakai koordinat layar fisik
                    // (1220x2712). Akibatnya semua kotak dan nomor jatuh di luar
                    // gambar — itulah anotasi yang tampak kacau.
                    val (bmp, err) = svc.captureScreenBitmap(mutable = true)
                    if (bmp == null) {
                        val errMsg = err ?: "gagal mengambil screenshot"
                        Log.e(TAG, "annotatedScreenshot failed: $errMsg")
                        resp.put("ok", false).put("error", "annotatedScreenshot: $errMsg")
                    } else {
                        try {
                            val width = bmp.width
                            val height = bmp.height
                            val roots = svc.getAllInteractiveRoots()
                            val (realW, realH) = PhysicalDisplayMetrics.getRealSize(svc)
                            val annotation = AnnotatedScreenshotHelper.annotateRootsWithMeta(
                                bitmap = bmp,
                                rootNodes = roots,
                                scale = scale,
                                quality = quality,
                                roi = roi,
                                displayWidth = realW,
                                displayHeight = realH
                            )
                            resp.put("ok", true)
                            resp.put("result", JSONObject().apply {
                                put("image_base64", annotation.imageBase64)
                                put("elements", annotation.elements)
                                put("width", roi?.width() ?: width)
                                put("height", roi?.height() ?: height)
                                put("scale", scale)
                                put("quality", quality)
                                if (annotation.systemNavTop > 0) {
                                    put("system_nav_top", annotation.systemNavTop)
                                }
                                if (roi != null) {
                                    put("roi", JSONArray(listOf(roi.left, roi.top, roi.right, roi.bottom)))
                                }
                            })
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "annotatedScreenshot exception", t)
                    resp.put("ok", false).put("error", "annotatedScreenshot: ${t.message ?: t.javaClass.simpleName}")
                }
            }
            CMD_CLICK_AND_WAIT -> {
                val clickText = req.optString("click_text", "").takeIf { it.isNotEmpty() }
                val clickDesc = req.optString("click_desc", "").takeIf { it.isNotEmpty() }
                val clickResId = req.optString("click_res_id", "").takeIf { it.isNotEmpty() }
                val clickX = if (req.has("click_x")) req.optInt("click_x") else null
                val clickY = if (req.has("click_y")) req.optInt("click_y") else null

                val waitText = req.optString("wait_text", "").takeIf { it.isNotEmpty() }
                val waitDesc = req.optString("wait_desc", "").takeIf { it.isNotEmpty() }
                val waitResId = req.optString("wait_res_id", "").takeIf { it.isNotEmpty() }
                val timeout = req.optLong("timeout_ms", 4000L)

                val start = System.currentTimeMillis()
                val (clicked, settled, rect) = svc.clickAndWait(
                    clickText, clickDesc, clickResId, clickX, clickY,
                    waitText, waitDesc, waitResId, timeout
                )
                val elapsed = System.currentTimeMillis() - start

                resp.put("ok", clicked)
                resp.put("result", JSONObject().apply {
                    put("clicked", clicked)
                    put("settled", settled)
                    put("elapsed_ms", elapsed)
                    if (rect != null) {
                        put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                        put("center", JSONObject().apply {
                            put("x", rect.centerX())
                            put("y", rect.centerY())
                        })
                    }
                })
                if (!clicked) {
                    resp.put("error", "gagal mengetuk elemen target")
                } else if (!settled && (waitText != null || waitDesc != null || waitResId != null)) {
                    resp.put("error", "elemen berhasil diklik, namun transisi target belum muncul setelah ${elapsed}ms")
                }
            }
            CMD_EXECUTE_BATCH -> {
                val batchReq = com.gososmed.agent.batch.BatchRequest.fromJson(req)
                val executor = com.gososmed.agent.batch.BatchFlowExecutor(
                    telemetryEmitter = { report ->
                        AgentWsClient.sendEvent(report.toJson())
                    }
                )
                val batchResult = kotlinx.coroutines.runBlocking {
                    executor.execute(
                        request = batchReq,
                        requestId = "batch_${System.currentTimeMillis()}",
                        deadlineMs = batchReq.timeoutTotalMs
                    )
                }
                resp.put("ok", batchResult.status == "COMPLETED")
                resp.put("result", batchResult.toJson())
                if (batchResult.status != "COMPLETED") {
                    resp.put("error", batchResult.reasonCode ?: "batch_execution_failed")
                }
            }
            CMD_SET_CLIPBOARD -> {
                val text = req.optString("text", "")
                val ok = NodeActionExecutor.setClipboard(svc.applicationContext, text)
                resp.put("ok", ok)
                if (ok) {
                    resp.put("result", JSONObject().apply {
                        put("ok", true)
                        put("length", text.length)
                    })
                } else {
                    resp.put("error", "gagal menyalin ke clipboard")
                }
            }
            CMD_COPY_TEXT -> {
                val targetNodeId = req.optJSONObject("target")?.optString("node_id")?.takeIf { it.isNotBlank() }
                    ?: req.optString("target_node_id").takeIf { it.isNotBlank() }
                    ?: req.optString("node_id").takeIf { it.isNotBlank() }
                val (ok, text) = NodeActionExecutor.copyText(svc, targetNodeId)
                resp.put("ok", true)
                resp.put("result", JSONObject().apply {
                    put("ok", ok)
                    put("text", text)
                })
            }
            CMD_PASTE_TEXT -> {
                val targetNodeId = req.optJSONObject("target")?.optString("node_id")?.takeIf { it.isNotBlank() }
                    ?: req.optString("target_node_id").takeIf { it.isNotBlank() }
                    ?: req.optString("node_id").takeIf { it.isNotBlank() }
                val ok = NodeActionExecutor.pasteText(svc, targetNodeId)
                resp.put("ok", true)
                resp.put("result", buildPasteResult(ok))
            }
            CMD_ERASE_TEXT -> {
                val characters = req.optInt("characters", 1).coerceAtLeast(1)
                val ok = NodeActionExecutor.eraseText(svc, characters)
                resp.put("ok", true)
                resp.put("result", buildEraseResult(ok, characters))
            }
            CMD_SCAN_MEDIA, CMD_ADD_MEDIA -> {
                val path = req.optString("path", "")
                if (path.isBlank()) {
                    resp.put("ok", false).put("error", "scanMedia requires path")
                } else {
                    val timeout = req.optLong("timeout_ms", 5000L)
                    val result = MediaStager.scanMedia(svc.applicationContext, path, timeout)
                    val ok = result.optBoolean("ok", false)
                    resp.put("ok", ok)
                    if (ok) {
                        resp.put("result", result.optJSONObject("result"))
                    } else {
                        resp.put("error", result.optString("error", "scanMedia failed"))
                        if (result.has("result")) {
                            resp.put("result", result.optJSONObject("result"))
                        }
                    }
                }
            }
            CMD_WAIT_FOR_SETTLE -> {
                val timeoutMs = req.optLong("timeout_ms", 5000L).coerceIn(500L, 60_000L)
                val settleMs = req.optLong("settle_ms", 500L).coerceIn(50L, 10_000L)
                val displayProvider = SnapshotCollector.AndroidDisplayInfoProvider(svc, svc)
                val treeSource = WindowRootCollector.AndroidWindowTreeSource(svc)
                val settleResult = kotlinx.coroutines.runBlocking {
                    ScreenTransitionVerifier.waitForSettle(
                        timeoutMs = timeoutMs,
                        settleMs = settleMs,
                        snapshotProvider = {
                            SnapshotCollector.capture(displayProvider, treeSource)
                        }
                    )
                }
                resp.put("ok", true)
                resp.put("result", settleResult.toJson())
            }
            CMD_CHECK_SECURITY_CHALLENGE -> {
                val challengeResult = svc.checkSecurityChallenge()
                resp.put("ok", true)
                resp.put("result", challengeResult)
            }
            CMD_NODE_INSPECTOR -> {
                val text = req.optString("text", "").takeIf { it.isNotEmpty() }
                val desc = req.optString("content_desc", "").takeIf { it.isNotEmpty() }
                val resId = req.optString("resource_id", "").takeIf { it.isNotEmpty() }
                val node = svc.inspectNode(text, desc, resId)
                if (node != null) {
                    resp.put("ok", true)
                    resp.put("result", node)
                } else {
                    resp.put("ok", false)
                    resp.put("error", "node tidak ditemukan")
                }
            }
            else -> resp.put("ok", false).put("error", "unknown cmd: $cmd")
        }
        return resp
    }
}
