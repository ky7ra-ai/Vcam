# Vcam

Aplikasi kamera Android (Kotlin + Camera2) dengan zoom halus untuk video, mode Pro, stabilizer, dan integrasi Shizuku. Dibuat untuk POCO X8 Pro, tapi pilihan videonya otomatis menyesuaikan kemampuan perangkat.

## Download
Ambil `Vcam.apk` terbaru di halaman [Releases](../../releases). Setiap push ke `main` membangun APK baru otomatis lewat GitHub Actions.

- APK ditandatangani dengan keystore tetap (`app/vcam.keystore`), jadi build baru bisa menimpa yang lama tanpa uninstall.
- Keystore ini ada di repo publik, jadi hanya cocok untuk pemakaian pribadi, bukan untuk Play Store.

## Pemakaian
1. Pasang dan Start Shizuku (Wireless debugging) dari https://shizuku.rikka.app/download/.
2. Buka Vcam. Aplikasi mendeteksi perangkat, lalu meminta izin Shizuku.
3. Pilih FOTO atau VIDEO di bawah. Di mode VIDEO muncul pilihan resolusi, fps, dan stabilizer.

## Fitur
- **Deteksi perangkat**: membaca merek, model, nama pasar, dan chipset.
- **Shizuku**: cek aktif, minta izin, lalu memberi izin kamera/mikrofon dan mengecualikan aplikasi dari pembatasan baterai.
- **Video sesuai perangkat**: resolusi (4K/1080p/720p) dan fps (24/30/60) hanya yang benar-benar didukung hardware. Jika konfigurasi ditolak, aplikasi otomatis turun ke 30 fps lalu ke resolusi lebih rendah.
- **Stabilizer**: Mati, Standar (EIS), OIS, OIS + EIS, dan Sinematik (preview stabilization). Hanya mode yang didukung HP yang muncul.
- **Zoom halus**: pegas critically damped di skala logaritmik dengan batas kecepatan. Pinch, tombol preset, dan tombol +/- (tahan untuk zoom konstan). Kecepatan bisa diubah di panel Pro (Cepat, Halus, Sinematik).
- **Mode Pro**: ISO, shutter, brightness (EV), fokus manual, kontras, white balance. Kontrol yang tidak didukung otomatis nonaktif.
- Hasil tersimpan di `DCIM/Vcam` (foto) dan `Movies/Vcam` (video).

## Batasan
- Shizuku tidak membuka fitur kamera tersembunyi. Kemampuan kamera tetap ditentukan Camera2 dan HAL milik pabrikan.
- Saturasi dan sharpness tidak punya kontrol langsung di Camera2.
- Perpindahan lensa saat zoom diatur oleh HAL dan bisa terasa sedikit "klik" di titik pindah.
- Jika nama pasar HP tidak terbaca, tambahkan kode model ke `extraModelCodes` di `DeviceDetector.kt`.

## Build sendiri
Buka folder ini di Android Studio, tunggu Gradle sync, lalu Run. Atau jalankan workflow "Build Vcam APK" dari tab Actions.
