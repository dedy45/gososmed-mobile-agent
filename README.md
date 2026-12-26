# GoSosmed Mobile Agent

**Enterprise-Grade Android Automation Engine untuk Arsitektur GoSosmed BYOD (Bring Your Own Device).**

Aplikasi ini menghubungkan HP Android fisik ke server otomasi GoSosmed **tanpa PC perantara, tanpa root, dan tanpa aplikasi pihak ketiga**. Menggantikan model peternakan HP sewaan (*datacenter emulator farm*) yang rawan terdeteksi fraud, GoSosmed mengorkestrasi perangkat fisik nyata dengan identitas perangkat dan jaringan seluler rumahan yang 100% legal, aman, dan anti-banned.

🌐 **[Bahasa Indonesia](README.md)** • **[English](README.en.md)**

[![Build APK](https://github.com/dedy45/gososmed-mobile-agent/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/dedy45/gososmed-mobile-agent/actions/workflows/build.yml)
[![Rilis terbaru](https://img.shields.io/github/v/release/dedy45/gososmed-mobile-agent?include_prereleases&label=rilis)](https://github.com/dedy45/gososmed-mobile-agent/releases)
[![SaaS Platform](https://img.shields.io/badge/SaaS-bamsbung.id-FF7A2F)](https://bamsbung.id)
[![Dokumentasi](https://img.shields.io/badge/docs-docs.bamsbung.id-4f46e5)](https://docs.bamsbung.id)
[![System Status](https://img.shields.io/badge/status-status.bamsbung.id-10b981)](https://status.bamsbung.id)
[![Lisensi](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

> **Versi Aktif: `v1.2.25` (Stabil / Production Channel).**
> Sumber kebenaran versi (*Single Source of Truth*): `app/build.gradle.kts` (`versionName`) dan [GitHub Releases](https://github.com/dedy45/gososmed-mobile-agent/releases).  
> **Mandiri & Terintegrasi Penuh:** Sejak v0.9.0, transport shell setara ADB UID 2000 terintegrasi langsung di dalam APK. Anda **tidak lagi membutuhkan Shizuku** atau perkakas tambahan pihak ketiga.
---

## 📱 Tangkapan Layar Aplikasi (Referensi Antarmuka v1.2.1)

Antarmuka native Android GoSosmed Agent dirancang dengan tema gelap modern (*modern dark theme*), navigasi intuitif, dan transparansi sistem tingkat enterprise (tangkapan layar diambil dari v1.2.1; v1.2.25 menambahkan panduan Opsi Pengembang dinamis, kartu Anti-Deteksi Per-App dengan penguncian paket otomasi & merge-safe A11y, filter PiP, `automation_lease`, dan tata letak responsif `320dp`):

| **1. Beranda & Status BYOD** | **2. Setup 3-Langkah** | **3. Telemetri & Kesehatan HP** | **4. Log Realtime & Privasi** |
|:---:|:---:|:---:|:---:|
| <img src="img/01-home-screen.jpg" width="230" alt="Beranda & Koneksi BYOD" /> | <img src="img/02-setup-screen.jpg" width="230" alt="Setup 3-Langkah Aksesibilitas & ADB" /> | <img src="img/03-diagnostics-screen.jpg" width="230" alt="Telemetri & Kesehatan Perangkat" /> | <img src="img/04-logs-trust-center.jpg" width="230" alt="Log Realtime & Pusat Kepercayaan" /> |
| **Koneksi WebSocket & Pairing**<br>Status terhubung, pairing code, QR scan, dan mode layar redup anti-lock untuk operasional server. | **Aksesibilitas & Pairing ADB**<br>Status aktivasi Step 1 (Aksesibilitas), Step 2 (Overlay), dan Step 3 (Wireless ADB lokal UID 2000). | **Telemetri & Deteksi Aplikasi**<br>Monitoring suhu baterai real-time (35.4°C), RTT latensi WebSocket, serta deteksi aplikasi sosial media terpasang. | **Pusat Kepercayaan & Log**<br>Stream log eksekusi sub-150ms serta akses cepat Kebijakan Privasi, Ketentuan Layanan, dan Lisensi. |

---
## 🏛️ Arsitektur Dual-Engine Control Plane

GoSosmed Agent merekayasa arsitektur **Dual-Engine** native Android yang bekerja secara paralel tanpa saling mengganggu:

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                             PERANGKAT ANDROID FISIK                         │
├──────────────────────────────────────┬──────────────────────────────────────┤
│  ENGINE 1: ACCESSIBILITY SERVICE     │  ENGINE 2: LOCAL ADB PRIVILEGED      │
│  (UID 10xxx — Latensi ~2ms)          │  (UID 2000 — 127.0.0.1:5555 Loopback)│
├──────────────────────────────────────┼──────────────────────────────────────┤
│ • In-Memory UI Traversal (Depth 8+)  │ • Bypass Scoped Storage Android 10+  │
│ • Pelukis Set-of-Marks (Ember 2048)  │ • Peluncur Aplikasi Langsung (am)   │
│ • Deteksi Elemen Semantik Tak-Klik   │ • MediaScanner Broadcast Trigger     │
│ • Refleks Native Fast-Polling (80ms) │ • Mode Kunci Kecerahan Global (1%)   │
│ • Aksi Semantik ACTION_CLICK         │ • Shell Denylist Terkendali (UID 2000)│
└──────────────────────────────────────┴──────────────────────────────────────┘
                                  │
                  Koneksi Keluar (Outbound WSS / TLS 1.3)
                  Heartbeat · Auto-Reconnect · Anti-DDoS
                                  ▼
                [ GoSosmed Cloud / Local MCP Server ]
```

---

## ⚡ Matriks Kapabilitas Perintah (v1.1.0+)

APK ini menyediakan **28+ perintah native** berkinerja tinggi yang dirancang khusus untuk efisiensi token AI dan stabilitas publishing:

| Kategori | Perintah Native | Keunggulan Arsitektur & Efisiensi Token |
|---|---|---|
| **AI Vision & Marks** | `annotatedScreenshot` | Menghasilkan Set-of-Marks berpenanda nomor oranye `[1]`, `[2]` tepat di atas tombol fisik (`PhysicalDisplayMetrics.getRealSize()`), metadata elemen lengkap (`package`, `clickable`, `resource_id`, `editable`, `focused`, `system_nav_top`), dan **Region of Interest (ROI)** sub-region cropping untuk zoom CAPTCHA/puzzle (~85 token). |
| **Compound Action** | `clickAndWait` | Mengetuk elemen target (`click_res_id` mencoba `ACTION_CLICK` + parent clickable terlebih dahulu) dan langsung menunggu transisi layar muncul dalam satu siklus memori HP. **Memangkas 50% putaran giliran komunikasi LLM.** |
| **Refleks Cepat** | `waitForNode` | Native in-memory polling (80ms, latensi <200ms) tanpa overhead serialisasi XML mentah; v1 mengembalikan `current_package` dan `node` lengkap. |
| **Teks & Formulir** | `replaceText` | Mengosongkan kolom, mengetik teks unicode (emoji & karakter lokal), serta opsi `submit: true` untuk eksekusi Enter. Saat `submit: false`, tidak mengirim `keyevent BACK` buta (`keyboard_dismissed: false`). |
| **Siklus Media** | `stageMedia` | Pengunduhan aset video/foto via HTTP mandiri langsung ke MediaStore (`DCIM/Camera`) dengan validasi ukuran byte dan checksum SHA-256. |
| **Pembersih Galeri** | `cleanupMedia` | Pembersihan berkas duplikat/sementara secara legal melalui `ContentResolver.delete()` dan `MediaScannerConnection` untuk 5 awalan staging (`gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, `post_*`, termasuk `.trashed-*`/`.pending-*` & `DCIM/GoSosmed`). |
| **Deterministik v2** | `observe`, `resolve`, `actAndVerify` | Eksekusi berbasis `snapshot_id`, verifikasi transisi settle, resolusi *clickable ancestor*, dan proteksi ambiguitas (*zero ambiguous taps*). Memancarkan `verified`, `action_performed`, dan `nodes_digest` deterministik. |
| **Paritas Maestro** | `scrollUntilVisible`, `spatialFilter` | Pengguliran native in-memory hingga elemen masuk area aman viewport (15%–85% layar) dan seleksi elemen 2D geometris relatif (`below`, `above`, `leftOf`, `rightOf`) berbasis jarak Euclidean terdekat. |
| **Fallback Screenshot** | `screenshot` | Otomatis memakai `screencap -p \| base64` via ADB bila `AccessibilityService` nonaktif atau `takeScreenshot` gagal pada perangkat headless (mis. Redroid/CloudPhone). |
| **Daftar Paket** | `listPackages` | Mendukung `scope` (`launcher`, `all`, `third_party`, `system`), `third_party`, dan `flags` (`-3`/`-s`) via `PackageManager.getInstalledApplications(0)` tanpa butuh ADB. |
| **Live Remote Control** | `startLocalServer`, `remoteControl` | Streaming layar H.264 perangkat keras 60 FPS (WebCodecs/MSE) dan injeksi input sentuhan langsung melalui browser lokal Wi-Fi (Port 8765/8766). |
| **Manajemen Daya** | `globalDim`, `setDisplayPower` | Mengunci kecerahan sistem ke 1% atau mengontrol daya layar headless (blocking timeout `5s` dengan status jujur bila shell gagal). |
| **Diagnostik Sistem** | `health`, `capabilities` | Pelaporan komprehensif status koneksi WS, kesiapan Accessibility, `devOptionsEnabled`, `adb_uid` (`-1` saat gagal/putus), baterai, suhu, dan lisensi pabrikan (OEM). |
---
## 🎮 Remote Live Streaming & Kontrol Jarak Jauh (Dual-Engine H.264 / WebCodecs)

GoSosmed Agent menyertakan engine streaming layar perangkat keras (*hardware-accelerated screen streaming*) dan injeksi sentuhan real-time. Untuk transparansi operasional dan efisiensi sumber daya, terdapat **dua jalur akses dengan batasan yang jelas**:

### 1. Jalur Akses Browser Lokal (LAN User-End) — Aktif & Gratis
* **URL Akses:** `http://[IP-HP]:8765` (Mode HTTP / MSE fMP4 Muxer) atau `https://[IP-HP]:8766` (Mode HTTPS / WebCodecs 60 FPS).
* **Target Pengguna:** Pengguna yang ingin memantau dan mengontrol HP langsung dari laptop atau PC pada jaringan Wi-Fi lokal yang sama.
* **Karakteristik & Keunggulan:**
  * **Latensi Ultra-Rendah (<50ms):** Menggunakan encoder perangkat keras H.264 (*MediaCodec Surface zero-copy*) dengan bypass buffer *no-frame-reordering* via `SpsFix.annexB`.
  * **Nol Bandwidth Cloud (Zero Cloud Bandwidth):** Seluruh data video mengalir langsung di jaringan lokal tanpa keluar ke internet, menghemat kuota seluler 100%.
  * **Keamanan Berlapis:** Setiap sesi dilindungi PIN 6-digit acak yang dibuat dinamis pada layar HP, cookie autentikasi 192-bit HttpOnly (`SameSite=Strict`), dan proteksi lockout otomatis setelah 8 kali percobaan salah.

### 2. Jalur Remote Relay via Web Cloud Dashboard — Dinonaktifkan (Khusus Paket Enterprise)
* **Status:** **Dinonaktifkan secara default** pada biner open-source ini.
* **Batasan & Desain Arsitektur:**
  * Streaming video resolusi tinggi (720p/1080p pada 60 FPS) secara kontinu membutuhkan *bandwidth* konstan sebesar **2 s/d 5 Mbps per HP aktif**.
  * Melakukan relay streaming video untuk puluhan HP secara simultan melalui server cloud publik menimbulkan lonjakan beban bandwidth server dan menuntut infrastruktur WebRTC/TURN dedicated berbiaya tinggi.
  * Jalur remote relay melalui dasbor cloud web ([bamsbung.id](https://bamsbung.id)) hanya disediakan khusus untuk paket langganan enterprise / user plan berbayar.
  * Pengguna open-source dapat menggunakan jalur browser lokal LAN secara penuh tanpa batasan kuota.

---


## 🔒 Pusat Kepercayaan & Privasi (Enterprise Trust Center)

Karena agent ini berjalan di perangkat pribadi dan meminta izin **Accessibility Service**, transparansi keamanan adalah prioritas nomor satu:

### 1. Prinsip Zero-Spyware & Anti-Keylogger
* **Redaksi Sandi Otomatis:** Seluruh kolom bertipe kata sandi Android otomatis diredaksi menjadi `[REDACTED]`. Sistem tidak pernah membaca, mencatat, atau mentransmisikan kata sandi akun sosial media Anda ke server mana pun.
* **Sesi Login Tetap di HP:** Pengguna melakukan login secara manual di aplikasi resmi (Instagram, TikTok, dsb.). Kredensial tidak pernah keluar dari penyimpanan aman aplikasi target.

### 2. Isolasi Penyimpanan Berkas (Strict Scoped Storage Isolation)
* **Kamera Pribadi 100% Aman:** Logika penghapusan media dibatasi ketat hanya pada 5 awalan staging: `gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, dan `post_*` (termasuk varian `.trashed-*`/`.pending-*` dan direktori `DCIM/GoSosmed`).
* **Berkas Pribadi Terlindungi:** Foto keluarga, video pribadi, dan dokumen kamera (`IMG_*`, `VID_*`, WhatsApp Media) **dijamin secara kode tidak disentuh atau dihapus**.

### 3. Penjaga Keamanan Shell (`PrivilegedShell`)
* Eksekusi shell ADB lokal dijaga oleh `PrivilegedShell.BLOCKED_BINARIES` dan `BLOCKED_PATTERNS` yang memblokir biner serta pola destruktif sebelum dijalankan (termasuk `reboot`, `poweroff`, `dd`, `mkfs`, `fastboot`, `insmod`, `su`, `magisk`, `run-as`, dan penghapusan partisi/data root).
* Operasi yang lolos pembatasan tetap hanya berjalan dengan hak akses `shell` (UID 2000), bukan root.

### 4. Keamanan Jaringan Searah (Outbound-Only TLS)
* HP Anda tidak memerlukan IP publik, tidak memerlukan port masuk yang terbuka, dan tidak dapat diakses dari luar. Semua komunikasi terjalin melalui WebSocket keluar (*outbound persistent TLS 1.3*) yang diotentikasi via pairing token.

### 5. Verifikasi Tanda Tangan Kriptografis (Device Attestation)
* APK mengekstrak SHA-256 fingerprint sertifikat penandatangan resminya (`74197a2440023bdb4eee85b1fc7d1585387b14b32f4a4c87b22978d7f28f27fa`) saat runtime dan menyertakannya di handshake registrasi WebSocket. Backend memverifikasi tanda tangan ini untuk memastikan hanya build resmi GoSosmed yang dapat tersambung, secara efektif menolak APK modifikasi pihak ketiga yang tidak sah.

### 6. Proteksi Anti-MITM Proxy, Strict TLS Modern & Pengecualian Loopback
* Seluruh pertukaran data publik ditegakkan melalui TLS 1.2/1.3 (`MODERN_TLS`/`RESTRICTED_TLS`) dan diproteksi via `network_security_config.xml` yang hanya mempercayai System Root CA resmi (`cleartextTrafficPermitted="false"` secara global). Sertifikat CA kustom pengguna (Charles Proxy, Burp Suite, mitmproxy) ditolak otomatis. Pengecualian cleartext hanya diizinkan pada loopback `127.0.0.1` dan `localhost` (`includeSubdomains="false"`) untuk CloudPhone/Redroid via `adb reverse`.

### 7. Optimalisasi Memori Tanpa Kebocoran (Zero-Leak Lifecycle)
* Alokasi bitmap Set-of-Marks didekode langsung secara mutable (`inMutable = true`) tanpa kloning ganda 12,6 MB, dan seluruh resource grafik diproteksi dalam siklus blok `try ... finally` yang ketat, menjamin nol kebocoran memori pada sesi operasi jangka panjang.

---

## ⚠️ Kepatuhan Distribusi Google Play

Agent ini memanfaatkan **Accessibility Service untuk otomasi antarmuka**. Kebijakan publik Google Play Store melarang penggunaan Accessibility Service untuk keperluan selain aksesibilitas disabilitas umum.

| Jalur Distribusi | Status | Keterangan |
|---|---|---|
| **Sideload APK Langsung (BYOD)** | **Resmi Didukung** | Jalur standar untuk pemilik perangkat fisik |
| **Play Console Internal / Closed Track** | Didukung | Untuk keperluan pengujian organisasi tertutup |
| **Play Store Publik (Production)** | Tidak Tersedia | Kebijakan Google melarang kategori automasi |

---

## 🛠️ Panduan Pemasangan & Persiapan (Setup 3 Langkah)

> Panduan interaktif dan pemecahan masalah selengkapnya dapat dibaca di **[Panduan Setup 3 Langkah](docs/SETUP-3-LANGKAH.md)** dan **[Indeks Dokumentasi Teknis](docs/)**.

```bash
# Unduh app-release.apk bertanda tangan dari GitHub Releases lalu pasang via ADB
adb install -r app-release.apk
```

1. **Langkah 1 — Aksesibilitas (Wajib):**  
   Buka **Setelan → Aksesibilitas → GoSosmed Agent** → Aktifkan.
2. **Langkah 2 — Tampilkan di Atas Aplikasi Lain (Wajib):**  
   Buka **Setelan → Aplikasi → GoSosmed Agent → Tampilkan di atas aplikasi lain** → Aktifkan. (Pada ROM Xiaomi/HyperOS, aktifkan juga *Autostart*).
3. **Langkah 3 — Wireless ADB / Kontrol Lanjutan (Wajib untuk Mode Otonom Penuh):**  
   Ketuk tombol **Aktifkan Developer (7–8×)** agar aplikasi memindai merek, model, dan skin Android HP Anda secara dinamis (`HyperOS`, `MIUI`, `One UI`, `ColorOS`, `Realme UI`, `OxygenOS`, `FuntouchOS/OriginOS`, `EMUI`, `MagicOS`, `HiOS/XOS`, `ZenUI/ROG UI`, dan fallback Android generik), lalu aktifkan **Opsi Pengembang → Debug Nirkabel** dan tekan **Hubungkan** untuk pairing lokal ke `127.0.0.1`. (Pada Xiaomi/HyperOS, aktifkan juga *Debugging USB (Setelan keamanan)* dan restart HP bila `WRITE_SECURE_SETTINGS` belum aktif.)
4. **Anti-Deteksi Per-App (Opsional, Butuh ADB):**  
   Mengelola penyembunyian sementara 4 sinyal sistem (`DEVELOPER_OPTIONS`, `USB_DEBUGGING`, `WIRELESS_DEBUGGING`, dan `ACCESSIBILITY` dengan ADB foreground watcher) untuk aplikasi yang dipilih pengguna. *Batas jujur:* fitur ini tidak menembus Play Integrity, deteksi root/bootloader, atau pemindaian nama paket.
5. **Layar Redup Otomasi (Opsional):**  
   Nyalakan switch **"Layar Redup Otomasi"** di bawah Wireless ADB untuk mengunci kecerahan layar ke 1% saat agent bekerja semalaman.

---

## 🏗️ Kompilasi dari Sumber (Build Instructions)

### Cara 1 — GitHub Actions CI/CD (Rekomendasi Otomatis)
Setiap kali ada commit pada branch `main` atau `dev`, pipeline GitHub Actions akan mem-build APK secara bersih dan mempublikasikannya ke tab Artifacts/Releases:
```bash
gh workflow run build-apk --repo dedy45/gososmed-mobile-agent
```

### Cara 2 — Kompilasi Lokal (Windows / macOS / Linux)
Prasyarat: JDK 17, Android SDK Platform 34, Build-Tools 34.0.0. Panduan konfigurasi lingkungan lengkap tersedia di **[TOOLCHAIN-LOKAL.md](docs/TOOLCHAIN-LOKAL.md)**.
```powershell
# Di Windows PowerShell:
git clone https://github.com/dedy45/gososmed-mobile-agent.git
cd gososmed-mobile-agent

# Build APK Debug
gradle assembleDebug     # Hasil: app/build/outputs/apk/debug/app-debug.apk

# Build APK Release (Signed)
gradle assembleRelease
```

---

## 📜 Lisensi & Integritas Perangkat Lunak

Repositori ini dilisensikan di bawah **[Apache License 2.0](LICENSE)** — Copyright © 2026 Dedy (dedy45).

* **Integritas Rilis:** Setiap biner APK yang dipublikasikan secara resmi diverifikasi menggunakan tanda tangan digital kriptografis (*Signed Release*) dan checksum SHA-256 yang tercantum pada [GitHub Releases Tags](https://github.com/dedy45/gososmed-mobile-agent/releases).
* **Arsitektur Bersih (*Clean-Room Architecture*):** Seluruh logika kontrol memori, format pesan, dan serializer dibangun secara independen mengikuti standar terbuka Android Open Source Project (AOSP).

---

## 🤖 Integrasi AI Agent & Skill Resmi (MCP)

Repositori ini menyertakan harness operasional dan skill kanonik untuk AI Coding Agent (Claude Code, OpenAI Codex, Cursor IDE, Windsurf):
* **File Skill Resmi:** [`skills/gososmed-mobile-mcp/SKILL.md`](skills/gososmed-mobile-mcp/SKILL.md)
* **Pemasangan Instan (1-Liner):**
  ```bash
  # Untuk Claude Code
  mkdir -p .claude/skills/gososmed-mobile-mcp && \
  curl -fsSL https://raw.githubusercontent.com/dedy45/gososmed-mobile-agent/main/skills/gososmed-mobile-mcp/SKILL.md -o .claude/skills/gososmed-mobile-mcp/SKILL.md

  # Untuk OpenAI Codex / Cursor / Universal Agent
  mkdir -p .agents/skills/gososmed-mobile-mcp && \
  curl -fsSL https://raw.githubusercontent.com/dedy45/gososmed-mobile-agent/main/skills/gososmed-mobile-mcp/SKILL.md -o .agents/skills/gososmed-mobile-mcp/SKILL.md
  ```

---

## 🌐 Ekosistem & Layanan Resmi Bamsbung

* **Platform SaaS Utama:** [bamsbung.id](https://bamsbung.id)
* **Dokumentasi Resmi:** [docs.bamsbung.id](https://docs.bamsbung.id)
* **Status Sistem & Ketersediaan Layanan:** [status.bamsbung.id](https://status.bamsbung.id)
* **Repositori GitHub:** [github.com/dedy45/gososmed-mobile-agent](https://github.com/dedy45/gososmed-mobile-agent)
