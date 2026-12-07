# PocoPro Cam

Aplikasi kamera Android (Kotlin + Camera2) untuk POCO X8 Pro, dengan zoom halus saat rekam video, mode Pro, dan integrasi Shizuku.

**Status: kode ini belum dikompilasi atau diuji di perangkat.** Dibuat tanpa Android SDK, jadi kemungkinan ada error build kecil atau perilaku yang perlu disesuaikan di HP-mu.

## Cara build
1. Buka folder `PocoProCam` di Android Studio (Ladybug atau lebih baru). Biarkan Gradle sync dan membuat wrapper.
2. Colok HP (USB debugging aktif), lalu Run.
3. Pasang Shizuku dari https://shizuku.rikka.app/download/ dan Start lewat Wireless debugging.
4. Buka PocoPro Cam. Aplikasi mendeteksi perangkat, lalu meminta izin Shizuku.

## Fitur
- Deteksi perangkat: membaca merek, model, `ro.product.marketname`, dan chipset. Jika bukan POCO X8 Pro, aplikasi tetap jalan.
- Alur Shizuku: cek aktif, minta izin, lalu lewat UserService menjalankan `pm grant` (kamera, mikrofon), whitelist battery optimization, dan izin background.
- Zoom halus: pinch dan tombol preset (0.6x, 1x, 2x, dst. sesuai rentang kamera) digerakkan pegas critically damped di skala logaritmik. Kecepatan bisa diganti (Cepat, Halus, Sinematik) di panel Pro.
- Mode Pro: eksposur manual (ISO + shutter), brightness (EV), fokus manual, kontras, white balance, stabilisasi video. Kontrol yang tidak didukung hardware otomatis nonaktif.
- Foto JPEG (4:3) dan video MP4 H.264 (4K atau 1080p, 24/30/60 fps sesuai dukungan), disimpan ke DCIM/PocoProCam dan Movies/PocoProCam.

## Batasan yang perlu kamu tahu
- Shizuku tidak membuka fitur kamera tersembunyi. Ia hanya memberi akses level shell ke sistem. Yang bisa dilakukan kamera tetap ditentukan Camera2 API dan HAL milik Xiaomi/POCO.
- Saturasi dan sharpness tidak punya kontrol langsung di Camera2, jadi belum ada. Kontras memakai tonemap curve, hanya aktif kalau HP mendukung `TONEMAP_MODE_CONTRAST_CURVE`.
- Aplikasi memakai kamera logical belakang (zoom 0.6x sampai tele, kalau diekspos HP). Perpindahan lensa saat zoom diatur oleh HAL dan bisa terasa sedikit "klik" di titik pindah.
- Kalau nama pasar HP tidak terbaca, tambahkan kode model ke `extraModelCodes` di `DeviceDetector.kt`.

## Ide lanjutan
Tap-to-focus, histogram, pilih lensa fisik, HEVC/10-bit, RAW (DNG), dan pengaturan simpan preset Pro.
