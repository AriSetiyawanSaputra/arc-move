# PRD_PHASE2.md — ArcMove v2.0 (Commercial Stability & Licensing)

## 1. Ringkasan & Tujuan Utama
ArcMove v2.0 adalah rilis siap jual (komersial) yang berfokus pada dua pilar utama:
1. **Keandalan Inti Mode 1 & Mode 2** khusus untuk permainan **Chess.com melalui browser Firefox Android** (tanpa panah hilang prematur, tanpa gagal muncul, tanpa berhenti di tengah permainan, dan kalibrasi papan otomatis yang akurat).
2. **Gerbang Lisensi Komersial** terintegrasi dengan `https://arcmove.web.id` menggunakan License Key (`ARCM-XXXX-XXXX-XXXX`), penguncian 1 perangkat (`device_hash`), dan verifikasi offline kriptografi **Ed25519 (masa tenggang 48 jam)**.

## 2. Batasan Tegas (Scope Freeze)
Untuk menjaga arsitektur tetap bersih, ringan, dan aman untuk distribusi komersial:
- **TIDAK ADA fitur AI / Gemini** di aplikasi Android (baik UI, API, maupun cache).
- **HAPUS TOTAL Mode 3** beserta seluruh `AccessibilityService`, auto-gesture/tap, konfigurasi XML aksesibilitas, dan deklarasinya di `AndroidManifest.xml`.
- **TIDAK ADA Kalibrasi Manual Fallback** — perbaikan difokuskan pada stabilitas dan akurasi algoritma auto-kalibrasi papan yang sudah ada.
- **TIDAK ADA tautan eksternal** ("Beli Lisensi", WhatsApp, atau bantuan) di layar Aktivasi KEY pada versi ini.

## 3. Target Lingkungan Penggunaan Utama
- **Platform:** Android fisik ARM64 (non-root).
- **Target Aplikasi Catur:** **Chess.com via browser Firefox Android**.
- **Karakteristik Layar Target yang Harus Ditangani:**
  - Toolbar/address bar dinamis Firefox (atas/bawah) yang dapat menggeser posisi Y papan jika halaman ter-scroll.
  - Elemen UI web Chess.com di luar papan (jam catur berdetak tiap detik, avatar pemain, banner notifikasi, border papan).
  - Highlight petak asal/tujuan langkah terakhir serta efek animasi gerak bidak bawaan Chess.com.

---

## 4. Spesifikasi Fungsional

### 4.1 Penghapusan Total Mode 3
- Hapus enum/state Mode 3, kartu pilihan Mode 3 di UI utama, tombol/shortcut Mode 3 di floating overlay, serta pengaturan terkait.
- Hapus kelas `AccessibilityService`, layanan injeksi sentuhan/gesture, file `res/xml/*accessibility*`, serta tag `<service>` dan permission terkait dari `AndroidManifest.xml`.
- Aplikasi hanya menampilkan **Mode 1 (Auto-Detect)** dan **Mode 2 (Manual Scan)**.

### 4.2 Penyempurnaan Mode 1 & Mode 2 (Perbaikan 4 Masalah Kritis)

#### A. Panah Menghilang Cepat Sebelum Melangkah → *Sticky Arrows & ROI Masking*
- **Masking Area 8×8 Ketat:** Algoritma *frame diff* hanya boleh membandingkan piksel di dalam koordinat grid 8×8 papan yang sudah terkalibrasi—mengabaikan total jam catur, teks skor, dan toolbar Firefox.
- **Sticky Arrows:** Panah rekomendasi Stockfish (`MultiPV=3`) **wajib tetap tampil** di layar sampai salah satu kondisi berikut terjadi secara eksplisit:
  1. Terkonfirmasi perubahan posisi bidak/FEN yang valid (stabil selama minimal 2 frame berturut-turut, bukan sekadar *flicker*, highlight sentuhan jari, atau animasi setengah jalan).
  2. Pengguna menekan tombol Scan ulang (Mode 2), Kalibrasi ulang, atau Stop overlay.
- Hapus timer *auto-hide* yang menghapus panah terlalu cepat sebelum pengguna sempat menggerakkan bidak.

#### B. Panah Terkadang Tidak Muncul → *FEN Sanity Validator & Auto-Retry*
- Tambahkan validator FEN sebelum dikirim ke Stockfish:
  - Wajib memiliki tepat 1 Raja Putih (`K`) dan 1 Raja Hitam (`k`).
  - Format 8 baris × 8 kolom valid dan giliran langkah (`w`/`b`) konsisten dengan sisi pemain.
- **Auto-Retry Cerdas:** Jika hasil baca frame pertama menghasilkan FEN tidak valid (misalnya karena bidak sedang meluncur/animasi) atau Stockfish mengembalikan `bestmove (none)`, ulangi tangkapan layar otomatis hingga 2 kali (jeda 250–350 ms) sebelum menyerah.
- **Indikator Status Ringkas di Floating Pill:** Tampilkan status visual jelas (`Siap`, `Memindai...`, `Menganalisis...`, atau `Papan tidak terbaca — ketuk ulang`) agar pengguna tidak mengira aplikasi macet.
- **Mode 2 Force Reset:** Setiap ketukan tombol scan di Mode 2 selalu memaksa pembersihan panah lama, membatalkan perhitungan Stockfish sebelumnya (`stop`), lalu memindai ulang papan aktual saat itu juga (tidak pernah bergantung pada apakah bidak Panah #1 sudah digerakkan).

#### C. Berhenti di Pertengahan Pertandingan → *Lifecycle Resilience & Stockfish Watchdog*
- **Disiplin Memori `MediaProjection`:** Setiap objek `Image` dari `ImageReader` wajib ditutup di blok `finally`; `Bitmap` sementara wajib di-*recycle* atau menggunakan buffer tetap agar RAM tidak bocor selama pertandingan panjang (30+ menit).
- **Isolasi Error Loop:** Seluruh siklus pemindaian (`capture -> detect -> FEN -> Stockfish -> render`) di Mode 1 dan Mode 2 wajib dibungkus penanganan exception yang aman sehingga satu frame korup tidak pernah menghentikan coroutine/loop pemindaian.
- **Stockfish Watchdog:** Jika `libstockfish.so` tidak mengembalikan `bestmove` dalam batas waktu (misalnya 3.500 ms) atau proses native mati/EOF, sistem otomatis menjalankan `stop` / me-restart proses `libstockfish.so` secara transparan lalu mengulang perhitungan terakhir.
- **Callback `MediaProjection.Callback.onStop()`:** Jika sistem Android menghentikan izin rekam layar di tengah jalan, tampilkan status peringatan yang jelas pada floating overlay agar pengguna tahu sesi terputus dan dapat memulai ulang dengan 1 ketukan.

#### D. Gagal Kalibrasi Papan → *Hardening Auto-Kalibrasi untuk Chess.com di Firefox*
- Perkuat deteksi grid otomatis papan 8×8 agar tahan terhadap tema papan Chess.com web (hijau/krem klasik, cokelat, biru, abu-abu, mode gelap Firefox) dan offset tinggi address bar Firefox.
- Tambahkan validasi geometri hasil kalibrasi: rasio aspek papan mendekati bujur sangkar (`0.92 <= width/height <= 1.08`), ukuran papan proporsional terhadap lebar layar (minimal 55% lebar layar), dan 8×8 sel terdeteksi simetris.
- Jika percobaan kalibrasi pertama gagal, lakukan *retry* otomatis hingga 3 kali (jeda 300 ms) sebelum menampilkan pesan kegagalan yang informatif (misalnya *"Pastikan papan Chess.com terlihat penuh di Firefox dan tidak terpotong"*).
- Pastikan koordinat kalibrasi mudah di-reset dengan tombol **Kalibrasi Ulang** di kontrol overlay jika pengguna tidak sengaja men-scroll halaman Firefox.

### 4.3 Peringatan & Panduan Penggunaan Mode
- Sediakan kartu/dialog panduan dan peringatan yang jelas saat pengguna memilih atau pertama kali mengaktifkan **Mode 1** maupun **Mode 2** (serta bisa dibuka kembali dari ikon info `?` di layar utama):
  - **Panduan Mode 1 (Auto):** Cara kerja pemindaian otomatis, saran posisi papan tetap (jangan scroll Firefox saat bermain), dan peringatan stabilitas saat animasi bidak berjalan.
  - **Panduan Mode 2 (Manual):** Cara kerja 1-ketuk untuk memindai giliran aktual, keunggulan lebih hemat baterai & lebih akurat di posisi cepat, serta cara menggunakannya saat melangkah di luar saran panah.
  - **Tips Optimal Chess.com di Firefox:** Gunakan mode potret, pastikan seluruh papan 8×8 terlihat utuh tanpa tertutup keyboard/banner, dan nonaktifkan animasi bidak berat jika ingin respons tercepat.

---

## 5. Spesifikasi Lisensi Komersial (Terintegrasi `arcmove.web.id`)

### 5.1 Kontrak API Server
- **Base URL:** `https://arcmove.web.id`
- **Header Wajib:** `User-Agent: ArcMoveAndroid/2.0`, `Accept: application/json`, `Content-Type: application/json`.
- **Endpoint 1 — Aktivasi:** `POST /api/v1/license/activate`
  - Request: `{ "license_key", "device_hash", "device_model", "app_version_code" }`
  - Response: `session_token`, `plan`, `expires_at`, `server_time_ms`, `signed_offline_payload` (`payload`, `signature`, `algorithm`, `valid_until`).
- **Endpoint 2 — Verifikasi:** `POST /api/v1/license/verify`
  - Header tambahan: `Authorization: Bearer <session_token>`
  - Request: `{ "license_key", "device_hash", "app_version_code" }`
  - Response: pembaruan `signed_offline_payload`, `expires_at`, `server_time_ms`, dan `app_config` (`min_app_version_code`, `latest_version_name`, `download_url`, `maintenance_mode`, `announcement_text`).
- Kontrak bersih tanpa field `ai_*` dan tanpa pemisahan fitur `STANDARD`/`PRO`.

### 5.2 Layar Aktivasi & Alur Status Lisensi
- Aplikasi membuka **Layar Aktivasi KEY** jika belum ada lisensi valid tersimpan.
- Komponen layar aktivasi (minimalis & bersih):
  - Input License Key berformat otomatis (`ARCM-XXXX-XXXX-XXXX`, huruf kapital).
  - Tombol **Aktifkan Lisensi** dengan indikator loading.
  - Pesan error yang jelas dalam Bahasa Indonesia untuk kasus: key tidak ditemukan, key kadaluarsa, key diblokir (`revoked`), key sudah terikat di HP lain (`device_mismatch`), atau tidak ada koneksi internet.
  - **Tanpa** tombol/tautan eksternal ke web atau WhatsApp.
- Di layar utama (setelah aktif), tampilkan ringkasan status lisensi singkat (Status Aktif, Masa Berlaku / Lifetime, dan tombol Keluar/Ganti Key jika diperlukan).

### 5.3 Keamanan Offline Ed25519 & Anti-Bypass
- **Public Key:** `ARCMOVE_ED25519_PUBLIC_KEY` dibaca dari `local.properties` ke `BuildConfig` (tidak di-hardcode mentah di repositori Git).
- **Offline Grace Period 48 Jam:** Jika tidak ada internet saat aplikasi dibuka, `OfflineLicenseVerifier` memverifikasi signature Ed25519 dari `signed_offline_payload` tersimpan, mencocokkan `device_hash`, dan memastikan waktu saat ini `< valid_until` serta `< expires_at`.
- **Proteksi Mundur Jam HP (*Clock Rollback*):** Simpan `last_server_time_ms` dan `SystemClock.elapsedRealtime()` di `EncryptedSharedPreferences`. Jika jam sistem dimundurkan secara tidak wajar, tolak akses offline dan paksa verifikasi online ke server.
- **Gerbang Ganda (*Service Guard*):** Validasi lisensi aktif **wajib** dipanggil di layar utama **dan** tepat di dalam `FloatingOverlayService.onStartCommand()` (hentikan service seketika jika lisensi tidak valid/expired/revoked).
- **Penanganan `app_config`:**
  - Jika `maintenance_mode == true` → tampilkan layar maintenance dan blokir aktivasi overlay.
  - Jika `BuildConfig.VERSION_CODE < min_app_version_code` → tampilkan dialog wajib update (menampilkan `latest_version_name` dan link `download_url` bila tersedia).
  - Jika `announcement_text` tidak kosong → tampilkan banner info ringkas di layar utama.

---

## 6. Spesifikasi Production Hardening & Release
- `versionCode = 2`, `versionName = "2.0.0"`.
- Aktifkan R8/ProGuard (`isMinifyEnabled = true`, `isShrinkResources = true`) pada build `release` dengan aturan `proguard-rules.pro` yang:
  - Mengacak (*obfuscate*) paket kode lisensi, verifikasi Ed25519, dan konfigurasi API.
  - Melindungi (`-keep`) library native (`libstockfish.so`, ONNX Runtime / ML Kit), model DTO JSON serialisasi, serta entry point Android/Compose.
- Nonaktifkan log debug sensitif (seperti `session_token`, `license_key`, `device_hash`, atau raw payload lisensi) pada build `release`.