package com.gososmed.agent.hiding

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.gososmed.agent.AgentAccessibilityService
import com.gososmed.agent.AgentLog
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import com.gososmed.agent.privileged.ShellResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Engine Penyamaran Dinamis per-app (terinspirasi pola Shizuku-Next Hiding.kt).
 *
 * Sinyal yang didukung:
 *  1. `DEVELOPER_OPTIONS` (`global/development_settings_enabled` = `0`)
 *  2. `USB_DEBUGGING` (`global/adb_enabled` = `0`)
 *  3. `WIRELESS_DEBUGGING` (`global/adb_wifi_enabled` = `0` — opsional, dapat memutus sesi ADB)
 *  4. `ACCESSIBILITY` (`secure/enabled_accessibility_services` + `secure/accessibility_enabled`)
 *     — mematikan A11y sementara dan memakai ADB foreground watcher untuk memulihkan otomatis
 *     begitu pengguna meninggalkan aplikasi target.
 *
 * Batas jujur:
 *  - Wajib ADB shell (`UID 2000`) aktif.
 *  - Tidak menembus Play Integrity, deteksi root/bootloader, atau pemindaian nama paket.
 */
class DynamicHidingManager(
    private val store: HidingStore = MemoryHidingStore(),
    private val configStore: HidingConfigStore = MemoryHidingConfigStore(),
    private val shellProvider: () -> PrivilegedShell = { PrivilegedShellHolder.get() },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()
    private val watcherLock = Any()
    private var a11yWatcherJob: Job? = null
    private val tag = "GoAgentHiding"

    @Volatile
    private var lastObservedPackage: String? = null

    @Volatile
    private var restartedFor: String? = null

    @Volatile
    private var restartCooldownUntilMs: Long = 0L

    @Volatile
    var writeDeniedCooldownUntilMs: Long = 0L
        private set

    @Volatile
    var lastHidingError: String = ""
        private set

    @Volatile
    var a11yPausedByHiding: Boolean = false
        private set

    companion object {
        const val WATCHER_POLL_MS = 1_500L
        const val MAX_A11Y_HIDE_DURATION_MS = 10 * 60_000L
        const val WRITE_DENIED_COOLDOWN_MS = 5 * 60_000L

        val DEFAULT_SIGNALS_TO_HIDE: Set<Signal> = setOf(
            Signal.DEVELOPER_OPTIONS,
            Signal.USB_DEBUGGING
        )

        val DEFAULT_PROTECTED_PACKAGES: Set<String> = setOf(
            "com.btpn.dc",
            "com.bca",
            "com.bca.mybca",
            "com.jago.digitalBanking",
            "id.co.bankbkemobile.digitalbank",
            "id.bmri.livin",
            "id.co.bri.brimo",
            "id.co.bni.newmobile",
            "id.co.cimbniaga.octomobile",
            "id.dana",
            "com.shopeepay.id",
            "com.finaccel.android",
            "com.binance.dev",
            "com.binance.cloud.tokocrypto",
            "com.paypal.android.p2pmobile",
            "com.wallet.crypto.trustapp"
        )

        fun defaultConfig(): HidingConfig = HidingConfig(
            masterEnabled = true,
            rules = DEFAULT_PROTECTED_PACKAGES.associateWith { DEFAULT_SIGNALS_TO_HIDE }
        )

        @Volatile
        private var instance: DynamicHidingManager? = null

        fun getInstance(context: Context? = null): DynamicHidingManager {
            return instance ?: synchronized(this) {
                instance ?: DynamicHidingManager(
                    store = if (context != null) PrefsHidingStore(context) else MemoryHidingStore(),
                    configStore = if (context != null) PrefsHidingConfigStore(context) else MemoryHidingConfigStore(),
                ).also { instance = it }
            }
        }
    }

    private fun log(msg: String) {
        try { Log.i(tag, msg) } catch (_: Throwable) {}
        try { AgentLog.event(msg) } catch (_: Throwable) {}
    }

    private fun logWarn(msg: String) {
        try { Log.w(tag, msg) } catch (_: Throwable) {}
        try { AgentLog.event("WARN: $msg") } catch (_: Throwable) {}
    }

    fun isWriteBlockedByCooldown(): Boolean = clockMs() < writeDeniedCooldownUntilMs

    private fun isWriteSecureSettingsDenied(res: ShellResult): Boolean {
        val combined = "${res.stdout}\n${res.stderr}\n${res.failure.orEmpty()}"
        return combined.contains("WRITE_SECURE_SETTINGS", ignoreCase = true) ||
            combined.contains("SecurityException", ignoreCase = true)
    }

    private fun recordPutFailure(keyId: String, res: ShellResult) {
        val reason = PrivilegedShell.formatFailureReason(res) ?: "exit_code_${res.exitCode}"
        logWarn("Anti-Deteksi: gagal menulis $keyId ($reason)")
        if (isWriteSecureSettingsDenied(res)) {
            writeDeniedCooldownUntilMs = clockMs() + WRITE_DENIED_COOLDOWN_MS
            lastHidingError = "Izin WRITE_SECURE_SETTINGS ditolak sistem. Aktifkan setelan keamanan USB debugging di Opsi Pengembang jika tersedia (atau matikan/nyalakan Debugging USB dan restart HP bila baru diaktifkan), lalu coba lagi."
        } else {
            lastHidingError = "Gagal menulis $keyId ($reason)"
        }
    }

    private fun clearErrorOnSuccess() {
        lastHidingError = ""
        writeDeniedCooldownUntilMs = 0L
    }

    private fun currentSettingMatches(
        shell: PrivilegedShell,
        namespace: String,
        name: String,
        expected: String
    ): Boolean {
        val current = shell.exec("settings get $namespace $name")
        if (!current.ok) return false
        val raw = current.stdout.trim()
        return if (raw == "null") expected.isEmpty() else raw == expected
    }

    fun getConfig(): HidingConfig = configStore.load(defaultConfig())

    fun saveConfig(config: HidingConfig, shell: PrivilegedShell = shellProvider()) {
        configStore.save(config)
        if (!config.masterEnabled && hasHiddenSignals() && shell.status().available) {
            restoreAll(shell, force = true)
        }
    }

    fun hasHiddenSignals(): Boolean = store.getAllSavedKeys().isNotEmpty() || a11yPausedByHiding

    fun hideSignal(signal: Signal, shell: PrivilegedShell = shellProvider(), targetPackage: String = ""): Boolean {
        if (!shell.status().available) {
            logWarn("hideSignal: shell tidak tersedia untuk sinyal ${signal.name}")
            return false
        }

        if (signal == Signal.ACCESSIBILITY) {
            return hideAccessibilitySignal(shell, targetPackage)
        }

        var allSuccess = true
        for (key in signal.keys) {
            val savedBefore = store.getOriginal(key.id)
            val candidateOriginal = if (savedBefore == null) {
                val current = shell.exec("settings get ${key.namespace} ${key.name}")
                if (current.ok && current.stdout.isNotBlank() && current.stdout.trim() != "null") {
                    current.stdout.trim()
                } else {
                    null
                }
            } else {
                null
            }
            val putRes = shell.exec("settings put ${key.namespace} ${key.name} ${key.hiddenValue}")
            if (!putRes.ok || putRes.exitCode != 0) {
                allSuccess = false
                recordPutFailure(key.id, putRes)
                if (isWriteSecureSettingsDenied(putRes)) {
                    return false
                }
            } else if (savedBefore == null && candidateOriginal != null) {
                store.saveOriginal(key.id, candidateOriginal)
            }
        }
        val targetDesc = if (targetPackage.isNotEmpty()) " untuk $targetPackage" else ""
        if (allSuccess) {
            clearErrorOnSuccess()
            log("Anti-Deteksi: Sinyal ${signal.name} disembunyikan$targetDesc")
        }
        return allSuccess
    }

    private fun hideAccessibilitySignal(shell: PrivilegedShell, targetPackage: String): Boolean {
        val svcKey = SettingKey("secure", "enabled_accessibility_services", "")
        val enabledKey = SettingKey("secure", "accessibility_enabled", "0")
        val savedSvc = store.getOriginal(svcKey.id)
        val candidateSvc = if (savedSvc == null) {
            val curSvc = shell.exec("settings get secure enabled_accessibility_services")
            if (curSvc.ok) curSvc.stdout.trim().takeIf { it.isNotEmpty() && it != "null" } else null
        } else {
            null
        }
        val savedEnabled = store.getOriginal(enabledKey.id)
        val candidateEnabled = if (savedEnabled == null) {
            val curEn = shell.exec("settings get secure accessibility_enabled")
            if (curEn.ok) curEn.stdout.trim().takeIf { it.isNotEmpty() && it != "null" } else null
        } else {
            null
        }
        // Set flag BEFORE writing settings so AgentAccessibilityService.onUnbind() skips auto-revive.
        a11yPausedByHiding = true
        try { AgentAccessibilityService.hidingPausedByStealth = true } catch (_: Throwable) {}

        val r1 = shell.exec("settings put secure enabled_accessibility_services ''")
        if (!r1.ok || r1.exitCode != 0) {
            a11yPausedByHiding = false
            try { AgentAccessibilityService.hidingPausedByStealth = false } catch (_: Throwable) {}
            recordPutFailure(svcKey.id, r1)
            return false
        }
        if (savedSvc == null && candidateSvc != null) {
            store.saveOriginal(svcKey.id, candidateSvc)
        }

        val r2 = shell.exec("settings put secure accessibility_enabled 0")
        if (!r2.ok || r2.exitCode != 0) {
            recordPutFailure(enabledKey.id, r2)
            val rollbackSvc = savedSvc ?: candidateSvc
            if (rollbackSvc != null) {
                val escaped = rollbackSvc.replace("'", "'\\''")
                val rollback = shell.exec("settings put secure enabled_accessibility_services '$escaped'")
                if (rollback.ok && rollback.exitCode == 0) {
                    store.clearOriginal(svcKey.id)
                    a11yPausedByHiding = false
                    try { AgentAccessibilityService.hidingPausedByStealth = false } catch (_: Throwable) {}
                }
            }
            return false
        }
        if (savedEnabled == null && candidateEnabled != null) {
            store.saveOriginal(enabledKey.id, candidateEnabled)
        }
        clearErrorOnSuccess()
        val targetDesc = if (targetPackage.isNotEmpty()) " untuk $targetPackage" else ""
        log("Anti-Deteksi: Sinyal ACCESSIBILITY dijeda sementara$targetDesc (ADB watcher aktif)")
        return true
    }

    fun restoreSignal(signal: Signal, shell: PrivilegedShell = shellProvider()): Boolean {
        if (!shell.status().available) {
            logWarn("restoreSignal: shell tidak tersedia untuk sinyal ${signal.name}")
            return false
        }

        if (signal == Signal.ACCESSIBILITY) {
            return restoreAccessibilitySignal(shell)
        }

        var allSuccess = true
        for (key in signal.keys) {
            val original = store.getOriginal(key.id) ?: continue
            if (currentSettingMatches(shell, key.namespace, key.name, original)) {
                store.clearOriginal(key.id)
                log("Anti-Deteksi: key usang ${key.id} dibersihkan (nilai sistem sudah $original)")
                continue
            }
            val putRes = shell.exec("settings put ${key.namespace} ${key.name} $original")
            if (!putRes.ok || putRes.exitCode != 0) {
                allSuccess = false
                recordPutFailure(key.id, putRes)
                if (isWriteSecureSettingsDenied(putRes)) {
                    return false
                }
            } else {
                store.clearOriginal(key.id)
            }
        }
        return allSuccess
    }

    private fun restoreAccessibilitySignal(shell: PrivilegedShell): Boolean {
        val svcId = "secure/enabled_accessibility_services"
        val enabledId = "secure/accessibility_enabled"
        val origSvc = store.getOriginal(svcId)
        val origEnabled = store.getOriginal(enabledId)
        if (origSvc == null && origEnabled == null && !a11yPausedByHiding) {
            return true
        }
        var ok = true
        // Restore enabled_accessibility_services FIRST before turning accessibility_enabled back to 1.
        if (origSvc != null) {
            if (currentSettingMatches(shell, "secure", "enabled_accessibility_services", origSvc)) {
                store.clearOriginal(svcId)
                log("Anti-Deteksi: key usang $svcId dibersihkan (nilai sistem sudah sesuai)")
            } else {
                val escaped = origSvc.replace("'", "'\\''")
                val r1 = shell.exec("settings put secure enabled_accessibility_services '$escaped'")
                if (r1.ok && r1.exitCode == 0) {
                    store.clearOriginal(svcId)
                } else {
                    recordPutFailure(svcId, r1)
                    if (isWriteSecureSettingsDenied(r1)) return false
                    ok = false
                }
            }
        }
        if (origEnabled != null) {
            if (currentSettingMatches(shell, "secure", "accessibility_enabled", origEnabled)) {
                store.clearOriginal(enabledId)
                log("Anti-Deteksi: key usang $enabledId dibersihkan (nilai sistem sudah $origEnabled)")
            } else {
                val r2 = shell.exec("settings put secure accessibility_enabled $origEnabled")
                if (r2.ok && r2.exitCode == 0) {
                    store.clearOriginal(enabledId)
                } else {
                    recordPutFailure(enabledId, r2)
                    ok = false
                }
            }
        }
        if (ok) {
            a11yPausedByHiding = false
            try { AgentAccessibilityService.hidingPausedByStealth = false } catch (_: Throwable) {}
            stopA11yWatcher()
        }
        return ok
    }

    fun restoreAll(shell: PrivilegedShell = shellProvider(), force: Boolean = false): Boolean {
        if (!force && isWriteBlockedByCooldown()) {
            return false
        }
        var allOk = true
        for (signal in Signal.values()) {
            val ok = restoreSignal(signal, shell)
            if (!ok) allOk = false
        }
        if (allOk) {
            store.clearAll()
            restartedFor = null
            lastObservedPackage = null
            a11yPausedByHiding = false
            clearErrorOnSuccess()
            try { AgentAccessibilityService.hidingPausedByStealth = false } catch (_: Throwable) {}
            stopA11yWatcher()
            log("Anti-Deteksi: Pengaturan sistem dipulihkan kembali (allOk=true)")
        } else {
            val detail = if (lastHidingError.isNotEmpty()) ": $lastHidingError" else ""
            logWarn("Anti-Deteksi: Gagal memulihkan pengaturan sistem (allOk=false)$detail")
        }
        return allOk
    }

    private fun isTransientSystemPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower == "com.android.systemui" ||
            lower == "android" ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard") ||
            lower == "com.miui.securitycenter" ||
            lower == "com.google.android.permissioncontroller" ||
            lower == "com.android.permissioncontroller"
    }

    fun restartForLaunch(packageName: String, shell: PrivilegedShell, context: Context): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            val component = intent.component?.flattenToShortString() ?: return false
            log("Anti-Deteksi: Memulai ulang $packageName agar membaca setting yang baru disembunyikan...")

            shell.exec("am force-stop $packageName")
            Thread.sleep(200L)
            val res = shell.exec("am start -n $component")
            val success = res.ok && !res.stdout.contains("Error")
            if (success) {
                log("Anti-Deteksi: $packageName berhasil di-restart dengan memori bersih ✓")
            }
            success
        } catch (t: Throwable) {
            logWarn("restartForLaunch error: ${t.message}")
            false
        }
    }

    fun reconcile(
        currentPackage: String?,
        protectedPackages: Set<String> = DEFAULT_PROTECTED_PACKAGES,
        signalsToHide: Set<Signal> = DEFAULT_SIGNALS_TO_HIDE,
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null
    ) {
        val rules = protectedPackages.associateWith { signalsToHide }
        reconcileWithConfig(
            currentPackage = currentPackage,
            config = HidingConfig(masterEnabled = true, rules = rules),
            shell = shell,
            context = context,
            startWatcherIfA11yHidden = true
        )
    }

    fun reconcileWithConfig(
        currentPackage: String?,
        config: HidingConfig = getConfig(),
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null,
        startWatcherIfA11yHidden: Boolean = true,
        force: Boolean = false
    ) {
        if (!force && isWriteBlockedByCooldown()) {
            return
        }
        val targetSignals = config.signalsFor(currentPackage)
        if (currentPackage != null && targetSignals != null) {
            val hideNonA11y = targetSignals.filter { it != Signal.ACCESSIBILITY }
            var anyHidden = false
            for (sig in hideNonA11y) {
                if (hideSignal(sig, shell, targetPackage = currentPackage)) {
                    anyHidden = true
                } else if (isWriteBlockedByCooldown()) {
                    return
                }
            }
            val shouldHideA11y = Signal.ACCESSIBILITY in targetSignals
            if (shouldHideA11y) {
                val paused = hideSignal(Signal.ACCESSIBILITY, shell, targetPackage = currentPackage)
                if (paused) {
                    anyHidden = true
                    if (startWatcherIfA11yHidden) {
                        startA11yWatcher(protectedPackage = currentPackage, config = config)
                    }
                }
            }
            if (anyHidden && restartedFor != currentPackage && shell.status().available && context != null) {
                restartedFor = currentPackage
                restartCooldownUntilMs = System.currentTimeMillis() + 3_500L
                restartForLaunch(currentPackage, shell, context)
            }
        } else {
            if (currentPackage != null && isTransientSystemPackage(currentPackage)) {
                return
            }
            if (restartedFor != null && System.currentTimeMillis() < restartCooldownUntilMs) {
                return
            }
            restartedFor = null
            if (hasHiddenSignals() && shell.status().available) {
                restoreAll(shell)
            }
        }
    }

    internal fun shouldRestoreAfterWatcherPoll(
        protectedPackage: String,
        observedPackage: String?,
        elapsedMs: Long,
        maxDurationMs: Long = MAX_A11Y_HIDE_DURATION_MS
    ): Boolean {
        if (elapsedMs >= maxDurationMs) return true
        if (observedPackage.isNullOrBlank()) return false
        if (observedPackage == protectedPackage) return false
        if (isTransientSystemPackage(observedPackage)) return false
        return true
    }

    private fun startA11yWatcher(protectedPackage: String, config: HidingConfig) {
        synchronized(watcherLock) {
            a11yWatcherJob?.cancel()
            val startedAt = System.currentTimeMillis()
            a11yWatcherJob = scope.launch {
                try {
                    while (isActive && a11yPausedByHiding) {
                        delay(WATCHER_POLL_MS)
                        val shell = shellProvider()
                        if (!shell.status().available) continue
                        val dump = shell.exec("dumpsys activity activities", 3_000L)
                        val topPkg = if (dump.ok) ForegroundDumpParser.parseTopPackage(dump.stdout) else null
                        val elapsed = System.currentTimeMillis() - startedAt
                        if (shouldRestoreAfterWatcherPoll(protectedPackage, topPkg, elapsed)) {
                            // If user jumped directly to another app that ALSO hides A11y, keep A11y paused for it.
                            val nextSignals = topPkg?.let { config.signalsFor(it) }
                            if (topPkg != null && nextSignals != null && Signal.ACCESSIBILITY in nextSignals && elapsed < MAX_A11Y_HIDE_DURATION_MS) {
                                continue
                            }
                            log("Anti-Deteksi: keluar dari $protectedPackage (kini: ${topPkg ?: "timeout"}), memulihkan Aksesibilitas...")
                            reconcileMutex.withLock {
                                restoreAll(shell)
                            }
                            break
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stopA11yWatcher() {
        synchronized(watcherLock) {
            a11yWatcherJob?.cancel()
            a11yWatcherJob = null
        }
    }

    fun reconcileIfChanged(
        currentPackage: String?,
        protectedPackages: Set<String> = DEFAULT_PROTECTED_PACKAGES,
        signalsToHide: Set<Signal> = DEFAULT_SIGNALS_TO_HIDE,
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null
    ): Boolean {
        if (currentPackage.isNullOrBlank()) return false
        if (currentPackage == lastObservedPackage && currentPackage !in protectedPackages && !hasHiddenSignals()) {
            return false
        }
        if (currentPackage == lastObservedPackage && currentPackage in protectedPackages) {
            return false
        }
        lastObservedPackage = currentPackage
        reconcile(currentPackage, protectedPackages, signalsToHide, shell, context)
        return true
    }

    fun reconcileAsync(
        currentPackage: String?,
        context: Context? = null
    ) {
        if (currentPackage.isNullOrBlank() || currentPackage == lastObservedPackage) return
        scope.launch {
            reconcileMutex.withLock {
                val cfg = getConfig()
                if (!cfg.masterEnabled) {
                    if (hasHiddenSignals() && shellProvider().status().available) {
                        restoreAll(shellProvider())
                    }
                    lastObservedPackage = currentPackage
                    return@withLock
                }
                val isProtected = cfg.signalsFor(currentPackage) != null
                if (currentPackage == lastObservedPackage && !isProtected && !hasHiddenSignals()) {
                    return@withLock
                }
                if (currentPackage == lastObservedPackage && isProtected) {
                    return@withLock
                }
                lastObservedPackage = currentPackage
                reconcileWithConfig(currentPackage, cfg, shellProvider(), context)
            }
        }
    }

    class PrefsHidingStore(context: Context) : HidingStore {
        private val prefs: SharedPreferences =
            context.applicationContext.getSharedPreferences("hiding_originals", Context.MODE_PRIVATE)

        override fun saveOriginal(keyId: String, value: String) {
            if (!prefs.contains(keyId)) {
                prefs.edit().putString(keyId, value).apply()
            }
        }

        override fun getOriginal(keyId: String): String? = prefs.getString(keyId, null)

        override fun clearOriginal(keyId: String) {
            prefs.edit().remove(keyId).apply()
        }

        override fun getAllSavedKeys(): Set<String> = prefs.all.keys

        override fun clearAll() {
            prefs.edit().clear().apply()
        }
    }

    class PrefsHidingConfigStore(context: Context) : HidingConfigStore {
        private val prefs: SharedPreferences =
            context.applicationContext.getSharedPreferences("hiding_config", Context.MODE_PRIVATE)

        override fun load(defaultConfig: HidingConfig): HidingConfig {
            val raw = prefs.getString("config_json", null) ?: return defaultConfig
            return try {
                HidingConfig.fromJson(JSONObject(raw), defaultConfig.rules)
            } catch (_: Throwable) {
                defaultConfig
            }
        }

        override fun save(config: HidingConfig) {
            prefs.edit().putString("config_json", config.toJson().toString()).apply()
        }
    }
}
