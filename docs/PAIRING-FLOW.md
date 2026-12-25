# Cara Kerja & Alur Pairing (agent ↔ server)

> Dokumen alur publik. Bagian internal server (skema DB, handler, keputusan
> keamanan detail) tidak dibahas di sini — repo server privat.

## Alur koneksi (ringkas) — App Links Opsi C + auto-pairing aman

```
HP (agent APK)                          Server (GoSosmed agenthub)
────────────────                        ──────────────────────────
CARA UTAMA (1-tap, tanpa mengetik):
1. Buka dasbor GoSosmed (PWA / TWA Play Store id.bamsbung.app / browser)
2. Menu HP Pengguna (BYOD) → "Terbitkan kode pairing"
3. Tap tombol "Hubungkan HP ini"
   → App Link https://pair.bamsbung.id/pair-agent?env=prod&code=<KODE8>&return_to=byod
     (atau cadangan gososmed://pair?env=prod&ws=...&code=...)
     membuka aplikasi agent, memvalidasi allowlist host,
     kode terisi otomatis, koneksi langsung dijalin, dan
     auto-return sekali pakai kembali ke dasbor bila izin dasar lengkap
4. Dari aplikasi agent, tombol "Buka Dasbor GoSosmed" membuka TWA
   (id.bamsbung.app) atau Chrome Custom Tabs tanpa WebView di proses agent.

CARA CADANGAN (HP lain dari browser):
- Pindai QR atau ketik kode 8 karakter di aplikasi agent.
  URL server sudah terisi otomatis
  (host diisi lewat konfigurasi, bukan di-hardcode).

Detail teknis (kedua cara berujung sama):
4. Koneksi WS KELUAR (outbound) ────────►  upgrade WebSocket
5. Hello `register`                        │
   {id, device_id, pairing_code} ────────► validasi kode (single-use /
   ◄─────────────────────────────────────  reconnect dengan kode tersimpan)
   `register_ack` {ok, error?}
6a. ok:true  → device terdaftar & online di dasbor (terikat ke pemilik kode)
6b. ok:false → agent BERHENTI mencoba ulang; user memasukkan kode baru
7. Heartbeat ping tiap ~20s  ───────────►  server balas pong (`HEARTBEAT_MS = 20000L`)
   (jeda baca 45s di server mematikan koneksi zombie)
8. Command server→HP: dump / tap / text /
   back / home / startApp / screenshot ──►  dieksekusi via AccessibilityService,
   ◄─────────────────────────────────────  hasil dikirim balas ke server
```

### Persiapan HP (sekali saja, dipandu tab Setup UI agent)

Aplikasi agent memandu 3 langkah berurutan:

1. **Aktifkan Aksesibilitas (Wajib)** — tombol membuka langsung Setelan → Aksesibilitas (dan Info Aplikasi untuk membuka *Restricted settings* di Android 13/14+).
2. **Tampilkan di Atas Aplikasi Lain (Wajib)** — pengecualian *Background Activity Launch* Android 10+. (Pada tab Setup juga tersedia pintasan bebas hemat baterai.)
3. **Otomasi Lanjutan / Wireless ADB (Wajib untuk mode otonom penuh)** — dilengkapi tombol **Aktifkan Developer (7–8×)** dinamis semua merek HP (`DeveloperOptionsGuide.kt`) dan pairing lokal via notifikasi `RemoteInput`.

Setelah izin dasar aktif, hubungkan ke server lewat tautan dasbor (otomatis), pindai QR, atau ketik kode 8 karakter (cadangan).

Mode teknis (log, uji lokal, override URL server) tersembunyi dan hanya untuk pengembang: buka dengan ketuk 7× pada kartu info perangkat (`deviceInfoTv`). Ketuk badge versi di header sekarang langsung membuka dialog **Versi & Pembaruan GoSosmed** (tidak pernah memicu Mode Debug).

## Pairing ADB lokal (Otomasi Lanjutan)

Ini berbeda dari kode 8 karakter untuk menghubungkan HP ke server. Pairing ADB
lokal memberi agent hak setara `adb shell` di HP itu sendiri:

1. Pengguna menekan **Hubungkan** pada kartu "Otomasi Lanjutan (ADB)".
2. Agent menjalankan foreground service, memasang notifikasi, dan mulai
   discovery `_adb-tls-pairing._tcp`. **Tidak ada kartu overlay pairing** —
   jalur itu dihapus di v0.9.9-dev.3 setelah terbukti tidak stabil di perangkat.
3. Pengguna membuka **Setelan → Opsi Pengembang → Debug nirkabel → Pasangkan
   perangkat dengan kode pairing**. Dialog kode dibiarkan terbuka.
4. Port pairing dicari lewat mDNS dengan `MulticastLock` + retry. Sebagai
   jalur best-effort, AccessibilityService juga membaca dialog Setelan yang
   sedang terlihat untuk menemukan pasangan `IPv4:port` + kode enam angka.
   Pembacaan ini hanya aktif selama sesi pairing, hanya pada window Setelan,
   dan nilai kode tidak pernah ditulis ke log.
5. Jika port+kode terbaca otomatis, pairing langsung dicoba karena sesi sudah
   dimulai oleh pengguna.
6. Jika pembacaan otomatis tidak tersedia di OEM tertentu, pengguna mengetik
   kode lewat aksi inline **Ketik Kode Pairing** di notifikasi — jalur manual
   yang sudah terbukti bekerja di perangkat.
7. Aksi **Batal** di notifikasi menghentikan sesi.

Host pairing selalu `127.0.0.1` karena ini self-pairing ke `adbd` pada HP yang
sama. Port di dialog pairing berbeda dari port connect pada layar utama Debug
nirkabel; agent tidak mencampur keduanya.

## Alur lama (sebelum v0.4.0, referensi)

```
HP (agent APK)                          Server (GoSosmed agenthub)
────────────────                        ──────────────────────────
1. User menyalakan service              (foreground service + notifikasi)
2. User memasukkan:                        │
   - URL WS server                         │
   - Kode pairing (8 karakter)             │
3. Koneksi WS KELUAR (outbound) ────────►  upgrade WebSocket
4. Hello `register`                        │
   {id, device_id, pairing_code} ────────► validasi kode (single-use /
   ◄─────────────────────────────────────  reconnect dengan kode tersimpan)
   `register_ack` {ok, error?}
5a. ok:true  → device terdaftar & online di dasbor (terikat ke pemilik kode)
5b. ok:false → agent BERHENTI mencoba ulang; user memasukkan kode baru
6. Heartbeat ping tiap ~20s  ───────────►  server balas pong
   (jeda baca 45s di server mematikan koneksi zombie)
7. Command server→HP: dump / tap / text /
   back / home / startApp / screenshot ──►  dieksekusi via AccessibilityService,
   ◄─────────────────────────────────────  hasil dikirim balas ke server
```

## Aturan penting bagi pemilik HP

- **Kode pairing diterbitkan dasbor**, bukan dibuat di HP. Satu kode hanya
  untuk **satu pemasangan**, berlaku 15 menit.
- Setelah HP terpasang, `device_id` + kode tersimpan di HP untuk
  **reconnect otomatis** — tanpa memasang ulang tiap kali.
- HP bisa dicabut kapan saja dari dasbor ("Cabut device"): koneksi langsung
  diputus dan kode lama tidak bisa dipakai lagi.
- **Validasi tautan pairing ketat (`PairingLinkParser.kt`)** — tautan
  `https://pair.bamsbung.id/pair-agent`, `https://dev-pair.bamsbung.id/pair-agent`,
  dan `gososmed://pair` hanya menerima kode alfanumerik 6–16 karakter,
  host WebSocket dalam allowlist (`api.bamsbung.id` / `dev-api.bamsbung.id`)
  dengan path `/v1/agent/ws`, dan enum `return_to` statis (`byod`/`devices`/`none`)
  untuk mencegah hijack server WS maupun Open Redirect.
- **Kode yang salah/kedaluwarsa tidak di-retry terus-menerus** oleh agent —
  aplikasi berhenti dan menunggu kode baru. Saat `env` dikirim eksplisit
  melalui tautan pairing, fallback lintas lingkungan (`prod` ↔ `dev`)
  dimatikan agar lingkungan tidak pernah tercampur.

## Prinsip desain (mengapa aman untuk BYOD)

1. **Koneksi selalu keluar dari HP** (outbound WSS) — tidak ada port masuk,
   tidak perlu IP publik, tidak perlu root.
2. **Server yang menerbitkan identitas** (kode pairing) — bukan HP yang
   meng-claim sendiri. Kepemilikan device terbukti oleh kode dari dasbor.
3. **Perintah tertutup** — daftar command fix, tanpa remote-control bebas.
   Semua bisa diaudit di kode `AgentCommand.kt`.
4. **Data minimal** — identitas device + heartbeat + hierarki layar aplikasi
   target saat job berjalan + hasil eksekusi. Tidak ada kredensial akun
   sosmed yang dikirim ke server.
