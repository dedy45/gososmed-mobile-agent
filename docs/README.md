# Portal Dokumentasi Resmi GoSosmed Mobile Agent

Selamat datang di pusat dokumentasi resmi dan pusat transparansi (*Trust Center*) **GoSosmed Mobile Agent** (*BYOD Local Device Bridge*).

Aplikasi ini adalah jembatan otomasi perangkat Android berbasis Kotlin murni yang berjalan langsung di ponsel pengguna, menghubungkan perangkat secara *outbound* (keluar) melalui koneksi WebSocket TLS aman ke backend GoSosmed, dan mengeksekusi otomasi UI secara deterministik.

---

## 🛡️ Kebijakan Transparansi & Kepercayaan Publik (Trust Center)

Aplikasi ini meminta izin tingkat tinggi di sistem operasi Android, terutama **Aksesibilitas (`AccessibilityService`)** dan **Transport Shell ADB Lokal (UID 2000)**. Kami meyakini bahwa meminta kepercayaan sebesar itu pada perangkat pribadi pengguna menuntut keterbukaan kode sumber 100% tanpa kompromi:

1. **Kode Sumber Terbuka Penuh (Apache-2.0)**: Seluruh baris kode pada repositori ini dapat diaudit secara bebas oleh pengguna, tim keamanan, maupun peneliti independen.
2. **Nol Pelacak & Nol Iklan Pihak Ketiga**: Aplikasi ini **100% bebas dari SDK periklanan (AdMob), pelacak perilaku (Google Analytics/AppsFlyer), maupun library crash reporting komersial**. Privasi ponsel dan akun media sosial Anda sepenuhnya terlindungi.
3. **Nol Library Native Pihak Ketiga Tidak Teraudit untuk Video**: Encoding video hardware mengandalkan chip silikon hardware Android bawaan (`android.media.MediaCodec`) tanpa bundling binary `.so` ffmpeg/scrcpy. (Dependensi `conscrypt-android` hanya dipakai untuk TLS 1.3 pairing ADB standar Android.)
4. **Redaksi Sandi & Isolasi Galeri**: Seluruh node input berstatus `isPassword == true` otomatis diredaksi menjadi `[REDACTED]`. Penghapusan media (`cleanupMedia`) dibatasi ketat pada berkas staging berawalan `gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, dan `post_*` (termasuk varian `.trashed-*`/`.pending-*` dan direktori `DCIM/GoSosmed`) dengan verifikasi pasca-hapus *fail-closed* — foto dan video pribadi pengguna (`IMG_*`, `VID_*`, WhatsApp) tidak pernah disentuh.
5. **Pemisahan Batas Sistem (Boundary Discipline)**: Repositori ini hanya berisi aplikasi klien Android. Kode backend, dashboard web, dan basis data dikelola di repositori privat terpisah. Dokumen perencanaan kerja lokal, skema internal backend, dan log audit diabaikan oleh `.gitignore` dan tidak dipublikasikan ke repositori ini.

---

## 🧰 Katalog Lengkap Tools & Kapabilitas APK (Keterbukaan Jujur)

Berikut adalah daftar kapabilitas dan perintah aktual yang terimplementasi pada `AgentCommand.kt` dan `ProtocolV2.kt`, beserta izin yang dibutuhkan dan batasan keamanannya:

### 1. Otomasi Deterministik & Pemeriksaan Layar (Protocol v2)

| Tool / Perintah | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `observe` | Aksesibilitas | Mengumpulkan pohon elemen hierarki multi-window, orientasi, metrik layar, `tree_hash`, `screen_fingerprint`, dan tangkapan layar terkuantisasi (JPEG/PNG). | Tidak dapat membaca konten jendela `FLAG_SECURE`; kolom kata sandi otomatis diredaksi `[REDACTED]`. |
| `resolve` | Tidak butuh | Menilai kandidat elemen UI secara deterministik berdasarkan selektor teks, `resource_id`, `content_desc`, dan relasi spasial. | Berhenti aman (`ambiguous`) bila kandidat memiliki skor terlalu dekat (*zero ambiguous taps*). |
| `actNode` / `actAndVerify` | Aksesibilitas | Mengeksekusi aksi native (`ACTION_CLICK`, `ACTION_SET_TEXT`, dll.) atau fallback gestur pada node teresolusi, lalu memverifikasi transisi layar (`settle`). | Wajib menyertakan `snapshot_id` aktif (TTL 30 detik), memvalidasi `tree_hash`, dan dijaga `MutationGuard` + `submit_barrier`. |
| `scrollUntilVisible` | Aksesibilitas | Menggulir layar berulang secara lokal hingga node target muncul di viewport aman. | Dibatasi `max_scrolls` dan `deadline_ms`. |
| `waitForNode` / `waitForScreen` | Aksesibilitas | Menunggu kemunculan node atau stabilitas transisi layar secara in-memory (polling adaptif 50–200 ms). | Dibatasi `timeout_ms` dan `deadline_ms`, dapat dibatalkan kapan saja via `cancelAction`. |
| `executeBatch` | Aksesibilitas | Menjalankan serangkaian langkah otomasi berurutan di perangkat secara deterministik dengan telemetri `stepTrajectory`. | Berhenti aman pada langkah gagal (`batch_step_failed`) dan tunduk batas `timeout_total_ms`. |
| `cancelAction` | Tidak butuh | Membatalkan aksi asinkron Protocol v2 yang sedang berjalan di memori seketika. | Hanya membatalkan `target_request_id` yang sedang terdaftar di `CommandCancellationRegistry`. |
| `startDebugFrames` / `stopDebugFrames` | Aksesibilitas | Mengaktifkan atau menghentikan antrean frame debug berpasangan (`frame_meta` JSON + binary JPEG murni). | Antrean memori terbatas (*drop-newest* / 1-in-flight `FrameFlow`), nol penulisan ke disk, format WebP ditolak. |

### 2. Observasi AI Vision & Aksi Cepat (Protocol v1)

| Tool / Perintah | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `annotatedScreenshot` | Aksesibilitas | Mengambil tangkapan layar dengan kotak Set-of-Marks bernomor `[1]`, `[2]` + JSON elemen interaktif (`package`, `resource_id`, `clickable`, `editable`, `focused`, `system_nav_top`), mendukung pemotongan `roi`. | Skala koordinat memakai `PhysicalDisplayMetrics.getRealSize()` (`maximumWindowMetrics.bounds` pada API 30+); label child non-interaktif dikolaps ke parent clickable; bitmap di-recycle di blok `finally`. |
| `clickAndWait` | Aksesibilitas | Mengetuk elemen target (`click_res_id` mencoba `ACTION_CLICK` + climbing parent clickable terlebih dahulu) lalu menunggu kondisi transisi layar dalam satu siklus memori perangkat. | Menghindari loop polling berulang lintas jaringan. |
| `waitForNode` / `waitForSettle` | Aksesibilitas | Menunggu kemunculan elemen atau redanya animasi UI langsung di memori perangkat; `waitForNode` v1 menyertakan `current_package` dan `node` lengkap. | Dibatasi timeout eksplisit. |
| `nodeInspector` | Aksesibilitas | Mengambil atribut lengkap satu node (`class`, `text`, `content_desc`, `resource_id`, `bounds`, `center`, flag interaktif) tanpa dump XML penuh. | Kolom sandi otomatis diredaksi; hanya mengembalikan 1 node tercocok. |
| `checkSecurityChallenge` | Aksesibilitas | Mendeteksi dialog CAPTCHA, Puzzle Slide, 2FA, atau Checkpoint akun di memori perangkat. | Mengembalikan sinyal `human_intervention_required: true` agar otomasi berhenti (*fail-closed*). |
| `dump` / `dumpWindows` / `screenshot` / `package` | Aksesibilitas (+ADB fallback untuk `screenshot`) | Perintah observasi legacy v1 untuk kompatibilitas mundur (XML uiautomator, daftar window, tangkapan layar base64, paket foreground). `screenshot` otomatis fallback ke `screencap -p \| base64` bila A11y mati dan ADB aktif. | `dump` dan `screenshot` berstatus deprecated untuk alur AI baru; gunakan `observe` atau `annotatedScreenshot`. |

### 3. Navigasi Sistem, Gestur & Input Teks

| Tool / Perintah | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `back` / `home` / `recents` / `notify` | Aksesibilitas | Menekan tombol sistem Android (`GLOBAL_ACTION_BACK`, `HOME`, `RECENTS`, `NOTIFICATIONS`). | Standar navigasi global OS Android. |
| `tap` / `tapByText` / `tapFirstClickable` / `swipe` | ADB / Aksesibilitas | Mengetuk koordinat/elemen atau menggeser layar `(x1, y1) -> (x2, y2)`. | Mengutamakan `input` ADB UID 2000 bila aktif, fallback ke `dispatchGesture()` aksesibilitas. |
| `setText` / `replaceText` | Aksesibilitas (+ADB opsional) | Mengisi teks ke kolom input aktif; `replaceText` membersihkan kolom dan mengirim `KEYCODE_ENTER` bila `submit: true`. Saat `submit: false`, tidak mengirim `keyevent BACK` buta (`keyboard_dismissed: false`). | Hanya berjalan pada node input yang valid/fokus; `submitted` mencerminkan hasil eksekusi nyata. |
| `setClipboard` / `copyText` / `pasteText` / `eraseText` | Clipboard / Aksesibilitas | Mengelola clipboard sistem, menyalin/menempel teks pada node target, atau menghapus $N$ karakter ke belakang. | `setClipboard` berjalan *service-free*; `pasteText` memakai `ACTION_PASTE` dengan fallback keyevent `279`. |
| `volume_up` / `volume_down` / `power` / `rotate` | Aksesibilitas / Remote Control | Mengontrol volume, tombol daya, dan rotasi layar. | Dieksekusi melalui `RemoteControlManager`. |
| `wake` | WakeLock / ADB | Menyalakan layar saat padam untuk kesiapan sesi otomasi. | Menggunakan wakelock resmi bertenggang atau `input keyevent` ADB; tidak dapat membuka kunci PIN/pola pengguna. |

### 4. Siklus Hidup Aplikasi, Media & Kontrol Layar

| Tool / Perintah | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `startApp` / `killApp` | Package / Overlay / ADB | Membuka aplikasi target (dengan verifikasi foreground) atau menghentikan proses aplikasi. | `startApp` memakai overlay 1×1 untuk pengecualian BAL Android 10+ bila tanpa ADB; `am force-stop` penuh hanya aktif bila ADB UID 2000 terhubung. |
| `hasPackage` / `listPackages` | Package Visibility | Memeriksa ketersediaan paket atau daftar aplikasi terpasang (*service-free*); `listPackages` mendukung `scope` (`launcher`\|`all`\|`third_party`\|`system`), `third_party`, dan `flags` (`-3`\|`-s`) via `getInstalledApplications(0)`. | Default tanpa argumen hanya membaca launcher apps; filter `-3`/`third_party` bekerja tanpa ADB. |
| `stageMedia` / `scanMedia` / `addMedia` / `cleanupMedia` | Internet / Storage | Mengunduh aset media ke galeri (`MediaStore`) dengan deduplikasi pra-staging, memicu `MediaScanner`, dan membersihkan berkas staging sementara secara *fail-closed*. | `stageMedia` memvalidasi checksum SHA-256 & byte length serta mencegah duplikat ` (1).mp4`; `cleanupMedia` **hanya** menghapus awalan `gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, `post_*` dan melapor `ok: false` bila ada sisa berkas. |
| `globalDim` / `setDisplayPower` / `displaySize` / `displayDensity` / `restartSystemUi` | Shell ADB (UID 2000) | Mengatur kecerahan redup (1%), daya tampilan headless, ukuran/DPI layar (`wm`), atau me-restart `SystemUI`. | Berjalan *service-free*; membutuhkan sesi ADB lokal aktif untuk perubahan level sistem. |

### 5. Remote Live Streaming & Web Viewer Lokal (`LocalWebServer`)

| Tool / Fitur | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `startLocalServer` / `stopLocalServer` | Internet Lokal (Wi-Fi) | Menyalakan atau menghentikan server HTTP/WS lokal (`8765`) dan HTTPS/WSS WebCodecs (`8766`) di LAN Wi-Fi. | **Default OFF**. Hanya aktif saat toggle Remote dinyalakan + Aksesibilitas & Wireless Debugging aktif. |
| **MediaCodec H.264 / HEVC (30–60 FPS)** | MediaProjection | Streaming layar hardware zero-copy Surface dengan eliminasi jeda reordering (`SpsFix`). | Memerlukan persetujuan dialog sistem `MediaProjection` dari pengguna. Dilindungi PIN 6 digit acak, cookie 192-bit `HttpOnly`, validasi `Origin`, batas 4 klien WS, dan *path confinement* penyimpanan publik (`/sdcard`, `/storage/emulated`). |

### 6. Transport Shell ADB Mandiri (UID 2000) & Diagnostik

| Tool / Perintah | Izin Sistem | Deskripsi Fungsi | Batasan & Keamanan |
|---|---|---|---|
| `ping` / `health` / `capabilities` | Tidak butuh (*service-free*) | Mengecek koneksi hidup, kesehatan subsistem, dan kapabilitas runtime perangkat (`protocol_versions: [1, 2]`). | Tidak memerlukan `AccessibilityService` aktif agar status perangkat tetap terpantau jujur. |
| `adbPair` | Wi-Fi Multicast | Memulai atau memeriksa status pairing ADB nirkabel lokal (`127.0.0.1`) memakai TLS + SPAKE2 (`libadb-android`). | Berjalan lokal di loopback HP tanpa aplikasi pihak ketiga (Shizuku sudah dihapus sejak v0.9.0). |
| `shell` | Shell ADB (UID 2000) | Menjalankan perintah shell Android dengan hak `shell` (UID 2000). | **Penjaga Keamanan (`PrivilegedShell`)**: Memblokir biner destruktif di `BLOCKED_BINARIES` (`reboot`, `poweroff`, `halt`, `dd`, `mkfs*`, `fastboot`, `insmod`, `su`, `magisk`, `run-as`, dll.) serta pola berbahaya `BLOCKED_PATTERNS` (`sys.powerctl`, `rm -r` pada `/`, `/data`, `/system`, `/sdcard`, dll.). Tidak pernah berjalan sebagai root. |

### 7. Panduan Developer Dinamis & Anti-Deteksi Per-App (`v1.2.24+`)

| Fitur | Komponen | Deskripsi Fungsi | Batasan Jujur |
|---|---|---|---|
| **Panduan Opsi Pengembang Dinamis** | `DeveloperOptionsGuide.kt` | Memindai `Build.MANUFACTURER`, `Build.BRAND`, `Build.MODEL`, versi Android, dan properti sistem (`HyperOS`, `MIUI`, `One UI`, `ColorOS`, `Realme UI`, `OxygenOS`, `FuntouchOS/OriginOS`, `EMUI`, `MagicOS`, `HiOS/XOS`, `ZenUI/ROG UI`, serta fallback Android generik) lalu membuka `ACTION_DEVICE_INFO_SETTINGS`. | Android melarang aplikasi menyalakan `DEVELOPMENT_SETTINGS_ENABLED` diam-diam tanpa akses ADB/root yang sudah aktif. |
| **Anti-Deteksi Per-App** | `DynamicHidingManager.kt`, `HidingUiController.kt`, `HidingModels.kt` | Menyembunyikan sementara 4 sinyal (`DEVELOPER_OPTIONS`, `USB_DEBUGGING`, `WIRELESS_DEBUGGING`, dan `ACCESSIBILITY` dengan ADB foreground watcher + timeout aman 10 menit) untuk daftar aplikasi pilihan pengguna, lengkap dengan self-healing `hiding_originals` dan cooldown error 5 menit. | Tidak menembus Play Integrity, deteksi root/bootloader, maupun pemindaian nama paket. Membutuhkan izin `WRITE_SECURE_SETTINGS` via ADB aktif. |

---

## 🗺️ Peta Dokumentasi Publik

Dokumentasi publik repositori ini disusun terstruktur agar mudah diaudit oleh pengguna, developer, maupun peneliti keamanan:

### 1. Panduan Pengguna & Operasional
- **[SETUP-3-LANGKAH.md](SETUP-3-LANGKAH.md)**: Panduan 3 langkah mengaktifkan izin Aksesibilitas, izin Overlay (*Display over other apps*), dan pairing ADB nirkabel lokal.
- **[PAIRING-FLOW.md](PAIRING-FLOW.md)**: Alur pairing HP ke server GoSosmed (`gososmed://pair` / kode 8-karakter) serta pairing ADB lokal via notifikasi.

### 2. Keamanan, Arsitektur & Spesifikasi Protokol
- **[SECURITY.md](SECURITY.md)**: *Threat model* server lokal (`LocalWebServer`), prinsip Kerckhoffs, autentikasi PIN 6-digit, validasi `Origin`, dan *path confinement*.
- **[AGENT-COMMAND-CONTRACT.md](AGENT-COMMAND-CONTRACT.md)**: Kontrak kawat publik komunikasi WebSocket antara agent APK dan server (handshake `register`, `capabilities`, Protocol v1 & v2, 19 `reason_code`, dan Two-Message JPEG protocol).
- **[TRANSPORT-ADB-LOKAL.md](TRANSPORT-ADB-LOKAL.md)**: Arsitektur transport ADB lokal tertanam (UID 2000) tanpa aplikasi pihak ketiga.

### 3. Panduan Pengembang, Integrasi AI & Referensi Sejarah
- **[TOOLCHAIN-LOKAL.md](TOOLCHAIN-LOKAL.md)**: Spesifikasi toolchain resmi (JDK 17, Gradle 8.9, Android SDK 34) agar build lokal identik dengan GitHub Actions CI.
- **[F0-LIBRARY-VALIDATION.md](F0-LIBRARY-VALIDATION.md)**: Catatan evaluasi dan bukti pemilihan library `libadb-android`.
- **[SHIZUKU-TRANSPORT.md](SHIZUKU-TRANSPORT.md)**: Arsip sejarah desain v0.8.0 sebelum Shizuku dihapus total pada v0.9.0.
- **[SKILL.md (GoSosmed Mobile MCP)](../skills/gososmed-mobile-mcp/SKILL.md)**: Panduan operasional kanonik untuk AI Agent yang terhubung ke perangkat melalui GoSosmed MCP Hub.

---

## 🔒 Kebijakan Rilis & Integritas Build

Proyek ini menerapkan aturan rilis ketat untuk menjamin keamanan pengguna:
1. **Pemisahan Kanal Rilis**:
   - `vX.Y.Z`: Rilis **STABIL** untuk pengguna akhir, wajib telah diuji langsung pada ponsel fisik nyata dan dicatat pada [CHANGELOG.md](../CHANGELOG.md).
   - `vX.Y.Z-dev.N`: Rilis **DEV** (prerelease) untuk pengujian pengembang.
2. **Integritas Tanda Tangan APK**:
   - Seluruh rilis resmi ditandatangani melalui GitHub Actions menggunakan APK Signature Scheme v2/v3 dengan verifikasi `apksigner verify`. Keystore signing tidak pernah disimpan di repositori git publik.
3. **Verifikasi Mandiri**:
   - Kompilasi dan pengujian unit JVM dapat dijalankan secara mandiri menggunakan perintah:
     ```bash
     gradle testDebugUnitTest assembleDebug
     ```
