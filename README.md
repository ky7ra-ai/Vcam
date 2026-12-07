# Vcam

Aplikasi kamera Android (Kotlin + Camera2) dengan zoom halus, mode Pro, stabilizer, video 60 fps / H.265 / HDR, dan integrasi Shizuku. Dibuat untuk POCO X8 Pro, tapi semua opsi menyesuaikan kemampuan perangkat.

## Download
Ambil `Vcam.apk` terbaru di halaman [Releases](../../releases). Setiap push ke `main` membangun APK baru lewat GitHub Actions.

- APK ditandatangani dengan keystore tetap (`app/vcam.keystore`), jadi build baru menimpa yang lama tanpa uninstall.
- Keystore ada di repo publik: hanya untuk pemakaian pribadi, bukan Play Store.

## Mode
FOTO, POTRET, MALAM, VIDEO, SINEMATIK, PRO (geser baris mode di bawah).

| Mode | Cara kerja |
|---|---|
| Foto | JPEG, opsi rasio (4:3, 16:9, 1:1), resolusi, HDR, flash |
| Potret | Scene potret bila ada + blur latar software (ML Kit, hanya untuk orang) |
| Malam | Scene malam bawaan HAL bila ada, noise reduction kualitas tinggi, eksposur lebih panjang |
| Video | Resolusi, fps 24/30/60, HDR, stabilizer, H.264/H.265 |
| Sinematik | Video 24 fps, zoom lambat, stabilizer terbaik. Blur latar real-time pada video tidak ada |
| Pro | ISO, shutter, EV, fokus manual, kontras, white balance |

## Pengaturan
Ikon di kanan atas. Tab Foto, Video, Umum mengikuti aplikasi kamera bawaan: jarak fokus bawaan, format gambar (JPG / JPG+RAW), kualitas, pengukuran, selfie, tipe rana, fokus pelacakan, distorsi lensa, grid, pengkodean video, audio, HDR10+, laju bingkai otomatis. Umum berisi info kamera/FPS dan diagnostik Shizuku.

## Kurva zoom
Pengaturan > Video (atau Umum, atau tombol di panel Pro) > **Kurva dan kecepatan zoom**. Geser dua titik kontrol untuk membentuk kurva percepatan (cubic-bezier, seperti easing CSS) dan atur level kecepatan 1-10. Ada preset Linear, Halus, Sinematik, dll. Berlaku untuk zoom lewat tombol 0.6x/1x/2x dan tombol volume. Cubit dua jari tetap mengikuti jari. Mode Sinematik otomatis dua kali lebih lambat.

## Shizuku
Aplikasi mendeklarasikan izin `moe.shizuku.manager.permission.API_V23` agar muncul di **Shizuku > Aplikasi yang diizinkan**. Jika dialog izin tidak muncul (HyperOS sering memblokir pop-up dari latar belakang), aktifkan Vcam dari daftar itu. Titik di pojok kanan atas: abu = mati, kuning = izin ada tapi layanan belum tersambung, hijau = tersambung.

## Batasan
- Shizuku tidak membuka fitur kamera tersembunyi; kemampuan kamera tetap ditentukan Camera2 dan HAL pabrikan.
- 60 fps selalu ditawarkan; jika HAL menolak, aplikasi turun otomatis dan menampilkan fps nyata saat merekam. 4K60 bisa saja hanya tersedia di aplikasi kamera bawaan.
- HDR video butuh dukungan 10-bit di kamera dan encoder; jika ditolak, aplikasi mencoba profil lain lalu SDR.
- HDR foto: memakai scene HDR bawaan bila ada, kalau tidak 3 foto digabung software (jaga ponsel diam).
- Pelacakan fokus berupa tap-to-focus dengan area dipertahankan, bukan pelacakan objek penuh.
