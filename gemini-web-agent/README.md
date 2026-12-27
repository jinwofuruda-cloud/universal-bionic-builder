# Gemini Agent

Aplikasi Android yang membungkus **situs gemini.google.com** menjadi **API lokal yang kompatibel dengan OpenAI**.

> Tidak membobol, tidak memalsukan, dan tidak memakai API privat: aplikasi membuka situs Gemini asli
> lewat WebView, memakai akun Anda sendiri, menyuntikkan prompt ke halaman, lalu mengubah aliran SSE
> situs menjadi protokol OpenAI standar. Status login, mode, dan unggahan lampiran tetap memakai situs.

---

## Fitur

- **Kompatibel OpenAI**: `/v1/chat/completions` (streaming / non-streaming), `/v1/models`, `/health`
- **Pemetaan model**: `gemini` (alias `gemini-2.5-flash` dan `gemini-2.5-pro`)
- **Pemisahan pemikiran / jawaban**: DeepThink → `reasoning_content`, jawaban → `content`
- **Pemanggilan alat**: definisi alat disuntikkan ke prompt, hasil `<|tool▁calls▁begin|>…<|tool▁calls▁end|>` diubah menjadi `tool_calls` standar
- **MCP (Model Context Protocol)**: hubungkan server MCP dari UI, alat digabung otomatis, dan dapat dijalankan di sisi server
- **Percakapan multi-turn**: memakai konteks sesi situs (hanya mengirim bagian baru), tersedia mode tanpa status
- **Gambar / berkas**: mendukung `image_url` (data URL atau http) dan blok berkas
- **Anti-tarik**: jika balasan ditarik atau difilter situs, konten asli dari cache lokal tetap dikembalikan
- **Pemantauan konteks**: memperkirakan token sesi terhadap batas situs, membuat percakapan baru otomatis saat ambang tercapai
- **Toleransi alat**: JSON bertingkat / ter-escape diperbaiki otomatis; penanda alat di teks tidak bocor ke jawaban

---

## Android (APK)

### Unduh dan pasang
Unduh `GeminiAgent-x.x.x.apk` dari [Releases](https://github.com/Hiweny/gemini-web-agent/releases), lalu pasang.

### Penggunaan
1. Buka aplikasi (layanan dan situs dimuat otomatis).
2. Buka tab **Obrolan**, masuk ke akun Gemini Anda.
3. Di tab **Kontrol**, salin **Base URL** (default `http://127.0.0.1:8787/v1`) dan **API Key** (default `sk-geminiagent`).

```bash
curl http://127.0.0.1:8787/v1/chat/completions \
  -H "Content-Type: application/json" -H "Authorization: Bearer sk-geminiagent" \
  -d '{"model":"gemini","messages":[{"role":"user","content":"Halo"}],"stream":true}'
```

> Server HTTP hanya mendengarkan `127.0.0.1`, sehingga hanya bisa dipanggil oleh aplikasi di perangkat yang sama.

### Mengatur dan Menggunakan MCP (Model Context Protocol)
1. **In-App Standalone MCP (Otomatis)**:
   - Cukup aktifkan toggle **Aktifkan MCP** di tab Kontrol.
   - Layanan MCP in-app bawaan (`builtin_geminiagent`) langsung aktif menyediakan tools otonom (`geminiagent_status`, `geminiagent_new_session`, `geminiagent_chat`, `geminiagent_history`, `geminiagent_delete_session`, `geminiagent_agent`) tanpa perlu server eksternal.
2. **Server MCP Eksternal**:
   - Buka **Kontrol → MCP → Kelola server MCP → Tambah**.
   - Isi nama, URL (`http://` atau `https://`), transport (`http` untuk Streamable HTTP, `sse` untuk transport SSE lama), header HTTP bila perlu, dan waktu tunggu.
3. Aktifkan **Jalankan alat MCP otomatis** agar server mengeksekusi alat MCP dan melanjutkan jawaban tanpa campur tangan klien.
4. Atur **Maksimum putaran MCP** (default 6) untuk membatasi jumlah putaran pemanggilan alat.

Aplikasi dilengkapi smart alias resolution yang mengenali pemanggilan alat format standar (`mcp_<server>_<alat>`), format nama asli (`<alat>`), format native Gemini V3/R1 (`<｜tool call begin｜>function<｜tool sep｜>...`), maupun format XML `<tool_call>`, menghilangkan false-positif penolakan alat.

### Modern Debian 13 (Trixie) Rootfs Container
Aplikasi menyematkan virtualisasi rootless PRoot Linux (arsitektur Dedroid) berkecepatan tinggi dengan akselerator kernel (`process_vm = yes`, `seccomp_filter = yes`):
- **Lingkungan OS Nyata**: Menyediakan rootfs Debian 13 arm64 yang mendukung `apt`, `dpkg`, `bash`, `python3`, `patch`, `git`, serta compiler native.
- **Tools MCP Debian**: Gemini dapat menjalankan perintah langsung tanpa batasan `noexec` Android:
  - `debian_status`: Cek status instalasi, arsitektur, dan kapasitas disk.
  - `debian_install`: Bootstrap dan unduh rootfs Debian 13 secara otomatis.
  - `debian_exec`: Eksekusi perintah bash / script / patch dengan timeout dan isolasi aman.
  - `debian_write_file` & `debian_read_file`: Baca/tulis berkas dan patch ke filesystem Debian atau workspace.
- **Mount Otomatis Storage Android**: `/storage/emulated/0` dan `/sdcard` terhubung langsung ke dalam container.

### CLI Standalone
Tersedia binary mandiri yang siap digunakan di terminal Android/Termux/AGY:
- `ds-debian`: Container CLI untuk mengelola, memasang, atau menjalankan shell/perintah di Debian 13 Trixie (`ds-debian status`, `ds-debian run "<cmd>"`, `ds-debian shell`).
- `geminiagent-mcp`: Standalone MCP stdio server berbasis Java 17 JAR.
- `dsmcp`: Standalone Python 3.14 reverse-engineered client/agent dengan akselerasi C core PoW (270k+ hash/s).

### Tampilan
Navigasi bawah dua halaman: **Kontrol** (status, alamat, kunci, statistik, pengaturan, MCP, log) dan **Obrolan** (WebView Gemini). Tema gelap mengikuti sistem.

### Sesi dan konteks
- **Mode tanpa status (default)**: seluruh percakapan dikirim ke situs setiap permintaan.
- **Pemantauan konteks**: memperkirakan token (karakter CJK ≈1,35 token/karakter, lainnya ≈4 karakter/token). Saat ambang tercapai (default 70%), percakapan baru dibuat otomatis; percakapan lama tetap ada.
- Nilai **Batas konteks (token)** dan **Ambang percakapan baru (%)** dapat diubah di Kontrol.

### Keep-alive
Notifikasi foreground dan wake lock menjaga layanan HTTP tetap hidup. Tersedia opsi mulai otomatis setelah boot,
daftar putih penghemat baterai, dan layanan aksesibilitas untuk memulai ulang layanan yang dihentikan sistem.

---

## Arsitektur

```
Klien eksternal (ChatBox / Open WebUI / alat kompatibel OpenAI / curl)
        │  HTTP (hanya 127.0.0.1)
        ▼
Server HTTP di aplikasi (rute kompatibel OpenAI + SSE)
        │  urai permintaan → susun teks yang disuntikkan
        ▼
Kanal native ↔ halaman (reqId; perintah masuk / event keluar)
        ▼
WebView Android · gemini.google.com
        │  bridge.js:
        │   · cari kolom input → suntik prompt → klik kirim
        │   · kaitkan XHR: urai SSE, pisahkan pemikiran/jawaban
        │   · anti-tarik: simpan konten asli sebelum ditarik
        │   · lampiran: base64 → File → input[type=file]
        ▼
Respons kompatibel OpenAI (streaming / non-streaming + tool_calls)
```

## Membangun sendiri

```bash
./gradlew :app:assembleRelease
# Hasil: app/build/outputs/apk/release/app-release.apk
```

Push tag `v*` akan memicu GitHub Actions untuk membangun dan merilis APK.

## Izin

| Izin | Kegunaan |
|------|----------|
| INTERNET | Memuat situs Gemini |
| FOREGROUND_SERVICE(_DATA_SYNC) | Layanan foreground agar API HTTP tetap hidup |
| POST_NOTIFICATIONS | Notifikasi status panggilan API |
| WAKE_LOCK / RECEIVE_BOOT_COMPLETED | Bangun latar belakang dan mulai otomatis setelah boot |
| REQUEST_IGNORE_BATTERY_OPTIMIZATIONS | Mencegah layanan dihentikan penghemat baterai |
| Aksesibilitas (opsional) | Memulai ulang layanan saat dihentikan atau macet |

## Keamanan dan catatan

- Server HTTP hanya mendengarkan `127.0.0.1`, tidak terbuka ke LAN atau internet.
- Status login hanya tersimpan di cookie WebView perangkat, tidak diunggah ke pihak ketiga.
- Gunakan untuk belajar dan produktivitas pribadi; patuhi ketentuan layanan Gemini.

## Lisensi

MIT
