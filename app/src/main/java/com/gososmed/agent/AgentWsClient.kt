package com.gososmed.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okio.ByteString.Companion.toByteString
import com.gososmed.agent.stream.LiveFrameSession
import com.gososmed.agent.stream.NormalizedImageConfig

/**
 * Outbound WebSocket client to the GoSosmed agenthub.
 *
 * The DEVICE calls OUT to the server (never the other way around) so the
 * connection works behind NAT/CGNAT with no port forwarding. On drop it
 * auto-reconnects with backoff, and sends a lightweight ping periodically so
 * the server can detect liveness (mirrors the worker heartbeat pattern).
 *
 * M2 (server-issued pairing): the pairing code is now entered by the user from
 * the GoSosmed dashboard (single-use, 8-char), NOT generated locally. The
 * server replies to the "register" hello with a `register_ack` message; on
 * `ok:false` we STOP (no more reconnect loop) and surface the rejection so the
 * UI can ask for a fresh code — this breaks the old "fake connected" loop where
 * a wrong code kept retrying forever.
 *
 * M3: the client now owns the connection lifecycle properly (started/stopped by
 * AgentForegroundService), uses OkHttp `pingInterval` for transport keepalive,
 * and (S3) reconnects immediately when ConnectivityManager reports the network
 * is back instead of waiting out the backoff.
 */
class AgentWsClient(
    private val context: Context,
    private val url: String,
    private val deviceId: String,
    // @Volatile: ditulis dari UI (updatePairingCode) dan dibaca di thread
    // reader OkHttp saat onOpen → register().
    @Volatile private var pairingCode: String,
    private val onStatus: (String) -> Unit,
    private val onPairingRejected: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "GoAgentWS"
        private const val RECONNECT_BASE_MS = 2000L
        private const val RECONNECT_MAX_MS = 30000L
        private const val HEARTBEAT_MS = 20000L // Backend read deadline 45s
        private const val PING_INTERVAL_MS = 25000L
        private const val MAX_MISSED_PONGS = 2

        @Volatile var lastPingLatencyMs: Long = -1L
        @Volatile var lastPongTimestamp: Long = 0L
        @Volatile var instance: AgentWsClient? = null
            internal set

        fun sendBinary(bytes: ByteArray): Boolean {
            return instance?.sendBinary(bytes) ?: false
        }

        fun sendEvent(json: JSONObject): Boolean {
            return instance?.sendEvent(json) ?: false
        }

        val CONCURRENT_READONLY_COMMANDS = setOf(
            AgentCommand.CMD_PING,
            AgentCommand.CMD_HEALTH,
            AgentCommand.CMD_CAPABILITIES,
            AgentCommand.CMD_DUMP,
            AgentCommand.CMD_DUMP_WINDOWS,
            AgentCommand.CMD_SCREENSHOT,
            AgentCommand.CMD_ANNOTATED_SCREENSHOT,
            AgentCommand.CMD_WAIT_FOR_NODE,
            AgentCommand.CMD_HAS_PACKAGE,
            AgentCommand.CMD_LIST_PACKAGES
        )

        val CONCURRENT_NON_UI_COMMANDS = setOf(
            AgentCommand.CMD_STAGE_MEDIA,
            AgentCommand.CMD_CLEANUP_MEDIA,
            AgentCommand.CMD_SCAN_MEDIA,
            AgentCommand.CMD_ADD_MEDIA,
            AgentCommand.CMD_SET_CLIPBOARD
        )

        private val V2_NON_MUTATING_COMMANDS = setOf(
            ProtocolV2.Commands.OBSERVE,
            ProtocolV2.Commands.RESOLVE,
            ProtocolV2.Commands.WAIT_FOR_NODE,
            ProtocolV2.Commands.WAIT_FOR_SCREEN,
            ProtocolV2.Commands.CANCEL_ACTION,
            ProtocolV2.Commands.START_DEBUG_FRAMES,
            ProtocolV2.Commands.STOP_DEBUG_FRAMES
        )

        /** Commands that mutate UI or require sequential focus/gesture state must hold [commandExecutionMutex]. */
        internal fun requiresMutationMutex(cmdName: String): Boolean {
            return cmdName !in CONCURRENT_READONLY_COMMANDS &&
                cmdName !in CONCURRENT_NON_UI_COMMANDS &&
                cmdName !in V2_NON_MUTATING_COMMANDS
        }

        internal fun isLoopbackWsUrl(url: String): Boolean {
            val host = try {
                URI(url.trim()).host?.lowercase()?.trim()
            } catch (_: Exception) {
                null
            } ?: return false
            return host == "127.0.0.1" || host == "localhost"
        }

        internal fun connectionSpecsForUrl(url: String, isDebugBuild: Boolean): List<ConnectionSpec> =
            if (isDebugBuild || isLoopbackWsUrl(url)) {
                listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.CLEARTEXT)
            } else {
                listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.RESTRICTED_TLS)
            }

        internal fun dispatchFrameAck(
            obj: JSONObject,
            onAckId: (String) -> Boolean,
            onAckSeq: (Long) -> Boolean
        ): Boolean {
            val explicitBinId = obj.optString("binary_message_id", "").trim()
            if (explicitBinId.isNotEmpty()) {
                return onAckId(explicitBinId)
            }
            val fallbackId = obj.optString("id", "").trim()
            if (fallbackId.isNotEmpty() && onAckId(fallbackId)) {
                return true
            }
            val frameSeq = if (obj.has("frame_seq") && !obj.isNull("frame_seq")) {
                obj.optLong("frame_seq", -1L).takeIf { it > 0L }
            } else {
                null
            }
            return if (frameSeq != null) onAckSeq(frameSeq) else false
        }
    }

    internal class PendingCallbackStore {
        private data class Entry(val createdAtMs: Long, val callback: (JSONObject) -> Unit)
        private val map = ConcurrentHashMap<Long, Entry>()

        fun put(id: Long, nowMs: Long = System.currentTimeMillis(), callback: (JSONObject) -> Unit) {
            map[id] = Entry(nowMs, callback)
        }

        fun remove(id: Long): ((JSONObject) -> Unit)? = map.remove(id)?.callback

        fun evictExpired(nowMs: Long = System.currentTimeMillis(), ttlMs: Long = 30_000L): Int {
            var evicted = 0
            val it = map.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (nowMs - e.value.createdAtMs > ttlMs) {
                    it.remove()
                    evicted++
                }
            }
            return evicted
        }

        fun clear() = map.clear()
        fun size(): Int = map.size
    }

    fun sendBinary(bytes: ByteArray): Boolean {
        val socket = ws ?: return false
        return try {
            socket.send(bytes.toByteString())
        } catch (_: Exception) {
            false
        }
    }

    fun sendEvent(json: JSONObject): Boolean {
        val socket = ws ?: return false
        return try {
            socket.send(json.toString())
        } catch (_: Exception) {
            false
        }
    }

    @Volatile private var missedPongs = 0
    @Volatile private var lastPingSentTime = 0L
    @Volatile private var awaitingHeartbeatPong = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Mutex to sequence incoming command executions on Dispatchers.IO without blocking Main Looper (Anti-ANR)
    private val commandExecutionMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectionSpecs(connectionSpecsForUrl(url, BuildConfig.DEBUG))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // no read timeout on WS
        .pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS) // M3: transport keepalive
        .build()
    @Volatile
    private var ws: WebSocket? = null
    private val connectLock = Any()
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    val liveFrameSession: LiveFrameSession by lazy {
        LiveFrameSession(
            captureProvider = {
                val svc = AgentAccessibilityService.instance
                    ?: return@LiveFrameSession AgentAccessibilityService.RawScreenshotResult(
                        null, 0, 0, "accessibility_not_ready"
                    )
                svc.takeScreenshotRawBytes(
                    scale = 1f,
                    format = NormalizedImageConfig.FORMAT_JPEG,
                    quality = NormalizedImageConfig.DEFAULT_QUALITY,
                    maxWidth = NormalizedImageConfig.DEFAULT_MAX_WIDTH
                )
            },
            frameSender = { metaJson, rawBytes ->
                ws?.let { socket ->
                    socket.send(metaJson.toString())
                    socket.send(rawBytes.toByteString())
                }
            },
            scope = scope,
            onFrameActivity = {
                AgentForegroundService.instance?.bumpPowerLease("live_frame")
            }
        )
    }

    private fun stopDebugStreaming(sessionId: String? = null) {
        liveFrameSession.stop(sessionId)
    }

    private suspend fun startDebugStreaming(args: JSONObject, requestId: String) {
        val sessionId = args.optString("session_id", requestId.ifEmpty { "debug-stream" })
        val fps = args.optDouble("fps", LiveFrameSession.SessionConfig.DEFAULT_FPS)
            .coerceIn(LiveFrameSession.SessionConfig.MIN_FPS, LiveFrameSession.SessionConfig.MAX_FPS)
        val quality = args.optInt("quality", NormalizedImageConfig.DEFAULT_QUALITY)
            .coerceIn(NormalizedImageConfig.MIN_QUALITY, NormalizedImageConfig.MAX_QUALITY)
        val maxWidth = args.optInt("max_width", NormalizedImageConfig.DEFAULT_MAX_WIDTH)
            .coerceIn(NormalizedImageConfig.MIN_MAX_WIDTH, NormalizedImageConfig.MAX_MAX_WIDTH)

        val config = LiveFrameSession.SessionConfig(
            sessionId = sessionId,
            fps = fps,
            format = NormalizedImageConfig.FORMAT_JPEG,
            quality = quality,
            maxWidth = maxWidth
        )
        liveFrameSession.start(config)
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var closed = false
    @Volatile private var rejected = false
    @Volatile private var connected = false

    fun isConnected(): Boolean = connected
    @Volatile private var connecting = false
    private val idSeq = AtomicInteger(0)
    private val pending = PendingCallbackStore()

    fun start() {
        synchronized(connectLock) {
            if (connected || connecting) return
            closed = false
            rejected = false
        }
        connect()
        registerNetwork()
    }

    fun stop() {
        val oldWs: WebSocket?
        synchronized(connectLock) {
            closed = true
            rejected = false
            connecting = false
            connected = false
            oldWs = ws
            ws = null
        }
        unregisterNetwork()
        stopDebugStreaming()
        AgentCommand.debugFrameQueue.clear()
        pending.clear()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        oldWs?.close(1000, "client stop")
        if (instance === this) instance = null
    }

    fun destroy() {
        stop()
        scope.cancel()
        try {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        } catch (_: Throwable) {}
    }

    /** M2: perbarui pairing code (dari UI) lalu putus WS agar register ulang
     *  memakai kode baru. Dipanggil AgentForegroundService.setPairingCode. */
    fun updatePairingCode(code: String) {
        pairingCode = code
        if (!closed && connected) {
            // Tutup koneksi aktif → onClosed → reconnect dengan kode baru.
            ws?.close(1000, "pairing code updated")
        } else if (!closed) {
            reconnectJob?.cancel()
            connect()
        }
    }

    private fun connect() {
        synchronized(connectLock) {
            if (closed || rejected || connecting || connected) return
            connecting = true
        }
        val request = Request.Builder().url(url).build()
        onStatus("connecting…")
        val socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(connectLock) {
                    if (webSocket !== ws || closed || rejected) {
                        webSocket.close(1000, "stale")
                        return
                    }
                    connecting = false
                    connected = true
                }
                reconnectJob?.cancel()
                reconnectJob = null
                onStatus("connected")
                AgentLog.event("tersambung ke server")
                instance = this@AgentWsClient
                register(webSocket)
                startHeartbeat()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws || closed) return
                try {
                    val obj = JSONObject(text)
                    // M2: server membalas hello register dengan register_ack.
                    if (obj.optString("type") == "register_ack") {
                        if (obj.optBoolean("ok")) {
                            onStatus("paired ✓")
                            AgentLog.event("pairing diterima ✓")
                            // v0.7.0: server menyertakan versi agent terbaru +
                            // URL APK di register_ack (satu sumber kebenaran
                            // dengan dasbor BYOD) → simpan untuk banner update.
                            obj.optJSONObject("result")?.let { res ->
                                val latest = res.optString("latest_agent_version", "")
                                val apkUrl = res.optString("apk_url", "")
                                if (latest.isNotEmpty()) {
                                    AgentUpdateState.latestVersion = latest
                                    if (apkUrl.isNotEmpty()) AgentUpdateState.apkUrl = apkUrl
                                    if (AgentUpdateState.isNewer(BuildConfig.VERSION_NAME)) {
                                        AgentLog.event("update tersedia: v$latest (terpasang v${BuildConfig.VERSION_NAME}) — buka tab Setup → Cek Update")
                                    }
                                }
                            }
                        } else {
                            val reason = obj.optString("error", "pairing ditolak")
                            onStatus("pairing ditolak: $reason")
                            AgentLog.event("pairing ditolak: $reason")
                            handleReject(reason)
                        }
                        return
                    }
                    // Server frame acknowledgment handling
                    if (obj.optString("type") == "ack_frame" || obj.optString("cmd") == "ack_frame") {
                        dispatchFrameAck(
                            obj = obj,
                            onAckId = { id ->
                                val liveAcked = liveFrameSession.onAck(id)
                                val queueAcked = AgentCommand.debugFrameQueue.acknowledge(id)
                                liveAcked || queueAcked
                            },
                            onAckSeq = { seq ->
                                val liveAcked = liveFrameSession.onAck(binaryMessageId = null, frameSeq = seq)
                                val queueAcked = AgentCommand.debugFrameQueue.acknowledgeBySeq(seq)
                                liveAcked || queueAcked
                            }
                        )
                        return
                    }
                    connected = true
                    missedPongs = 0
                    lastPongTimestamp = System.currentTimeMillis()
                    // Inbound command from the agenthub (has a cmd field): this
                    // is the server demanding we act (dump/tap/setText/back/...).
                    // Execute it and reply — this is the whole point of P1.
                    // Execute commands off the OkHttp reader thread; serialize UI mutations under
                    // commandExecutionMutex while letting read-only / non-UI media commands run concurrently.
                    if (obj.has("protocol_version") && obj.optInt("protocol_version") == 2) {
                        val cmdName = obj.optString("cmd", "")
                        val args = obj.optJSONObject("args") ?: JSONObject()
                        val reqId = obj.optString("request_id", "")
                        val trackLease = cmdName != AgentCommand.CMD_PING
                        scope.launch(Dispatchers.IO) {
                            val runV2: suspend () -> Unit = {
                                val execResult = AgentCommand.executeV2WithBinary(obj)
                                webSocket.send(execResult.responseJson.toString())
                                execResult.observeBinaryPayload?.let { payload ->
                                    webSocket.send(payload.metadataJson.toString())
                                    webSocket.send(payload.binaryBytes.toByteString())
                                }
                                if (cmdName == ProtocolV2.Commands.START_DEBUG_FRAMES) {
                                    startDebugStreaming(args, reqId)
                                } else if (cmdName == ProtocolV2.Commands.STOP_DEBUG_FRAMES) {
                                    stopDebugStreaming(args.optString("session_id").ifEmpty { null })
                                }
                            }
                            if (trackLease) {
                                AgentForegroundService.instance?.beginPowerLease("v2:$cmdName")
                            }
                            try {
                                val completed = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                                    if (requiresMutationMutex(cmdName)) {
                                        commandExecutionMutex.withLock { runV2() }
                                    } else {
                                        runV2()
                                    }
                                    true
                                }
                                if (completed == null) {
                                    Log.w(TAG, "V2 command $cmdName timed out after 60s")
                                    if (reqId.isNotEmpty()) {
                                        CommandCancellationRegistry.cancel(reqId)
                                        val errResp = ProtocolV2.Response.error(
                                            requestId = reqId,
                                            reasonCode = ProtocolV2.ReasonCodes.TIMEOUT,
                                            result = JSONObject().apply {
                                                put("cmd", cmdName)
                                                put("error", "command execution timed out after 60s")
                                            }
                                        ).toJson()
                                        webSocket.send(errResp.toString())
                                    }
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "cmd exec (v2) error", e)
                                if (reqId.isNotEmpty()) {
                                    val errResp = ProtocolV2.Response.error(
                                        requestId = reqId,
                                        reasonCode = ProtocolV2.ReasonCodes.ACTION_REJECTED,
                                        result = JSONObject().apply {
                                            put("cmd", cmdName)
                                            put("error", e.message ?: e.javaClass.simpleName)
                                        }
                                    ).toJson()
                                    webSocket.send(errResp.toString())
                                }
                            } finally {
                                if (trackLease) {
                                    AgentForegroundService.instance?.endPowerLease("v2:$cmdName")
                                }
                            }
                        }
                        return
                    }

                    if (obj.has("cmd")) {
                        val cmdName = obj.optString("cmd", "")
                        val trackLease = cmdName != AgentCommand.CMD_PING
                        scope.launch(Dispatchers.IO) {
                            if (trackLease) {
                                AgentForegroundService.instance?.beginPowerLease("v1:$cmdName")
                            }
                            try {
                                if (!requiresMutationMutex(cmdName)) {
                                    try {
                                        val resp = AgentCommand.execute(obj)
                                        webSocket.send(resp.toString())
                                    } catch (e: Exception) {
                                        Log.w(TAG, "concurrent cmd exec error", e)
                                        val errResp = JSONObject()
                                            .put("id", obj.optLong("id", -1L))
                                            .put("ok", false)
                                            .put("error", e.message ?: e.javaClass.simpleName)
                                        webSocket.send(errResp.toString())
                                    }
                                    return@launch
                                }

                                val executed = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                                    commandExecutionMutex.withLock {
                                        var tries = 0
                                        if (cmdName !in AgentCommand.SERVICE_FREE_COMMANDS) {
                                            while (AgentAccessibilityService.instance == null && tries < 10) {
                                                delay(200)
                                                tries++
                                            }
                                        }
                                        try {
                                            val resp = AgentCommand.execute(obj)
                                            webSocket.send(resp.toString())
                                        } catch (e: Exception) {
                                            Log.w(TAG, "cmd exec error", e)
                                            val errResp = JSONObject()
                                                .put("id", obj.optLong("id", -1L))
                                                .put("ok", false)
                                                .put("error", e.message ?: e.javaClass.simpleName)
                                            webSocket.send(errResp.toString())
                                        }
                                    }
                                    true
                                }
                                if (executed == null) {
                                    Log.e(TAG, "Command $cmdName timed out after 30s in commandExecutionMutex")
                                    val timeoutResp = JSONObject().apply {
                                        put("ok", false)
                                        put("error", "command_execution_timeout_30s")
                                        put("id", obj.optLong("id", -1L))
                                        put("cmd", cmdName)
                                    }
                                    webSocket.send(timeoutResp.toString())
                                }
                            } finally {
                                if (trackLease) {
                                    AgentForegroundService.instance?.endPowerLease("v1:$cmdName")
                                }
                            }
                        }
                        return
                    }
                    // Otherwise it's a reply to one of our own client-side
                    // requests; route it to the matching pending callback.
                    val id = obj.optLong("id", -1)
                    pending.remove(id)?.invoke(obj)
                } catch (e: Exception) {
                    Log.w(TAG, "bad server message", e)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) {
                    webSocket.close(code, reason)
                    return
                }
                stopDebugStreaming()
                webSocket.close(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(connectLock) {
                    if (webSocket !== ws) return
                    connecting = false
                    connected = false
                    ws = null
                }
                Log.w(TAG, "ws failure: ${t.message}")
                stopDebugStreaming()
                AgentCommand.debugFrameQueue.clear()
                pending.clear()
                onStatus("disconnected (${t.message ?: "?"})")
                AgentLog.event("koneksi gagal: ${t.message ?: "?"}")
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(connectLock) {
                    if (webSocket !== ws) return
                    connecting = false
                    connected = false
                    ws = null
                }
                stopDebugStreaming()
                AgentCommand.debugFrameQueue.clear()
                pending.clear()
                onStatus("closed")
                AgentLog.event("koneksi ditutup")
                scheduleReconnect()
            }
        })
        synchronized(connectLock) {
            if (closed || rejected) {
                socket.close(1000, "closed")
                connecting = false
            } else {
                ws = socket
            }
        }
    }

    private fun register(webSocket: WebSocket) {
        // M2: sertakan id agar server bisa mengaitkan register_ack ke hello ini.
        val id = nextId()
        // v0.4.1: laporkan info perangkat (model, Android, layar, density) agar
        // dasbor menampilkan kartu perangkat informatif ala referensi
        // NeuralBridge — user tidak lagi menebak device_id.
        // v0.6.1: + agent_version untuk badge "update tersedia" di dasbor
        // (server bandingkan dengan GOSOSMED_AGENT_LATEST_VERSION).
        val shellStatus = com.gososmed.agent.privileged.PrivilegedShellHolder.get().status()
        val dm = context.resources.displayMetrics
        val (realW, realH) = PhysicalDisplayMetrics.getRealSize(context)
        val hello = JSONObject()
            .put("type", "register")
            .put("id", id)
            .put("device_id", deviceId)
            .put("pairing_code", pairingCode)
            .put("protocol_versions", org.json.JSONArray(listOf(1, 2)))
            .put("app_signature", getSigningCertificateFingerprint())
            .put("is_debug_build", BuildConfig.DEBUG)
            .put("adb_paired", shellStatus.paired)
            .put("adb_connected", shellStatus.connected)
            .put("adb_port", shellStatus.port)
            .put("device_info", JSONObject()
                .put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                .put("android_ver", Build.VERSION.RELEASE ?: "")
                .put("sdk_int", Build.VERSION.SDK_INT)
                .put("screen", "${realW}x${realH}")
                .put("density", "${dm.density}x")
                .put("agent_version", BuildConfig.VERSION_NAME)
                .put("installed_platforms", installedSocialPlatforms()))
        webSocket.send(hello.toString())
    }

    /**
     * Menghitung SHA-256 fingerprint sertifikat penandatangan APK saat runtime.
     * Dipakai server untuk Device Attestation: memastikan hanya build resmi GoSosmed
     * yang diizinkan pairing di environment produksi, mencegah APK hasil modifikasi
     * pihak ketiga terhubung ke infrastruktur SaaS.
     */
    private fun getSigningCertificateFingerprint(): String {
        return try {
            val pm = context.packageManager
            val pkgName = context.packageName
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageInfo(pkgName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                pi.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                val pi = pm.getPackageInfo(pkgName, android.content.pm.PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pi.signatures
            }
            val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return ""
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val digest = md.digest(certBytes)
            digest.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * v0.7.0 — laporkan platform sosial yang benar-benar terpasang di user
     * primary (clone MIUI/XSpace di user lain tidak terlihat PackageManager —
     * sesuai kebutuhan: hanya app murni yang di-automasi). Dasbor memakainya
     * untuk menawarkan hanya app yang ada di HP ini. Dibaca via PackageManager
     * langsung agar tidak bergantung status service aksesibilitas saat hello
     * dikirim.
     */
    private fun installedSocialPlatforms(): org.json.JSONArray {
        val known = linkedMapOf(
            "instagram" to listOf("com.instagram.android"),
            "tiktok" to listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
            "youtube" to listOf("com.google.android.youtube"),
            "facebook" to listOf("com.facebook.katana"),
            "threads" to listOf("com.instagram.barcelona"),
        )
        val out = org.json.JSONArray()
        for ((platform, pkgs) in known) {
            val installed = pkgs.any { pkg ->
                try {
                    context.packageManager.getPackageInfo(pkg, 0)
                    true
                } catch (e: Exception) {
                    false
                }
            }
            if (installed) out.put(platform)
        }
        return out
    }

    private fun handleReject(reason: String) {
        // M2: hentikan loop reconnect — user harus memasukkan kode baru.
        rejected = true
        closed = true
        connected = false
        pending.clear()
        unregisterNetwork()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        ws?.close(1000, "rejected")
        ws = null
        onPairingRejected(reason)
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        missedPongs = 0
        awaitingHeartbeatPong = false
        heartbeatJob = scope.launch {
            while (!closed && !rejected) {
                delay(HEARTBEAT_MS)
                if (!connected) continue
                pending.evictExpired()
                AgentCommand.debugFrameQueue.evictExpiredAcks()

                if (awaitingHeartbeatPong) {
                    missedPongs++
                    Log.w(TAG, "Heartbeat pong belum diterima (missed: $missedPongs/$MAX_MISSED_PONGS)")
                    if (missedPongs >= MAX_MISSED_PONGS) {
                        Log.e(TAG, "Zombie Socket terdeteksi (TCP Half-Open)! Memaksa reset socket dan reconnect segera (~3s)")
                        forceReconnect()
                        continue
                    }
                }

                // Status ADB dibaca secara pasif lewat healthSnapshot() tanpa memicu probe shell per 10 detik.

                val id = nextId()
                lastPingSentTime = System.currentTimeMillis()
                awaitingHeartbeatPong = true
                pending.put(id, lastPingSentTime) { _ ->
                    val now = System.currentTimeMillis()
                    lastPingLatencyMs = now - lastPingSentTime
                    lastPongTimestamp = now
                    missedPongs = 0
                    awaitingHeartbeatPong = false
                    Log.d(TAG, "Heartbeat pong diterima, RTT: ${lastPingLatencyMs}ms")
                }

                val heartbeat = JSONObject()
                    .put("id", id)
                    .put("cmd", AgentCommand.CMD_PING)
                    .put("health", AgentAccessibilityService.healthSnapshot())
                send(heartbeat)
            }
        }
    }

    /**
     * Memaksa reset soket WebSocket (OkHttp cancel) dan memicu reconnect segera (~2-3s)
     * saat terdeteksi dead-socket / TCP Half-Open.
     */
    fun forceReconnect() {
        val oldWs: WebSocket?
        synchronized(connectLock) {
            missedPongs = 0
            awaitingHeartbeatPong = false
            connected = false
            connecting = false
            oldWs = ws
            ws = null
        }
        try {
            oldWs?.cancel()
        } catch (_: Throwable) {}
        scheduleReconnect()
    }

    /**
     * Mengirim echo ping satu-klik untuk tes latensi dan konfirmasi liveness koneksi.
     */
    fun sendEchoPing(onComplete: (Long) -> Unit) {
        val webSocket = ws
        if (webSocket == null || !connected) {
            onComplete(-1L)
            return
        }
        val id = nextId()
        val start = System.currentTimeMillis()
        pending.put(id, start) { resp ->
            if (!resp.optBoolean("ok", true)) {
                onComplete(-1L)
            } else {
                val rtt = System.currentTimeMillis() - start
                lastPingLatencyMs = rtt
                onComplete(rtt)
            }
        }
        val req = JSONObject()
            .put("id", id)
            .put("cmd", AgentCommand.CMD_PING)
            .put("echo", true)
        send(req)
        scope.launch {
            delay(5_000L)
            pending.remove(id)?.invoke(JSONObject().put("id", id).put("ok", false).put("error", "timeout"))
        }
    }

    private fun scheduleReconnect() {
        heartbeatJob?.cancel()
        if (closed || rejected) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            var backoff = RECONNECT_BASE_MS
            while (!closed && !rejected) {
                delay(backoff)
                // S3: hentikan loop segera begitu koneksi terbentuk; onOpen
                // juga membatalkan job ini, tapi guard ini mencegah socket
                // ganda seandainya ternyata sudah terhubung.
                if (connected || connecting) break
                connect()
                // Backoff eksponensial + jitter acak (hindari reconnect storm
                // saat banyak device restart bersamaan) — S3.
                val jitter = (backoff / 2).coerceAtLeast(0)
                backoff = ((backoff * 2) + kotlin.random.Random.nextLong(0, jitter + 1))
                    .coerceAtMost(RECONNECT_MAX_MS)
            }
        }
    }

    // M3 (S3): reconnect segera saat koneksi jaringan kembali tersedia, alih-alih
    // menunggu backoff habis.
    private fun registerNetwork() {
        unregisterNetwork()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (!closed && !rejected && !connected && !connecting) {
                        reconnectJob?.cancel()
                        connect()
                    }
                }
            }
        }
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), networkCallback!!)
        } catch (e: Exception) {
            Log.w(TAG, "registerNetworkCallback gagal: ${e.message}")
        }
    }

    private fun unregisterNetwork() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
            // sudah dilepas / belum terpasang — abaikan
        }
    }

    private fun nextId(): Long = idSeq.incrementAndGet().toLong()

    private fun send(json: JSONObject) {
        val w = ws ?: return
        w.send(json.toString())
    }

    /**
     * Sends a command and awaits the matching reply. Used by the server-side
     * hub → not invoked from the UI in P0 (we validate dump/tap/text via the
     * in-app local command channel instead).
     */
    fun request(req: JSONObject, timeoutMs: Long = 15_000, onDone: (JSONObject) -> Unit) {
        val id = nextId()
        req.put("id", id)
        pending.put(id, System.currentTimeMillis(), onDone)
        send(req)
        scope.launch {
            delay(timeoutMs)
            pending.remove(id)?.invoke(JSONObject().put("id", id).put("ok", false).put("error", "timeout"))
        }
    }
}
