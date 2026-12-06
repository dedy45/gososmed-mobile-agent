package com.gososmed.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

/**
 * Validation/control channel for `adb shell am broadcast` (build DEBUG saja).
 * Because the Accessibility service keeps reading the ACTIVE window, a
 * `cmd=dump` fired while Facebook or TikTok is in the foreground dumps THAT
 * app's window — real evidence that the agent reads third-party app UIs, not
 * just its own.
 *
 * P0-2 (Plan 07): di build RELEASE receiver ini MENOLAK semua broadcast
 * (`BuildConfig.DEBUG` guard) — app lain di HP tidak boleh memicu
 * dump/tap/setText diam-diam. Jalur produksi tetap lewat WSS agenthub yang
 * terikat pairing, bukan broadcast lokal.
 *
 * Usage (from adb, DEBUG build only):
 *   adb shell am broadcast -a com.gososmed.agent.CMD \
 *     --es cmd dump
 *   adb shell am broadcast -a com.gososmed.agent.CMD \
 *     --es cmd tapByText --es text "Log in"
 *   adb shell am broadcast -a com.gososmed.agent.CMD \
 *     --es cmd setText --es text "user@example.com"
 *
 * Results are written to the app INTERNAL files dir (`run-as` readable) and
 * echoed to logcat (tag "GoAgent") so validation never depends on storage
 * permissions.
 */
class AgentReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // P0-2: tanpa guard ini, siapa pun di HP bisa broadcast CMD. Debug
        // tetap lengkap untuk validasi adb (kriteria lulus P0-2: release
        // menolak, debug jalan).
        if (!BuildConfig.DEBUG) {
            Log.w("GoAgent", "CMD broadcast ditolak: build release tidak menerima broadcast lokal (P0-2)")
            return
        }
        try {
            val jsonFile = intent.getStringExtra("json_file")
            val jsonInline = intent.getStringExtra("json")
            val pending = goAsync()
            Thread {
                var cmdTag = "unknown"
                try {
                    val req = when {
                        !jsonFile.isNullOrBlank() -> JSONObject(java.io.File(jsonFile).readText(Charsets.UTF_8))
                        !jsonInline.isNullOrBlank() -> JSONObject(jsonInline.trim().removeSurrounding("'").removeSurrounding("\""))
                        else -> {
                            val cmd = intent.getStringExtra("cmd") ?: return@Thread
                            val r = JSONObject().put("cmd", cmd)
                            intent.getStringExtra("text")?.let { r.put("text", it) }
                            intent.getStringExtra("content_desc")?.let { r.put("content_desc", it) }
                            intent.getStringExtra("resource_id")?.let { r.put("resource_id", it) }
                            if (intent.hasExtra("timeout_ms")) r.put("timeout_ms", intent.getLongExtra("timeout_ms", 4000L))
                            intent.getStringExtra("package")?.let { r.put("package", it) }
                            if (intent.hasExtra("x")) r.put("x", intent.getIntExtra("x", -1))
                            if (intent.hasExtra("y")) r.put("y", intent.getIntExtra("y", -1))
                            if (intent.hasExtra("scale")) r.put("scale", intent.getStringExtra("scale")?.toDoubleOrNull() ?: 0.6)
                            if (intent.hasExtra("quality")) r.put("quality", intent.getIntExtra("quality", 75))
                            intent.getStringExtra("roi")?.let { r.put("roi", it) }
                            intent.getStringExtra("command")?.let { r.put("command", it) }
                            if (intent.hasExtra("on")) r.put("on", intent.getBooleanExtra("on", false))
                            intent.getStringExtra("url")?.let { r.put("url", it) }
                            intent.getStringExtra("filename")?.let { r.put("filename", it) }
                            intent.getStringExtra("sha256")?.let { r.put("sha256", it) }
                            if (intent.hasExtra("bytes")) r.put("bytes", intent.getLongExtra("bytes", 0L))
                            intent.getStringExtra("path")?.let { r.put("path", it) }
                            r
                        }
                    }
                    val rawCmd = req.optString("cmd", "")
                    cmdTag = when {
                        req.has("protocol_version") && rawCmd.isNotEmpty() -> "v2_$rawCmd"
                        rawCmd.isNotEmpty() -> rawCmd
                        else -> "unknown"
                    }

                    if (rawCmd !in AgentCommand.SERVICE_FREE_COMMANDS) {
                        var ready = AgentAccessibilityService.instance?.isServiceReady() == true
                        var attempts = 0
                        while (!ready && attempts < 6) {
                            Thread.sleep(500)
                            attempts++
                            ready = AgentAccessibilityService.instance?.isServiceReady() == true
                        }
                    }
                    val resp = AgentCommand.execute(req)
                    ResultStore.write(context, cmdTag, resp.toString())
                } catch (t: Throwable) {
                    Log.e("GoAgent", "Async CMD execution failed: ${t.message}", t)
                    val errJson = JSONObject().put("ok", false).put("error", "${t.javaClass.simpleName}: ${t.message}")
                    ResultStore.write(context, cmdTag, errJson.toString())
                } finally {
                    try {
                        pending.finish()
                    } catch (_: Throwable) {}
                }
            }.start()
        } catch (t: Throwable) {
            Log.e("GoAgent", "onReceive failed: ${t.message}", t)
        }
    }

    object ResultStore {
        private const val TAG = "GoAgent"

        fun write(context: Context, tag: String, value: String) {
            Log.i(TAG, "RESULT[$tag] => $value")
            try {
                val dir = context.getFilesDir()
                val f = java.io.File(dir, "agent_result.txt")
                f.writeText("$tag => $value\n")
                Log.i(TAG, "written to ${f.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "write failed: ${e.message}")
            }
            // Also mirror to external files dir (adb-pull friendly) when it
            // exists; failures here are non-fatal.
            try {
                val ext = context.getExternalFilesDir(null)
                if (ext != null) {
                    java.io.File(ext, "agent_result.txt").writeText("$tag => $value\n")
                }
            } catch (_: Exception) {
                // non-fatal
            }
        }
    }
}
