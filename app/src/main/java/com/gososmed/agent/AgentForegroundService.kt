package com.gososmed.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gososmed.agent.privileged.AdbPairingController
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps the agent process in the FOREGROUND and OWNS the outbound WebSocket
 * connection to the GoSosmed agenthub (M3 / gap S1).
 *
 * Why the service owns the WS (and not MainActivity):
 *  - Android destroys activities freely (rotation, swipe-away, memory
 *    pressure) — a WS owned by the activity dies with the UI and leaves the
 *    device "offline" while the app still looks alive. A START_STICKY
 *    foreground service survives and restarts.
 *  - On restart (START_STICKY with a null intent) the service re-reads its
 *    persisted config (ws_url + pairing code) and reconnects by itself, so the
 *    device comes back online after a process kill or reboot without any UI.
 *
 * M2: pairing code is SERVER-ISSUED (from the GoSosmed dashboard, single-use
 * 8-char). MainActivity delivers it here via ACTION_SET_PAIRING; the service
 * persists it and (re)starts AgentWsClient. Rejection (`register_ack ok:false`)
 * stops the reconnect loop and surfaces via the status broadcast so the UI can
 * ask for a fresh code.
 *
 * Usage (validation, P0):
 *   adb shell am start-foreground-service \
 *     -n com.gososmed.agent/.AgentForegroundService --es cmd dump
 * Result is written to the internal files dir (run-as readable) + logcat.
 */
class AgentForegroundService : Service() {

    companion object {
        private const val TAG = "GoAgent"
        private const val LEGACY_CHANNEL_ID = "agent"
        private const val CHANNEL_ID = "agent_status_v2"
        private const val NOTIF_ID = 1

        const val ACTION_SET_PAIRING = "com.gososmed.agent.SET_PAIRING"
        const val EXTRA_WS_URL = "ws_url"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        const val EXTRA_ALLOW_ENV_FALLBACK = "allow_env_fallback"
        const val ACTION_STOP_WS = "com.gososmed.agent.STOP_WS"

        // Broadcast status agar MainActivity (yang mungkin sudah mati) bisa
        // menampilkan status koneksi terbaru tanpa memegang referensi service.
        const val ACTION_STATUS = "com.gososmed.agent.STATUS"
        const val EXTRA_STATUS = "status"
        const val EXTRA_REJECTED = "rejected"
        const val EXTRA_PAIRED_CODE = "paired_code"

        @Volatile
        var instance: AgentForegroundService? = null
            private set

        internal val sharedPowerLease = PowerLeaseController()

        fun hasActiveAutomationLeaseGlobal(): Boolean = sharedPowerLease.hasActiveCommandLease()

        @Volatile
        var lastPairedCode: String = ""
            private set

        fun commandIntent(context: Context, cmd: String, text: String? = null): Intent {
            val i = Intent(context, AgentForegroundService::class.java)
            i.putExtra("cmd", cmd)
            text?.let { i.putExtra("text", it) }
            return i
        }

        internal fun canAccessCredentialStorage(userUnlocked: Boolean): Boolean = userUnlocked

        internal fun shouldPostNotification(previousKey: String?, nextKey: String): Boolean =
            previousKey != nextKey
    }

    @Volatile
    private var ws: AgentWsClient? = null

    // On-demand CPU & Wi-Fi power leases: held only while executing commands,
    // streaming frames, or within the short idle grace window (plus CPU-only pin
    // when explicit Server Mode is enabled).
    private val powerLease = sharedPowerLease
    private val powerLockGuard = Any()
    private var powerReleaseFuture: ScheduledFuture<*>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var lastWsStatus: String = ""
    @Volatile
    private var lastNotificationKey: String? = null
    private var watchdogExecutor: ScheduledExecutorService? = null
    private var unlockReceiverRegistered = false
    private val adbStateListener: () -> Unit = { updateNotification() }
    private val a11yStateListener: () -> Unit = { updateNotification() }
    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                unregisterUnlockReceiver()
                initCredentialBackedSubsystems()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun getWsClient(): AgentWsClient? = ws
    fun getLastWsStatus(): String = lastWsStatus

    fun beginPowerLease(reason: String = "cmd") {
        powerLease.beginOperation()
        reconcilePowerLocks()
    }

    fun endPowerLease(reason: String = "cmd") {
        powerLease.endOperation()
        reconcilePowerLocks()
    }

    fun bumpPowerLease(reason: String = "activity") {
        powerLease.bumpActivity()
        reconcilePowerLocks()
    }

    fun setServerModePinned(pinned: Boolean) {
        powerLease.setServerModePinned(pinned)
        reconcilePowerLocks()
    }

    fun isPowerLeaseActive(): Boolean = powerLease.isActive()

    fun hasActiveAutomationLease(): Boolean = powerLease.hasActiveCommandLease()

    fun isWifiLockHeld(): Boolean = synchronized(powerLockGuard) { wifiLock?.isHeld == true }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "ForegroundService created")
        try {
            AdbPairingController.addStateListener(adbStateListener)
            AgentAccessibilityService.addStateListener(a11yStateListener)

            val nm = getSystemService(NotificationManager::class.java)
            try { nm?.deleteNotificationChannel(LEGACY_CHANNEL_ID) } catch (_: Throwable) {}
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Agent GoSosmed Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Status liveness otomasi Agent GoSosmed (A11y, Wireless ADB, Server)"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm?.createNotificationChannel(channel)

            val (initialNotif, initialKey) = buildNotificationWithKey()
            lastNotificationKey = initialKey
            startForegroundCompat(initialNotif)

            if (canAccessCredentialStorage(BootReceiver.isUserUnlocked(this))) {
                initCredentialBackedSubsystems()
            } else {
                registerUnlockReceiver()
                Log.i(TAG, "Direct Boot aktif: menunda ADB/WS hingga pengguna membuka kunci layar")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onCreate gagal ditangani aman: ${t.message}", t)
            AgentLog.event("service init error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground bertipe gagal, mencoba fallback: ${t.message}")
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, 0)
            } catch (t2: Throwable) {
                Log.e(TAG, "startForeground cadangan gagal: ${t2.message}", t2)
            }
        }
    }

    private fun initCredentialBackedSubsystems() {
        try {
            powerLease.setServerModePinned(prefs().getBoolean("server_mode", false))
            AdbPairingController.bootstrap(this)
            com.gososmed.agent.headless.DisplayPowerManager.ensureJarDeployed(this)
            com.gososmed.agent.hiding.DynamicHidingManager.getInstance(applicationContext)
                .recoverStaleHiddenStateOnStartupAsync()
            startWsFromPrefs()
            startWatchdog()
            reconcilePowerLocks()
        } catch (t: Throwable) {
            Log.e(TAG, "initCredentialBackedSubsystems gagal: ${t.message}", t)
            AgentLog.event("init error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                userUnlockReceiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            unlockReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Gagal mendaftarkan userUnlockReceiver: ${t.message}")
        }
    }

    private fun unregisterUnlockReceiver() {
        if (!unlockReceiverRegistered) return
        unlockReceiverRegistered = false
        try {
            unregisterReceiver(userUnlockReceiver)
        } catch (_: Throwable) {}
    }

    /**
     * Membangun notifikasi persisten real-time yang menampilkan kondisi nyata
     * Aksesibilitas, Wireless ADB, dan koneksi server WebSocket.
     */
    private fun buildNotificationWithKey(hint: String? = null): Pair<Notification, String> {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pIntent = PendingIntent.getActivity(
            this, 0, mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val a11yAlive = AgentAccessibilityService.isServiceAlive()
        val a11yEnabled = AgentAccessibilityService.isEnabled()
        val adbStatus = AdbPairingController.status()
        val wsConnected = ws?.isConnected() == true

        val a11yText = when {
            a11yAlive -> "A11y: AKTIF ✓"
            a11yEnabled -> "A11y: MENUNGGU..."
            else -> "A11y: MATI ⚠️"
        }

        val adbText = when {
            adbStatus.connected -> "ADB: TERSAMBUNG ✓"
            adbStatus.paired -> "ADB: TERPUTUS (Auto-reconnect) ⏳"
            else -> "ADB: BELUM DIPASANGKAN"
        }

        val effectiveWs = lastWsStatus.ifBlank { "BELUM TERHUBUNG" }
        val wsText = if (wsConnected) "WS: ONLINE ✓" else "WS: $effectiveWs"
        val summary = "$a11yText • $adbText"
        val detail = if (!hint.isNullOrEmpty() && hint != lastWsStatus) {
            "$summary\n$wsText\nStatus: $hint"
        } else {
            "$summary\n$wsText"
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Agent GoSosmed • Server Mode")
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return notif to "$summary|$detail"
    }

    fun updateNotification(hint: String? = null) {
        try {
            val (notif, key) = buildNotificationWithKey(hint)
            if (!shouldPostNotification(lastNotificationKey, key)) return
            lastNotificationKey = key
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, notif)
        } catch (t: Throwable) {
            Log.w(TAG, "updateNotification gagal: ${t.message}")
        }
    }

    /**
     * Watchdog berkala untuk menjaga koneksi ADB nirkabel tetap hidup setara USB
     * dan menyegarkan notifikasi liveness di latar belakang secara otonom.
     */
    private fun startWatchdog() {
        watchdogExecutor?.shutdownNow()
        watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "gososmed-service-watchdog").apply { isDaemon = true }
        }
        watchdogExecutor?.scheduleWithFixedDelay({
            try {
                // 1) Auto-reconnect ADB bila pernah paired tapi terputus (server mode tanpa kabel)
                AdbPairingController.maybeAutoReconnect(3500L)

                // 2) Reconcile aksesibilitas dari OS settings & pulihkan state hiding yang tertinggal
                if (!AgentAccessibilityService.userDisabled && !AgentAccessibilityService.hidingPausedByStealth) {
                    com.gososmed.agent.hiding.DynamicHidingManager.getInstance(applicationContext)
                        .recoverStaleHiddenStateOnStartupAsync()
                }
                AgentAccessibilityService.reconcileFromSettings(applicationContext)

                // 3) Update notifikasi live & rekonsiliasi power lock
                updateNotification()
                reconcilePowerLocks()
            } catch (t: Throwable) {
                Log.w(TAG, "Watchdog error: ${t.message}")
            }
        }, 5, 30, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (!canAccessCredentialStorage(BootReceiver.isUserUnlocked(this))) {
                Log.w(TAG, "onStartCommand saat Direct Boot terkunci — menunggu unlock")
                return START_STICKY
            }
            when {
                intent?.action == ACTION_SET_PAIRING -> {
                    val url = intent.getStringExtra(EXTRA_WS_URL)?.trim().orEmpty()
                    val code = intent.getStringExtra(EXTRA_PAIRING_CODE)?.trim().orEmpty()
                    val allowEnvFallback = intent.getBooleanExtra(EXTRA_ALLOW_ENV_FALLBACK, true)
                    if (url.isNotEmpty() && code.isNotEmpty()) {
                        lastPairedCode = ""
                        val env = if (url.contains("dev-api")) "dev" else "prod"
                        prefs().edit()
                            .putString("ws_url", url)
                            .putString("ws_env", env)
                            .putString("pairing_code", code)
                            .apply()
                        startWs(url, code, allowEnvFallback = allowEnvFallback)
                    }
                }
                intent?.action == ACTION_STOP_WS -> {
                    stopWs()
                }
                intent?.hasExtra("cmd") == true -> {
                    if (!BuildConfig.DEBUG) {
                        Log.w(TAG, "cmd extra ditolak pada build release")
                        return START_STICKY
                    }
                    val cmd = intent.getStringExtra("cmd")
                    val text = intent.getStringExtra("text")
                    val contentDesc = intent.getStringExtra("content_desc")
                    val resourceId = intent.getStringExtra("resource_id")
                    val timeoutMs = readIntExtra(intent, "timeout_ms")?.toLong()
                    val x = readIntExtra(intent, "x")
                    val y = readIntExtra(intent, "y")
                    Thread {
                        try {
                            var ready = AgentAccessibilityService.instance?.isServiceReady() == true
                            var attempts = 0
                            while (!ready && attempts < 6) {
                                Thread.sleep(500)
                                attempts++
                                ready = AgentAccessibilityService.instance?.isServiceReady() == true
                            }
                            val req = JSONObject().put("cmd", cmd)
                            text?.let { req.put("text", it) }
                            contentDesc?.let { req.put("content_desc", it) }
                            resourceId?.let { req.put("resource_id", it) }
                            timeoutMs?.let { req.put("timeout_ms", it) }
                            x?.let { req.put("x", it) }
                            y?.let { req.put("y", it) }
                            val resp = AgentCommand.execute(req)
                            AgentReceiver.ResultStore.write(this, cmd ?: "?", resp.toString())
                        } catch (e: Exception) {
                            Log.e(TAG, "command failed: ${e.message}")
                        }
                    }.start()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onStartCommand gagal ditangani aman: ${t.message}", t)
            AgentLog.event("service cmd error: ${t.javaClass.simpleName}: ${t.message}")
        }
        return START_STICKY
    }

    private fun prefs() = getSharedPreferences("agent", MODE_PRIVATE)

    private fun startWsFromPrefs() {
        val url = prefs().getString("ws_url", "") ?: ""
        val code = prefs().getString("pairing_code", "") ?: ""
        if (url.isNotEmpty() && code.isNotEmpty()) {
            startWs(url, code)
        }
    }

    private fun startWs(url: String, code: String, allowEnvFallback: Boolean = true) {
        ws?.destroy()
        ws = AgentWsClient(
            context = this,
            url = url,
            deviceId = prefs().getString("device_id", "") ?: "",
            pairingCode = code,
            onStatus = { status ->
                Log.i(TAG, "ws status ($url): $status")
                lastWsStatus = status
                if (status.contains("paired")) {
                    lastPairedCode = code
                    val env = if (url.contains("dev-api")) "dev" else "prod"
                    prefs().edit()
                        .putString("ws_url", url)
                        .putString("ws_env", env)
                        .apply()
                }
                broadcastStatus(status, rejected = false, pairedCode = if (status.contains("paired")) code else "")
                updateNotification(status)
            },
            onPairingRejected = { reason ->
                val altUrl = when (url) {
                    BuildConfig.DEV_WS_URL -> BuildConfig.PROD_WS_URL
                    BuildConfig.PROD_WS_URL -> BuildConfig.DEV_WS_URL
                    else -> ""
                }
                if (allowEnvFallback && altUrl.isNotEmpty() && altUrl != url) {
                    val altEnv = if (altUrl.contains("dev-api")) "Development" else "Produksi"
                    Log.i(TAG, "Kode ditolak di $url ($reason), mencoba fallback otomatis ke $altEnv ($altUrl)")
                    AgentLog.event("mencoba server $altEnv ($altUrl)…")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        startWs(altUrl, code, allowEnvFallback = false)
                    }
                } else {
                    // M2: pairing ditolak → hapus kode tersimpan
                    lastPairedCode = ""
                    prefs().edit().remove("pairing_code").apply()
                    broadcastStatus("pairing ditolak: $reason", rejected = true, pairedCode = "")
                }
            }
        ).also { it.start() }
    }

    private fun stopWs() {
        ws?.destroy()
        ws = null
        lastPairedCode = ""
        lastWsStatus = "stopped"
        broadcastStatus("stopped", rejected = false, pairedCode = "")
        updateNotification()
    }

    private fun broadcastStatus(status: String, rejected: Boolean, pairedCode: String = "") {
        val i = Intent(ACTION_STATUS).setPackage(packageName)
            .putExtra(EXTRA_STATUS, status)
            .putExtra(EXTRA_REJECTED, rejected)
            .putExtra(EXTRA_PAIRED_CODE, pairedCode)
        try {
            sendBroadcast(i)
        } catch (e: Exception) {
            Log.w(TAG, "broadcast status gagal: ${e.message}")
        }
    }

    /** Reads an integer extra tolerating both String (`am --es`) and Int
     *  (`am --ei`, or JSON from the server) representations. */
    private fun readIntExtra(intent: Intent, name: String): Int? {
        if (!intent.hasExtra(name)) return null
        intent.getStringExtra(name)?.let { s -> s.toIntOrNull()?.let { return it } }
        return intent.getIntExtra(name, -1).takeIf { it != -1 }
    }

    override fun onDestroy() {
        Log.i(TAG, "ForegroundService destroyed")
        instance = null
        unregisterUnlockReceiver()
        powerReleaseFuture?.cancel(false)
        powerReleaseFuture = null
        powerLease.reset()
        watchdogExecutor?.shutdownNow()
        watchdogExecutor = null
        AdbPairingController.removeStateListener(adbStateListener)
        AgentAccessibilityService.removeStateListener(a11yStateListener)
        ws?.destroy()
        ws = null
        releaseWakeLocks()
        super.onDestroy()
    }

    private fun reconcilePowerLocks() {
        synchronized(powerLockGuard) {
            try {
                val now = System.currentTimeMillis()
                if (powerLease.shouldHoldCpuLock(now)) {
                    if (wakeLock == null) {
                        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                        wakeLock = pm?.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "gososmed:agent"
                        )?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    wakeLock?.acquire(120_000L)
                } else {
                    wakeLock?.let { if (it.isHeld) it.release() }
                }

                if (powerLease.shouldHoldWifiLock(now)) {
                    if (wifiLock == null) {
                        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        } else {
                            @Suppress("DEPRECATION")
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF
                        }
                        wifiLock = wm?.createWifiLock(wifiMode, "gososmed:agent")?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    wifiLock?.let { if (!it.isHeld) it.acquire() }
                } else {
                    wifiLock?.let { if (it.isHeld) it.release() }
                }

                powerReleaseFuture?.cancel(false)
                powerReleaseFuture = null
                val delayMs = powerLease.nextExpiryDelayMs(now)
                val exec = watchdogExecutor
                if (delayMs > 0L && exec != null && !exec.isShutdown) {
                    powerReleaseFuture = exec.schedule({
                        reconcilePowerLocks()
                    }, delayMs + 50L, TimeUnit.MILLISECONDS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gagal rekonsiliasi power locks: ${e.message}")
            }
        }
    }

    private fun releaseWakeLocks() {
        synchronized(powerLockGuard) {
            try {
                powerReleaseFuture?.cancel(false)
                powerReleaseFuture = null
                wakeLock?.let { if (it.isHeld) it.release() }
                wakeLock = null
                wifiLock?.let { if (it.isHeld) it.release() }
                wifiLock = null
                Log.i(TAG, "Wake locks released")
            } catch (e: Exception) {
                Log.w(TAG, "Gagal release wake lock: ${e.message}")
            }
        }
    }
}
