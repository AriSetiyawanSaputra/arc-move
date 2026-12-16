# TASKS_PHASE2.md — Roadmap Eksekusi Bertahap ArcMove v2.0

Aturan kerja wajib:
1. Kerjakan satu sub-fase sampai **100% lulus unit test + lolos uji langsung di HP fisik (Chess.com di Firefox)**.
2. Wajib melakukan **Git commit bersih** di akhir setiap sub-fase sebelum menyentuh sub-fase berikutnya.
3. Jalankan build & test lewat terminal (`.\gradlew.bat testDebugUnitTest`, `.\gradlew.bat installDebug`).

---

## Sub-Fase 2A: Hapus Mode 3 + Stabilisasi Mode 1 & Mode 2 + Panduan Mode

### 2A.1 Penghapusan Total Mode 3
- [x] Audit & hapus seluruh kelas `AccessibilityService`, gesture dispatcher, dan file resource XML terkait Mode 3.
- [x] Bersihkan deklarasi `<service>` dan permission terkait Mode 3 dari `AndroidManifest.xml`.
- [x] Hapus opsi, enum, state, dan komponen UI Mode 3 dari Main Screen, Overlay, dan Settings.

### 2A.2 Perbaikan 4 Masalah Kritis (Fokus Chess.com di Firefox)
- [x] **Kalibrasi Papan:** Perketat validasi geometri grid 8×8, tambahkan auto-retry 3×, dan pastikan tahan terhadap offset toolbar Firefox & tema papan Chess.com web.
- [x] **Sticky Arrows & ROI Masking:** Batasi deteksi perubahan piksel ketat di area 8×8 papan; pertahankan panah hingga perubahan FEN terkonfirmasi stabil (≥ 2 frame) atau dipicu ulang secara manual.
- [x] **FEN Validator & Anti Panah Kosong:** Tambahkan validasi FEN ketat (tepat 1 Raja Putih & 1 Raja Hitam, struktur 8×8 valid), auto-retry scan hingga 2× jika gagal, indikator status ringkas pada floating pill, dan *Force Reset* di setiap ketukan Mode 2.
- [x] **Anti Berhenti di Tengah Pertandingan:** Audit dan perbaiki manajemen `Image`/`Bitmap` `MediaProjection` (`close`/`recycle` di `finally`), bungkus loop pemindaian dengan isolasi exception, implementasikan **Stockfish Watchdog** (timeout 3.5 detik + auto-restart `libstockfish.so`), dan tangani `MediaProjection.Callback.onStop()`.

### 2A.3 Peringatan & Panduan Penggunaan Mode
- [x] Tambahkan panduan dan peringatan penggunaan **Mode 1** & **Mode 2** (termasuk tips Chess.com di Firefox) yang tampil saat pemilihan/aktivasi mode dan dapat diakses ulang dari tombol info.

### 2A.4 Gate Verifikasi & Commit 2A
- [x] Unit test lulus: FEN validator, Sticky Arrow state transition, Mode 2 force reset, dan Stockfish watchdog recovery.
- [ ] Terminal gate lulus: `.\gradlew.bat testDebugUnitTest installDebug` (`testDebugUnitTest`, `assembleDebug`, dan `lintDebug` sudah lulus 100%; tinggal `installDebug` ke HP fisik).
- [ ] Uji fisik di HP (main 2–3 game penuh di **Chess.com via Firefox** pada Mode 1 dan Mode 2): panah tidak hilang prematur, selalu muncul, tidak macet di tengah game, dan kalibrasi akurat.
- [ ] **Git Commit:** `git commit -m "feat(phase-2a): hapus mode 3, stabilisasi mode 1-2 untuk chess.com firefox, dan panduan mode"`

---

## Sub-Fase 2B: Gerbang Lisensi Komersial (`arcmove.web.id`)

### 2B.1 Infrastruktur Kriptografi & Penyimpanan Aman
- [x] Konfigurasi `ARCMOVE_ED25519_PUBLIC_KEY` dan `ARCMOVE_API_BASE_URL` melalui `local.properties` -> `BuildConfig`.
- [x] Implementasi `DeviceFingerprintProvider` (`DeviceIdProvider`, `device_hash` SHA-256 stabil).
- [x] Implementasi `LicenseStorage` berbasis `SecurePrefsManager` (Android Keystore `AES/GCM/NoPadding` + `SharedPreferences` — menyimpan `license_key`, `session_token`, `signed_offline_payload`, `last_server_time_ms`, `last_elapsed_realtime_ms`, dan `last_app_config` secara atomik).
- [x] Implementasi `OfflineLicenseVerifier` & `Ed25519Verifier` pure Kotlin RFC 8032 (verifikasi signature Ed25519 API 26–37, cek `device_hash`, cek `valid_until` 48 jam, cek `expires_at`, dan deteksi *clock rollback*).

### 2B.2 Integrasi API & `app_config`
- [x] Implementasi HTTP client (`POST /api/v1/license/activate` dan `POST /api/v1/license/verify`) dengan header `User-Agent: ArcMoveAndroid/2.0` dan kontrak JSON bersih (tanpa field AI).
- [x] Implementasi `LicenseManager` untuk alur: Startup Verify Online -> Fallback Offline 48 Jam -> Handle Revoked/Expired/Device Mismatch.
- [x] Implementasi handler `app_config`: layar `maintenance_mode`, dialog wajib update (`min_app_version_code`), dan banner `announcement_text`.

### 2B.3 UI Aktivasi & Service Guard
- [x] Buat **Layar Aktivasi KEY** (`LicenseActivationActivity`, input format `ARCM-XXXX-XXXX-XXXX`, tombol Aktifkan, pesan error jelas, tanpa tautan eksternal).
- [x] Tampilkan status lisensi ringkas di layar utama (aktif / mode offline + masa berlaku / Lifetime + tombol Keluar / Ganti Key).
- [x] Pasang pengecekan lisensi wajib di dalam `FloatingBubbleService.onStartCommand()` dan `ScreenCaptureService.onStartCommand()` agar overlay & capture tidak bisa dijalankan tanpa lisensi valid.

### 2B.4 Gate Verifikasi & Commit 2B
- [x] Unit test lulus: validasi Ed25519 (RFC 8032 + raw 32B/64B Base64 + tampered), batas offline 48 jam, *clock rollback*, parsing respons API & `app_config`.
- [ ] Terminal gate lulus: `.\gradlew.bat testDebugUnitTest installDebug` (`testDebugUnitTest`, `assembleDebug`, dan `lintDebug` sudah lulus 100%; tinggal `installDebug` ke HP fisik).
- [ ] Uji fisik di HP dengan panel `arcmove.web.id`:
  1. Aktivasi key baru -> sukses masuk aplikasi & overlay jalan.
  2. Mode Pesawat (< 48 jam) -> aplikasi tetap jalan normal.
  3. Revoke key dari panel admin -> saat online, aplikasi langsung terkunci & overlay ditolak.
  4. Reset Device -> aktivasi ulang berjalan normal.
- [ ] **Git Commit:** `git commit -m "feat(phase-2b): integrasi lisensi komersial ed25519 offline 48 jam dan app_config"`

---

## Sub-Fase 2C: Production Hardening & APK Release v2.0.0

### 2C.1 Konfigurasi Release & Keamanan
- [x] Naikkan `versionCode = 2` dan `versionName = "2.0.0"` di `app/build.gradle.kts`.
- [x] Aktifkan `isMinifyEnabled = true` & `isShrinkResources = true` pada `buildTypes.release`.
- [x] Susun `proguard-rules.pro` (keep JNI/native `libstockfish.so`, ONNX/ML Kit, OkHttp/Coroutines; obfuscate & repackage penuh logika lisensi, Ed25519, dan `SecurePrefsManager`).
- [x] Pastikan tidak ada log sensitif (token/key/device_hash) tercetak pada build `release` (serta strip `Log.v/d/i` via R8 dan `allowBackup="false"`).
- [x] Konfigurasi signing release keystore lokal (kredensial keystore disimpan di `local.properties` / luar Git, dilindungi `.gitignore`).

### 2C.2 Gate Verifikasi & Release Tag
- [x] Terminal gate lulus: `.\gradlew.bat testDebugUnitTest lintDebug assembleRelease`.
- [ ] Pasang dan uji APK Release (`app-release.apk`) di HP fisik: aktivasi key, Mode Pesawat, Mode 1 & Mode 2 di Chess.com Firefox berjalan identik tanpa crash ProGuard.
- [ ] **Git Commit & Tag:** `git commit -m "chore(phase-2c): konfigurasi release r8 proguard dan kesiapan produksi v2.0.0"` lalu `git tag v2.0.0`.