# Kontrak Wire Protocol Agent APK (Protocol v1 & v2)

> **Cakupan dokumen:** Kontrak kawat publik antara **GoSosmed Mobile Agent (APK)**
> dan **WebSocket Server / MCP Hub** pada endpoint keluar `wss://<GOSOSMED_AGENT_HOST>/v1/agent/ws`.
>
> **Single Source of Truth (kode aktual):**
> - Dispatcher & daftar command: [`AgentCommand.kt`](../app/src/main/java/com/gososmed/agent/AgentCommand.kt)
> - Kontrak Protocol v2 & reason codes: [`ProtocolV2.kt`](../app/src/main/java/com/gososmed/agent/ProtocolV2.kt)
> - Handshake & koneksi WebSocket: [`AgentWsClient.kt`](../app/src/main/java/com/gososmed/agent/AgentWsClient.kt)
> - Kapabilitas perangkat: [`AgentAccessibilityService.kt`](../app/src/main/java/com/gososmed/agent/AgentAccessibilityService.kt)
> - Penjaga keamanan shell: [`PrivilegedShell.kt`](../app/src/main/java/com/gososmed/agent/privileged/PrivilegedShell.kt)
>
> Dokumen ini hanya mendefinisikan protokol sisi klien APK. Implementasi internal
> backend, database, dan dashboard web berada di repositori privat terpisah.

---

## 1. Arsitektur Transport & Dua Tingkat Eksekusi

Sejak `v0.9.0`, Shizuku **dihapus total** dan digantikan transport ADB lokal tertanam (`libadb-android` UID 2000). Terdapat dua tingkat kapabilitas di perangkat:

- `transport == "shell_adb"` → perintah **deterministik** (setara `adb shell` UID 2000).
- `transport == "accessibility"` → perintah **best-effort**, tunduk pada kebijakan Background Activity Launch (BAL) dan pembatasan OEM (MIUI/HyperOS). `am force-stop` penuh tidak tersedia di tingkat ini.
- **Cleartext Loopback (CloudPhone / Redroid `adb reverse`):** `network_security_config.xml` tetap memblokir trafik cleartext ke domain publik (`base-config cleartextTrafficPermitted="false"`), dan hanya mengizinkan `cleartextTrafficPermitted="true"` untuk `127.0.0.1` serta `localhost` (`includeSubdomains="false"`). `AgentWsClient` menyertakan `ConnectionSpec.CLEARTEXT` saat `BuildConfig.DEBUG` atau host target WS adalah `127.0.0.1`/`localhost`.

### Pemisahan Thread Eksekusi di APK

`AgentCommand.execute()` membagi eksekusi menjadi:
1. **Protocol v2 (`protocol_version: 2`)** → diproses oleh `executeV2Internal()` (stateful snapshot + `MutationGuard` + pembatalan asinkron).
2. **`SERVICE_FREE_COMMANDS` (Protocol v1)** → tidak memerlukan `AgentAccessibilityService` aktif, dijalankan di thread IO agar anti-ANR.
3. **`ASYNC_BACKGROUND_COMMANDS` (Protocol v1)** → perintah UI/media berdurasi panjang yang dijalankan di coroutine latar belakang.
4. **Perintah sinkron aksesibilitas** → dieksekusi di `executeWith(svc, ...)` menggunakan layanan aksesibilitas aktif.

---

## 2. Handshake WebSocket & Pesan Tingkat Koneksi

### 2.1 Pesan `register` (APK → Server)

Saat koneksi WebSocket terbuka, `AgentWsClient.register()` mengirimkan pesan registrasi:

```json
{
  "type": "register",
  "id": 1,
  "device_id": "<android-device-id>",
  "pairing_code": "<pairing-code>",
  "protocol_versions": [1, 2],
  "app_signature": "<sha256-signing-cert-fingerprint>",
  "is_debug_build": false,
  "adb_paired": true,
  "adb_connected": true,
  "adb_port": 5555,
  "device_info": {
    "model": "Xiaomi 2312DRA50G",
    "android_ver": "15",
    "sdk_int": 35,
    "screen": "1220x2712",
    "density": "3.0x",
    "agent_version": "1.2.25",
    "installed_platforms": ["com.instagram.android", "com.ss.android.ugc.trill"]
  }
}
```

### 2.2 Pesan `register_ack` & Heartbeat

| Pesan | Arah | Isi Utama |
|---|---|---|
| `register_ack` | Server → APK | `ok`, `error?`, `result{latest_agent_version?, apk_url?}` |
| Heartbeat | APK → Server | `cmd: "ping"` berkala untuk menjaga koneksi keluar tetap aktif |
| Telemetry Event | APK → Server | Event `stepTrajectory` saat `executeBatch` berjalan |

---

## 3. Protocol Version 1 (Legacy & Direct Commands)

### 3.1 Bentuk Amplop Pesan (v1)

Request (Server → APK):

```json
{ "id": 42, "cmd": "startApp", "package": "com.facebook.katana", "activity": ".LoginActivity" }
```

Response (APK → Server):

```json
{ "id": 42, "ok": true, "result": { "ok": false, "reason": "bal_blocked: ..." } }
```

> **Aturan penting Protocol v1:**
> - `ok` **level luar** menandakan command dikenali dan diproses dispatcher, **bukan** selalu berarti aksi UI berhasil.
> - Untuk aksi seperti `startApp`, `killApp`, `tap`, `adbPair`, `shell`, dan `copyText`/`pasteText`/`eraseText`, server wajib membaca `result.ok` serta `result.reason` (`kode: penjelasan`).
> - Untuk keandalan deterministik penuh tanpa ambiguitas envelope, gunakan **Protocol v2** (§6).

### 3.2 Daftar Command `SERVICE_FREE_COMMANDS` (Bebas AccessibilityService)

| `cmd` | Argumen | `result` Utama |
|---|---|---|
| `ping` | — | `{ "pong": true }` |
| `health` | — | Snapshot kesehatan seluruh subsistem (`a11y`, `adb`, `ws`) |
| `capabilities` | — | Lihat §5 |
| `hasPackage` | `package` | `{ "installed": true \| false }` |
| `listPackages` | `scope?` (`launcher`\|`all`\|`third_party`\|`system`), `third_party?`, `flags?` (`-3`\|`-s`) | `{ "packages": ["com.pkg..."] }` (default tanpa argumen = launcher apps; filter `-3`/`third_party`/`system`/`all` memakai `getInstalledApplications(0)` + `FLAG_SYSTEM` tanpa butuh ADB) |
| `adbPair` | `host?`, `port?`, `code?` | `{ "ok", "paired", "adb_connected", "adb_port", "reason?" }` |
| `shell` | `command`, `timeoutMs?` | `{ "ok", "exit_code", "stdout", "stderr", "transport", "reason?" }` (saat `!ok && failure == null`, `reason` diisi `"exit_code_<code>: <stdout/stderr maks 240 karakter>"`) |
| `stageMedia` | `url`, `filename?`, `sha256?`, `bytes?` | `{ "ok", "result": { "path", "uri", "bytes", "sha256" } }` |
| `cleanupMedia` | — | Fail-closed: menghapus file staging berawalan `gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, `post_*` (termasuk `.trashed-*`/`.pending-*` & `DCIM/GoSosmed`); `ok: false` bila `remaining_count > 0`, selalu menyertakan `result` lengkap (`remaining_count`, `remaining_files`, `shell_available`, `shell_error`, `errors`). |
| `scanMedia` / `addMedia` | `path`, `timeout_ms?` | `{ "ok", "path", "uri" }` |
| `setClipboard` | `text` | `{ "ok": true, "length": N }` |
| `automation_lease` | `action` (`acquire`\|`renew`\|`release`\|`status`), `ttl_ms?` (`10000..600000`, default `180000`) | `{ "active", "action", "ttl_ms?", "remaining_ms", "expires_at_ms" }` |
| `startLocalServer` | — | `{ "url": "http://<ip>:8765" }` |
| `stopLocalServer` | — | `{ "ok": true }` |
| `globalDim` | `enabled?`, `brightness?` | `{ "dimmed", "brightness", "applied_via_shell" }` |
| `setDisplayPower` | `on` | `{ "display_power", "status", "shell_available", "shell_connected", "shell_paired", "shell_uid", "shell_error", "reason?" }` (menunggu hasil maks `5s`; mengembalikan `ok: false` + `status: "failed"` + `reason` bila shell mati, `display_power.jar` hilang, atau `app_process` gagal) |
| `restartSystemUi` | — | `{ "restarted": true \| false }` |
| `displaySize` | `reset?` \| `width`, `height` \| kosong | Mengubah/mereset atau membaca `{ "current", "physical", "is_overridden" }` |
| `displayDensity` | `reset?` \| `density`/`dpi` \| kosong | Mengubah/mereset atau membaca `{ "current", "physical", "is_overridden" }` |

### 3.3 Daftar Command Berbasis Aksesibilitas (Protocol v1)

| `cmd` | Argumen | `result` Utama | Status / Catatan |
|---|---|---|---|
| `package` | — | `{ "package": "..." }` | Membaca package foreground aktif |
| `startApp` | `package`, `activity?` | `{ "ok", "package", "foreground", "transport", "reason?" }` | Verifikasi foreground aktif; `shell_adb` atau `accessibility` |
| `killApp` | `package` | `{ "ok", "mode", "force_stop", "transport" }` | `force_stop: true` hanya bila `shell_adb` tersedia |
| `wake` | — | `{ "ok": true \| false }` | Best-effort menyalakan layar |
| `annotatedScreenshot` | `scale?`, `quality?`, `roi?` | `{ "image_base64", "elements[]", "width", "height", "scale", "quality", "system_nav_top?", "roi?" }` (`elements[]` berisi `id`, `package`, `class`, `resource_id`, `text`, `bounds`, `center`, `clickable`, `editable`, `focused`; label child non-interaktif dikolaps ke parent clickable tanpa teks langsung) | **Rekomendasi utama** observasi AI (Set-of-Marks 1:1) |
| `waitForNode` | `text?`, `content_desc?`, `resource_id?`, `timeout_ms?` | `{ "found", "elapsed_ms", "current_package", "bounds?", "center?", "node?": { "text", "content_desc", "resource_id", "class_name", "node_id" } }` | Polling in-memory cepat tanpa dump XML; termasuk `CONCURRENT_READONLY_COMMANDS` |
| `clickAndWait` | `click_*`, `wait_*`, `timeout_ms?` | `{ "clicked", "settled", "elapsed_ms", "bounds?", "center?" }` | Compound action 1 round-trip (`click_res_id` mencoba `ACTION_CLICK` + climbing parent clickable sebelum fallback koordinat) |
| `nodeInspector` | `text?`, `content_desc?`, `resource_id?` | Atribut detail 1 node (`class`, `text`, `bounds`, `center`, flag) | Pengganti hemat token untuk `dump` |
| `checkSecurityChallenge` | — | `{ "detected", "challenge_type", "human_intervention_required" }` | Guard fail-closed CAPTCHA / Puzzle / 2FA / Checkpoint |
| `replaceText` | `text`, `submit?` | `{ "replaced", "submitted", "keyboard_dismissed", "submit_error?" }` | Tidak lagi mengirim `input keyevent 4` buta saat `submit=false`; `submitted` mencerminkan hasil nyata `input keyevent 66` dan `keyboard_dismissed` selalu jujur (`false`) |
| `back` / `home` / `recents` / `notify` | — | `{ "ok": true \| false }` | `GLOBAL_ACTION_*` Android |
| `volume_up` / `volume_down` / `power` / `rotate` | — | `{ "ok": true \| false }` | Kontrol tombol/orientasi via `RemoteControlManager` |
| `swipe` | `x1`/`fromX`, `y1`/`fromY`, `x2`/`toX`, `y2`/`toY`, `duration?` | `{ "ok": true \| false }` | `A→S` (ADB `input swipe` atau `dispatchGesture`) |
| `copyText` | `target.node_id?` | `{ "ok", "text" }` | Menyalin teks node ke clipboard |
| `pasteText` | `target.node_id?` | `{ "ok", "action_performed" }` | `ACTION_PASTE` dengan fallback ADB keyevent `279` |
| `eraseText` | `characters?` | `{ "ok", "erased_count" }` | Menghapus N karakter ke belakang |
| `waitForSettle` | `timeout_ms?`, `settle_ms?` | Hasil stabilitas layar (`settled`, `duration_ms`, `tree_hash`) | Sinkronisasi animasi lokal |
| `executeBatch` | `steps[]`, `timeout_total_ms?` | `BatchResult` (`status`, langkah, `reason_code?`) | Eksekusi batch berantai di perangkat |
| `dump` *(Legacy)* | — | `{ "xml", "package" }` | **Deprecated** untuk alur AI baru; pertahankan hanya untuk kompatibilitas mundur |
| `dumpWindows` *(Legacy)* | — | `{ "windows[]", "activePackage" }` | **Deprecated**; gunakan `observe` (v2) |
| `screenshot` *(Legacy)* | `scale?`, `format?`, `quality?` | `{ "format", "data" }` | **Deprecated**; gunakan `annotatedScreenshot` atau `observe`. Bila `AgentAccessibilityService.instance == null` namun ADB shell aktif, otomatis fallback ke `screencap -p \| base64` (bukan `a11y_disabled`). |
| `tap` / `tapByText` / `tapFirstClickable` / `setText` *(Legacy)* | Koordinat / `text` | `{ "ok": true \| false, "bounds?", "center?" }` (`tapByText` mencocokkan `text`, `content_desc`, dan `viewIdResourceName`, clamp di atas nav bar, dan mengembalikan `bounds` + `center`) | **Deprecated** untuk kartu baru; gunakan `resolve` + `actNode`/`actAndVerify` (v2) |

### 3.4 Batas Keamanan `shell` (`PrivilegedShell`)

Eksekusi `shell` berjalan sebagai UID 2000 (`shell`, bukan root) dan divalidasi oleh `PrivilegedShell.validateCommand()` menggunakan **model denylist + deteksi pola berbahaya**:

1. **`BLOCKED_BINARIES`**: memblokir biner destruktif sebelum dijalankan, antara lain:
   - Daya/reboot: `reboot`, `poweroff`, `halt`
   - Disk/partisi/format: `dd`, `fdisk`, `gdisk`, `sgdisk`, `parted`, `mkfs*`, `mke2fs`, `newfs_msdos`, `mkswap`, `wipe`, `secdiscard`, `tune2fs`, `resize2fs`
   - Firmware/verity: `fastboot`, `remount`, `disable-verity`, `enable-verity`, `set-verity-state`, `update_engine`, `update_engine_client`
   - Kernel module: `insmod`, `rmmod`, `modprobe`
   - Root/eskalasi hak: `su`, `magisk`, `daemonsu`, `run-as`
2. **`BLOCKED_PATTERNS`**: memblokir pola `sys.powerctl` dan `rm -r` terhadap path akar/sistem (`/`, `/data`, `/system`, `/vendor`, `/product`, `/sdcard`).
3. Perintah yang diblokir ditolak dengan `reason = "blocked: ..."` dan `exit_code = -1`.
4. `timeoutMs` default `15000`, dibatasi `1000..60000`.
5. `stdout` dan `stderr` pada stream `shell:` ADB digabung ke `stdout` (`stderr` kosong `""`); `exit_code` diekstrak dari penanda internal.

### 3.5 Semantik `adbPair`

- Dengan `host` + `port` + `code` → menjalankan pairing TLS + SPAKE2 (default `host = "127.0.0.1"`).
- Tanpa argumen → melaporkan status pairing & koneksi saat ini (`paired`, `adb_connected`, `adb_port`).
- **`result.ok = true` berarti pairing berhasil dan kunci tersimpan**, bukan jaminan sesi `adb_connected` sudah aktif seketika (koneksi sesi berjalan asinkron di belakang). Klien harus membaca `adb_connected` secara terpisah.

---

## 4. Daftar Kode `reason` Protocol v1

### 4.1 Kode ADB Lokal

| Kode | Arti |
|---|---|
| `adb_not_paired` | Belum pernah pairing / kunci RSA belum diotorisasi |
| `adb_pair_failed` | Kode pairing salah, kedaluwarsa, atau pairing ditolak |
| `adb_auth_failed` | Kunci RSA ditolak oleh `adbd` lokal |
| `adb_disconnected` | Sesi pernah ada tetapi kini terputus |
| `adb_port_unknown` | Port Wireless Debugging belum ditemukan otomatis |
| `adb_disabled` | Debug nirkabel sedang mati di perangkat |

### 4.2 Kode Eksekusi Lainnya

| Kode | Arti |
|---|---|
| `a11y_paused_by_hiding` | Layanan Aksesibilitas GoSosmed sedang dijeda sementara oleh **Anti-Deteksi Per-App** (bukan dimatikan manual oleh pengguna) |
| `a11y_dead` | Service terdaftar aktif di OS tetapi prosesnya mati (perlu toggle Off/On) |
| `a11y_disabled` | Layanan Aksesibilitas belum diaktifkan di Setelan Android |
| `not_installed` | Paket aplikasi target tidak terpasang |
| `bal_blocked` | Launch dari latar belakang diblokir OS (izin overlay/ADB belum siap) |
| `launch_not_foreground` | Intent launch terkirim namun aplikasi tidak menjadi foreground dalam batas tunggu |
| `launch_rejected` | Sistem menolak permintaan launch |
| `blocked` | Perintah shell ditolak oleh `PrivilegedShell` (`BLOCKED_BINARIES` / `BLOCKED_PATTERNS`) |

---

## 5. `capabilities` — Snapshot Kesiapan Perangkat

Hasil command `capabilities` (dan `capabilitiesSnapshot` ketika Aksesibilitas belum aktif):

```json
{
  "protocol_versions": [1, 2],
  "agent_version": "1.2.25",
  "api_level": 35,
  "manufacturer": "Xiaomi",
  "model": "2312DRA50G",
  "a11y_enabled": true,
  "a11y_ready": true,
  "a11y_blocked": false,
  "can_draw_overlay": true,
  "overlay_attached": true,
  "transport_tier": "shell_adb",
  "last_launch_transport": "shell_adb",
  "adb_paired": true,
  "adb_connected": true,
  "adb_port": 5555,
  "adb_uid": 2000,
  "adb_error": "",
  "can_shell": true,
  "can_launch_app": true,
  "can_force_stop": true,
  "can_inject_input": true,
  "can_screenshot": true,
  "battery_unrestricted": true,
  "screen_interactive": true,
  "a11y_paused_by_hiding": false,
  "hiding_has_saved_keys": false,
  "hiding_last_error": ""
}
```

- `adb_uid`: `2000` = hak `shell` (normal), `0` = root (mis. teramati pada CloudPhone `V08` Android 16), `-1` = belum terhubung atau hasil `probeUid()` gagal parse/exception (tidak lagi fallback diam-diam ke `2000`).
- `a11y_enabled` vs `a11y_ready`: `a11y_enabled` menandakan layanan aktif di konfigurasi OS; `a11y_ready` menandakan instance service terikat dan siap membaca window saat ini.
- Disarankan TTL cache singkat (maks 60 detik) di sisi pemanggil karena sesi Wireless ADB mati saat perangkat reboot.

---

## 6. Protocol Version 2 — Deterministic Android Portal

Protocol Version 2 mengatasi non-determinisme v1 dengan request/response envelope tunggal, `snapshot_id`, `tree_hash`, `MutationGuard`, dan `ScreenTransitionVerifier`.

### 6.1 Request & Response Envelope Schema (v2)

Request (Server → APK):

```json
{
  "protocol_version": 2,
  "request_id": "req-uuid-or-ulid",
  "cmd": "observe",
  "deadline_ms": 10000,
  "args": {}
}
```

Response sukses (`ok: true`):

```json
{
  "protocol_version": 2,
  "request_id": "req-uuid-or-ulid",
  "ok": true,
  "retryable": false,
  "result": {},
  "timing": {
    "started_at_ms": 1728000000000,
    "completed_at_ms": 1728000000150,
    "duration_ms": 150
  }
}
```

Response gagal (`ok: false`):

```json
{
  "protocol_version": 2,
  "request_id": "req-uuid-or-ulid",
  "ok": false,
  "reason_code": "ambiguous",
  "retryable": false,
  "result": {},
  "timing": {
    "started_at_ms": 1728000000000,
    "completed_at_ms": 1728000000020,
    "duration_ms": 20
  }
}
```

**Invarian Envelope (`ProtocolV2.Response`):**
1. Top-level `ok` adalah kebenaran final (*ground truth*).
2. `reason_code` wajib ada saat `ok == false`, dan wajib `null`/tidak disertakan saat `ok == true`.
3. Jika `result` memiliki field `ok`, nilainya tidak boleh bertentangan dengan top-level `ok`.
4. `request_id` wajib tidak kosong pada Protocol v2 (penolakan: `action_rejected`).
5. Versi di luar `1..2` ditolak seketika dengan `reason_code: "protocol_mismatch"`.

### 6.2 Daftar Command Protocol Version 2 (`ProtocolV2.Commands` + `setDisplayPower`)

| Command | Argumen Utama | Hasil Utama (`result`) | Deskripsi |
|---|---|---|---|
| `observe` | `include_nodes`, `include_image`, `max_width`, `format`, `quality`, `scale` | `snapshot_id`, `display`, `foreground`, `tree_hash`, `screen_fingerprint`, `nodes[]`, `image?` | Mengambil snapshot multi-window terpadu, hash integritas, dan frame biner opsional |
| `resolve` | `snapshot_id?`, `selector`, `nodes?` | `resolve_result` (`candidates[]`, `selected_node`, `is_ambiguous`) | Menilai kandidat node dengan proteksi ambiguitas (*zero ambiguous taps*) |
| `actNode` | `snapshot_id`, `selector`, `action`, `action_args?`, `postcondition?`, `operation_id?`, `is_submit?` | Status aksi, `verified`, `before/after` | Eksekusi aksi deterministik pada node teresolusi dengan verifikasi `tree_hash` |
| `actAndVerify` | Sama seperti `actNode` | Sama seperti `actNode` (`require_screen_change = true`) | Eksekusi aksi dan wajib membuktikan layar berubah setelah settle |
| `scrollUntilVisible` | `selector`, `max_scrolls?`, `direction?` | Hasil scroll dan status elemen terlihat | Menggulir layar berulang hingga target terlihat di viewport aman |
| `waitForNode` | `selector`, `timeout_ms?`, `poll_interval_ms?` | `found`, `node` (`non_authoritative?` untuk Toast) | Polling in-memory dengan interval ter-clamp (`50..200 ms`) |
| `waitForScreen` | `expected_package?`, `postcondition?`, `require_screen_change?`, `timeout_ms?`, `poll_interval_ms?` | `settled`, `snapshot?` | Menunggu transisi aplikasi/layar stabil |
| `executeBatch` | `steps[]`, `timeout_total_ms?` | `BatchResult` (`status`, hasil per langkah) | Menjalankan serangkaian aksi deterministik berantai dan mengirim event `stepTrajectory` |
| `cancelAction` | `target_request_id` | `{ "cancelled": true \| false }` | Membatalkan aksi v2 yang sedang berjalan di `CommandCancellationRegistry` |
| `startDebugFrames` | `fps?`, `format?`, `quality?`, `scale?` | `{ "status": "started", "queue_stats" }` | Memulai sesi frame debug antrean terbatas |
| `stopDebugFrames` | — | `{ "status": "stopped", "queue_stats" }` | Menghentikan sesi frame debug |
| `setDisplayPower` | `on` | `{ "display_power": true \| false }` | Mengontrol daya layar headless melalui `DisplayPowerManager` (terdaftar di `ProtocolV2.Commands.ALL` dan didukung di v1 & v2) |
| `setClipboard`, `copyText`, `pasteText`, `eraseText`, `scanMedia`, `addMedia`, `waitForSettle` | Mengikuti argumen v1 (`node_id?`, `text`, `characters`, `path`, `timeout_ms?`, `settle_ms?`) | Envelope Protocol v2 kanonik (`ok`, `reason_code?`, `result`, `timing`) | Terhubung penuh di `executeV2Internal` (Protocol v2) maupun jalur Protocol v1 (§3.2–§3.3) |

### 6.3 Daftar 19 Canonical Reason Codes (`ProtocolV2.ReasonCodes.ALL`)

| Kode `reason_code` | Keterangan |
|---|---|
| `no_node` | Tidak ditemukan node yang cocok dengan selektor pada snapshot aktif |
| `ambiguous` | Dua atau lebih kandidat node memiliki skor terlalu dekat (mencegah salah ketuk) |
| `invalid_bounds` | Bounding box node target kosong (`0x0`), negatif, atau di luar layar |
| `stale_snapshot` | `snapshot_id` tidak ditemukan, kedaluwarsa (>30 detik), atau `tree_hash` layar sudah berubah |
| `wrong_package` | Foreground package berbeda dari `expected_package` yang diminta |
| `unstable_tree` | Hierarki pohon aksesibilitas terus berubah di tengah pembacaan |
| `action_not_supported` | Command atau aksi node tidak didukung (misal command v2 tidak dikenal atau node non-editable) |
| `action_rejected` | Sistem UI menolak `performAction()` atau `request_id` kosong pada Protocol v2 |
| `gesture_cancelled` | Injeksi gestur dibatalkan oleh `WindowManager` / sistem |
| `screen_not_changed` | Aksi dijalankan tetapi tampilan dan `screen_fingerprint` tidak berubah setelah settle |
| `unexpected_screen` | Layar berpindah ke paket atau dialog yang tidak diharapkan |
| `blocked_dialog` | Interaksi terhalang dialog sistem OS, izin runtime, atau overlay keamanan |
| `timeout` | Batas waktu operasi (`timeout_ms` / `deadline_ms`) terlampaui |
| `cancelled` | Operasi dibatalkan secara eksplisit melalui `cancelAction` |
| `device_busy` | Lock mutasi aktif, `request_id` duplikat in-flight, atau layanan aksesibilitas belum siap |
| `submit_barrier` | Aksi submit ber-`operation_id` / `idempotency_key` sama ditolak untuk mencegah eksekusi ganda |
| `screenshot_failed` | Pengambilan bitmap screenshot gagal pada tingkat sistem |
| `protocol_mismatch` | `protocol_version` di luar rentang yang didukung (`1..2`) |
| `batch_step_failed` | Salah satu langkah di dalam `executeBatch` gagal memenuhi kondisi |

### 6.4 SnapshotRegistry, MutationGuard & Submit Barrier

1. **`SnapshotRegistry`**: cache memori LRU berkapasitas 5 snapshot dengan TTL 30 detik. Setiap `observe` mendaftarkan snapshot baru dan `tree_hash`.
2. **`MutationGuard` & Submit Barrier**:
   - Hanya satu aksi mutasi (`actNode` / `actAndVerify`) aktif per perangkat pada satu waktu; permintaan konkuren ditolak dengan `device_busy`.
   - Permintaan dengan `is_submit: true` dan `operation_id` / `idempotency_key` dicatat selama TTL 10 menit; replay ditolak dengan `submit_barrier`.

### 6.5 Catatan Sinkronisasi Dual-Repo Protocol v2 (`Go` ↔ `APK`)

Kontrak kawat Protocol v2 pada kode APK belum diubah sepihak pada `v1.2.25`. Sebelum mengunci perubahan v2 lintas repo (`gososmed-dev/internal/agenthub` dan `gososmed-mobile-agent`), koordinasikan tabel kompatibilitas dua arah berikut:

| Area Schema | Field Sisi Go (`agenthub`) | Field Sisi APK Saat Ini | Strategi Transisi Kompatibel Dua Arah |
|---|---|---|---|
| `observe` args | `include_screenshot` (bool) & `screenshot{}` (objek nested) | `include_image` (bool), alias `screenshot` (bool), plus field datar `image_format`/`format`, `image_quality`/`quality`, `image_scale`/`scale`, `max_width` | Terima kedua alias (`include_screenshot` dan `include_image`, objek `screenshot{}` dan field datar) lalu tolak jika nilainya saling bertentangan |
| `SelectorQuery` / `TargetSelector` | `view_id`, `content_desc` | `resource_id`, `content_description` | Parse kedua pasangan alias saat transisi (`resource_id` \| `view_id`, `content_description` \| `content_desc`) dengan aturan konflik eksplisit |
| `actNode` / `actAndVerify` args | `target`, `action_type` (string), `postcondition` | `selector`, `action` (int `AccessibilityNodeInfo.ACTION_*`), `postcondition` | Petakan `target` ↔ `selector`, dukung `action_type` string maupun `action` int kanonik, dan selaraskan skema `postcondition` sebelum menghapus alias lama |

Selama masa transisi, kedua sisi wajib menerima alias Go maupun APK agar rollout antara backend dan perangkat pengguna tidak memutus sesi aktif.

---

## 7. Protokol Frame Biner (Two-Message JPEG) & Remote Control Lokal

1. **Two-Message JPEG Protocol (`observe` dengan `include_image: true` / `startDebugFrames`)**:
   - **Format:** `jpeg` (standar `max_width = 480`, `quality = 75`, rentang `30..95`) atau `png`. Format `webp` ditolak eksplisit.
   - **Pesan 1 (Text JSON `frame_meta`):** berisi `type: "frame_meta"`, `session_id`, `binary_message_id`, `frame_seq`, `format`, `width`, `height`, `source_width`, `source_height`, `source_scale`, `quality`, `byte_length`, `timestamp_ms`.
   - **Pesan 2 (Binary Frame):** byte mentah JPEG/PNG murni tanpa header magic byte tambahan.
   - **Flow control:** `ack_frame` dengan batas 1-in-flight (`FrameFlow`, timeout auto-unblock 2000 ms, kebijakan *drop-newest*). Korelasi mencocokkan `binary_message_id` lebih dulu (mismatch eksplisit ditolak), lalu `id`, dan fallback `frame_seq` bila `binary_message_id` kosong (berlaku untuk `LiveFrameSession` maupun `debugFrameQueue`).
2. **Protokol Remote Control Lokal (`LocalWebServer`, port `8765`/`8766`)**:
   - Melayani web viewer (`tools/browser-viewer/` & `assets/html/`) di LAN Wi-Fi dengan proteksi PIN 6-digit, cookie 192-bit `HttpOnly`, validasi `Origin`, thread pool terbatas, dan *path confinement* penyimpanan publik (detail di [SECURITY.md](SECURITY.md)).
