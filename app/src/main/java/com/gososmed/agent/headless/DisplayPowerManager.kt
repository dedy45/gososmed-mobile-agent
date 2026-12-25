package com.gososmed.agent.headless

import android.content.Context
import android.util.Base64
import android.util.Log
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware display power controller (`scrcpy --turn-screen-off` parity).
 *
 * Uses `DisplayManagerGlobal.requestDisplayPower` on Android 15+ and
 * `SurfaceControl.setDisplayPowerMode` on Android 8-14 via `app_process` (UID 2000).
 */
object DisplayPowerManager {

    private const val TAG = "GoAgent"
    private const val TARGET_JAR = "/data/local/tmp/display_power.jar"
    private const val LOCK_FILE = "/data/local/tmp/headless_display.lock"
    private const val LOG_FILE = "/data/local/tmp/dp.log"
    const val DEFAULT_BLOCKING_TIMEOUT_MS = 5_000L

    data class PowerResult(
        val ok: Boolean,
        val displayPower: Boolean,
        val reason: String? = null
    )

    @Volatile
    private var appContext: Context? = null

    fun ensureJarDeployed(context: Context) {
        appContext = context.applicationContext
        Thread({
            try {
                var shell = PrivilegedShellHolder.get()
                var attempts = 0
                while (!shell.status().available && attempts < 10) {
                    Thread.sleep(300L)
                    shell = PrivilegedShellHolder.get()
                    attempts++
                }
                if (shell.status().available) {
                    deployJarSync(context.applicationContext, shell)
                } else {
                    Log.w(TAG, "DisplayPowerManager ensureJarDeployed: shell not available after wait")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "DisplayPowerManager ensureJarDeployed error: ${t.message}", t)
            }
        }, "gososmed-dp-deploy").start()
    }

    private fun deployJarSync(context: Context, shell: PrivilegedShell): Boolean {
        val jarBytes = try {
            context.assets.open("display_power.jar").use { it.readBytes() }
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayPowerManager failed reading asset display_power.jar: ${t.message}")
            return false
        }

        // Strategy 1: stage via externalCacheDir (/sdcard/Android/data/<pkg>/cache),
        // which UID 2000 shell can read across Android 10-15 without /data/user/0 EACCES.
        try {
            val extDir = context.externalCacheDir
            if (extDir != null) {
                val staged = File(extDir, "display_power.jar")
                FileOutputStream(staged).use { it.write(jarBytes) }
                val cpRes = shell.exec("cp '${staged.absolutePath}' $TARGET_JAR && chmod 644 $TARGET_JAR", 5_000L)
                staged.delete()
                if (cpRes.ok) {
                    Log.i(TAG, "DisplayPowerManager deployed JAR via externalCacheDir to $TARGET_JAR")
                    return true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayPowerManager externalCacheDir deploy fallback: ${t.message}")
        }

        // Strategy 2: base64 pipe directly over ADB shell stdin (SELinux & Scoped Storage immune).
        return try {
            val b64 = Base64.encodeToString(jarBytes, Base64.NO_WRAP)
            val res = shell.exec("echo '$b64' | base64 -d > $TARGET_JAR && chmod 644 $TARGET_JAR", 5_000L)
            Log.i(TAG, "DisplayPowerManager deployed JAR via base64 to $TARGET_JAR (ok=${res.ok})")
            res.ok
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayPowerManager base64 deploy failed: ${t.message}")
            false
        }
    }

    private fun ensureJarPresentOnDevice(shell: PrivilegedShell): Boolean {
        val check = shell.exec("test -s $TARGET_JAR", 2_000L)
        if (check.ok) return true
        val ctx = appContext ?: return false
        return deployJarSync(ctx, shell)
    }

    private fun safeLogW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: RuntimeException) {}
    }

    private fun safeLogI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: RuntimeException) {}
    }

    internal fun executeDisplayPower(
        on: Boolean,
        shell: PrivilegedShell,
        ensureJarPresent: (PrivilegedShell) -> Boolean = ::ensureJarPresentOnDevice,
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
        maxWaitForShellMs: Long = 1_000L
    ): PowerResult {
        var st = shell.status()
        if (!st.available && st.paired && maxWaitForShellMs > 0L) {
            val deadline = System.currentTimeMillis() + maxWaitForShellMs
            while (!st.available && System.currentTimeMillis() < deadline) {
                sleepMs(200L)
                st = shell.status()
            }
        }
        if (!st.available) {
            val err = st.error.ifEmpty { "adb_not_connected" }
            safeLogW("DisplayPowerManager setDisplayPower: shell not available (paired=${st.paired}, err=$err)")
            return PowerResult(ok = false, displayPower = on, reason = "shell_unavailable: $err")
        }

        if (!ensureJarPresent(shell)) {
            safeLogW("DisplayPowerManager setDisplayPower: $TARGET_JAR missing and could not be deployed")
            return PowerResult(
                ok = false,
                displayPower = on,
                reason = "display_power_jar_missing: $TARGET_JAR tidak tersedia atau gagal di-deploy"
            )
        }

        if (on) {
            shell.exec("rm -f $LOCK_FILE", 2_000L)
            shell.exec("pkill -f com.gososmed.agent.headless.DisplayPower", 2_000L)
            val res = shell.exec(
                "app_process -Djava.class.path=$TARGET_JAR / com.gososmed.agent.headless.DisplayPower on",
                5_000L
            )
            val ok = res.ok && res.failure == null && res.stdout.contains("SUCCESS:")
            safeLogI("DisplayPowerManager setDisplayPower(on=true) => ok=$ok out=${res.stdout.trim()}")
            if (ok) return PowerResult(ok = true, displayPower = true)
            val reason = PrivilegedShell.formatFailureReason(res)
                ?: res.stdout.trim().take(240).ifEmpty { "missing_success_marker" }
            return PowerResult(ok = false, displayPower = true, reason = "app_process_failed: $reason")
        } else {
            shell.exec("rm -f $LOCK_FILE $LOG_FILE", 2_000L)
            shell.exec("pkill -f com.gososmed.agent.headless.DisplayPower", 2_000L)
            sleepMs(100L)
            val res = shell.exec(
                "setsid sh -c \"app_process -Djava.class.path=$TARGET_JAR / com.gososmed.agent.headless.DisplayPower off </dev/null >$LOG_FILE 2>&1 &\"",
                5_000L,
            )
            sleepMs(300L)
            val logCheck = shell.exec("cat $LOG_FILE 2>/dev/null", 2_000L)
            val verified = res.ok && res.failure == null && logCheck.stdout.contains("SUCCESS:")
            safeLogI("DisplayPowerManager setDisplayPower(on=false) => verified=$verified log=${logCheck.stdout.trim().take(180)}")
            if (verified) return PowerResult(ok = true, displayPower = false)
            val reason = PrivilegedShell.formatFailureReason(res)
                ?: logCheck.stdout.trim().take(240).ifEmpty { "missing_success_marker" }
            return PowerResult(ok = false, displayPower = false, reason = "app_process_failed: $reason")
        }
    }

    fun setDisplayPowerBlocking(
        on: Boolean,
        timeoutMs: Long = DEFAULT_BLOCKING_TIMEOUT_MS
    ): PowerResult {
        val boundedMs = timeoutMs.coerceIn(500L, 15_000L)
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<PowerResult?>(null)
        Thread({
            try {
                resultRef.set(executeDisplayPower(on, PrivilegedShellHolder.get()))
            } catch (t: Throwable) {
                safeLogW("DisplayPowerManager setDisplayPowerBlocking error: ${t.message}")
                resultRef.set(PowerResult(ok = false, displayPower = on, reason = "display_power_error: ${t.message ?: t.javaClass.simpleName}"))
            } finally {
                latch.countDown()
            }
        }, "gososmed-dp-exec").start()

        val completed = try {
            latch.await(boundedMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (completed) {
            resultRef.get() ?: PowerResult(ok = false, displayPower = on, reason = "display_power_no_result")
        } else {
            PowerResult(ok = false, displayPower = on, reason = "display_power_timeout: melewati ${boundedMs}ms")
        }
    }

    fun setDisplayPower(on: Boolean, onComplete: ((Boolean) -> Unit)? = null) {
        Thread({
            val res = try {
                executeDisplayPower(on, PrivilegedShellHolder.get())
            } catch (t: Throwable) {
                safeLogW("DisplayPowerManager setDisplayPower error: ${t.message}")
                PowerResult(ok = false, displayPower = on, reason = t.message)
            }
            onComplete?.invoke(res.ok)
        }, "gososmed-dp-exec").start()
    }
}
