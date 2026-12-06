# Project Cam

![Version](https://img.shields.io/badge/version-1.0%20Beta-FFC107?style=flat-square)
![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%2B)-22C55E?style=flat-square)
![License](https://img.shields.io/badge/license-MIT-blue?style=flat-square)
![Telegram](https://img.shields.io/badge/Telegram-%40zaiverid-22D3EE?style=flat-square)

> **"Kamera HD untuk semua HP. Termasuk HP kentang."**

---

## Deskripsi

**Project Cam** adalah aplikasi kamera Android *offline-first* yang dirancang khusus untuk mengangkat hasil tangkapan HP dengan sensor kamera kelas entry-level ("HP kentang") agar lebih tajam, bersih dari noise, dan memiliki dynamic range lebih luas—tanpa hardware tambahan maupun koneksi internet.

Dengan menggabungkan **Computational Photography** (penumpukan multi-frame berurutan dengan kompensasi goyangan tangan, HDR exposure bracketing `-2 / 0 / +2 EV`, dan Lucky Imaging untuk foto bulan) serta **On-Device AI** berbasis **TensorFlow Lite + GPU Delegate**, Project Cam memproses foto langsung di perangkat. Untuk HP dengan RAM <= 3GB, sistem *Device Capability Profiler* secara otomatis menurunkan beban burst dan ukuran tile agar aplikasi tetap stabil dan tidak *OutOfMemoryError*.

---

## Fitur Utama

### 📷 Kamera & Kontrol Manual
- **Mode Foto Dasar**: Auto HD, Timer (`OFF` / `3s` / `10s`), Grid 3x3, Horizon Spirit Level, Flash (`OFF` / `AUTO` / `ON`), Rasio (`4:3`, `16:9`, `1:1`, `3:4`).
- **Mode Khusus**: Night Mode (stacking + denoise malam), Pro Mode (ISO, Shutter Speed, Manual Focus, White Balance Kelvin, Focus Peaking), Portrait Bokeh, Macro + Focus Peaking, Panorama (dipandu gyroscope), Video (1080p/4K + EIS), Slow-Mo (menyesuaikan FPS hardware), dan Timelapse MP4 encoder (`MediaCodec` + `MediaMuxer`).
- **Preset Default**: `Auto HD`, `Night Stack`, `Moon SuperRes`, dan `Portrait Bokeh`.

### 🧠 AI & Computational Photography (100% Offline)
- **Multi-Frame Stacking**: Menangkap beberapa frame beruntun, mencari pergeseran global (SAD block alignment), dan menggabungkan dengan pembobotan robust agar noise sensor turun drastis.
- **AI Denoise & HDR**: Mendukung model TFLite terkuantisasi (`nafnet_denoise_int8.tflite`, `hdrnet_tone_int8.tflite`) dengan fallback kernel komputasi lokal (bilateral denoise & Mertens exposure fusion).
- **AI Super Resolution (2x / 4x)**: Tiled inference `realesrgan_lite_int8.tflite` agar aman di RAM kecil.
- **Deteksi Objek & Scene Otomatis**: Mendeteksi Wajah, Makanan, Dokumen/Teks, Bintang, dan Bulan secara *real-time* dari stream `ImageAnalysis` YUV.
- **Toggle AI ON / RAW**: Satu ketukan di bar atas untuk membandingkan atau mematikan pemrosesan AI.

### 🌕 Zoom Jauh & Moon Mode (Transparan & Jujur)
- **Digital Zoom 1x–100x**: Menggunakan zoom optik/sensor bawaan hingga batas hardware perangkat, lalu melanjutkan dengan **Digital Zoom + AI Enhancement** (bukan klaim zoom optik palsu).
- **Moon Mode**:
  - Deteksi objek bulan berbasis kontras langit gelap & rasio kebulatan disc.
  - Monitor stabilitas **Tripod Detection** real-time via Accelerometer (`TripodSensorMonitor`).
  - **Lucky Imaging**: Mengambil burst frame, menilai ketajaman tiap frame menggunakan Laplacian variance, menyelaraskan titik pusat bulan, menumpuk frame terbaik, lalu meningkatkan detail kawah.
  - **Info Jujur di UI**: *"Moon Mode — hasil terbaik di tripod, kamera HP tidak bisa zoom optik 30x seperti iPhone Pro."*

---

## Screenshot

| Viewfinder Auto & Level | Moon Mode & Tripod Monitor | Pro Mode + Focus Peaking | Galeri & Detail AI |
| :---: | :---: | :---: | :---: |
| `[Placeholder: Viewfinder]` | `[Placeholder: Moon Mode]` | `[Placeholder: Pro Mode]` | `[Placeholder: Gallery]` |

---

## Cara Install

### 1. Download APK Rilis
Unduh build APK resmi terbaru melalui situs:
- **Website**: [https://projectcam.web.id](https://projectcam.web.id)

### 2. Build from Source
1. Clone repository ini:
   ```bash
   git clone https://github.com/projectcam/project-cam-android.git
   cd project-cam-android
   ```
2. *(Opsional untuk model neural penuh)* Letakkan file model TFLite terkuantisasi (`< 200 MB` total) ke `app/src/main/assets/models/` sesuai daftar pada `app/src/main/assets/models/models_manifest.json`. Tanpa file biner model pun aplikasi tetap berjalan penuh menggunakan kernel computational photography bawaan.
3. Buka project di Android Studio (AGP 9.x, JDK 11+) atau jalankan via Gradle:
   ```bash
   gradle :app:assembleDebug
   ```
4. Install APK hasil build dari `app/build/outputs/apk/debug/` ke perangkat Android 7.0+.

---

## Cara Pakai

- **Basic Shooting (Auto HD)**: Arahkan kamera, sejajarkan garis horizon hingga hijau, lalu tekan tombol shutter bulat putih di bawah. Multi-frame HDR & stacking berjalan otomatis.
- **Night Mode**: Pilih mode `MALAM` di pemilih mode bagian atas. Tahan HP stabil 1–2 detik saat menangkap tumpukan frame malam.
- **Moon Mode**:
  1. Pilih mode `BULAN` dan arahkan ke bulan di malam cerah.
  2. Naikkan zoom ke `10x–30x` (perhatikan label *"Digital Zoom + AI Enhancement"*).
  3. Pasang HP di **tripod** atau sandarkan ke bidang padat sampai indikator berubah menjadi *"Tripod stabil terdeteksi"*, lalu tekan shutter.
- **AI Enhancement Toggle**: Ketuk tombol `AI ON` di kanan atas untuk beralih ke mode `RAW` polos kapan saja.

---

## Tech Stack & AI Models

- **Bahasa & UI**: Kotlin, Classic XML Layouts + ViewBinding, Material 3 Dark Theme
- **Kamera**: CameraX (`Core`, `Camera2`, `Lifecycle`, `View`, `Video`) + `Camera2Interop`
- **AI & Inference**: TensorFlow Lite + GPU Delegate + XNNPACK CPU fallback
- **Model AI Target (< 200 MB Quantized)**:
  - `realesrgan_lite_int8.tflite` (~42 MB) — Upscale 2x/4x
  - `nafnet_denoise_int8.tflite` (~34 MB) — Low-light Denoise
  - `hdrnet_tone_int8.tflite` (~18 MB) — Tone Mapping
  - `efficientdet_lite0.tflite` (~16 MB) — Deteksi Objek/Scene
  - `blazeface_short_range.tflite` (~4 MB) — Deteksi Wajah
- **Database & Penyimpanan**: Room (metadata galeri & preset), DataStore Preferences, Android `MediaStore` API, ExifInterface, `MediaCodec` + `MediaMuxer`

---

## Struktur Project

```text
app/src/main/
├── assets/models/
│   └── models_manifest.json
├── java/com/project/cam/
│   ├── ai/
│   │   ├── AiEnhancer.kt
│   │   ├── DeviceCapabilityProfiler.kt
│   │   ├── MoonModeHandler.kt
│   │   └── ObjectDetector.kt
│   ├── camera/
│   │   ├── Camera2RawHelper.kt
│   │   └── CameraController.kt
│   ├── processing/
│   │   ├── ComputationalPipeline.kt
│   │   ├── FocusPeakingProcessor.kt
│   │   ├── MultiFrameStacker.kt
│   │   └── TimelapseEncoder.kt
│   ├── storage/
│   │   ├── AppDatabase.kt
│   │   ├── CameraRepository.kt
│   │   ├── MediaStoreSaver.kt
│   │   └── Models.kt
│   ├── ui/
│   │   ├── CameraOverlayView.kt
│   │   ├── CameraViewModel.kt
│   │   ├── GalleryActivity.kt
│   │   ├── MainActivity.kt
│   │   └── SettingsActivity.kt
│   └── utils/
│       ├── ImageUtils.kt
│       └── TripodSensorMonitor.kt
└── res/layout/
    ├── activity_gallery.xml
    ├── activity_main.xml
    ├── activity_settings.xml
    └── item_gallery_photo.xml
```

---

## Requirements

- **OS**: Android 7.0 Nougat (API 24) atau lebih baru
- **RAM**: Minimal 2 GB (mode hemat HP kentang aktif otomatis di <= 3 GB)
- **Storage**: Minimal 500 MB ruang kosong untuk hasil foto/video & cache burst
- **Hardware**: Kamera belakang dengan Autofocus (disarankan punya Gyroscope untuk Panorama & Level akurat)

---

## Known Limitations (Jujur)

1. **Zoom Optik Terbatas Hardware**: Zoom 10x–100x pada HP tanpa lensa periskop tetap bersifat **digital crop + AI enhancement**, bukan zoom optik sejati.
2. **Moon Mode Butuh Stabilitas Ekstra**: Tanpa tripod atau tumpuan kokoh, getaran tangan pada zoom tinggi membuat detail kawah bulan sulit dikunci.
3. **Kecepatan Proses di HP Low-End**: Penumpukan banyak frame dan upscale AI membutuhkan waktu 1–4 detik di CPU kelas entry-level.
4. **Bukan Pengganti Kamera Profesional**: Sensor fisik kecil pada smartphone memiliki batas fisika cahaya yang tidak sepenuhnya bisa digantikan oleh software.

---

## Roadmap

- **v1.0 Beta** *(Saat Ini)*: Core CameraX + Camera2Interop, Multi-frame stack, HDR bracketing, Moon Mode + Tripod detector, Room presets, Gallery + Photo Picker AI Enhance, Timelapse MP4.
- **v1.0 Stable**: Integrasi penuh penulisan file RAW `.dng` langsung lewat `DngCreator`, peningkatan alignment berbasis OpenGL ES shader, dan optimasi memory footprint.
- **v2.0**: Custom LUT import untuk Color Grading, Astro-stacking mode (star trails & Milky Way alignment), serta preset komunitas.

---

## Kontribusi & Lisensi

Kontribusi (PR, bug report, dan tuning device HP kentang) sangat terbuka!
Dirilis di bawah lisensi **MIT License**.

---

## Kontak

- **Download**: [https://projectcam.web.id](https://projectcam.web.id)
- **Feedback / Bug Report**: Telegram [@zaiverid](https://t.me/zaiverid)

---

## Disclaimer

Hasil pemrosesan AI Enhancement (terutama pada zoom ekstrem, Moon Mode, dan kondisi minim cahaya) dapat mengalami *over-sharpening* atau rekonstruksi tekstur yang sedikit berbeda dari kondisi optik asli. Selalu aktifkan opsi **"Simpan foto asli untuk perbandingan (A/B)"** di Pengaturan jika ingin membandingkan hasil AI dengan foto mentah sensor.
